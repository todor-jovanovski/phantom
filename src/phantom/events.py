"""What the peripherals observed, numbered so a test can ask for everything after the last event it saw."""

from __future__ import annotations

import asyncio
import contextlib
from collections import deque
from dataclasses import dataclass
from typing import Any

from phantom.behaviours import Clock

# A notification stream at 100 Hz fills this in about 15 minutes; older events are dropped and reported.
CAPACITY = 100_000


@dataclass(frozen=True)
class Page:
    events: list[dict[str, Any]]
    # How many events after the requested one were discarded for capacity before they could be read.
    dropped: int
    # Where to continue from: every event before it has been considered, whichever device it was for.
    next: int


class EventLog:
    def __init__(self, clock: Clock, capacity: int = CAPACITY):
        self._clock = clock
        self._origin_ms = clock.now_ms()
        self._events: deque[dict[str, Any]] = deque(maxlen=capacity)
        self._next_seq = 0
        self._changed = asyncio.Event()

    @property
    def next_seq(self) -> int:
        return self._next_seq

    def emit(self, device: str, kind: str, **fields: Any) -> dict[str, Any]:
        event = {
            "seq": self._next_seq,
            "atMs": self._clock.now_ms() - self._origin_ms,
            "device": device,
            "type": kind,
            **{key: value for key, value in fields.items() if value is not None},
        }
        self._next_seq += 1
        self._events.append(event)
        self._changed.set()
        self._changed = asyncio.Event()
        return event

    def since(self, seq: int, device: str | None = None) -> Page:
        oldest = self._events[0]["seq"] if self._events else self._next_seq
        start = max(0, seq - oldest)
        found = [e for e in list(self._events)[start:] if device is None or e["device"] == device]
        return Page(found, max(0, oldest - seq), max(seq, self._next_seq))

    async def wait(self, seq: int, device: str | None, timeout_ms: int) -> Page:
        deadline = self._clock.now_ms() + timeout_ms
        while True:
            page = self.since(seq, device)
            remaining = deadline - self._clock.now_ms()
            if page.events or page.dropped or remaining <= 0:
                return page
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(self._changed.wait(), remaining / 1000)
