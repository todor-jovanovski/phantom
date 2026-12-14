"""Faults: persistent rules that make a peripheral misbehave, declared in a profile or armed at runtime.

The peripheral asks this module what to do at each hook (connect, read, write, notification) and never
inspects a rule itself, so adding a fault touches this file and nothing in the GATT or behaviour code.
"""

from __future__ import annotations

import random
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Literal

from phantom.jsonreader import Field, Fields, Reader, unknown_token

if TYPE_CHECKING:
    from phantom.profile import Characteristic

# The reasons HCI_Disconnect accepts (Core spec Vol 4, Part E, 7.1.6); a controller rejects any other.
DISCONNECT_REASONS = {
    0x05: "authentication failure",
    0x13: "remote user terminated connection",
    0x14: "remote device terminated connection due to low resources",
    0x15: "remote device terminated connection due to power off",
    0x1A: "unsupported remote feature",
    0x29: "pairing with unit key not supported",
    0x3B: "unacceptable connection parameters",
}
REMOTE_USER_TERMINATED = 0x13

Operation = Literal["read", "write"]


@dataclass(frozen=True)
class ErrorResponse:
    on: Operation
    status: int
    characteristic: str | None = None
    every: int = 1
    type = "errorResponse"


@dataclass(frozen=True)
class SlowResponse:
    on: Operation
    delay_ms: int
    characteristic: str | None = None
    every: int = 1
    type = "slowResponse"


@dataclass(frozen=True)
class NoResponse:
    on: Operation
    characteristic: str | None = None
    every: int = 1
    type = "noResponse"


@dataclass(frozen=True)
class DisconnectAfterWrite:
    count: int
    characteristic: str | None = None
    reason: int = REMOTE_USER_TERMINATED
    type = "disconnectAfterWrite"


@dataclass(frozen=True)
class Disconnect:
    after_ms: int
    reason: int = REMOTE_USER_TERMINATED
    type = "disconnect"


@dataclass(frozen=True)
class LinkLoss:
    after_ms: int
    duration_ms: int
    type = "linkLoss"


@dataclass(frozen=True)
class RefuseConnection:
    reason: int = REMOTE_USER_TERMINATED
    type = "refuseConnection"


@dataclass(frozen=True)
class StopNotifying:
    characteristic: str
    after_ms: int | None = None
    after_count: int | None = None
    type = "stopNotifying"


@dataclass(frozen=True)
class DropNotifications:
    characteristic: str
    every: int
    type = "dropNotifications"


@dataclass(frozen=True)
class DuplicateNotifications:
    characteristic: str
    every: int = 1
    type = "duplicateNotifications"


@dataclass(frozen=True)
class TruncateNotifications:
    characteristic: str
    to_bytes: int
    every: int = 1
    type = "truncateNotifications"


@dataclass(frozen=True)
class GarbageNotifications:
    characteristic: str
    every: int = 1
    seed: int = 0
    type = "garbageNotifications"


@dataclass(frozen=True)
class RequestMtu:
    mtu: int
    delay_ms: int = 0
    type = "requestMtu"


@dataclass(frozen=True)
class RequestConnectionParameters:
    interval_ms: float
    latency: int
    timeout_ms: int
    delay_ms: int = 0
    type = "requestConnectionParameters"


RequestFault = ErrorResponse | SlowResponse | NoResponse
NotificationFault = (
    StopNotifying | DropNotifications | DuplicateNotifications | TruncateNotifications | GarbageNotifications
)
FaultRule = (
    RequestFault
    | DisconnectAfterWrite
    | Disconnect
    | LinkLoss
    | RefuseConnection
    | NotificationFault
    | RequestMtu
    | RequestConnectionParameters
)


def describe(rule: FaultRule) -> dict[str, object]:
    """The rule as the JSON a profile or the control surface would carry, for events and listings."""
    names = {"delay_ms": "delayMs", "after_ms": "afterMs", "duration_ms": "durationMs",
             "after_count": "afterCount", "to_bytes": "toBytes", "interval_ms": "intervalMs",
             "timeout_ms": "timeoutMs"}  # fmt: skip
    described: dict[str, object] = {"type": rule.type}
    for key, value in vars(rule).items():
        if value is not None:
            described[names.get(key, key)] = value
    return described


def read_reason(reader: Reader, found: Field | None) -> int | None:
    if found is None:
        return REMOTE_USER_TERMINATED
    reason = reader.code(found, 0x01, 0xFF)
    if reason is not None and reason not in DISCONNECT_REASONS:
        allowed = ", ".join(f"0x{code:02x} ({meaning})" for code, meaning in DISCONNECT_REASONS.items())
        reader.reject(found.pointer, f"a peripheral can only disconnect with one of: {allowed}")
        return None
    return reason


