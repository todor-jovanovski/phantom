package dev.phantom.behaviour

import dev.phantom.profile.BehaviourSpec
import dev.phantom.profile.Bytes
import dev.phantom.profile.Encoding
import dev.phantom.profile.ReplayFrame
import dev.phantom.profile.Shape
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class) // testScheduler, still experimental in 1.7.3
class SchedulingTest {

    @Test
    fun `a one-off stall does not shift the schedule that follows it`() = runTest {
        val now = { testScheduler.currentTime }
        val source = SequenceSource(
            BehaviourSpec.Sequence(values = listOf(Bytes.ofHex("01")!!), stepMs = 100, loop = true),
            now,
        )
        val scheduled = mutableListOf<Long>()
        val delivered = mutableListOf<Long>()

        source.values(originMs = 0).take(20).collectIndexed { index, tick ->
            scheduled += tick.scheduledAtMs
            delivered += now()
            if (index == 0) delay(450) // one slow consumer, the shape a stack hiccup takes
        }

        // Relative delays would put tick 19 at 2350: 1900 plus the stall, carried forever.
        assertEquals(1900, scheduled[19])
        assertEquals(1900, delivered[19])
    }

    @Test
    fun `ticks caught up after a stall keep their original due times`() = runTest {
        val now = { testScheduler.currentTime }
        val source = SequenceSource(
            BehaviourSpec.Sequence(values = listOf(Bytes.ofHex("01")!!), stepMs = 100, loop = true),
            now,
        )
        val scheduled = mutableListOf<Long>()

        source.values(originMs = 0).take(6).collectIndexed { index, tick ->
            scheduled += tick.scheduledAtMs
            if (index == 0) delay(450)
        }

        assertEquals(listOf(0L, 100, 200, 300, 400, 500), scheduled)
    }

    @Test
    fun `a generator ticks at stepMs`() = runTest {
        val now = { testScheduler.currentTime }
        val source = GeneratorSource(
            BehaviourSpec.Generator(Shape.Counter, Encoding.UINT8, stepMs = 250, amplitude = 10.0, offset = 0.0),
            now,
        )

        val ticks = source.values(originMs = 0).take(4).toList()

        assertEquals(listOf(0L, 250, 500, 750), ticks.map { it.scheduledAtMs })
        assertEquals(listOf(0, 1, 2, 3), ticks.map { it.value.value.single().toInt() })
    }

    @Test
    fun `a replay places each frame at its captured offset`() = runTest {
        val now = { testScheduler.currentTime }
        val source = ReplaySource(
            BehaviourSpec.Replay(
                frames = listOf(
                    ReplayFrame(0, Bytes.ofHex("01")!!),
                    ReplayFrame(20, Bytes.ofHex("02")!!),
                    ReplayFrame(500, Bytes.ofHex("03")!!),
                ),
                loop = false,
            ),
            now,
        )

        val ticks = source.values(originMs = 0).toList()

        assertEquals(listOf(0L, 20, 500), ticks.map { it.scheduledAtMs })
        assertEquals(listOf("01", "02", "03"), ticks.map { it.value.toString() })
        assertEquals(500, testScheduler.currentTime)
    }

    @Test
    fun `a looping replay restarts at the last frame's offset`() = runTest {
        val now = { testScheduler.currentTime }
        val source = ReplaySource(
            BehaviourSpec.Replay(
                frames = listOf(ReplayFrame(0, Bytes.ofHex("01")!!), ReplayFrame(100, Bytes.ofHex("02")!!)),
                loop = true,
            ),
            now,
        )

        val ticks = source.values(originMs = 0).take(5).toList()

        assertEquals(listOf(0L, 100, 100, 200, 200), ticks.map { it.scheduledAtMs })
    }

    @Test
    fun `a sequence that does not loop ends after its last value`() = runTest {
        val now = { testScheduler.currentTime }
        val source = SequenceSource(
            BehaviourSpec.Sequence(
                values = listOf(Bytes.ofHex("64")!!, Bytes.ofHex("3f")!!, Bytes.ofHex("02")!!),
                stepMs = 1000,
                loop = false,
            ),
            now,
        )

        val ticks = source.values(originMs = 0).toList()

        assertEquals(3, ticks.size)
        assertEquals(listOf(0L, 1000, 2000), ticks.map { it.scheduledAtMs })
    }

    @Test
    fun `a looping sequence wraps back to its first value`() = runTest {
        val now = { testScheduler.currentTime }
        val source = SequenceSource(
            BehaviourSpec.Sequence(
                values = listOf(Bytes.ofHex("01")!!, Bytes.ofHex("02")!!),
                stepMs = 100,
                loop = true,
            ),
            now,
        )

        val ticks = source.values(originMs = 0).take(5).toList()

        assertEquals(listOf("01", "02", "01", "02", "01"), ticks.map { it.value.toString() })
    }
}
