package dev.phantom.e2e

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dev.phantom.client.Event
import dev.phantom.client.Fault
import dev.phantom.client.Operation
import dev.phantom.client.Phantom
import dev.phantom.client.PhantomDevice
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The app's side of every fault: each test makes Phantom misbehave and checks what Android reports to an
 * app, over the emulator's real Bluetooth stack. Needs `phantom run` serving e2e.json, small-mtu.json and
 * ibeacon.json; see e2e/README.md.
 */
@RunWith(AndroidJUnit4::class)
class FaultsTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val sessions = mutableListOf<GattSession>()
    private lateinit var e2e: PhantomDevice

    companion object {
        private val phantom by lazy { Phantom.connectFromEmulator(timeout = 30.seconds) }
        private var scanned: Map<String, ScanResult> = emptyMap()
        private val observations = sortedMapOf<String, String>()

        @AfterClass
        @JvmStatic
        fun report() {
            val platform = "API $apiLevel ${Build.MODEL}"
            observations.forEach { (fault, saw) -> Log.i("PhantomCompat", "| $platform | $fault | $saw |") }
            phantom.close()
        }

        // SDK_INT alone cannot tell Android 16 (36) from its 36.1 feature drop, where Android's answers differ.
        private val sdkFull =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) Build.VERSION.SDK_INT_FULL else Build.VERSION.SDK_INT * 100_000
        private const val ANDROID_16_1 = 3_600_001
        private const val ANDROID_17 = 3_700_000

        // netsim's controller announces a power-off as it closes, which a central rarely hears before the device
        // has left the air; Phantom cannot order the two.
        private const val NETSIM_POWER_OFF = 0x15

        // A request still pending when the link drops fails with 133 until Android 17, which drops its callback.
        private val pendingFailure = if (sdkFull >= ANDROID_17) emptyList() else listOf(133)
        private val apiLevel = "${sdkFull / 100_000}" + if (sdkFull >= 3_600_000) ".${sdkFull % 100_000}" else ""
    }

    @Before
    fun setUp() {
        phantom.reset()
        e2e = phantom.device("e2e")
        if (scanned.isEmpty()) {
            val ids = phantom.devices().associate { it.address.uppercase() to it.id }
            scanned = scanFor(context, ids.keys).mapKeys { (address, _) -> ids.getValue(address) }
        }
    }

    @After
    fun tearDown() {
        val mark = phantom.cursor()
        val connected = phantom.devices().filter { it.connected }.map { it.id }
        sessions.forEach { it.close() }
        phantom.reset()
        connected.forEach { phantom.device(it).awaitDisconnected(since = mark, timeout = 10.seconds) }
    }

    private fun connect(id: String = "e2e", service: java.util.UUID = SERVICE): GattSession {
        val session = GattSession(context, scanned.getValue(id).device)
        sessions += session
        session.awaitConnected()
        session.discover(service)
        return session
    }

    private fun observe(fault: String, saw: String) {
        observations[fault] = saw
    }

    @Test
    fun aReadReturnsTheBehavioursValueAndThePeripheralSeesIt() {
        val mark = phantom.cursor()
        val session = connect()
        assertTrue(session.read(session.characteristic(SERVICE, VALUE)))
        val read = session.await(GattEvent.Read::class, 5_000)
        assertEquals(BluetoothGatt.GATT_SUCCESS, read.status)
        assertEquals(4, read.value.size)
        e2e.awaitEvent("read", since = mark) { it.characteristic == "value" }
    }

    @Test
    fun anErrorResponseReachesTheAppAsItsStatus() {
        e2e.arm(Fault.ErrorResponse(Operation.READ, 0x80, "value"))
        e2e.arm(Fault.ErrorResponse(Operation.WRITE, 0x03, "value"))
        val session = connect()
        val value = session.characteristic(SERVICE, VALUE)
        session.read(value)
        val read = session.await(GattEvent.Read::class, 5_000).status
        session.write(value, byteArrayOf(1))
        val write = session.await(GattEvent.Write::class, 5_000).status
        observe("errorResponse 0x80 on read, 0x03 on write", "onCharacteristicRead status $read, onCharacteristicWrite status $write")
        assertEquals(0x80, read)
        assertEquals(BluetoothGatt.GATT_WRITE_NOT_PERMITTED, write)
    }

    @Test
    fun aSlowResponseArrivesAfterItsDelay() {
        e2e.arm(Fault.SlowResponse(Operation.READ, 2.seconds))
        val session = connect()
        val start = now()
        session.read(session.characteristic(SERVICE, VALUE))
        val read = session.await(GattEvent.Read::class, 10_000)
        val elapsed = read.atMs - start
        observe("slowResponse 2 s on read", "onCharacteristicRead status ${read.status} after $elapsed ms")
        assertEquals(BluetoothGatt.GATT_SUCCESS, read.status)
        assertTrue("took $elapsed ms", elapsed in 2_000..3_000)
    }

    @Test
    fun aRequestThatIsNeverAnsweredHitsAndroidsAttTimeout() {
        e2e.arm(Fault.NoResponse(Operation.READ, "value"))
        val session = connect()
        val start = now()
        session.read(session.characteristic(SERVICE, VALUE))
        val state = session.await(GattEvent.ConnectionState::class, 45_000)
        Thread.sleep(2_000)
        val reads = session.drain(GattEvent.Read::class).map { it.status to it.atMs }
        observe(
            "noResponse on read",
            "the read ${pendingOutcome(reads, state)}; disconnected with status ${state.status} after ${state.atMs - start} ms",
        )
        assertEquals(BluetoothProfile.STATE_DISCONNECTED, state.newState)
        assertTrue(state.atMs - start in 29_000..35_000)
        assertEquals(pendingFailure, reads.map { it.first })
    }

    @Test
    fun aPeripheralDisconnectIsReportedWithItsReason() {
        val session = connect()
        e2e.disconnect()
        val state = session.await(GattEvent.ConnectionState::class, 5_000)
        observe("disconnect 0x13 (action)", "onConnectionStateChange status ${state.status}")
        assertEquals(BluetoothProfile.STATE_DISCONNECTED, state.newState)
        assertEquals(0x13, state.status)
    }

    @Test
    fun disconnectAfterWriteDropsTheLinkBeforeTheResponse() {
        e2e.arm(Fault.DisconnectAfterWrite(2, "value"))
        val mark = phantom.cursor()
        val session = connect()
        val value = session.characteristic(SERVICE, VALUE)
        session.write(value, byteArrayOf(1))
        assertEquals(BluetoothGatt.GATT_SUCCESS, session.await(GattEvent.Write::class, 5_000).status)
        session.write(value, byteArrayOf(2))
        val state = session.await(GattEvent.ConnectionState::class, 10_000)
        Thread.sleep(2_000)
        val writes = session.drain(GattEvent.Write::class).map { it.status to it.atMs }
        observe("disconnectAfterWrite 2", "the second write ${pendingOutcome(writes, state)}; disconnected with status ${state.status}")
        assertEquals(BluetoothProfile.STATE_DISCONNECTED, state.newState)
        assertEquals(pendingFailure, writes.map { it.first })
        assertArrayEquals(byteArrayOf(2), e2e.awaitEvent("write", mark) { it.value?.contentEquals(byteArrayOf(2)) == true }.value)
    }

    @Test
    fun aLinkLossIsASupervisionTimeoutAndThePeripheralComesBack() {
        val (start, state) = loseLink(connect()).let { first ->
            if (first.second.status != NETSIM_POWER_OFF) return@let first
            Log.w("PhantomE2e", "netsim announced a power-off before taking e2e off the air; losing the link again")
            loseLink(connect())
        }
        observe("linkLoss (off the air)", "onConnectionStateChange status ${state.status} after ${state.atMs - start} ms")
        assertEquals(BluetoothProfile.STATE_DISCONNECTED, state.newState)
        assertEquals(0x08, state.status)

        val again = GattSession(context, scanned.getValue("e2e").device)
        sessions += again
        assertEquals(BluetoothProfile.STATE_CONNECTED, again.await(GattEvent.ConnectionState::class, 30_000).newState)
    }

    @Test
    fun aRefusedConnectionEndsStraightAway() {
        e2e.arm(Fault.RefuseConnection())
        val session = GattSession(context, scanned.getValue("e2e").device)
        sessions += session
        val states = mutableListOf<GattEvent.ConnectionState>()
        do {
            states += session.await(GattEvent.ConnectionState::class, 10_000)
        } while (states.last().newState != BluetoothProfile.STATE_DISCONNECTED)
        observe("refuseConnection", states.joinToString(", ") { "state ${it.newState} status ${it.status}" })
    }

    @Test
    fun notificationsStopAfterTheirCountWithoutDisconnecting() {
        e2e.arm(Fault.StopNotifying("value", afterCount = 5))
        val session = connect()
        session.subscribe(session.characteristic(SERVICE, VALUE))
        Thread.sleep(1_500)
        val received = session.drain(GattEvent.Notification::class)
        observe("stopNotifying after 5", "${received.size} notifications, link still up")
        assertEquals(5, received.size)
        assertTrue(phantom.devices().single { it.id == "e2e" }.connected)
    }

    @Test
    fun droppedAndDuplicatedNotificationsReachTheAppAsSuch() {
        e2e.arm(Fault.DropNotifications("value", every = 2))
        e2e.arm(Fault.DuplicateNotifications("value", every = 1))
        val session = connect()
        session.subscribe(session.characteristic(SERVICE, VALUE))
        Thread.sleep(1_200)
        val counters = session.drain(GattEvent.Notification::class).map { counter(it.value) }
        observe("dropNotifications every 2 + duplicateNotifications", "counters $counters")
        assertTrue(counters.size >= 6)
        assertEquals(counters.chunked(2).map { it.first() }, counters.chunked(2).map { it.last() })
        assertTrue(counters.distinct().zipWithNext().all { (a, b) -> b - a == 2 })
    }

    @Test
    fun truncatedNotificationsReachTheAppShortened() {
        e2e.arm(Fault.TruncateNotifications("value", toBytes = 1, every = 2))
        val received = notificationsOfValue(1_200)
        observe("truncateNotifications to 1 byte every 2", "sizes ${received.map { it.size }}, each as sent")
        assertTrue(received.size >= 6)
        assertEquals(List(received.size) { if (it % 2 == 0) 4 else 1 }, received.map { it.size })
    }

    @Test
    fun anEmptyNotificationStillReachesTheApp() {
        e2e.arm(Fault.TruncateNotifications("value", toBytes = 0, every = 2))
        val received = notificationsOfValue(1_200)
        observe("truncateNotifications to 0 bytes every 2", "sizes ${received.map { it.size }}")
        assertTrue(received.size >= 6)
        assertEquals(List(received.size) { if (it % 2 == 0) 4 else 0 }, received.map { it.size })
    }

    @Test
    fun garbageNotificationsReachTheAppUnchanged() {
        e2e.arm(Fault.GarbageNotifications("value", every = 2, seed = 7))
        val received = notificationsOfValue(1_200)
        val intact = received.filterIndexed { index, _ -> index % 2 == 0 }.map(::counter)
        observe("garbageNotifications every 2", "every other value is 4 random bytes, each as sent: ${received.take(4).map(::hex)}")
        assertTrue(received.size >= 6)
        assertTrue(received.all { it.size == 4 })
        assertTrue("$intact", intact.zipWithNext().all { (a, b) -> b - a == 2 })
    }

    @Test
    fun aLinkLossOnOnePeripheralLeavesTheOtherConnected() {
        val nus = connect("small-mtu", NUS)
        nus.subscribe(nus.characteristic(NUS, NUS_TX))
        val session = connect()
        session.subscribe(session.characteristic(SERVICE, VALUE))
        val (start, lost) = loseLink(session)
        Thread.sleep(3_000)
        val since = nus.drain(GattEvent.Notification::class).filter { it.atMs > start }
        observe(
            "linkLoss on one of two connected peripherals",
            "that link reports status ${lost.status} after ${lost.atMs - start} ms; the other stays connected and " +
                "delivers ${since.size} notifications in the ${now() - start} ms since the loss, one a second as before",
        )
        assertTrue("status ${lost.status}", lost.status == 0x08 || lost.status == NETSIM_POWER_OFF)
        assertTrue(nus.drain(GattEvent.ConnectionState::class).isEmpty())
        assertTrue("${since.size} notifications", since.size >= 4)
        assertTrue(since.all { it.characteristic == NUS_TX })
        assertTrue(phantom.devices().single { it.id == "small-mtu" }.connected)
    }

    @Test
    fun aPeripheralStartedMtuExchangePreemptsTheApps() {
        val session = connect()
        assertEquals(100, e2e.requestMtu(100))
        Thread.sleep(300)
        val unprompted = session.drain(GattEvent.MtuChanged::class)
        val mark = phantom.cursor()
        session.requestMtu(247)
        val changed = session.await(GattEvent.MtuChanged::class, 5_000)
        val sent = e2e.events(since = mark).events.any { it.type == "mtu" }
        observe(
            "requestMtu 100 from the peripheral",
            "no callback until the app asks ($unprompted); requestMtu(247) then reports ${changed.mtu}, and Android " +
                if (sent) "sends the app's exchange, which the peripheral answers with 100" else "sends no exchange of its own",
        )
        assertEquals(100, changed.mtu)
    }

    @Test
    fun requestedConnectionParametersReachTheApp() {
        val start = now()
        val session = connect()
        // From 36.1, Android connects with fast parameters and soon moves the link to its balanced ones itself.
        val own = if (sdkFull >= ANDROID_16_1) session.await(GattEvent.ConnectionUpdated::class, 10_000) else null
        val mark = phantom.cursor()
        val requested = Triple(80, 4, 600)
        e2e.requestConnectionParameters(100.milliseconds, 4, 6.seconds)
        val updated = session.await(GattEvent.ConnectionUpdated::class, 5_000)
        e2e.awaitEvent("connectionParameters", since = mark) { parameters(it) == requested }
        Thread.sleep(500)
        val later = session.drain(GattEvent.ConnectionUpdated::class)
        observe(
            "requestConnectionParameters 100 ms, 4, 6 s",
            (own?.let { "Android first moves the link to ${parameters(it)} ${it.atMs - start} ms after connectGatt; then " } ?: "") +
                "onConnectionUpdated${parameters(updated)}, in 1.25 ms and 10 ms units, as requested",
        )
        own?.let { assertEquals(Triple(40, 0, 500), parameters(it)) }
        assertEquals(requested, parameters(updated))
        assertTrue("$later", later.isEmpty())
    }

    @Test
    fun aWriteIsEchoedAndThePeripheralRecordsIt() {
        val mark = phantom.cursor()
        val session = connect()
        session.subscribe(session.characteristic(SERVICE, TX))
        session.write(session.characteristic(SERVICE, RX), byteArrayOf(0xab.toByte(), 0xcd.toByte()))
        val echoed = session.await(GattEvent.Notification::class, 5_000)
        assertEquals(TX, echoed.characteristic)
        assertArrayEquals(byteArrayOf(0xab.toByte(), 0xcd.toByte()), echoed.value)
        assertArrayEquals(byteArrayOf(0xab.toByte(), 0xcd.toByte()), e2e.awaitWrite("rx", since = mark))
    }

    @Test
    fun aSmallMtuCapsTheExchangeAndTruncatesNotifications() {
        val session = connect("small-mtu", NUS)
        session.requestMtu(517)
        val changed = session.await(GattEvent.MtuChanged::class, 5_000)
        session.subscribe(session.characteristic(NUS, NUS_TX))
        val notification = session.await(GattEvent.Notification::class, 5_000)
        observe("maxMtu 23 (small-mtu fixture)", "requestMtu(517) reports ${changed.mtu}; a 100-byte value arrives as ${notification.value.size} bytes")
        assertEquals(23, changed.mtu)
        assertEquals(20, notification.value.size)
    }

    @Test
    fun aBeaconIsSeenAndIsNotConnectable() {
        val beacon = scanned.getValue("ibeacon")
        val data = beacon.scanRecord!!.getManufacturerSpecificData(0x004C)!!
        observe("non-connectable advertising (ibeacon fixture)", "ScanResult.isConnectable ${beacon.isConnectable}")
        assertFalse(beacon.isConnectable)
        assertArrayEquals(byteArrayOf(0x02, 0x15), data.copyOfRange(0, 2))
    }

    /** Subscribes to e2e's value for [forMs] and returns what the app received, checked against what Phantom sent. */
    private fun notificationsOfValue(forMs: Long): List<ByteArray> {
        val session = connect()
        val mark = phantom.cursor()
        session.subscribe(session.characteristic(SERVICE, VALUE))
        Thread.sleep(forMs)
        val received = session.drain(GattEvent.Notification::class).map { it.value }
        val sent = e2e.events(since = mark).events.filter { it.type == "notified" && it.characteristic == "value" }
        assertEquals(sent.take(received.size).map { hex(it.value!!) }, received.map(::hex))
        return received
    }

    /** Takes e2e off the air for 4 s and returns when, and how, [session]'s link ended. */
    private fun loseLink(session: GattSession): Pair<Long, GattEvent.ConnectionState> {
        val start = now()
        e2e.linkLoss(4.seconds)
        return start to session.await(GattEvent.ConnectionState::class, 20_000)
    }

    private fun pendingOutcome(callbacks: List<Pair<Int, Long>>, disconnected: GattEvent.ConnectionState): String =
        if (callbacks.isEmpty()) {
            "gets no callback, even 2 s after the disconnect"
        } else {
            callbacks.joinToString { (status, atMs) ->
                "fails with $status ${if (atMs <= disconnected.atMs) "before" else "after"} the disconnect"
            }
        }

    private fun parameters(update: GattEvent.ConnectionUpdated) = Triple(update.interval, update.latency, update.timeout)

    /** A `connectionParameters` event in the units Android reports: 1.25 ms intervals and a 10 ms timeout. */
    private fun parameters(event: Event): Triple<Int, Int, Int> {
        fun number(key: String) = event.fields.getValue(key).jsonPrimitive.double
        return Triple((number("intervalMs") / 1.25).roundToInt(), number("latency").roundToInt(), (number("timeoutMs") / 10).roundToInt())
    }

    private fun counter(value: ByteArray): Int = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN).int

    private fun hex(value: ByteArray): String = value.joinToString("") { "%02x".format(it) }
}
