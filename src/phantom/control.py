"""The control surface: one JSON object per line over TCP, answered by one JSON object per line.

JSON lines over a plain socket rather than HTTP, because an instrumented test runs inside the app under
test, whose network security policy blocks cleartext HTTP to the host but not a raw socket. It also needs
nothing beyond `nc` to drive by hand.
"""

from __future__ import annotations

import asyncio
import json
import logging
from collections.abc import Awaitable, Callable
from typing import Any

from phantom.events import EventLog
from phantom.faults import read_fault, read_reason
from phantom.jsonreader import Field, Fields, Reader, load_json, unknown_token
from phantom.peripheral import Peripheral, PhantomError

log = logging.getLogger(__name__)

MAX_WAIT_MS = 60_000


class ControlServer:
    def __init__(self, peripherals: list[Peripheral], events: EventLog):
        self._peripherals = {p.id: p for p in peripherals}
        self._events = events
        self._operations: dict[str, Callable[[_Request], Awaitable[dict[str, Any]]]] = {
            "devices": self._devices,
            "arm": self._arm,
            "disarm": self._disarm,
            "reset": self._reset,
            "disconnect": self._disconnect,
            "linkLoss": self._link_loss,
            "notify": self._notify,
            "setValue": self._set_value,
            "requestMtu": self._request_mtu,
            "requestConnectionParameters": self._request_connection_parameters,
            "events": self._read_events,
            "cursor": self._cursor,
        }

    async def start(self, host: str, port: int) -> asyncio.Server:
        return await asyncio.start_server(self._serve, host, port)

    async def handle(self, line: str) -> dict[str, Any]:
        reader = Reader()
        try:
            root = load_json(line)
        except ValueError as error:
            return _failure(f"not valid JSON: {error}")
        fields = reader.fields(Field("", root))
        if fields is None:
            return _failure("; ".join(map(str, reader.errors)))
        op_field = fields.required("op")
        op = reader.token(op_field, self._operations) if op_field else None
        if op is None:
            return _failure("; ".join(map(str, reader.errors)))
        request = _Request(reader, fields)
        try:
            response = await self._operations[op](request)
        except _Invalid:
            return _failure("; ".join(map(str, reader.errors)))
        except PhantomError as error:
            return _failure(str(error))
        except Exception as error:
            log.exception("control operation %s failed", op)
            return _failure(f"{op} failed: {error}")
        return {"ok": True, **response}

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            while line := await reader.readline():
                if not line.strip():
                    continue
                response = await self.handle(line.decode("utf-8", errors="replace"))
                writer.write(json.dumps(response).encode() + b"\n")
                await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError, ValueError) as error:
            log.debug("control client went away: %s", error)
        finally:
            writer.close()

    async def _devices(self, request: _Request) -> dict[str, Any]:
        request.finish()
        return {"devices": [p.describe() for p in self._peripherals.values()]}

    async def _arm(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        fault_field = request.fields.required("fault")
        characteristics = {c.name: c for c in peripheral.profile.characteristics} if peripheral else {}
        rule = read_fault(request.reader, fault_field, characteristics) if fault_field else None
        request.finish()
        return {"faultId": peripheral.arm(rule).id}

    async def _disarm(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        found = request.fields.optional("faultId")
        fault_id = request.reader.positive(found) if found else None
        request.finish()
        return {"disarmed": peripheral.disarm(fault_id)}

    async def _reset(self, request: _Request) -> dict[str, Any]:
        found = request.fields.optional("device")
        targets = [request.device(self._peripherals)] if found else list(self._peripherals.values())
        request.finish()
        for peripheral in targets:
            await peripheral.reset()
        return {}

    async def _disconnect(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        reason = read_reason(request.reader, request.fields.optional("reason"))
        request.finish()
        await peripheral.disconnect(reason)
        return {}

    async def _link_loss(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        found = request.fields.required("durationMs")
        duration_ms = request.reader.positive(found) if found else None
        request.finish()
        await peripheral.link_loss(duration_ms)
        return {}

    async def _notify(self, request: _Request) -> dict[str, Any]:
        peripheral, characteristic, value = request.characteristic_value(self._peripherals)
        await peripheral.notify(characteristic, value)
        return {}

    async def _set_value(self, request: _Request) -> dict[str, Any]:
        peripheral, characteristic, value = request.characteristic_value(self._peripherals)
        peripheral.set_value(characteristic, value)
        return {}

    async def _request_mtu(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        rule = request.as_fault("requestMtu", ("mtu",))
        return {"mtu": await peripheral.request_mtu(rule.mtu)}

    async def _request_connection_parameters(self, request: _Request) -> dict[str, Any]:
        peripheral = request.device(self._peripherals)
        rule = request.as_fault("requestConnectionParameters", ("intervalMs", "latency", "timeoutMs"))
        await peripheral.request_connection_parameters(rule.interval_ms, rule.latency, rule.timeout_ms)
        return {}

    async def _cursor(self, request: _Request) -> dict[str, Any]:
        """Where the event log ends now, so a test can wait for what happens after its next action."""
        request.finish()
        return {"next": self._events.next_seq}

    async def _read_events(self, request: _Request) -> dict[str, Any]:
        device_field = request.fields.optional("device")
        device = request.device(self._peripherals).id if device_field else None
        since_field = request.fields.optional("since")
        since = request.reader.non_negative(since_field) if since_field else 0
        wait_field = request.fields.optional("waitMs")
        wait_ms = request.reader.in_range(wait_field, 0, MAX_WAIT_MS) if wait_field else 0
        request.finish()
        page = await self._events.wait(since, device, wait_ms)
        return {"events": page.events, "next": page.next, "dropped": page.dropped}


class _Invalid(Exception):
    pass


class _Request:
    def __init__(self, reader: Reader, fields: Fields):
        self.reader = reader
        self.fields = fields

    def finish(self) -> None:
        self.fields.reject_unknown()
        if self.reader.errors:
            raise _Invalid

    def device(self, peripherals: dict[str, Peripheral]) -> Peripheral:
        found = self.fields.optional("device")
        if found is None:
            if len(peripherals) == 1:
                return next(iter(peripherals.values()))
            self.reader.reject("", f'missing "device", which is needed when serving {len(peripherals)}')
            raise _Invalid
        name = self.reader.string(found)
        if name is not None and name not in peripherals:
            self.reader.reject(found.pointer, unknown_token(name, peripherals))
        if name not in peripherals:
            raise _Invalid
        return peripherals[name]

    def characteristic_value(self, peripherals: dict[str, Peripheral]) -> tuple[Peripheral, str, bytes]:
        peripheral = self.device(peripherals)
        name_field = self.fields.required("characteristic")
        name = self.reader.non_blank(name_field) if name_field else None
        hex_field = self.fields.required("hex")
        value = self.reader.hex_bytes(hex_field) if hex_field else None
        self.finish()
        return peripheral, name, value

    def as_fault(self, kind: str, keys: tuple[str, ...]) -> Any:
        """Validates an action's parameters with the rules of the fault that performs it on connect."""
        values = {key: field.value for key in keys if (field := self.fields.optional(key))}
        rule = read_fault(self.reader, Field("", {"type": kind, **values}), {})
        self.finish()
        return rule


def _failure(message: str) -> dict[str, Any]:
    return {"ok": False, "error": message}
