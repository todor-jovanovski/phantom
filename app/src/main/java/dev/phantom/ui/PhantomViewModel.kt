package dev.phantom.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.phantom.advertise.BleCapability
import dev.phantom.gatt.PhantomEvent
import dev.phantom.platform.AdapterName
import dev.phantom.platform.BlePermissions
import dev.phantom.profile.AdvertiseModeChoice
import dev.phantom.profile.ParseResult
import dev.phantom.profile.ProfileParser
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class PhantomViewModel(app: Application) : AndroidViewModel(app) {

    data class LogLine(val sinceStartMs: Long, val text: String)

    data class UiState(
        val capabilityFailure: String? = null,
        val permissionsGranted: Boolean = false,
        val fixtures: List<String> = emptyList(),
        val selectedFixture: String? = null,
        val modeOverride: AdvertiseModeChoice? = null,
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

    private var session: PhantomSession? = null
    private var collectJob: Job? = null
    private var startedAt = 0L

    init {
        val fixtures = Fixtures.names(getApplication())
        _state.value = _state.value.copy(
            permissionsGranted = BlePermissions.allGranted(getApplication()),
            fixtures = fixtures,
            selectedFixture = fixtures.firstOrNull(),
        )
        restoreBorrowedName()
    }

    // A run killed mid-rename leaves the phone called something else, and only this app knows its real
    // name. Repairing at launch rather than at the next start means opening Phantom is enough.
    private fun restoreBorrowedName() {
        val adapter = (BleCapability.probe(getApplication()) as? BleCapability.Ready)?.adapter ?: return
        AdapterName(getApplication(), adapter).restore()
    }

    fun refreshPermissions() {
        _state.value = _state.value.copy(
            permissionsGranted = BlePermissions.allGranted(getApplication())
        )
    }

    fun selectFixture(name: String) {
        if (_state.value.running) return
        _state.value = _state.value.copy(selectedFixture = name)
    }

    fun selectMode(mode: AdvertiseModeChoice?) {
        if (_state.value.running) return
        _state.value = _state.value.copy(modeOverride = mode)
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

        val fixture = _state.value.selectedFixture ?: return

        startedAt = SystemClock.elapsedRealtime()
        _state.value = _state.value.copy(
            capabilityFailure = null,
            running = true,
            log = emptyList(),
            notificationsAccepted = 0,
        )

        val parsed = ProfileParser.parse(Fixtures.read(getApplication(), fixture))
        if (parsed is ParseResult.Invalid) {
            parsed.errors.forEach { append("REJECTED  $it") }
            _state.value = _state.value.copy(running = false)
            return
        }

        val valid = parsed as ParseResult.Valid
        valid.warnings.forEach { append("WARNING  $it") }

        val started = PhantomSession(getApplication(), adapter, viewModelScope)
        session = started
        observe(started)

        viewModelScope.launch {
            val mode = _state.value.modeOverride
                ?: AdvertiseModeChoice.nearest(valid.profile.advertising.intervalMs)
            if (!started.start(valid.profile, mode)) stop()
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
        session?.stop()
        session = null
        _state.value = _state.value.copy(
            running = false,
            advertisedName = null,
            connected = 0,
            subscribers = 0,
        )
        append("stopped")
    }

    private fun observe(session: PhantomSession) {
        collectJob = viewModelScope.launch {
            launch {
                session.events.collect { event ->
                    append(event.render())
                    when (event) {
                        is PhantomEvent.NotificationSent -> _state.value = _state.value.copy(
                            notificationsAccepted = _state.value.notificationsAccepted + 1
                        )

                        is PhantomEvent.AdvertisingStarted -> _state.value = _state.value.copy(
                            advertisedName = event.advertisedName
                        )

                        else -> Unit
                    }
                }
            }
            launch { session.connectedCount.collect { _state.value = _state.value.copy(connected = it) } }
            launch { session.subscriberCount.collect { _state.value = _state.value.copy(subscribers = it) } }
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