def read_fault(
    reader: Reader, field: Field, characteristics: Mapping[str, Characteristic]
) -> FaultRule | None:
    fields = reader.fields(field)
    if fields is None:
        return None
    kind_field = fields.required("type")
    kind = reader.token(kind_field, _READERS) if kind_field else None
    rule = _READERS[kind](_Context(reader, fields, characteristics)) if kind else None
    fields.reject_unknown()
    return rule


@dataclass
class _Context:
    reader: Reader
    fields: Fields
    characteristics: Mapping[str, Characteristic]

    def required_positive(self, key: str) -> int | None:
        found = self.fields.required(key)
        return self.reader.positive(found) if found else None

    def optional_positive(self, key: str, default: int) -> int | None:
        found = self.fields.optional(key)
        return self.reader.positive(found) if found else default

    def non_negative(self, key: str, default: int | None) -> int | None:
        found = self.fields.optional(key) if default is not None else self.fields.required(key)
        if found is None:
            return default
        return self.reader.non_negative(found)

    def reason(self) -> int | None:
        return read_reason(self.reader, self.fields.optional("reason"))

    def operation(self) -> Operation | None:
        found = self.fields.required("on")
        return self.reader.token(found, ("read", "write")) if found else None  # type: ignore[return-value]

    def characteristic(self, required: bool, needs: str | None = None) -> tuple[bool, str | None]:
        """Whether the key is acceptable, and the name it holds; an absent optional key means every one."""
        found = self.fields.required("characteristic") if required else self.fields.optional("characteristic")
        if found is None:
            return not required, None
        name = self.reader.non_blank(found)
        if name is None:
            return False, None
        target = self.characteristics.get(name)
        if target is None:
            self.reader.reject(found.pointer, unknown_token(name, self.characteristics))
            return False, None
        if needs == "subscription" and not target.subscribable:
            self.reader.reject(
                found.pointer, f'"{name}" has neither notify nor indicate, so it never notifies'
            )
            return False, None
        if needs == "read" and "read" not in target.properties:
            self.reader.reject(found.pointer, f'"{name}" has no read property, so a central never reads it')
            return False, None
        if needs == "write" and not target.properties & {"write", "writeNoResponse", "signedWrite"}:
            self.reader.reject(found.pointer, f'"{name}" has no write property, so a central never writes it')
            return False, None
        return True, name


def _request_fault(ctx: _Context, build: Callable[[Operation, str | None, int], RequestFault | None]):
    on = ctx.operation()
    ok, name = ctx.characteristic(required=False, needs=on)
    every = ctx.optional_positive("every", 1)
    if on is None or not ok or every is None:
        return None
    return build(on, name, every)


def _error_response(ctx: _Context) -> FaultRule | None:
    found = ctx.fields.required("status")
    status = ctx.reader.code(found, 0x01, 0xFF) if found else None

    def build(on: Operation, name: str | None, every: int) -> RequestFault | None:
        return ErrorResponse(on, status, name, every) if status is not None else None

    return _request_fault(ctx, build)


def _slow_response(ctx: _Context) -> FaultRule | None:
    delay_ms = ctx.required_positive("delayMs")

    def build(on: Operation, name: str | None, every: int) -> RequestFault | None:
        return SlowResponse(on, delay_ms, name, every) if delay_ms is not None else None

    return _request_fault(ctx, build)


def _no_response(ctx: _Context) -> FaultRule | None:
    return _request_fault(ctx, lambda on, name, every: NoResponse(on, name, every))


def _disconnect_after_write(ctx: _Context) -> FaultRule | None:
    count = ctx.required_positive("count")
    ok, name = ctx.characteristic(required=False, needs="write")
    reason = ctx.reason()
    if count is None or not ok or reason is None:
        return None
    return DisconnectAfterWrite(count, name, reason)


def _disconnect(ctx: _Context) -> FaultRule | None:
    after_ms = ctx.non_negative("afterMs", None)
    reason = ctx.reason()
    if after_ms is None or reason is None:
        return None
    return Disconnect(after_ms, reason)


def _link_loss(ctx: _Context) -> FaultRule | None:
    after_ms = ctx.non_negative("afterMs", None)
    duration_ms = ctx.required_positive("durationMs")
    if after_ms is None or duration_ms is None:
        return None
    return LinkLoss(after_ms, duration_ms)


def _refuse_connection(ctx: _Context) -> FaultRule | None:
    reason = ctx.reason()
    return RefuseConnection(reason) if reason is not None else None


