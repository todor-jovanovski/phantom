package dev.phantom.behaviour

import dev.phantom.profile.BehaviourSpec
import dev.phantom.profile.Bytes
import dev.phantom.profile.Profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.UUID

// Emits rather than calling the GATT server, which keeps `behaviour/` free of Android and testable on the
// JVM under virtual time.
class BehaviourEngine(
    profile: Profile,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {

    data class Emission(
        val characteristic: UUID,
        val value: Bytes,
        val scheduledAtMs: Long,
        val emittedAtMs: Long,
    ) {
        val slipMs: Long get() = emittedAtMs - scheduledAtMs
    }

    private val _emissions = MutableSharedFlow<Emission>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val emissions: SharedFlow<Emission> = _emissions.asSharedFlow()

    private val writeStreams = mutableMapOf<UUID, MutableSharedFlow<Write>>()
    private val sources = mutableMapOf<UUID, MutableList<ValueSource>>()

    private val lock = Any()
    private val running = mutableMapOf<UUID, Job>()

    init {
        val uuidsByName = profile.peripheral.services
            .flatMap { it.characteristics }
            .associate { it.name to it.uuid }

        for ((name, behaviour) in profile.behaviours) {
            val uuid = uuidsByName[name] ?: continue
            when (behaviour) {
                is BehaviourSpec.Sequence -> sourcesFor(uuid) += SequenceSource(behaviour, now)
                is BehaviourSpec.Generator -> sourcesFor(uuid) += GeneratorSource(behaviour, now)
                is BehaviourSpec.Replay -> sourcesFor(uuid) += ReplaySource(behaviour, now)

                // Declared on the characteristic being written but produces values on another one.
                is BehaviourSpec.Echo -> uuidsByName[behaviour.toCharacteristic]?.let { target ->
                    sourcesFor(target) += EchoSource(behaviour, writesTo(uuid), now)
                }

                // Already served as the characteristic's initialValue; a source would only republish it.
                is BehaviourSpec.Static -> Unit
            }
        }
    }

    fun onSubscriptionsChanged(subscribed: Set<UUID>) {
        synchronized(lock) {
            for (uuid in running.keys - subscribed) running.remove(uuid)?.cancel()
            for (uuid in subscribed - running.keys) start(uuid)
        }
    }

    fun onWrite(characteristic: UUID, value: Bytes) {
        writeStreams[characteristic]?.tryEmit(Write(value, now()))
    }

    fun stop() {
        synchronized(lock) {
            running.values.forEach { it.cancel() }
            running.clear()
        }
    }

    // Taking the origin at subscribe is what lets a test assert on the first notification: connection setup
    // time no longer decides which step the central arrives at.
    private fun start(uuid: UUID) {
        val forCharacteristic = sources[uuid] ?: return
        val originMs = now()
        running[uuid] = scope.launch {
            forCharacteristic.map { it.values(originMs) }.merge().collect { tick ->
                _emissions.emit(Emission(uuid, tick.value, tick.scheduledAtMs, now()))
            }
        }
    }

    private fun sourcesFor(uuid: UUID) = sources.getOrPut(uuid) { mutableListOf() }

    private fun writesTo(uuid: UUID) = writeStreams.getOrPut(uuid) {
        MutableSharedFlow(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }
}
