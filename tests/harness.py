"""A Phantom peripheral and a Bumble central on an in-process link, so GATT and faults are tested over
real ATT and link-layer exchanges without a radio or an emulator."""

from __future__ import annotations

import asyncio
import copy
import json
from types import SimpleNamespace
from typing import Any

from bumble.controller import Controller
from bumble.device import Connection, Device, Peer
from bumble.gatt_client import CharacteristicProxy
from bumble.hci import Address
from bumble.host import Host
from bumble.link import LocalLink
from bumble.transport.common import AsyncPipeSink

from phantom.behaviours import Clock
from phantom.events import EventLog
from phantom.parser import parse
from phantom.peripheral import Peripheral, device_address

SERVICE = "7e1a0001-5f3b-4c2a-9d6e-0b1c2d3e4f50"
VALUE = "7e1a0002-5f3b-4c2a-9d6e-0b1c2d3e4f50"
RX = "7e1a0003-5f3b-4c2a-9d6e-0b1c2d3e4f50"
TX = "7e1a0004-5f3b-4c2a-9d6e-0b1c2d3e4f50"

BASE_PROFILE: dict[str, Any] = {
    "name": "rig",
    "advertise": {"serviceUuids": [SERVICE], "localName": "Rig", "scanResponse": {"includeName": True}},
    "services": [
        {
            "uuid": SERVICE,
            "characteristics": [
                {
                    "uuid": VALUE,
                    "name": "value",
                    "properties": ["read", "write", "writeNoResponse", "notify"],
                    "behaviour": {
                        "type": "sequence",
                        "values": ["01", "02", "03"],
                        "stepMs": 40,
                        "loop": True,
                    },
                },
                {
                    "uuid": RX,
                    "name": "rx",
                    "properties": ["write", "writeNoResponse"],
                    "behaviour": {"type": "echo", "toCharacteristic": "tx", "delayMs": 30},
                },
                {"uuid": TX, "name": "tx", "properties": ["notify"]},
            ],
        }
    ],
}


def profile_json(**overrides: Any) -> dict[str, Any]:
    profile = copy.deepcopy(BASE_PROFILE)
    profile.update(overrides)
    return profile


def _device(link: LocalLink, name: str, address: Address) -> Device:
    controller = Controller(name, link=link)
    return Device(name=name, address=address, host=Host(controller, AsyncPipeSink(controller)))


class Central:
    def __init__(self, connection: Connection):
        self.connection = connection
        self.peer = Peer(connection)
        self.disconnected: asyncio.Future[int] = asyncio.get_running_loop().create_future()
        connection.on("disconnection", self._on_disconnection)

    def _on_disconnection(self, reason: int) -> None:
        if not self.disconnected.done():
            self.disconnected.set_result(reason)

    async def characteristic(self, uuid: str) -> CharacteristicProxy:
        if not self.peer.services:
            await self.peer.discover_services()
            for service in self.peer.services:
                await service.discover_characteristics()
        for service in self.peer.services:
            for characteristic in service.characteristics:
                if str(characteristic.uuid).lower() == uuid.lower() or _short(characteristic) == uuid.lower():
                    await characteristic.discover_descriptors()
                    return characteristic
        raise AssertionError(f"{uuid} not discovered")

    async def subscribe(self, uuid: str) -> asyncio.Queue[bytes]:
        received: asyncio.Queue[bytes] = asyncio.Queue()
        await (await self.characteristic(uuid)).subscribe(received.put_nowait)
        return received


def _short(characteristic: CharacteristicProxy) -> str:
    return characteristic.uuid.to_hex_str().lower()


class LocalLinkHandle:
    """Stands in for NetsimLink on the in-process link: closing it takes the controller off the air."""

    def __init__(self, link: LocalLink, name: str):
        self.link = link
        self.name = name
        self.controller: Controller | None = None
        self.opened = 0

    async def open(self) -> Any:
        self.controller = Controller(self.name, link=self.link)
        self.sink = _DroppableSink(AsyncPipeSink(self.controller))
        self.opened += 1
        return SimpleNamespace(source=self.controller, sink=self.sink)

    async def close(self) -> None:
        self.link.remove_controller(self.controller)
        self.sink.dropped = True


class _DroppableSink:
    """Once dropped, swallows what the host sends, as a netsim connection that is gone would."""

    def __init__(self, sink: Any):
        self.sink = sink
        self.dropped = False

    def on_packet(self, packet: bytes) -> None:
        if not self.dropped:
            self.sink.on_packet(packet)


class Rig:
    def __init__(self, profile: dict[str, Any], droppable: bool = False):
        result = parse(json.dumps(profile))
        assert result.profile is not None, result.errors
        self.profile = result.profile
        self.link = LocalLink()
        self.clock = Clock()
        self.events = EventLog(self.clock)
        self.handle = LocalLinkHandle(self.link, "peripheral") if droppable else None
        self.others: list[Peripheral] = []
        self._centrals = 1

    async def start(self) -> Rig:
        address = device_address(self.profile.name)
        if self.handle is not None:
            transport = await self.handle.open()
            host = Host(transport.source, transport.sink)
            device = Device(name="peripheral", address=address, host=host)
            # A command sent to a dropped controller is never answered; fail it fast enough to see in a test.
            device.command_timeout = 0.5
        else:
            device = _device(self.link, "peripheral", address)
        self.peripheral = Peripheral(self.profile, device, self.events, self.clock, self.handle)
        self.central_device = _device(self.link, "central", Address("F0:00:00:00:00:01"))
        await self.peripheral.start()
        await self.central_device.power_on()
        return self

    async def serve_another(self, profile: dict[str, Any]) -> Peripheral:
        """Serves one more peripheral on the same link and event log, as `phantom run` serves several."""
        result = parse(json.dumps(profile))
        assert result.profile is not None, result.errors
        name = result.profile.name
        peripheral = Peripheral(
            result.profile, _device(self.link, name, device_address(name)), self.events, self.clock
        )
        self.others.append(peripheral)
        await peripheral.start()
        return peripheral

    async def connect(self, peripheral: Peripheral | None = None) -> Central:
        target = peripheral or self.peripheral
        return Central(await self.central_device.connect(target.device.random_address))

    # Bumble's emulated controller has no supervision timeout, so after a link loss the first central still
    # holds its connection; a phone's would have timed out, which a fresh central stands in for.
    async def connect_from_another_central(self) -> Central:
        self._centrals += 1
        device = _device(
            self.link, f"central{self._centrals}", Address(f"F0:00:00:00:00:{self._centrals:02X}")
        )
        await device.power_on()
        return Central(await device.connect(self.peripheral.device.random_address))

    def events_of(self, kind: str) -> list[dict[str, Any]]:
        return [e for e in self.events.since(0).events if e["type"] == kind]

    async def stop(self) -> None:
        for peripheral in [self.peripheral, *self.others]:
            await peripheral.stop()
