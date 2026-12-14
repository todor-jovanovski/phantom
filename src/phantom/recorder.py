"""Record mode: connect to a real peripheral as a central and write what it does as a replay profile.

The capture keeps the advertisement, the GATT tree, every readable value, and every notification with its
time from the moment of subscribing, which is the same origin a replay starts from.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import re
import time
from dataclasses import dataclass, field
from typing import Any
from uuid import UUID

from bumble.att import ATT_Error
from bumble.core import UUID as BumbleUuid
from bumble.device import Advertisement, Connection, Device, Peer
from bumble.gatt import Characteristic as BumbleCharacteristic
from bumble.gatt_client import CharacteristicProxy
from bumble.hci import Address
from bumble.transport import open_transport

from phantom import parser
from phantom.uuids import parse_uuid, short_form

# The peripheral's own GAP and GATT services; a replaying peripheral serves its own.
_STACK_SERVICES = {parse_uuid("1800"), parse_uuid("1801")}
_PROPERTY_TOKENS = {
    BumbleCharacteristic.Properties.BROADCAST: "broadcast",
    BumbleCharacteristic.Properties.READ: "read",
    BumbleCharacteristic.Properties.WRITE_WITHOUT_RESPONSE: "writeNoResponse",
    BumbleCharacteristic.Properties.WRITE: "write",
    BumbleCharacteristic.Properties.NOTIFY: "notify",
    BumbleCharacteristic.Properties.INDICATE: "indicate",
    BumbleCharacteristic.Properties.AUTHENTICATED_SIGNED_WRITES: "signedWrite",
    BumbleCharacteristic.Properties.EXTENDED_PROPERTIES: "extendedProps",
}
_UUID_LIST_SIZES = {0x02: 2, 0x03: 2, 0x04: 4, 0x05: 4, 0x06: 16, 0x07: 16}
_SHORTENED_NAME, _COMPLETE_NAME, _MANUFACTURER_DATA = 0x08, 0x09, 0xFF
_SCAN_TIMEOUT_S = 20.0


@dataclass
class Advertised:
    service_uuids: list[UUID] = field(default_factory=list)
    name: str | None = None
    name_in_scan_response: bool = False
    manufacturer_data: tuple[int, bytes] | None = None

    def merge(self, data: bytes, scan_response: bool) -> None:
        for ad_type, payload in _ad_structures(data):
            if ad_type in _UUID_LIST_SIZES:
                size = _UUID_LIST_SIZES[ad_type]
                for start in range(0, len(payload) - size + 1, size):
                    uuid = _uuid_from_air(payload[start : start + size])
                    if uuid not in self.service_uuids:
                        self.service_uuids.append(uuid)
            elif ad_type in (_SHORTENED_NAME, _COMPLETE_NAME) and self.name is None:
                self.name = payload.decode("utf-8", errors="replace")
                self.name_in_scan_response = scan_response
            elif ad_type == _MANUFACTURER_DATA and len(payload) >= 2 and self.manufacturer_data is None:
                self.manufacturer_data = (int.from_bytes(payload[:2], "little"), payload[2:])


@dataclass
class Recording:
    profile: dict[str, Any]
    summary: list[str]

    def to_json(self) -> str:
        return json.dumps(self.profile, indent=2)


async def record(transport: str, target: str, seconds: float, name: str | None) -> Recording:
    async with await open_transport(transport) as (hci_source, hci_sink):
        device = Device.with_hci("phantom-recorder", Address("F0:50:48:41:4E:54"), hci_source, hci_sink)
        await device.power_on()
        found, advertised = await _scan(device, target)
        connection = await device.connect(found.address)
        return await capture(connection, advertised, seconds, name)


async def capture(
    connection: Connection, advertised: Advertised, seconds: float, name: str | None
) -> Recording:
    peer = Peer(connection)
    mtu = await peer.request_mtu(517)
    await peer.discover_services()
    services = []
    frames: dict[str, list[dict[str, Any]]] = {}
    subscribed: list[tuple[CharacteristicProxy, str]] = []
    names = _Names()
    for service in peer.services:
        if _uuid(service.uuid) in _STACK_SERVICES:
            continue
        await service.discover_characteristics()
        characteristics = []
        for proxy in service.characteristics:
            properties = [token for flag, token in _PROPERTY_TOKENS.items() if proxy.properties & flag]
            characteristic: dict[str, Any] = {
                "uuid": short_form(_uuid(proxy.uuid)),
                "name": names.for_uuid(proxy.uuid),
                "properties": properties,
            }
            if "read" in properties:
                # A value the peripheral refuses to read is recorded as absent rather than ending the capture.
                with contextlib.suppress(ATT_Error):
                    value = await proxy.read_value()
                    characteristic["behaviour"] = {"type": "static", "hex": bytes(value).hex()}
            if {"notify", "indicate"} & set(properties):
                await proxy.discover_descriptors()
                subscribed.append((proxy, characteristic["name"]))
            characteristics.append(characteristic)
        if characteristics:
            services.append({"uuid": short_form(_uuid(service.uuid)), "characteristics": characteristics})

    origin = time.monotonic()
    for proxy, characteristic_name in subscribed:
        frames[characteristic_name] = []

        def received(value: bytes, into: list[dict[str, Any]] = frames[characteristic_name]) -> None:
            into.append({"atMs": round((time.monotonic() - origin) * 1000), "hex": bytes(value).hex()})

        await proxy.subscribe(received)
    interval_ms = connection.parameters.connection_interval
    disconnected = asyncio.get_running_loop().create_future()
    connection.on("disconnection", lambda reason: disconnected.done() or disconnected.set_result(reason))
    try:
        await asyncio.wait_for(asyncio.shield(disconnected), seconds)
        ended = "the peripheral disconnected"
    except TimeoutError:
        ended = f"{seconds:g} s elapsed"
        await connection.disconnect()

    for service in services:
        for characteristic in service["characteristics"]:
            captured = frames.get(characteristic["name"])
            if captured:
                characteristic["behaviour"] = {"type": "replay", "frames": captured}
    profile = _profile(name or advertised.name or "recorded", advertised, services, mtu)
    summary = [
        f"recorded until {ended}",
        f"negotiated MTU {mtu}, connection interval {interval_ms:g} ms",
        *(f"{n}: {len(f)} notifications" for n, f in frames.items()),
    ]
    return Recording(profile, summary)


def _profile(name: str, advertised: Advertised, services: list[dict[str, Any]], mtu: int) -> dict[str, Any]:
    advertise: dict[str, Any] = {"serviceUuids": [short_form(u) for u in advertised.service_uuids]}
    if advertised.name:
        advertise["localName"] = advertised.name
        target = advertise.setdefault("scanResponse", {}) if advertised.name_in_scan_response else advertise
        target["includeName"] = True
    if advertised.manufacturer_data:
        company_id, data = advertised.manufacturer_data
        advertise["manufacturerData"] = {"id": company_id, "hex": data.hex()}
    profile: dict[str, Any] = {"name": name, "advertise": advertise, "services": services}
    if mtu < 517:
        profile["maxMtu"] = mtu

    # The capture fitted on the air, but splitting it between packets is a guess; move the name to the scan
    # response if the advertisement as rebuilt does not fit.
    result = parser.parse(json.dumps(profile))
    if (
        result.profile is None
        and any(e.pointer == "advertise" for e in result.errors)
        and "includeName" in advertise
    ):
        del advertise["includeName"]
        advertise.setdefault("scanResponse", {})["includeName"] = True
    return profile


async def _scan(device: Device, target: str) -> tuple[Advertisement, Advertised]:
    found: asyncio.Future[Advertisement] = asyncio.get_running_loop().create_future()
    advertised = Advertised()
    wanted = target.upper()

    def on_advertisement(advertisement: Advertisement) -> None:
        address = str(advertisement.address).split("/")[0].upper()
        name = _name_in(advertisement.data_bytes)
        if address == wanted or (name is not None and name.upper() == wanted) or found.done():
            if found.done() and str(found.result().address) != str(advertisement.address):
                return
            advertised.merge(advertisement.data_bytes, advertisement.is_scan_response)
            if not found.done():
                found.set_result(advertisement)

    device.on("advertisement", on_advertisement)
    await device.start_scanning(active=True)
    try:
        advertisement = await asyncio.wait_for(found, _SCAN_TIMEOUT_S)
        await asyncio.sleep(1.0)  # gives the scan response time to arrive and be merged
    except TimeoutError:
        raise SystemExit(
            f"no device with address or name {target} advertised within {_SCAN_TIMEOUT_S:g} s"
        ) from None
    finally:
        await device.stop_scanning()
    return advertisement, advertised


class _Names:
    """Characteristic names derived from the SIG name where Bumble knows one, unique within the profile."""

    def __init__(self) -> None:
        self._used: set[str] = set()

    def for_uuid(self, uuid: BumbleUuid) -> str:
        base = _camel(uuid.name) if uuid.name else f"c{short_form(_uuid(uuid))[:8]}"
        name, suffix = base, 2
        while name in self._used:
            name, suffix = f"{base}{suffix}", suffix + 1
        self._used.add(name)
        return name


def _camel(text: str) -> str:
    words = re.findall(r"[A-Za-z0-9]+", text)
    return words[0].lower() + "".join(w.capitalize() for w in words[1:]) if words else "characteristic"


def _uuid(uuid: BumbleUuid) -> UUID:
    return _uuid_from_air(uuid.uuid_bytes)


def _uuid_from_air(little_endian: bytes) -> UUID:
    value = int.from_bytes(little_endian, "little")
    if len(little_endian) == 16:
        return UUID(int=value)
    return parse_uuid(f"{value:0{len(little_endian) * 2}x}")


def _ad_structures(data: bytes) -> list[tuple[int, bytes]]:
    structures, offset = [], 0
    while offset < len(data) and data[offset]:
        length = data[offset]
        structures.append((data[offset + 1], data[offset + 2 : offset + 1 + length]))
        offset += 1 + length
    return structures


def _name_in(data: bytes) -> str | None:
    for ad_type, payload in _ad_structures(data):
        if ad_type in (_SHORTENED_NAME, _COMPLETE_NAME):
            return payload.decode("utf-8", errors="replace")
    return None
