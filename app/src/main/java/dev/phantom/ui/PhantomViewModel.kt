package dev.phantom.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.phantom.advertise.BleCapability
import dev.phantom.advertise.PhantomAdvertiser
import dev.phantom.gatt.PhantomEvent
import dev.phantom.gatt.PhantomGattServer
import dev.phantom.platform.BlePermissions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class PhantomViewModel(app: Application) : AndroidViewModel(app) {

    data class LogLine(val sinceStartMs: Long, val text: String)

    data class UiState(
        val capabilityFailure: String? = null,
        val permissionsGranted: Boolean = false,
        val running: Boolean = false,
        val advertisedName: String? = null,
        val connected: Int = 0,
        val subscribers: Int = 0,
        val notificationsAccepted: Int = 0,
        val log: List<LogLine> = emptyList(),
    ) {
        val notificationsFlowing: Boolean get() = notificationsAccepted > 0
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val server = PhantomGattServer(app)
    private var advertiser: PhantomAdvertiser? = null

    private var tickJob: Job? = null
    private var collectJob: Job? = null
    private var startedAt = 0L
    private var counter = 0

    init {
        refreshPermissions()
    }

    fun refreshPermissions() {
        _state.value = _state.value.copy(
            permissionsGranted = BlePermissions.allGranted(getApplication())
        )
    }

    fun start() {
        if (_state.value.running) return

        val adapter = when (val capability = BleCapability.probe(getApplication())) {
            is BleCapability.Unavailable -> {
                _state.value = _state.value.copy(capabilityFailure = capability.reason)
                return
            }

            is BleCapability.Ready -> capability.adapter
        }

        startedAt = SystemClock.elapsedRealtime()
        counter = 0
        _state.value = _state.value.copy(
            capabilityFailure = null,
            running = true,
            log = emptyList(),
            notificationsAccepted = 0,
        )

        observeServer()

        if (!server.start(KillCriterion.spec)) {
            append("could not open the GATT server")
            stop()
            return
        }

        startAdvertising(adapter)
        startTicking()
    }

    fun stop() {
        tickJob?.cancel()
        tickJob = null
        collectJob?.cancel()
        collectJob = null
        advertiser?.stop()
        advertiser = null
        server.stop()
        _state.value = _state.value.copy(running = false, advertisedName = null, connected = 0, subscribers = 0)
        append("stopped")
    }

    private fun startAdvertising(adapter: BluetoothAdapter) {
        val adv = PhantomAdvertiser(adapter)
        advertiser = adv

        // AdvertiseCallback arrives on a binder thread and append() read-modify-writes the log, so
        // every mutation is funnelled onto viewModelScope rather than racing the event collector.
        adv.start(KillCriterion.SERVICE_UUID) { result ->
            viewModelScope.launch {
                val event = when (result) {
                    is PhantomAdvertiser.Result.Started -> {
                        _state.value = _state.value.copy(advertisedName = result.advertisedName)
                        PhantomEvent.AdvertisingStarted(
                            SystemClock.elapsedRealtime(),
                            result.advertisedName,
                            KillCriterion.SERVICE_UUID,
                        )
                    }

                    is PhantomAdvertiser.Result.Failed -> PhantomEvent.AdvertisingFailed(
                        SystemClock.elapsedRealtime(),
                        result.errorCode,
                        result.explanation,
                    )
                }
                append(event.render())
            }
        }
    }

    private fun observeServer() {
        collectJob = viewModelScope.launch {
            launch {
                server.events.collect { event ->
                    // The replay buffer survives a stop/start cycle, so events from the previous run
                    // would otherwise repopulate a log the user just watched being cleared.
                    if (event.atMillis < startedAt) return@collect

                    append(event.render())
                    if (event is PhantomEvent.NotificationSent) {
                        _state.value = _state.value.copy(
                            notificationsAccepted = _state.value.notificationsAccepted + 1
                        )
                    }
                }
            }
            launch {
                server.connectedCount.collect { _state.value = _state.value.copy(connected = it) }
            }
            launch {
                server.subscriberCount.collect { _state.value = _state.value.copy(subscribers = it) }
            }
        }
    }

    // A counter rather than a constant so a dropped notification shows up on the central as a gap.
    private fun startTicking() {
        tickJob = viewModelScope.launch {
            while (isActive) {
                delay(KillCriterion.TICK_MS)
                if (_state.value.subscribers > 0) {
                    server.notifySubscribers(
                        KillCriterion.COUNTER_UUID,
                        KillCriterion.encodeCounterLe(counter++),
                    )
                }
            }
        }
    }

    private fun append(text: String) {
        val line = LogLine(SystemClock.elapsedRealtime() - startedAt, text)
        val log = (_state.value.log + line).takeLast(MAX_LOG_LINES)
        _state.value = _state.value.copy(log = log)
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    private companion object {
        const val MAX_LOG_LINES = 300
    }
}
