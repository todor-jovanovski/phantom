"""One profile served as a Bumble device: advertising, the GATT server, behaviours, and the fault hooks.

This module asks `faults` what to do at each hook and carries it out; it never inspects a fault rule.
"""

from __future__ import annotations

import asyncio
import contextvars
import hashlib
import logging
from collections.abc import Coroutine
from functools import reduce
from operator import or_
from typing import Any
from uuid import UUID

from bumble import gatt
from bumble.att import ATT_Error
from bumble.core import UUID as BumbleUuid
from bumble.device import AdvertisingType, Connection, Device
from bumble.hci import HCI_CONNECTION_TIMEOUT_ERROR, Address

from phantom import advertising as ad
from phantom.behaviours import Clock, ticks
from phantom.events import EventLog
from phantom.faults import (
    ArmedFault,
    ConnectionFaults,
    Disconnect,
    FaultRule,
    LinkLoss,
    RequestConnectionParameters,
    RequestMtu,
    RequestOutcome,
    describe,
)
from phantom.netsim import NetsimLink, RadioUnavailable
from phantom.profile import Echo, Generator, Profile, Replay, Sequence, initial_value
from phantom.uuids import encoded_size

log = logging.getLogger(__name__)

_PROPERTY_FLAGS = {
    "broadcast": gatt.Characteristic.Properties.BROADCAST,
    "read": gatt.Characteristic.Properties.READ,
    "writeNoResponse": gatt.Characteristic.Properties.WRITE_WITHOUT_RESPONSE,
    "write": gatt.Characteristic.Properties.WRITE,
    "notify": gatt.Characteristic.Properties.NOTIFY,
    "indicate": gatt.Characteristic.Properties.INDICATE,
    "signedWrite": gatt.Characteristic.Properties.AUTHENTICATED_SIGNED_WRITES,
    "extendedProps": gatt.Characteristic.Properties.EXTENDED_PROPERTIES,
}
_PERMISSION_FLAGS = {"read": gatt.Characteristic.READABLE, "write": gatt.Characteristic.WRITEABLE}

# Bumble calls one value callback for a read and for each blob of a long read, and one write callback for
# write requests and write commands. Faults count reads and only answer requests, so the GATT server's
# handlers are wrapped to say which kind of PDU the callback is serving.
_pdu_kind: contextvars.ContextVar[str] = contextvars.ContextVar("phantom_pdu_kind", default="request")


class PhantomError(Exception):
    """A control request this peripheral cannot carry out; the message goes back to the caller."""


def device_address(profile_name: str) -> Address:
    """A static random address derived from the profile name, so an app that remembers the address of a
    device finds it again on the next run."""
    octets = bytearray(hashlib.sha256(profile_name.encode()).digest()[:6])
    octets[0] |= 0xC0
    return Address(":".join(f"{octet:02X}" for octet in octets))


def create_device(profile: Profile, hci_source: Any, hci_sink: Any) -> Device:
    return Device.with_hci(profile.device_name, device_address(profile.name), hci_source, hci_sink)