def _stop_notifying(ctx: _Context) -> FaultRule | None:
    ok, name = ctx.characteristic(required=True, needs="subscription")
    after_ms_field = ctx.fields.optional("afterMs")
    after_count_field = ctx.fields.optional("afterCount")
    after_ms = ctx.reader.non_negative(after_ms_field) if after_ms_field else None
    after_count = ctx.reader.non_negative(after_count_field) if after_count_field else None
    if after_ms_field and after_count_field:
        ctx.reader.reject(ctx.fields.pointer, 'give "afterMs" or "afterCount", not both')
        return None
    if not ok or (after_ms_field and after_ms is None) or (after_count_field and after_count is None):
        return None
    return StopNotifying(name, after_ms, after_count)


def _notification_fault(ctx: _Context, build: Callable[[str], NotificationFault | None]):
    ok, name = ctx.characteristic(required=True, needs="subscription")
    return build(name) if ok else None


def _drop_notifications(ctx: _Context) -> FaultRule | None:
    every = ctx.required_positive("every")
    return _notification_fault(ctx, lambda name: DropNotifications(name, every) if every else None)


def _duplicate_notifications(ctx: _Context) -> FaultRule | None:
    every = ctx.optional_positive("every", 1)
    return _notification_fault(ctx, lambda name: DuplicateNotifications(name, every) if every else None)


def _truncate_notifications(ctx: _Context) -> FaultRule | None:
    to_bytes = ctx.non_negative("toBytes", None)
    every = ctx.optional_positive("every", 1)
    return _notification_fault(
        ctx,
        lambda name: TruncateNotifications(name, to_bytes, every) if to_bytes is not None and every else None,
    )


def _garbage_notifications(ctx: _Context) -> FaultRule | None:
    every = ctx.optional_positive("every", 1)
    seed_field = ctx.fields.optional("seed")
    seed = ctx.reader.integer(seed_field) if seed_field else 0
    return _notification_fault(
        ctx,
        lambda name: GarbageNotifications(name, every, seed) if every and seed is not None else None,
    )


def _request_mtu(ctx: _Context) -> FaultRule | None:
    found = ctx.fields.required("mtu")
    mtu = ctx.reader.in_range(found, 23, 517) if found else None
    delay_ms = ctx.non_negative("delayMs", 0)
    if mtu is None or delay_ms is None:
        return None
    return RequestMtu(mtu, delay_ms)


def _request_connection_parameters(ctx: _Context) -> FaultRule | None:
    interval_field = ctx.fields.required("intervalMs")
    interval_ms = ctx.reader.number(interval_field) if interval_field else None
    latency_field = ctx.fields.required("latency")
    latency = ctx.reader.in_range(latency_field, 0, 499) if latency_field else None
    timeout_field = ctx.fields.required("timeoutMs")
    timeout_ms = ctx.reader.in_range(timeout_field, 100, 32000) if timeout_field else None
    delay_ms = ctx.non_negative("delayMs", 0)

    # Core spec Vol 6, Part B, 4.5.2: intervals step in 1.25 ms, and the supervision timeout must outlast
    # the longest gap latency allows, or the link would time out while behaving as configured.
    if interval_ms is not None and not (7.5 <= interval_ms <= 4000 and (interval_ms / 1.25).is_integer()):
        ctx.reader.reject(
            interval_field.pointer, f"must be a multiple of 1.25 in 7.5..4000, was {interval_ms}"
        )
        return None
    if None in (interval_ms, latency, timeout_ms, delay_ms):
        return None
    if timeout_ms <= (1 + latency) * interval_ms * 2:
        ctx.reader.reject(
            timeout_field.pointer,
            f"must exceed (1 + latency) x interval x 2 = {(1 + latency) * interval_ms * 2:g} ms",
        )
        return None
    return RequestConnectionParameters(interval_ms, latency, timeout_ms, delay_ms)


_READERS: dict[str, Callable[[_Context], FaultRule | None]] = {
    "errorResponse": _error_response,
    "slowResponse": _slow_response,
    "noResponse": _no_response,
    "disconnectAfterWrite": _disconnect_after_write,
    "disconnect": _disconnect,
    "linkLoss": _link_loss,
    "refuseConnection": _refuse_connection,
    "stopNotifying": _stop_notifying,
    "dropNotifications": _drop_notifications,
    "duplicateNotifications": _duplicate_notifications,
    "truncateNotifications": _truncate_notifications,
    "garbageNotifications": _garbage_notifications,
    "requestMtu": _request_mtu,
    "requestConnectionParameters": _request_connection_parameters,
}
FAULT_TYPES = tuple(_READERS)


@dataclass(frozen=True)
class ArmedFault:
    id: int
    rule: FaultRule
    from_profile: bool


@dataclass
class RequestOutcome:
    """What a read or write should do; `fired` names the faults that shaped it, for the event log."""

    delay_ms: int = 0
    error: int | None = None
    hang: bool = False
    disconnect_reason: int | None = None
    fired: list[ArmedFault] = field(default_factory=list)


