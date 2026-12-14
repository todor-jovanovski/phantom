"""A Phantom peripheral and a Bumble central on an in-process link, so GATT and faults are tested over
real ATT and link-layer exchanges without a radio or an emulator."""

from __future__ import annotations

import asyncio
import copy
import json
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


class Rig:
    def __init__(self, profile: dict[str, Any], radio: Any = None):
        result = parse(json.dumps(profile))
        assert result.profile is not None, result.errors
        self.profile = result.profile
        self.link = LocalLink()
        self.clock = Clock()
        self.events = EventLog(self.clock)
        device = _device(self.link, "peripheral", device_address(self.profile.name))
        self.peripheral = Peripheral(self.profile, device, self.events, self.clock, radio)
        self.central_device = _device(self.link, "central", Address("F0:00:00:00:00:01"))

    async def start(self) -> Rig:
        await self.peripheral.start()
        await self.central_device.power_on()
        return self

    async def connect(self) -> Central:
        connection = await self.central_device.connect(self.peripheral.device.random_address)
        return Central(connection)

    def events_of(self, kind: str) -> list[dict[str, Any]]:
        return [e for e in self.events.since(0).events if e["type"] == kind]

    async def stop(self) -> None:
        await self.peripheral.stop()
