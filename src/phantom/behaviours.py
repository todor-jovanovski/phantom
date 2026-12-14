"""Value schedules: when each behaviour emits what, as a pure function of its origin.

The peripheral sleeps until each tick is due. Every deadline is computed from the origin rather than by
chaining relative sleeps, because a sleep lasts at least as long as asked, and chaining them would add the
scheduler's latency to every tick until a long replay ended up seconds away from its capture.
"""

from __future__ import annotations

import asyncio
import math
import random
import time
from collections.abc import Iterator
from dataclasses import dataclass

from phantom.profile import Behaviour, Counter, Generator, Random, Replay, Sawtooth, Sequence, Shape, Sine


class Clock:
    def now_ms(self) -> int:
        return time.monotonic_ns() // 1_000_000

    async def sleep_until(self, due_ms: int) -> None:
        remaining = due_ms - self.now_ms()
        if remaining > 0:
            await asyncio.sleep(remaining / 1000)


@dataclass(frozen=True)
class Tick:
    value: bytes
    due_ms: int


def ticks(behaviour: Behaviour, origin_ms: int) -> Iterator[Tick]:
    """The ticks a timed behaviour emits; static and echo have none, since nothing drives them but reads
    and writes."""
    match behaviour:
        case Sequence(values, step_ms, loop):
            step = 0
            while loop or step < len(values):
                yield Tick(values[step % len(values)], origin_ms + step * step_ms)
                step += 1
        case Generator(shape, encoding, step_ms, amplitude, offset):
            rng = random.Random(shape.seed if isinstance(shape, Random) else 0)
            step = 0
            while True:
                elapsed_ms = step * step_ms
                value = value_at(shape, step, elapsed_ms, amplitude, offset, rng)
                yield Tick(encoding.encode(value), origin_ms + elapsed_ms)
                step += 1
        case Replay(frames, loop, period_ms):
            cycle_origin = origin_ms
            while True:
                for frame in frames:
                    yield Tick(frame.value, cycle_origin + frame.at_ms)
                if not loop:
                    return
                cycle_origin += period_ms


# A waveform is a function of elapsed time and a counter of the tick number, so both are passed. Sine and
# sawtooth sweep -1..+1 so that `amplitude` means the same thing whichever shape a profile picks.
def value_at(
    shape: Shape, step: int, elapsed_ms: int, amplitude: float, offset: float, rng: random.Random
) -> float:
    match shape:
        case Sine(period_ms):
            return offset + amplitude * math.sin(2 * math.pi * (elapsed_ms % period_ms) / period_ms)
        case Sawtooth(period_ms):
            return offset + amplitude * (2 * (elapsed_ms % period_ms) / period_ms - 1)
        case Random():
            return offset + amplitude * (2 * rng.random() - 1)
        case Counter():
            return offset + step % int(amplitude)