@dataclass
class ConnectPlan:
    refusal: ArmedFault | None = None
    timed: list[ArmedFault] = field(default_factory=list)


@dataclass
class _Observation:
    count: int = 0
    started_ms: int = 0
    rng: random.Random | None = None


class ConnectionFaults:
    """Applies the armed faults to one connection.

    Each fault counts only the events it matches, starting from whichever came later, the connection or
    its arming, so a fault armed mid-connection means the same as one that was there from the start.
    """

    def __init__(self, armed: Callable[[], Iterable[ArmedFault]], now_ms: Callable[[], int]):
        self._armed = armed
        self._now_ms = now_ms
        self._observations: dict[int, _Observation] = {}

    def on_connect(self) -> ConnectPlan:
        plan = ConnectPlan()
        for fault in self._armed():
            match fault.rule:
                case RefuseConnection():
                    return ConnectPlan(refusal=fault)
                case RequestMtu() | RequestConnectionParameters() | Disconnect() | LinkLoss():
                    plan.timed.append(fault)
        return plan

    def on_read(self, characteristic: str) -> RequestOutcome:
        return self._request("read", characteristic)

    def on_write(self, characteristic: str, with_response: bool) -> RequestOutcome:
        outcome = self._request("write", characteristic) if with_response else RequestOutcome()
        for fault in self._armed():
            match fault.rule:
                case DisconnectAfterWrite(count, target, reason) if target in (None, characteristic):
                    observation = self._observe(fault)
                    observation.count += 1
                    if observation.count == count and outcome.disconnect_reason is None:
                        outcome.disconnect_reason = reason
                        outcome.fired.append(fault)
        return outcome

    # A subscription restarts the behaviour, so "stop after 30 s" means 30 s after each subscribe.
    def on_subscribe(self, characteristic: str) -> None:
        for fault in self._armed():
            if _is_notification(fault.rule) and fault.rule.characteristic == characteristic:
                self._observations[fault.id] = _Observation(started_ms=self._now_ms())

    def on_notification(self, characteristic: str, value: bytes) -> tuple[list[bytes], list[ArmedFault]]:
        payloads = [value]
        fired: list[ArmedFault] = []
        for fault in self._armed():
            rule = fault.rule
            if not _is_notification(rule) or rule.characteristic != characteristic:
                continue
            # A notification already dropped is not seen, or counted, by the faults armed after the one
            # that dropped it.
            if not payloads:
                break
            observation = self._observe(fault)
            observation.count += 1
            transformed = self._transform(rule, observation, payloads)
            if transformed is not payloads:
                fired.append(fault)
                payloads = transformed
        return payloads, fired

    def _transform(self, rule: NotificationFault, seen: _Observation, payloads: list[bytes]) -> list[bytes]:
        match rule:
            case StopNotifying(_, after_ms, after_count):
                stopped = (
                    (after_ms is None and after_count is None)
                    or (after_ms is not None and self._now_ms() - seen.started_ms >= after_ms)
                    or (after_count is not None and seen.count > after_count)
                )
                return [] if stopped else payloads
            case DropNotifications(_, every) if seen.count % every == 0:
                return []
            case DuplicateNotifications(_, every) if seen.count % every == 0:
                return [p for p in payloads for _ in range(2)]
            case TruncateNotifications(_, to_bytes, every) if seen.count % every == 0:
                return [p[:to_bytes] for p in payloads]
            case GarbageNotifications(_, every, seed) if seen.count % every == 0:
                if seen.rng is None:
                    seen.rng = random.Random(seed)
                return [seen.rng.randbytes(len(p)) for p in payloads]
        return payloads

    def _request(self, operation: Operation, characteristic: str) -> RequestOutcome:
        outcome = RequestOutcome()
        for fault in self._armed():
            rule = fault.rule
            if not isinstance(rule, ErrorResponse | SlowResponse | NoResponse):
                continue
            if rule.on != operation or rule.characteristic not in (None, characteristic):
                continue
            observation = self._observe(fault)
            observation.count += 1
            if observation.count % rule.every:
                continue
            match rule:
                case NoResponse():
                    outcome.hang = True
                case SlowResponse(_, delay_ms):
                    outcome.delay_ms += delay_ms
                case ErrorResponse(_, status) if outcome.error is None:
                    outcome.error = status
                case _:
                    continue
            outcome.fired.append(fault)
        return outcome

    def _observe(self, fault: ArmedFault) -> _Observation:
        observation = self._observations.get(fault.id)
        if observation is None:
            observation = self._observations[fault.id] = _Observation(started_ms=self._now_ms())
        return observation


def _is_notification(rule: FaultRule) -> bool:
    return isinstance(
        rule,
        StopNotifying
        | DropNotifications
        | DuplicateNotifications
        | TruncateNotifications
        | GarbageNotifications,
    )
