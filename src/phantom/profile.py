from __future__ import annotations

import enum
import struct
from dataclasses import dataclass
from uuid import UUID

from phantom.faults import FaultRule

PROPERTIES = (
    "broadcast",
    "read",
    "writeNoResponse",
    "write",
    "notify",
    "indicate",
    "signedWrite",
    "extendedProps",
)
WRITE_PROPERTIES = frozenset({"write", "writeNoResponse", "signedWrite"})
PERMISSIONS = ("read", "write")

# Bumble's default, and the most a central may request: 512 bytes of value plus the ATT header.
DEFAULT_MAX_MTU = 517


@dataclass(frozen=True)
class ManufacturerData:
    company_id: int
    data: bytes


@dataclass(frozen=True)
class AdvertisingPayload:
    service_uuids: tuple[UUID, ...] = ()
    include_name: bool = False
    include_tx_power: bool = False
    manufacturer_data: ManufacturerData | None = None


@dataclass(frozen=True)
class Advertising:
    payload: AdvertisingPayload
    scan_response: AdvertisingPayload | None
    local_name: str | None
    interval_ms: int
    connectable: bool


class Encoding(enum.Enum):
    UINT8 = ("uint8", "<B", (0, 255))
    INT16LE = ("int16le", "<h", (-(2**15), 2**15 - 1))
    INT32LE = ("int32le", "<i", (-(2**31), 2**31 - 1))
    # Any finite number rounds to something float32 can hold, so there is no range to check.
    FLOAT32LE = ("float32le", "<f", None)

    def __init__(self, token: str, struct_format: str, representable: tuple[int, int] | None):
        self.token = token
        self.struct_format = struct_format
        self.representable = representable

    @property
    def width(self) -> int:
        return struct.calcsize(self.struct_format)

    def encode(self, value: float) -> bytes:
        if self is Encoding.FLOAT32LE:
            return struct.pack(self.struct_format, value)
        return struct.pack(self.struct_format, round(value))

    @classmethod
    def by_token(cls) -> dict[str, Encoding]:
        return {encoding.token: encoding for encoding in cls}


@dataclass(frozen=True)
class Sine:
    period_ms: int
    token = "sine"


@dataclass(frozen=True)
class Sawtooth:
    period_ms: int
    token = "sawtooth"


# Seeded rather than random: a fixture that emits different bytes on every run cannot be asserted against.
@dataclass(frozen=True)
class Random:
    seed: int = 0
    token = "random"


@dataclass(frozen=True)
class Counter:
    token = "counter"


Shape = Sine | Sawtooth | Random | Counter


@dataclass(frozen=True)
class Static:
    value: bytes


@dataclass(frozen=True)
class Sequence:
    values: tuple[bytes, ...]
    step_ms: int
    loop: bool


@dataclass(frozen=True)
class Generator:
    shape: Shape
    encoding: Encoding
    step_ms: int
    amplitude: float
    offset: float

    # Shared by the parser and the engine, so a profile is rejected against exactly what would be produced.
    @property
    def reachable_range(self) -> tuple[float, float]:
        if isinstance(self.shape, Counter):
            return self.offset, self.offset + self.amplitude - 1
        return self.offset - self.amplitude, self.offset + self.amplitude


@dataclass(frozen=True)
class Echo:
    to_characteristic: str
    delay_ms: int


@dataclass(frozen=True)
class Frame:
    at_ms: int
    value: bytes


@dataclass(frozen=True)
class Replay:
    frames: tuple[Frame, ...]
    loop: bool
    # The length of one loop. A capture's last frame has no duration of its own, so looping needs this to
    # know when the next cycle starts rather than firing two frames at the same instant.
    period_ms: int | None


Behaviour = Static | Sequence | Generator | Echo | Replay


def initial_value(behaviour: Behaviour) -> bytes:
    match behaviour:
        case Static(value):
            return value
        case Sequence(values, _, _):
            return values[0]
        case Replay(frames, _, _):
            return frames[0].value
        # Zero-filled to the encoding's width, so a read that beats the first tick still parses.
        case Generator(_, encoding, _, _, _):
            return bytes(encoding.width)
        case Echo():
            return b""


@dataclass(frozen=True)
class Characteristic:
    uuid: UUID
    name: str
    properties: frozenset[str]
    permissions: frozenset[str]
    behaviour: Behaviour

    @property
    def subscribable(self) -> bool:
        return bool(self.properties & {"notify", "indicate"})


@dataclass(frozen=True)
class Service:
    uuid: UUID
    primary: bool
    characteristics: tuple[Characteristic, ...]


@dataclass(frozen=True)
class Profile:
    name: str
    advertising: Advertising
    services: tuple[Service, ...]
    max_mtu: int
    faults: tuple[FaultRule, ...]
    description: str | None = None

    @property
    def characteristics(self) -> tuple[Characteristic, ...]:
        return tuple(c for service in self.services for c in service.characteristics)

    def characteristic(self, name: str) -> Characteristic | None:
        return next((c for c in self.characteristics if c.name == name), None)

    @property
    def device_name(self) -> str:
        return self.advertising.local_name or self.name