class Peripheral:
    def __init__(
        self,
        profile: Profile,
        device: Device,
        events: EventLog,
        clock: Clock,
        link: NetsimLink | None = None,
    ):
        self.profile = profile
        self.id = profile.name
        self.device = device
        self._events = events
        self._clock = clock
        self._link = link
        self._values = {c.name: initial_value(c.behaviour) for c in profile.characteristics}
        self._armed = [ArmedFault(i, rule, True) for i, rule in enumerate(profile.faults, start=1)]
        self._next_fault_id = len(self._armed) + 1
        self._gatt: dict[str, gatt.Characteristic] = {}
        self._names: dict[int, str] = {}
        self._connection: Connection | None = None
        self._faults: ConnectionFaults | None = None
        self._disconnected = asyncio.Event()
        self._subscriptions: dict[str, tuple[bool, bool]] = {}
        self._behaviours: dict[str, asyncio.Task] = {}
        self._connection_tasks: set[asyncio.Task] = set()
        self._background: set[asyncio.Task] = set()
        self._link_lost = False
        self._build_gatt()

    @property
    def connected(self) -> bool:
        return self._connection is not None

    @property
    def address(self) -> str:
        return str(self.device.random_address)

    def describe(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "address": self.address,
            "name": self.profile.device_name,
            "connected": self.connected,
            "radio": self._link is not None,
            "faults": [{"id": f.id, "fromProfile": f.from_profile, **describe(f.rule)} for f in self._armed],
        }

    async def start(self) -> None:
        self.device.gatt_server.max_mtu = self.profile.max_mtu
        self.device.on("connection", self._on_connection)
        self.device.on("characteristic_subscription", self._on_subscription)
        await self.device.power_on()
        await self._advertise()

    async def stop(self) -> None:
        for task in [*self._behaviours.values(), *self._connection_tasks, *self._background]:
            task.cancel()
        if self._link_lost:
            return
        if self._connection is not None:
            await self._connection.disconnect()
        await self.device.power_off()

    def arm(self, rule: FaultRule) -> ArmedFault:
        fault = ArmedFault(self._next_fault_id, rule, from_profile=False)
        self._next_fault_id += 1
        self._armed.append(fault)
        self._events.emit(self.id, "armed", faultId=fault.id, fault=describe(rule))
        if self._connection is not None:
            self._start_timed_fault(self._connection, fault)
        return fault

    def disarm(self, fault_id: int | None) -> list[int]:
        """Removes one armed fault, or every fault armed at runtime; the profile's own faults stay."""
        if fault_id is not None and not any(f.id == fault_id for f in self._armed):
            raise PhantomError(f"no fault with id {fault_id} is armed")
        removed = [f.id for f in self._armed if f.id == fault_id or (fault_id is None and not f.from_profile)]
        self._armed = [f for f in self._armed if f.id not in removed]
        if removed:
            self._events.emit(self.id, "disarmed", faultIds=removed)
        return removed

    async def reset(self) -> None:
        self.disarm(None)
        for name, characteristic in ((c.name, c) for c in self.profile.characteristics):
            if name not in self._behaviours:
                self._values[name] = initial_value(characteristic.behaviour)
        if self._link_lost:
            await self._reattach()

    async def disconnect(self, reason: int) -> None:
        connection = self._require_connection()
        await connection.disconnect(reason)

    async def link_loss(self, duration_ms: int) -> None:
        """Takes the device off the air for `duration_ms`. Nothing after the disconnection is reported may
        await, because a timed fault runs this in a task that the disconnection cancels."""
        if self._link is None:
            raise PhantomError("linkLoss needs the android-netsim transport, the only one Phantom can drop")
        if self._link_lost:
            raise PhantomError(f'"{self.id}" has already lost its link')
        # Advertising would otherwise restart, on this connection's end, on a controller that is gone.
        await self.device.stop_advertising()
        connection = self._connection
        await self._link.close()
        self._link_lost = True
        if connection is not None:
            # The controller that would report the supervision timeout is gone. Bumble is told only enough to
            # forget the connection, because its disconnection event would restart advertising on that controller.
            self.device.connections.pop(connection.handle, None)
            self.device.gatt_server.on_disconnection(connection)
            self._on_disconnection(connection, HCI_CONNECTION_TIMEOUT_ERROR)
        self._events.emit(self.id, "radio", on=False, durationMs=duration_ms)
        self._spawn(self._background, self._restore_link(duration_ms))

    async def notify(self, characteristic: str, value: bytes) -> None:
        self._require_characteristic(characteristic)
        self._require_connection()
        if characteristic not in self._subscriptions:
            raise PhantomError(f'the central has not subscribed to "{characteristic}"')
        await self._publish(characteristic, value)

    def set_value(self, characteristic: str, value: bytes) -> None:
        self._require_characteristic(characteristic)
        self._values[characteristic] = value

    async def request_mtu(self, mtu: int) -> int:
        return await self._exchange_mtu(self._require_connection(), mtu)

    async def _exchange_mtu(self, connection: Connection, mtu: int) -> int:
        # A device has one receive limit, so having told the central it takes `mtu`, it answers the
        # central's own exchange, which Android 13 still sends, with no more.
        self.device.gatt_server.max_mtu = min(self.profile.max_mtu, mtu)
        return await connection.gatt_client.request_mtu(mtu)

    async def request_connection_parameters(self, interval_ms: float, latency: int, timeout_ms: int) -> None:
        connection = self._require_connection()
        await connection.update_parameters(interval_ms, interval_ms, latency, timeout_ms)

    def _build_gatt(self) -> None:
        for service in self.profile.services:
            characteristics = []
            for spec in service.characteristics:
                characteristic = gatt.Characteristic(
                    _bumble_uuid(spec.uuid),
                    reduce(
                        or_, (_PROPERTY_FLAGS[p] for p in spec.properties), gatt.Characteristic.Properties(0)
                    ),
                    reduce(
                        or_,
                        (_PERMISSION_FLAGS[p] for p in spec.permissions),
                        gatt.Characteristic.Permissions(0),
                    ),
                    gatt.CharacteristicValue(read=self._reader(spec.name), write=self._writer(spec.name)),
                )
                self._gatt[spec.name] = characteristic
                self._names[id(characteristic)] = spec.name
                characteristics.append(characteristic)
            self.device.add_service(
                gatt.Service(_bumble_uuid(service.uuid), characteristics, primary=service.primary)
            )
        server = self.device.gatt_server
        server.on_att_read_blob_request = _tagged(server.on_att_read_blob_request, "blob")
        server.on_att_write_command = _tagged(server.on_att_write_command, "command")

    async def _advertise(self) -> None:
        advertising = self.profile.advertising
        scan_response = ad.scan_response(advertising)
        if advertising.connectable:
            kind = AdvertisingType.UNDIRECTED_CONNECTABLE_SCANNABLE
        elif scan_response is not None:
            kind = AdvertisingType.UNDIRECTED_SCANNABLE
        else:
            kind = AdvertisingType.UNDIRECTED
        await self.device.start_advertising(
            advertising_type=kind,
            auto_restart=advertising.connectable,
            advertising_data=ad.advertisement(advertising).to_bytes(),
            scan_response_data=scan_response.to_bytes() if scan_response else b"",
            advertising_interval_min=advertising.interval_ms,
            advertising_interval_max=advertising.interval_ms,
        )
        self._events.emit(self.id, "advertising", address=self.address)

    def _on_connection(self, connection: Connection) -> None:
        if self._connection is not None:
            self._spawn(self._background, connection.disconnect())
            return
        self._connection = connection
        self._disconnected = asyncio.Event()
        self._faults = ConnectionFaults(lambda: list(self._armed), self._clock.now_ms)
        connection.on("disconnection", lambda reason: self._on_disconnection(connection, reason))
        connection.on("connection_att_mtu_update", lambda: self._on_mtu(connection))
        connection.on("connection_parameters_update", lambda: self._on_parameters(connection))
        self._events.emit(self.id, "connected", peer=str(connection.peer_address), **_parameters(connection))

        plan = self._faults.on_connect()
        if plan.refusal is not None:
            self._emit_fault(plan.refusal)
            self._spawn(self._connection_tasks, connection.disconnect(plan.refusal.rule.reason))
            return
        for fault in plan.timed:
            self._start_timed_fault(connection, fault)

    def _on_disconnection(self, connection: Connection, reason: int) -> None:
        if connection is not self._connection:
            return
        self._events.emit(self.id, "disconnected", reason=reason)
        # Cancelled on the next turn of the loop: a task may be inside Bumble's own disconnect(), awaiting a
        # future that Bumble's listener for this same event has yet to resolve.
        loop = asyncio.get_running_loop()
        for task in [*self._behaviours.values(), *self._connection_tasks]:
            loop.call_soon(task.cancel)
        self._behaviours.clear()
        self._connection_tasks.clear()
        self._subscriptions.clear()
        self._values.update(
            {
                c.name: initial_value(c.behaviour)
                for c in self.profile.characteristics
                if _is_timed(c.behaviour)
            }
        )
        self.device.gatt_server.max_mtu = self.profile.max_mtu
        self._connection = None
        self._faults = None
        self._disconnected.set()

    def _on_mtu(self, connection: Connection) -> None:
        self._events.emit(self.id, "mtu", mtu=connection.att_mtu)

    def _on_parameters(self, connection: Connection) -> None:
        self._events.emit(self.id, "connectionParameters", **_parameters(connection))

    def _on_subscription(
        self, connection: Connection, characteristic: Any, notify: bool, indicate: bool
    ) -> None:
        name = self._names.get(id(characteristic))
        if name is None or connection is not self._connection or self._faults is None:
            return
        was_subscribed = name in self._subscriptions
        if not (notify or indicate):
            self._subscriptions.pop(name, None)
            if was_subscribed:
                self._stop_behaviour(name)
                self._events.emit(self.id, "unsubscribed", characteristic=name)
            return
        self._subscriptions[name] = (notify, indicate)
        if not was_subscribed:
            self._faults.on_subscribe(name)
            self._events.emit(self.id, "subscribed", characteristic=name, notify=notify, indicate=indicate)
            self._start_behaviour(name)

    # The origin is taken at subscription, so a test sees the same first value however long connection
    # setup took.
    def _start_behaviour(self, name: str) -> None:
        behaviour = next(c.behaviour for c in self.profile.characteristics if c.name == name)
        if _is_timed(behaviour):
            self._behaviours[name] = asyncio.create_task(self._run_behaviour(name, behaviour))

    def _stop_behaviour(self, name: str) -> None:
        task = self._behaviours.pop(name, None)
        if task is not None:
            task.cancel()
            spec = next(c for c in self.profile.characteristics if c.name == name)
            self._values[name] = initial_value(spec.behaviour)

    async def _run_behaviour(self, name: str, behaviour: Sequence | Generator | Replay) -> None:
        for tick in ticks(behaviour, self._clock.now_ms()):
            await self._clock.sleep_until(tick.due_ms)
            await self._publish(name, tick.value, tick.due_ms)

    async def _publish(self, name: str, value: bytes, due_ms: int | None = None) -> None:
        self._values[name] = value
        connection, faults = self._connection, self._faults
        if connection is None or faults is None or name not in self._subscriptions:
            return
        payloads, fired = faults.on_notification(name, value)
        for fault in fired:
            self._emit_fault(fault, characteristic=name)
        _, indicate = self._subscriptions[name]
        for payload in payloads:
            sent = payload[: connection.att_mtu - 3]
            slip = None if due_ms is None else self._clock.now_ms() - due_ms
            if indicate:
                await self.device.indicate_subscriber(connection, self._gatt[name], sent)
            else:
                await self.device.notify_subscriber(connection, self._gatt[name], sent)
            kind = "indicated" if indicate else "notified"
            self._events.emit(self.id, kind, characteristic=name, hex=sent.hex(), slipMs=slip)

    def _reader(self, name: str):
        async def read(connection: Connection) -> bytes:
            if _pdu_kind.get() == "blob" or connection is not self._connection or self._faults is None:
                return self._values[name]
            outcome = self._faults.on_read(name)
            try:
                await self._misbehave(connection, outcome, name)
            except ATT_Error as error:
                self._events.emit(self.id, "read", characteristic=name, error=error.error_code)
                raise
            value = self._values[name]
            self._events.emit(self.id, "read", characteristic=name, hex=value.hex())
            return value

        return read

    def _writer(self, name: str):
        async def write(connection: Connection, value: bytes) -> None:
            if connection is not self._connection or self._faults is None:
                return
            with_response = _pdu_kind.get() != "command"
            outcome = self._faults.on_write(name, with_response)
            self._events.emit(
                self.id, "write", characteristic=name, hex=value.hex(), withResponse=with_response
            )
            try:
                await self._misbehave(connection, outcome, name)
            except ATT_Error as error:
                self._events.emit(self.id, "writeRejected", characteristic=name, error=error.error_code)
                raise
            self._values[name] = value
            behaviour = next(c.behaviour for c in self.profile.characteristics if c.name == name)
            if isinstance(behaviour, Echo):
                self._spawn(self._connection_tasks, self._echo(behaviour, value, self._clock.now_ms()))

        return write

    async def _echo(self, echo: Echo, value: bytes, written_ms: int) -> None:
        # Due after the write that caused it rather than after the previous echo, so a burst of writes
        # does not push each echo progressively later.
        due_ms = written_ms + echo.delay_ms
        await self._clock.sleep_until(due_ms)
        await self._publish(echo.to_characteristic, value, due_ms)

    async def _misbehave(self, connection: Connection, outcome: RequestOutcome, name: str) -> None:
        for fault in outcome.fired:
            self._emit_fault(fault, characteristic=name)
        if outcome.disconnect_reason is not None:
            await connection.disconnect(outcome.disconnect_reason)
            # The link is gone before the response, which is the point; there is nothing left to answer.
            raise asyncio.CancelledError
        if outcome.hang:
            await self._disconnected.wait()
            raise asyncio.CancelledError
        if outcome.delay_ms:
            await asyncio.sleep(outcome.delay_ms / 1000)
        if outcome.error is not None:
            raise ATT_Error(outcome.error)

    def _start_timed_fault(self, connection: Connection, fault: ArmedFault) -> None:
        if isinstance(fault.rule, RequestMtu | RequestConnectionParameters | Disconnect | LinkLoss):
            self._spawn(self._connection_tasks, self._timed_fault(connection, fault))

    async def _timed_fault(self, connection: Connection, fault: ArmedFault) -> None:
        rule = fault.rule
        wait_ms = rule.after_ms if isinstance(rule, Disconnect | LinkLoss) else rule.delay_ms
        await asyncio.sleep(wait_ms / 1000)
        if connection is not self._connection or fault not in self._armed:
            return
        self._emit_fault(fault)
        match rule:
            case RequestMtu(mtu):
                await self._exchange_mtu(connection, mtu)
            case RequestConnectionParameters(interval_ms, latency, timeout_ms):
                await connection.update_parameters(interval_ms, interval_ms, latency, timeout_ms)
            case Disconnect(_, reason):
                await connection.disconnect(reason)
            case LinkLoss(_, duration_ms):
                await self.link_loss(duration_ms)

    async def _restore_link(self, duration_ms: int) -> None:
        await asyncio.sleep(duration_ms / 1000)
        if self._link_lost:
            await self._reattach()

    async def _reattach(self) -> None:
        try:
            transport = await self._link.open()
        except RadioUnavailable as error:
            raise PhantomError(f"could not bring {self.id} back: {error}") from error
        self.device.host.set_packet_source(transport.source)
        self.device.host.set_packet_sink(transport.sink)
        await self.device.power_on()
        self._link_lost = False
        self._events.emit(self.id, "radio", on=True)
        await self._advertise()

    def _emit_fault(self, fault: ArmedFault, characteristic: str | None = None) -> None:
        self._events.emit(
            self.id, "fault", faultId=fault.id, fault=describe(fault.rule), characteristic=characteristic
        )

    def _require_connection(self) -> Connection:
        if self._connection is None:
            raise PhantomError(f'"{self.id}" has no central connected')
        return self._connection

    def _require_characteristic(self, name: str) -> None:
        if name not in self._gatt:
            raise PhantomError(
                f'"{self.id}" has no characteristic named "{name}"; it has {", ".join(self._gatt)}'
            )

    def _spawn(self, tasks: set[asyncio.Task], coroutine: Coroutine[Any, Any, Any]) -> None:
        task = asyncio.create_task(self._logged(coroutine))
        tasks.add(task)
        task.add_done_callback(tasks.discard)

    async def _logged(self, coroutine: Coroutine[Any, Any, Any]) -> None:
        try:
            await coroutine
        # A background fault or disconnect that fails must be reported, not end the task silently.
        except Exception as error:  # noqa: BLE001
            log.warning("%s: %s", self.id, error)
            self._events.emit(self.id, "error", message=str(error))


def _tagged(handler: Any, kind: str) -> Any:
    def tagged(*args: Any) -> Any:
        token = _pdu_kind.set(kind)
        try:
            return handler(*args)
        finally:
            _pdu_kind.reset(token)

    return tagged


def _is_timed(behaviour: Any) -> bool:
    return isinstance(behaviour, Sequence | Generator | Replay)


def _parameters(connection: Connection) -> dict[str, Any]:
    parameters = connection.parameters
    return {
        "intervalMs": parameters.connection_interval,
        "latency": parameters.peripheral_latency,
        "timeoutMs": parameters.supervision_timeout,
    }


def _bumble_uuid(uuid: UUID) -> BumbleUuid:
    size = encoded_size(uuid)
    if size == 2:
        return BumbleUuid.from_16_bits(uuid.int >> 96)
    if size == 4:
        return BumbleUuid.from_32_bits(uuid.int >> 96)
    return BumbleUuid(str(uuid))
