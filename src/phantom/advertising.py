"""The advertising payloads as they go on the air, and the 31-byte budget measured from those same bytes.

Building and measuring from one list of AD structures means the budget cannot disagree with what is sent,
and an over-budget profile is rejected with a field-by-field breakdown instead of failing at the controller.
"""

from __future__ import annotations

from dataclasses import dataclass
from itertools import groupby
from uuid import UUID

from phantom.jsonreader import Issue
from phantom.profile import Advertising, AdvertisingPayload
from phantom.uuids import encoded_size

LEGACY_LIMIT_BYTES = 31

_FLAGS = 0x01
_COMPLETE_UUID_LISTS = {2: 0x03, 4: 0x05, 16: 0x07}
_COMPLETE_LOCAL_NAME = 0x09
_TX_POWER_LEVEL = 0x0A
_MANUFACTURER_DATA = 0xFF

# LE General Discoverable, BR/EDR not supported: what a BLE-only peripheral that wants to be found sends.
_FLAGS_VALUE = bytes([0x06])
TX_POWER_DBM = 0


@dataclass(frozen=True)
class AdStructure:
    field: str
    ad_type: int
    payload: bytes

    def to_bytes(self) -> bytes:
        return bytes([len(self.payload) + 1, self.ad_type]) + self.payload


@dataclass(frozen=True)
class Packet:
    pointer: str
    structures: tuple[AdStructure, ...]

    def to_bytes(self) -> bytes:
        return b"".join(structure.to_bytes() for structure in self.structures)

    @property
    def used_bytes(self) -> int:
        return len(self.to_bytes())

    @property
    def fits(self) -> bool:
        return self.used_bytes <= LEGACY_LIMIT_BYTES

    def breakdown(self) -> str:
        lines = [
            f"  {s.field}: {len(s.payload) + 2} bytes (2 header + {len(s.payload)})" for s in self.structures
        ]
        return "\n".join([*lines, f"  total: {self.used_bytes} of {LEGACY_LIMIT_BYTES}"])


def advertisement(advertising: Advertising) -> Packet:
    return _packet("advertise", advertising.payload, advertising.local_name, include_flags=True)


def scan_response(advertising: Advertising) -> Packet | None:
    if advertising.scan_response is None:
        return None
    return _packet("advertise.scanResponse", advertising.scan_response, advertising.local_name, False)


def budget_errors(advertising: Advertising) -> list[Issue]:
    packets = [advertisement(advertising), scan_response(advertising)]
    return [
        Issue(
            packet.pointer,
            f"over the {LEGACY_LIMIT_BYTES}-byte budget by {packet.used_bytes - LEGACY_LIMIT_BYTES}\n"
            f"{packet.breakdown()}",
        )
        for packet in packets
        if packet is not None and not packet.fits
    ]


def _packet(pointer: str, payload: AdvertisingPayload, local_name: str | None, include_flags: bool) -> Packet:
    structures: list[AdStructure] = []
    if include_flags:
        structures.append(AdStructure("flags", _FLAGS, _FLAGS_VALUE))
    structures.extend(_uuid_lists(payload.service_uuids))
    if payload.include_tx_power:
        structures.append(
            AdStructure("includeTxPower", _TX_POWER_LEVEL, TX_POWER_DBM.to_bytes(1, signed=True))
        )
    if payload.include_name and local_name:
        structures.append(AdStructure("includeName", _COMPLETE_LOCAL_NAME, local_name.encode()))
    if payload.manufacturer_data:
        data = payload.manufacturer_data
        structures.append(
            AdStructure(
                "manufacturerData", _MANUFACTURER_DATA, data.company_id.to_bytes(2, "little") + data.data
            )
        )
    return Packet(pointer, tuple(structures))


def _uuid_lists(uuids: tuple[UUID, ...]) -> list[AdStructure]:
    lists = []
    for size, group in groupby(sorted(dict.fromkeys(uuids), key=encoded_size), key=encoded_size):
        members = list(group)
        payload = b"".join(_little_endian(uuid, size) for uuid in members)
        lists.append(
            AdStructure(
                f"serviceUuids ({len(members)} x {size * 8}-bit)", _COMPLETE_UUID_LISTS[size], payload
            )
        )
    return lists


def _little_endian(uuid: UUID, size: int) -> bytes:
    value = uuid.int if size == 16 else uuid.int >> 96
    return value.to_bytes(size, "little")
