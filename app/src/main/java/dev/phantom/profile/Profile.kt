package dev.phantom.profile

import dev.phantom.gatt.PeripheralSpec
import java.util.UUID

// `name` identifies the profile and never reaches the radio. The advertised name is
// `AdvertisingSpec.localName`, which is opt-in because Android can only supply one by renaming the adapter.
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
        val periodMs: Long,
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

// Frames are inline rather than a reference to a capture file so the profile stays the whole reviewable
// artifact, which is the claim in DECISIONS #2.
data class ReplayFrame(val atMs: Long, val value: Bytes)

// What a read served before the behaviour engine's first tick returns. A generator answers with a
// zero-filled value of the right width so an early read parses instead of returning nothing.
val BehaviourSpec.initialValue: Bytes
    get() = when (this) {
        is BehaviourSpec.Static -> value
        is BehaviourSpec.Sequence -> values.firstOrNull() ?: Bytes.EMPTY
        is BehaviourSpec.Replay -> frames.firstOrNull()?.value ?: Bytes.EMPTY
        is BehaviourSpec.Generator -> Bytes(ByteArray(encoding.byteWidth))
        is BehaviourSpec.Echo -> Bytes.EMPTY
    }

enum class Shape(val token: String) {
    SINE("sine"),
    SAWTOOTH("sawtooth"),
    RANDOM("random"),
    COUNTER("counter"),
}

enum class Encoding(val token: String, val byteWidth: Int) {
    UINT8("uint8", 1),
    INT16LE("int16le", 2),
    INT32LE("int32le", 4),
    FLOAT32LE("float32le", 4),
}
