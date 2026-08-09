package dev.phantom.behaviour

import dev.phantom.profile.BehaviourSpec
import dev.phantom.profile.Bytes
import dev.phantom.profile.Shape
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.random.Random

// `scheduledAtMs` is when the tick was due, not when it was produced, so a caller can measure the gap.
internal class Tick(val value: Bytes, val scheduledAtMs: Long)

internal class Write(val value: Bytes, val atMs: Long)

// A Flow rather than a callback because faults decorate this: truncating, duplicating, delaying or
// dropping a value is then one operator, and no fault has to reach inside a source.
internal interface ValueSource {
    fun values(originMs: Long): Flow<Tick>
}

internal class SequenceSource(
    private val spec: BehaviourSpec.Sequence,
    private val now: () -> Long,
) : ValueSource {

    override fun values(originMs: Long): Flow<Tick> = flow {
        var step = 0L
        while (spec.loop || step < spec.values.size) {
            val dueAt = originMs + step * spec.stepMs
            awaitUntil(dueAt, now)
            emit(Tick(spec.values[(step % spec.values.size).toInt()], dueAt))
            step++
        }
    }
}

internal class GeneratorSource(
    private val spec: BehaviourSpec.Generator,
    private val now: () -> Long,
) : ValueSource {

    override fun values(originMs: Long): Flow<Tick> = flow {
        val random = Random((spec.shape as? Shape.Random)?.seed ?: Shape.Random.DEFAULT_SEED)
        var step = 0L
        while (true) {
            val elapsedMs = step * spec.stepMs
            val dueAt = originMs + elapsedMs
            awaitUntil(dueAt, now)
            val value = spec.shape.valueAt(step, elapsedMs, spec.amplitude, spec.offset, random)
            emit(Tick(spec.encoding.encode(value), dueAt))
            step++
        }
    }
}

internal class ReplaySource(
    private val spec: BehaviourSpec.Replay,
    private val now: () -> Long,
) : ValueSource {

    // The last frame's offset is the only length a capture attests to; it carries no duration of its own.
    private val cycleMs = spec.frames.last().atMs

    override fun values(originMs: Long): Flow<Tick> = flow {
        var cycle = 0L
        do {
            val cycleOrigin = originMs + cycle * cycleMs
            for (frame in spec.frames) {
                val dueAt = cycleOrigin + frame.atMs
                awaitUntil(dueAt, now)
                emit(Tick(frame.value, dueAt))
            }
            cycle++
        } while (spec.loop)
    }
}

internal class EchoSource(
    private val spec: BehaviourSpec.Echo,
    private val writes: Flow<Write>,
    private val now: () -> Long,
) : ValueSource {

    // Due `delayMs` after the write that caused it rather than after the previous echo, so a burst does not
    // push the last one progressively later.
    override fun values(originMs: Long): Flow<Tick> = writes.map { write ->
        val dueAt = write.atMs + spec.delayMs
        awaitUntil(dueAt, now)
        Tick(write.value, dueAt)
    }
}
