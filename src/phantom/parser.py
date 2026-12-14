"""Reads a profile, reporting every problem at once against the JSON path to edit.

Hand-written over the JSON tree rather than generated from annotated classes, because a generated
deserialiser reports a byte offset and this has to say which key is wrong and why.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from itertools import pairwise
from pathlib import Path

from phantom import advertising as ad
from phantom.faults import FaultRule, read_fault
from phantom.jsonreader import Field, Fields, Issue, Reader, child, load_json
from phantom.profile import (
    DEFAULT_MAX_MTU,
    PERMISSIONS,
    PROPERTIES,
    WRITE_PROPERTIES,
    Advertising,
    AdvertisingPayload,
    Behaviour,
    Characteristic,
    Counter,
    Echo,
    Encoding,
    Frame,
    Generator,
    ManufacturerData,
    Profile,
    Random,
    Replay,
    Sawtooth,
    Sequence,
    Service,
    Shape,
    Sine,
    Static,
)

BEHAVIOUR_TYPES = ("static", "sequence", "generator", "echo", "replay")
SHAPES = ("sine", "sawtooth", "random", "counter")

# Pairing is out of scope; these are named so the rejection can say why and what to use instead.
_BONDING_PERMISSIONS = (
    "readEncrypted",
    "readEncryptedMitm",
    "writeEncrypted",
    "writeEncryptedMitm",
    "writeSigned",
    "writeSignedMitm",
)

# Core spec Vol 6, Part B, 4.4.2.2: the legacy advertising interval range.
_MIN_INTERVAL_MS = 20
_MAX_INTERVAL_MS = 10240
_DEFAULT_INTERVAL_MS = 100


@dataclass(frozen=True)
class ParseResult:
    profile: Profile | None
    errors: list[Issue] = field(default_factory=list)
    warnings: list[Issue] = field(default_factory=list)


class ProfileError(Exception):
    def __init__(self, source: str, errors: list[Issue]):
        self.source = source
        self.errors = errors
        super().__init__(f"{source} is not a valid profile:\n" + "\n".join(f"  {e}" for e in errors))


def parse(text: str) -> ParseResult:
    try:
        root = load_json(text)
    except ValueError as error:
        return ParseResult(None, [Issue("", f"not valid JSON: {error}")])
    return _ProfileReader().read(Field("", root))


def load(path: str | Path) -> Profile:
    result = parse(Path(path).read_text(encoding="utf-8"))
    if result.profile is None:
        raise ProfileError(str(path), result.errors)
    return result.profile


@dataclass
class _Draft:
    pointer: str
    characteristic: Characteristic


class _ProfileReader(Reader):
    def __init__(self) -> None:
        super().__init__()
        self.warnings: list[Issue] = []
        self.drafts: list[_Draft] = []

    def read(self, root: Field) -> ParseResult:
        fields = self.fields(root)
        if fields is None:
            return ParseResult(None, self.errors)

        name_field = fields.required("name")
        name = self.non_blank(name_field) if name_field else None
        description_field = fields.optional("description")
        description = self.non_blank(description_field) if description_field else None
        advertising_field = fields.required("advertise")
        advertising = self._advertising(advertising_field) if advertising_field else None
        services = self._services(fields.optional("services"), advertising)
        max_mtu_field = fields.optional("maxMtu")
        max_mtu = self.in_range(max_mtu_field, 23, 517) if max_mtu_field else DEFAULT_MAX_MTU
        self._check_names_are_unique()
        self._check_echo_targets()
        faults = self._faults(fields.optional("faults"))
        fields.reject_unknown()

        if advertising is not None and services is not None:
            self._warn_on_unserved_uuids(advertising, services)
            self.errors.extend(ad.budget_errors(advertising))

        if self.errors or None in (name, advertising, services, max_mtu, faults):
            return ParseResult(None, self.errors, self.warnings)
        profile = Profile(name, advertising, services, max_mtu, faults, description)
        return ParseResult(profile, [], self.warnings)

    def _advertising(self, field: Field) -> Advertising | None:
        fields = self.fields(field)
        if fields is None:
            return None
        payload = self._payload(fields)
        local_name_field = fields.optional("localName")
        local_name = self.non_blank(local_name_field) if local_name_field else None
        interval_field = fields.optional("intervalMs")
        interval_ms = (
            self.in_range(interval_field, _MIN_INTERVAL_MS, _MAX_INTERVAL_MS)
            if interval_field
            else _DEFAULT_INTERVAL_MS
        )
        connectable_field = fields.optional("connectable")
        connectable = self.boolean(connectable_field) if connectable_field else True
        scan_response = None
        scan_response_field = fields.optional("scanResponse")
        if scan_response_field:
            response_fields = self.fields(scan_response_field)
            if response_fields:
                scan_response = self._payload(response_fields)
                response_fields.reject_unknown()
        fields.reject_unknown()

        for pointer, packet in (("advertise", payload), ("advertise.scanResponse", scan_response)):
            if packet and packet.include_name and local_name is None and local_name_field is None:
                self.reject(child(pointer, "includeName"), 'needs "advertise.localName", the name to include')
        if None in (payload, interval_ms, connectable):
            return None
        return Advertising(payload, scan_response, local_name, interval_ms, connectable)

    def _payload(self, fields: Fields) -> AdvertisingPayload | None:
        uuids: list = []
        uuids_field = fields.optional("serviceUuids")
        if uuids_field:
            uuids = [self.uuid(element) for element in self.elements(uuids_field) or []]
        include_name = self._flag(fields, "includeName")
        include_tx_power = self._flag(fields, "includeTxPower")
        manufacturer_field = fields.optional("manufacturerData")
        manufacturer = self._manufacturer_data(manufacturer_field) if manufacturer_field else None
        if None in uuids or None in (include_name, include_tx_power):
            return None
        if manufacturer_field and manufacturer is None:
            return None
        return AdvertisingPayload(tuple(uuids), include_name, include_tx_power, manufacturer)

    def _flag(self, fields: Fields, key: str) -> bool | None:
        found = fields.optional(key)
        return self.boolean(found) if found else False

    def _manufacturer_data(self, field: Field) -> ManufacturerData | None:
        fields = self.fields(field)
        if fields is None:
            return None
        id_field = fields.required("id")
        company_id = self.in_range(id_field, 0, 0xFFFF) if id_field else None
        hex_field = fields.required("hex")
        data = self.hex_bytes(hex_field) if hex_field else None
        fields.reject_unknown()
        if company_id is None or data is None:
            return None
        return ManufacturerData(company_id, data)

    def _services(self, field: Field | None, advertising: Advertising | None) -> tuple[Service, ...] | None:
        connectable = advertising is None or advertising.connectable
        if field is None:
            if connectable:
                self.reject("", 'missing required key "services", which a connectable profile needs')
                return None
            return ()
        elements = self.elements(field)
        if elements is None:
            return None
        if not elements and connectable:
            self.reject(field.pointer, "a connectable profile must declare at least one service")
            return None
        if elements and not connectable:
            self.warnings.append(
                Issue(field.pointer, "the profile is not connectable, so no central reaches these")
            )
        services = [self._service(element) for element in elements]
        return None if None in services else tuple(services)

    def _service(self, field: Field) -> Service | None:
        fields = self.fields(field)
        if fields is None:
            return None
        uuid_field = fields.required("uuid")
        uuid = self.uuid(uuid_field) if uuid_field else None
        primary_field = fields.optional("primary")
        primary = self.boolean(primary_field) if primary_field else True
        characteristics_field = fields.required("characteristics")
        characteristics = self._characteristics(characteristics_field) if characteristics_field else None
        fields.reject_unknown()
        if None in (uuid, primary, characteristics):
            return None
        return Service(uuid, primary, characteristics)

    def _characteristics(self, field: Field) -> tuple[Characteristic, ...] | None:
        elements = self.elements(field)
        if elements is None:
            return None
        if not elements:
            self.reject(field.pointer, "a service must declare at least one characteristic")
            return None
        parsed = [self._characteristic(element) for element in elements]
        return None if None in parsed else tuple(parsed)

    def _characteristic(self, field: Field) -> Characteristic | None:
        fields = self.fields(field)
        if fields is None:
            return None
        uuid_field = fields.required("uuid")
        uuid = self.uuid(uuid_field) if uuid_field else None
        name_field = fields.required("name")
        name = self.non_blank(name_field) if name_field else None
        properties_field = fields.required("properties")
        properties = self._properties(properties_field) if properties_field else None
        permissions_field = fields.optional("permissions")
        permissions = self._permissions(permissions_field) if permissions_field else None
        behaviour_field = fields.optional("behaviour")
        behaviour = self._behaviour(behaviour_field) if behaviour_field else Static(b"")
        fields.reject_unknown()

        if None in (uuid, name, properties, behaviour) or (permissions_field and permissions is None):
            return None
        if permissions is None:
            permissions = _implied_permissions(properties)
        self._check_permissions_cover(field.pointer, properties, permissions)
        characteristic = Characteristic(uuid, name, properties, permissions, behaviour)
        self.drafts.append(_Draft(field.pointer, characteristic))
        return characteristic

    def _properties(self, field: Field) -> frozenset[str] | None:
        elements = self.elements(field)
        if elements is None:
            return None
        if not elements:
            self.reject(field.pointer, "a characteristic needs at least one property")
            return None
        tokens = [self.token(element, PROPERTIES) for element in elements]
        return None if None in tokens else frozenset(tokens)

    def _permissions(self, field: Field) -> frozenset[str] | None:
        elements = self.elements(field)
        if elements is None:
            return None
        tokens = []
        for element in elements:
            text = self.string(element)
            if text in _BONDING_PERMISSIONS:
                self.reject(
                    element.pointer,
                    f'"{text}" needs bonding, which Phantom does not simulate. Use the errorResponse fault '
                    "with status 0x05 (insufficient authentication) to test how an app handles the refusal.",
                )
                tokens.append(None)
            else:
                tokens.append(self.token(element, PERMISSIONS) if text is not None else None)
        return None if None in tokens else frozenset(tokens)

    def _check_permissions_cover(self, pointer: str, properties: frozenset[str], permissions: frozenset[str]):
        if "read" in properties and "read" not in permissions:
            self.reject(child(pointer, "permissions"), 'the read property needs the "read" permission')
        if properties & WRITE_PROPERTIES and "write" not in permissions:
            self.reject(child(pointer, "permissions"), 'a write property needs the "write" permission')

    def _behaviour(self, field: Field) -> Behaviour | None:
        fields = self.fields(field)
        if fields is None:
            return None
        type_field = fields.required("type")
        kind = self.token(type_field, BEHAVIOUR_TYPES) if type_field else None
        behaviour = None
        if kind == "static":
            hex_field = fields.required("hex")
            value = self.hex_bytes(hex_field) if hex_field else None
            behaviour = Static(value) if value is not None else None
        elif kind is not None:
            behaviour = getattr(self, f"_{kind}")(fields)
        fields.reject_unknown()
        return behaviour

    def _sequence(self, fields: Fields) -> Behaviour | None:
        values_field = fields.required("values")
        values = None
        if values_field:
            elements = self.elements(values_field)
            if elements is not None:
                values = [self.hex_bytes(element) for element in elements]
                if not values:
                    self.reject(values_field.pointer, "a sequence needs at least one value")
        step_field = fields.required("stepMs")
        step_ms = self.positive(step_field) if step_field else None
        loop_field = fields.optional("loop")
        loop = self.boolean(loop_field) if loop_field else False
        if not values or None in values or step_ms is None or loop is None:
            return None
        return Sequence(tuple(values), step_ms, loop)

    def _generator(self, fields: Fields) -> Behaviour | None:
        shape_field = fields.required("shape")
        shape = self._shape(shape_field, fields) if shape_field else None
        encoding_field = fields.required("encoding")
        token = self.token(encoding_field, Encoding.by_token()) if encoding_field else None
        encoding = Encoding.by_token()[token] if token else None
        step_field = fields.required("stepMs")
        step_ms = self.positive(step_field) if step_field else None
        amplitude_field = fields.required("amplitude")
        amplitude = self.number(amplitude_field) if amplitude_field else None
        if amplitude is not None and amplitude <= 0:
            self.reject(amplitude_field.pointer, f"must be positive, was {amplitude:g}")
            amplitude = None
        offset_field = fields.optional("offset")
        offset = self.number(offset_field) if offset_field else 0.0
        if None in (shape, encoding, step_ms, amplitude, offset):
            return None

        generator = Generator(shape, encoding, step_ms, amplitude, offset)
        low, high = generator.reachable_range
        if encoding.representable is not None:
            min_value, max_value = encoding.representable
            if low < min_value or high > max_value:
                self.reject(
                    amplitude_field.pointer,
                    f"a {shape.token} of amplitude {amplitude:g} at offset {offset:g} reaches {low:g}..{high:g}, "
                    f"which does not fit {encoding.token} ({min_value}..{max_value})",
                )
                return None
        return generator

    # Each shape reads only the keys it uses, so a "periodMs" on a counter is left unread and rejected.
    def _shape(self, field: Field, fields: Fields) -> Shape | None:
        token = self.token(field, SHAPES)
        if token in ("sine", "sawtooth"):
            period_field = fields.required("periodMs")
            period_ms = self.positive(period_field) if period_field else None
            if period_ms is None:
                return None
            return Sine(period_ms) if token == "sine" else Sawtooth(period_ms)
        if token == "random":
            seed_field = fields.optional("seed")
            seed = self.integer(seed_field) if seed_field else 0
            return Random(seed) if seed is not None else None
        if token == "counter":
            return Counter()
        return None

    def _echo(self, fields: Fields) -> Behaviour | None:
        target_field = fields.required("toCharacteristic")
        target = self.non_blank(target_field) if target_field else None
        delay_field = fields.optional("delayMs")
        delay_ms = self.non_negative(delay_field) if delay_field else 0
        if target is None or delay_ms is None:
            return None
        return Echo(target, delay_ms)

    def _replay(self, fields: Fields) -> Behaviour | None:
        frames_field = fields.required("frames")
        frames = None
        if frames_field:
            elements = self.elements(frames_field)
            if elements is not None:
                frames = [self._frame(element) for element in elements]
                if not frames:
                    self.reject(frames_field.pointer, "a replay needs at least one frame")
        loop_field = fields.optional("loop")
        loop = self.boolean(loop_field) if loop_field else False
        period_field = fields.optional("periodMs")
        period_ms = self.positive(period_field) if period_field else None
        if not frames or None in frames or loop is None or (period_field and period_ms is None):
            return None

        # Rejected rather than sorted: quietly reordering would make the fixture claim a timing it never saw.
        ordered = True
        for index, (earlier, later) in enumerate(pairwise(frames), start=1):
            if later.at_ms < earlier.at_ms:
                self.reject(
                    f"{frames_field.pointer}[{index}].atMs",
                    f"frames must be ordered by time, {later.at_ms} follows {earlier.at_ms}",
                )
                ordered = False
        if loop and period_ms is None:
            self.reject(fields.pointer, 'a looping replay needs "periodMs", the length of one cycle')
            return None
        if loop and period_ms <= frames[-1].at_ms:
            self.reject(
                period_field.pointer,
                f"must be after the last frame ({frames[-1].at_ms} ms), or two frames fire at the same instant",
            )
            return None
        if not loop and period_field:
            self.reject(period_field.pointer, 'only a replay with "loop": true has a period')
            return None
        return Replay(tuple(frames), loop, period_ms) if ordered else None

    def _frame(self, field: Field) -> Frame | None:
        fields = self.fields(field)
        if fields is None:
            return None
        at_field = fields.required("atMs")
        at_ms = self.non_negative(at_field) if at_field else None
        hex_field = fields.required("hex")
        value = self.hex_bytes(hex_field) if hex_field else None
        fields.reject_unknown()
        if at_ms is None or value is None:
            return None
        return Frame(at_ms, value)

    def _faults(self, field: Field | None) -> tuple[FaultRule, ...] | None:
        if field is None:
            return ()
        elements = self.elements(field)
        if elements is None:
            return None
        by_name = {draft.characteristic.name: draft.characteristic for draft in self.drafts}
        rules = [read_fault(self, element, by_name) for element in elements]
        return None if None in rules else tuple(rules)

    def _check_names_are_unique(self) -> None:
        seen: set[str] = set()
        for draft in self.drafts:
            name = draft.characteristic.name
            if name in seen:
                self.reject(
                    child(draft.pointer, "name"),
                    f'"{name}" is already used by another characteristic, and faults and the control surface '
                    "address characteristics by name",
                )
            seen.add(name)

    def _check_echo_targets(self) -> None:
        by_name = {draft.characteristic.name: draft.characteristic for draft in self.drafts}
        for draft in self.drafts:
            source = draft.characteristic
            if not isinstance(source.behaviour, Echo):
                continue
            pointer = child(draft.pointer, "behaviour.toCharacteristic")
            target = by_name.get(source.behaviour.to_characteristic)
            if not source.properties & WRITE_PROPERTIES:
                self.reject(
                    child(draft.pointer, "properties"),
                    "an echo repeats writes, so its characteristic needs a write property",
                )
            if target is None:
                self.reject(pointer, f'no characteristic named "{source.behaviour.to_characteristic}"')
            elif not target.subscribable:
                self.reject(
                    pointer,
                    f'"{target.name}" has neither notify nor indicate, so an echo would never reach the central',
                )

    def _warn_on_unserved_uuids(self, advertising: Advertising, services: tuple[Service, ...]) -> None:
        served = {service.uuid for service in services}
        packets = (("advertise.serviceUuids", advertising.payload),
                   ("advertise.scanResponse.serviceUuids", advertising.scan_response))  # fmt: skip
        for pointer, payload in packets:
            if payload is None:
                continue
            for uuid in dict.fromkeys(payload.service_uuids):
                if uuid not in served and advertising.connectable:
                    self.warnings.append(
                        Issue(
                            pointer,
                            f"{uuid} is advertised but not served, so a central that connects won't find it",
                        )
                    )


def _implied_permissions(properties: frozenset[str]) -> frozenset[str]:
    implied = set()
    if "read" in properties:
        implied.add("read")
    if properties & WRITE_PROPERTIES:
        implied.add("write")
    return frozenset(implied)
