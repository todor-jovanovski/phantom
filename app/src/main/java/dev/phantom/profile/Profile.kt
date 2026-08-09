package dev.phantom.profile

import dev.phantom.gatt.PeripheralSpec
import java.util.UUID

// `name` identifies the profile and never reaches the radio; the advertised one is
// `AdvertisingSpec.localName`, kept separate because supplying it means renaming the phone.
data class Profile(
    val name: String,
    val advertising: AdvertisingSpec,
    val peripheral: PeripheralSpec,
    val behaviours: Map<String, BehaviourSpec>,
)

data class AdvertisingSpec(
    val payload: AdvertisingPayload,
    val scanResponse: AdvertisingPayload?,
    val localName: String?,
    val intervalMs: Int,
    val connectable: Boolean,
)

data class AdvertisingPayload(
    val serviceUuids: List<UUID> = emptyList(),
    val includeName: Boolean = false,
    val includeTxPower: Boolean = false,
    val manufacturerData: ManufacturerData? = null,
)

data class ManufacturerData(val id: Int, val data: Bytes)

sealed interface BehaviourSpec {

    data class Static(val value: Bytes) : BehaviourSpec

    data class Sequence(
        val values: List<Bytes>,
        val stepMs: Long,
        val loop: Boolean,
    ) : BehaviourSpec

    data class Generator(
        val shape: Shape,
        val encoding: Encoding,
        val stepMs: Long,
        val amplitude: Double,
        val offset: Double,
    ) : BehaviourSpec

    data class Echo(
        val toCharacteristic: String,
        val delayMs: Long,
    ) : BehaviourSpec

    data class Replay(
        val frames: List<ReplayFrame>,
        val loop: Boolean,
    ) : BehaviourSpec
}

// Inline rather than a path to a capture file, so the profile stays reviewable on its own.
data class ReplayFrame(val atMs: Long, val value: Bytes)

// A generator answers zero-filled to its encoding's width rather than empty, so a read that beats the first
// tick still parses.
val BehaviourSpec.initialValue: Bytes
    get() = when (this) {
        is BehaviourSpec.Static -> value
        is BehaviourSpec.Sequence -> values.firstOrNull() ?: Bytes.EMPTY
        is BehaviourSpec.Replay -> frames.firstOrNull()?.value ?: Bytes.EMPTY
        is BehaviourSpec.Generator -> Bytes(ByteArray(encoding.byteWidth))
        is BehaviourSpec.Echo -> Bytes.EMPTY
    }

// Shared so the parser rejects against exactly what the engine will produce; the engine does not clamp.
val BehaviourSpec.Generator.reachableRange: ClosedFloatingPointRange<Double>
    get() = when (shape) {
        is Shape.Counter -> offset..(offset + amplitude - 1)
        else -> (offset - amplitude)..(offset + amplitude)
    }

// Sealed rather than an enum because only two of the four shapes have a cycle, and a counter should not
// have to declare a `periodMs` it does not use.
sealed interface Shape {

    val token: String

    data class Sine(val periodMs: Long) : Shape {
        override val token = "sine"
    }

    data class Sawtooth(val periodMs: Long) : Shape {
        override val token = "sawtooth"
    }

    // Seeded, not genuinely random: a fixture that emits different bytes each run cannot be asserted against.
    data class Random(val seed: Long) : Shape {
        override val token = "random"

        companion object {
            const val DEFAULT_SEED = 0L
        }
    }

    data object Counter : Shape {
        override val token = "counter"
    }
}

enum class Encoding(val token: String, val byteWidth: Int, val representable: ClosedFloatingPointRange<Double>?) {
    UINT8("uint8", 1, 0.0..255.0),
    INT16LE("int16le", 2, Short.MIN_VALUE.toDouble()..Short.MAX_VALUE.toDouble()),
    INT32LE("int32le", 4, Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()),

    // Any finite double round-trips to something float32 can hold, so there is no range to check.
    FLOAT32LE("float32le", 4, null),
}
