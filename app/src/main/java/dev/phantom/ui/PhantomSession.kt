package dev.phantom.ui

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.phantom.advertise.PhantomAdvertiser
import dev.phantom.behaviour.BehaviourEngine
import dev.phantom.gatt.PhantomEvent
import dev.phantom.gatt.PhantomGattServer
import dev.phantom.platform.AdapterName
import dev.phantom.profile.AdvertiseModeChoice
import dev.phantom.profile.Bytes
import dev.phantom.profile.Profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

// Separate from the ViewModel because a foreground service will need to own this instead, and because
// stopping it has to put the borrowed adapter name back.
class PhantomSession(
    private val context: Context,
    private val adapter: BluetoothAdapter,
    private val scope: CoroutineScope,
) {

    private val server = PhantomGattServer(context)
    private val adapterName = AdapterName(context, adapter)

    private var advertiser: PhantomAdvertiser? = null
    private var engine: BehaviourEngine? = null
    private var wiring: Job? = null

    private val _events = MutableSharedFlow<PhantomEvent>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: Flow<PhantomEvent> = merge(server.events, _events)
    val connectedCount: StateFlow<Int> = server.connectedCount
    val subscriberCount: StateFlow<Int> = server.subscriberCount

    suspend fun start(profile: Profile, mode: AdvertiseModeChoice): Boolean {
        renameAdapter(profile)

        if (!server.start(profile.peripheral)) {
            emit(PhantomEvent.Warning(now(), "could not open the GATT server"))
            return false
        }

        val running = BehaviourEngine(profile, scope, ::now)
        engine = running
        wiring = scope.launch {
            launch { server.subscribedCharacteristics.collect { running.onSubscriptionsChanged(it) } }
            launch { server.writes.collect { running.onWrite(it.characteristic, Bytes(it.value)) } }
            launch {
                running.emissions.collect { emission ->
                    server.notifySubscribers(emission.characteristic, emission.value.value)
                    if (emission.slipMs > SLIP_TOLERANCE_MS) {
                        emit(PhantomEvent.ScheduleSlipped(now(), emission.characteristic, emission.slipMs))
                    }
                }
            }
        }

        startAdvertising(profile, mode)
        return true
    }

    fun stop() {
        wiring?.cancel()
        wiring = null
        engine?.stop()
        engine = null
        advertiser?.stop()
        advertiser = null
        server.stop()
        adapterName.restore()?.let { emit(PhantomEvent.AdapterNameRestored(now(), it)) }
    }

    private suspend fun renameAdapter(profile: Profile) {
        val localName = profile.advertising.localName ?: return
        val previous = adapterName.apply(localName) ?: return
        emit(PhantomEvent.AdapterRenamed(now(), previous, localName))

        // setName() reaches the adapter asynchronously, so advertising immediately would put the old name
        // in the scan response.
        if (!awaitName(localName)) {
            emit(PhantomEvent.Warning(now(), "adapter still reports \"${adapterName.current}\", advertising anyway"))
        }
    }

    private suspend fun awaitName(target: String): Boolean = withTimeoutOrNull(NAME_CHANGE_TIMEOUT_MS) {
        if (adapterName.current == target) return@withTimeoutOrNull true

        suspendCancellableCoroutine { continuation ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(received: Context, intent: Intent) {
                    if (adapterName.current != target) return
                    context.unregisterReceiver(this)
                    if (continuation.isActive) continuation.resumeWith(Result.success(true))
                }
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            continuation.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        }
    } ?: false

    private fun startAdvertising(profile: Profile, mode: AdvertiseModeChoice) {
        val requestedMs = profile.advertising.intervalMs
        if (mode.nominalIntervalMs != requestedMs) {
            emit(
                PhantomEvent.AdvertiseIntervalApproximated(
                    now(), requestedMs, mode.nominalIntervalMs, mode.token,
                )
            )
        }

        val adv = PhantomAdvertiser(adapter)
        advertiser = adv

        // AdvertiseCallback arrives on a binder thread, so it is funnelled onto the scope.
        adv.start(profile.advertising, mode) { result ->
            scope.launch {
                emit(
                    when (result) {
                        is PhantomAdvertiser.Result.Started -> PhantomEvent.AdvertisingStarted(
                            now(),
                            result.advertisedName,
                            profile.advertising.payload.serviceUuids.firstOrNull(),
                        )

                        is PhantomAdvertiser.Result.Failed ->
                            PhantomEvent.AdvertisingFailed(now(), result.errorCode, result.explanation)

                        is PhantomAdvertiser.Result.Refused ->
                            PhantomEvent.AdvertisingRefused(now(), result.breakdown)
                    }
                )
            }
        }
    }

    private fun emit(event: PhantomEvent) {
        _events.tryEmit(event)
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    private companion object {
        // Below this a slip is scheduler noise; above it the fixture is no longer keeping its own time.
        const val SLIP_TOLERANCE_MS = 25L

        const val NAME_CHANGE_TIMEOUT_MS = 2_000L
    }
}
