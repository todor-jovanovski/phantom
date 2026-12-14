import random
import struct
from itertools import islice

import pytest

from phantom.behaviours import ticks, value_at
from phantom.profile import (
    Counter,
    Encoding,
    Frame,
    Generator,
    Random,
    Replay,
    Sawtooth,
    Sequence,
    Sine,
    Static,
)


def first(behaviour, count, origin=0):
    return list(islice(ticks(behaviour, origin), count))


def test_a_sequence_that_does_not_loop_ends_after_its_last_value():
    schedule = first(Sequence((b"\x64", b"\x3f", b"\x02"), 1000, loop=False), 10)
    assert [(t.value, t.due_ms) for t in schedule] == [(b"\x64", 0), (b"\x3f", 1000), (b"\x02", 2000)]


def test_a_looping_sequence_wraps_to_its_first_value():
    schedule = first(Sequence((b"\x01", b"\x02"), 100, loop=True), 5)
    assert [t.value for t in schedule] == [b"\x01", b"\x02", b"\x01", b"\x02", b"\x01"]


def test_every_deadline_is_computed_from_the_origin():
    schedule = first(Sequence((b"\x01",), 100, loop=True), 20, origin=5000)
    assert schedule[19].due_ms == 5000 + 1900


def test_a_generator_ticks_at_its_step():
    schedule = first(Generator(Counter(), Encoding.UINT8, 250, 256, 0), 4)
    assert [(t.due_ms, t.value) for t in schedule] == [
        (0, b"\x00"),
        (250, b"\x01"),
        (500, b"\x02"),
        (750, b"\x03"),
    ]


def test_a_replay_places_each_frame_at_its_captured_offset():
    replay = Replay((Frame(0, b"\x01"), Frame(20, b"\x02"), Frame(500, b"\x03")), loop=False, period_ms=None)
    assert [(t.due_ms, t.value) for t in first(replay, 10)] == [(0, b"\x01"), (20, b"\x02"), (500, b"\x03")]


def test_a_looping_replay_starts_each_cycle_a_period_after_the_last():
    replay = Replay((Frame(0, b"\x01"), Frame(100, b"\x02")), loop=True, period_ms=150)
    assert [t.due_ms for t in first(replay, 6)] == [0, 100, 150, 250, 300, 400]


def test_static_and_echo_have_no_schedule():
    assert first(Static(b"\x01"), 3) == []


def test_integer_encodings_are_little_endian_twos_complement():
    assert Encoding.UINT8.encode(100) == b"\x64"
    assert Encoding.INT16LE.encode(0x1234) == b"\x34\x12"
    assert Encoding.INT16LE.encode(-1) == b"\xff\xff"
    assert Encoding.INT32LE.encode(0x12345678) == b"\x78\x56\x34\x12"
    assert Encoding.INT32LE.encode(256) == b"\x00\x01\x00\x00"


def test_float32le_is_the_ieee_754_bit_pattern():
    assert Encoding.FLOAT32LE.encode(1.0) == b"\x00\x00\x80\x3f"
    assert struct.unpack("<f", Encoding.FLOAT32LE.encode(-2.5))[0] == -2.5


def at(shape, step, step_ms=250, amplitude=100.0, offset=0.0, rng=None):
    return value_at(shape, step, step * step_ms, amplitude, offset, rng or random.Random(0))


def test_a_sine_starts_at_its_offset_and_peaks_a_quarter_cycle_in():
    assert [round(at(Sine(1000), step), 9) for step in range(4)] == [0, 100, 0, -100]


def test_a_sawtooth_ramps_from_minus_to_plus_amplitude_across_a_cycle():
    assert [at(Sawtooth(1000), step) for step in (0, 2, 4)] == [-100, 0, -100]


def test_a_counter_increments_per_step_wraps_at_its_amplitude_and_is_offset():
    assert [at(Counter(), step, amplitude=3) for step in range(5)] == [0, 1, 2, 0, 1]
    assert at(Counter(), 2, amplitude=3, offset=70) == 72


def test_random_stays_in_range_and_repeats_for_a_seed():
    def run(seed):
        rng = random.Random(seed)
        return [at(Random(seed), step, amplitude=120, offset=128, rng=rng) for step in range(200)]

    assert all(8 <= v <= 248 for v in run(0))
    assert run(1) == run(1)
    assert run(1) != run(2)


@pytest.mark.parametrize("encoding", list(Encoding))
def test_initial_widths_match_the_encoding(encoding):
    assert len(encoding.encode(0)) == encoding.width
