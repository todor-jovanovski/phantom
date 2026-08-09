package dev.phantom.behaviour

import dev.phantom.profile.Encoding
import dev.phantom.profile.Shape
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EncodersTest {

    @Test
    fun `uint8 is one byte`() {
        assertContentEquals(byteArrayOf(0x64), Encoding.UINT8.encode(100.0).value)
    }

    @Test
    fun `int16le is two bytes, least significant first`() {
        assertContentEquals(byteArrayOf(0x34, 0x12), Encoding.INT16LE.encode(0x1234.toDouble()).value)
    }

    @Test
    fun `int32le is four bytes, least significant first`() {
        assertContentEquals(
            byteArrayOf(0x78, 0x56, 0x34, 0x12),
            Encoding.INT32LE.encode(0x12345678.toDouble()).value,
        )
    }

    // The counter fixture has to reproduce the hard-coded uint32 little-endian counter byte for byte.
    @Test
    fun `int32le reproduces a little-endian counter`() {
        assertContentEquals(byteArrayOf(0, 0, 0, 0), Encoding.INT32LE.encode(0.0).value)
        assertContentEquals(byteArrayOf(1, 0, 0, 0), Encoding.INT32LE.encode(1.0).value)
        assertContentEquals(byteArrayOf(0, 1, 0, 0), Encoding.INT32LE.encode(256.0).value)
    }

    @Test
    fun `int16le encodes a negative value in two's complement`() {
        assertContentEquals(byteArrayOf(-1, -1), Encoding.INT16LE.encode(-1.0).value)
    }

    @Test
    fun `float32le is the IEEE-754 bit pattern`() {
        assertContentEquals(byteArrayOf(0x00, 0x00, 0x80.toByte(), 0x3f), Encoding.FLOAT32LE.encode(1.0).value)
    }

    @Test
    fun `a sine starts at its offset and peaks a quarter cycle in`() {
        val sine = Shape.Sine(periodMs = 1000)

        assertEquals(0.0, sine.at(step = 0, stepMs = 250), 1e-9)
        assertEquals(100.0, sine.at(step = 1, stepMs = 250), 1e-9)
        assertEquals(0.0, sine.at(step = 2, stepMs = 250), 1e-9)
        assertEquals(-100.0, sine.at(step = 3, stepMs = 250), 1e-9)
    }

    @Test
    fun `a sawtooth ramps from minus amplitude to plus amplitude across one cycle`() {
        val sawtooth = Shape.Sawtooth(periodMs = 1000)

        assertEquals(-100.0, sawtooth.at(step = 0, stepMs = 250), 1e-9)
        assertEquals(0.0, sawtooth.at(step = 2, stepMs = 250), 1e-9)
        assertEquals(-100.0, sawtooth.at(step = 4, stepMs = 250), 1e-9)
    }

    @Test
    fun `a counter increments by one per step and wraps at the amplitude`() {
        val values = (0L..4L).map { Shape.Counter.at(step = it, stepMs = 100, amplitude = 3.0) }

        assertEquals(listOf(0.0, 1.0, 2.0, 0.0, 1.0), values)
    }

    @Test
    fun `a counter is displaced by its offset`() {
        assertEquals(70.0, Shape.Counter.at(step = 0, stepMs = 100, amplitude = 3.0, offset = 70.0))
        assertEquals(72.0, Shape.Counter.at(step = 2, stepMs = 100, amplitude = 3.0, offset = 70.0))
    }

    @Test
    fun `random stays inside the reachable range`() {
        val random = Random(Shape.Random.DEFAULT_SEED)
        val shape = Shape.Random(Shape.Random.DEFAULT_SEED)

        repeat(500) { step ->
            val value = shape.valueAt(step.toLong(), 100, amplitude = 120.0, offset = 128.0, random = random)
            assertTrue(value in 8.0..248.0, "$value escaped the reachable range")
        }
    }

    @Test
    fun `the same seed produces the same sequence`() {
        val shape = Shape.Random(seed = 42)
        fun run() = (0L..9L).map { shape.valueAt(it, 100, 100.0, 0.0, Random(42)) }

        assertEquals(run(), run())
    }

    @Test
    fun `a different seed produces a different sequence`() {
        val shape = Shape.Random(seed = 1)
        val first = (0L..9L).map { shape.valueAt(it, 100, 100.0, 0.0, Random(1)) }
        val second = (0L..9L).map { shape.valueAt(it, 100, 100.0, 0.0, Random(2)) }

        assertTrue(first.zip(second).any { (a, b) -> abs(a - b) > 1e-9 })
    }

    private fun Shape.at(step: Long, stepMs: Long, amplitude: Double = 100.0, offset: Double = 0.0) =
        valueAt(step, step * stepMs, amplitude, offset, Random(0))
}
