package dev.phantom.behaviour

import dev.phantom.profile.Bytes
import dev.phantom.profile.Encoding
import dev.phantom.profile.Shape
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

// Both time arguments are needed: a waveform is a function of elapsed time, a counter of the tick number.
// Sine and sawtooth sweep -1..+1 so `amplitude` means the same thing whichever shape a profile picks.
internal fun Shape.valueAt(step: Long, elapsedMs: Long, amplitude: Double, offset: Double, random: Random): Double =
    when (this) {
        is Shape.Sine -> offset + amplitude * sin(2 * PI * phaseOf(elapsedMs, periodMs))
        is Shape.Sawtooth -> offset + amplitude * (2 * phaseOf(elapsedMs, periodMs) - 1)
        is Shape.Random -> offset + amplitude * (2 * random.nextDouble() - 1)
        is Shape.Counter -> offset + (step % amplitude.toLong())
    }

internal fun Encoding.encode(value: Double): Bytes = when (this) {
    Encoding.UINT8 -> Bytes(byteArrayOf(value.roundToInt().toByte()))
    Encoding.INT16LE -> Bytes(littleEndian(value.roundToLong(), byteWidth))
    Encoding.INT32LE -> Bytes(littleEndian(value.roundToLong(), byteWidth))
    Encoding.FLOAT32LE -> Bytes(littleEndian(value.toFloat().toRawBits().toLong(), byteWidth))
}

private fun phaseOf(elapsedMs: Long, periodMs: Long): Double =
    (elapsedMs % periodMs).toDouble() / periodMs

private fun littleEndian(value: Long, width: Int): ByteArray =
    ByteArray(width) { index -> (value ushr (index * Byte.SIZE_BITS)).toByte() }
