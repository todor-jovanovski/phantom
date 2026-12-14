package dev.phantom.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A control request the peripheral refused or could not carry out; the message says why. */
public class PhantomException(message: String) : RuntimeException(message)

/** A peripheral served by `phantom run`, as `devices` describes it. */
public data class DeviceInfo(
    val id: String,
    val address: String,
    val name: String,
    val connected: Boolean,
    /** Whether the radio can be silenced, which `linkLoss` needs. */
    val radio: Boolean,
)

/**
 * A connection to the control port of `phantom run`.
 *
 * Calls are blocking and serialised over one socket, which suits a test thread. Close it when done.
 */
public class Phantom private constructor(
    private val host: String,
    private val port: Int,
    private var connection: Connection?,
) : Closeable {
    private val lock = Any()

    internal class Connection(val socket: Socket) {
        val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
    }

    public companion object {
        public const val DEFAULT_PORT: Int = 8800

        /** The host's loopback as the Android emulator sees it, for instrumented tests. */
        public const val EMULATOR_HOST: String = "10.0.2.2"

        public const val LOCAL_HOST: String = "127.0.0.1"

        private val RESPONSE_GRACE = 15.seconds
        private val RECONNECT_TIMEOUT = 10.seconds

        // Requests that change nothing, so one whose answer was lost can be sent again.
        private val READ_ONLY = setOf("devices", "cursor", "events")

        /**
         * Connects to `phantom run`, retrying until its control port accepts or [timeout] passes, because
         * a test is usually started alongside it.
         */
        public fun connect(host: String = LOCAL_HOST, port: Int = DEFAULT_PORT, timeout: Duration = 10.seconds): Phantom =
            Phantom(host, port, open(host, port, timeout))

        private fun open(host: String, port: Int, timeout: Duration): Connection {
            val deadline = TimeSource.Monotonic.markNow() + timeout
            while (true) {
                try {
                    val socket = Socket()
                    socket.connect(InetSocketAddress(host, port), 2_000)
                    return Connection(socket)
                } catch (error: IOException) {
                    if (deadline.hasPassedNow()) {
                        throw PhantomException("phantom is not listening on $host:$port after $timeout: ${error.message}")
                    }
                    Thread.sleep(200)
                }
            }
        }

        /** Connects from an instrumented test on the Android emulator to `phantom run` on the host. */
        public fun connectFromEmulator(port: Int = DEFAULT_PORT, timeout: Duration = 10.seconds): Phantom =
            connect(EMULATOR_HOST, port, timeout)
    }

    public fun devices(): List<DeviceInfo> =
        request("devices").getValue("devices").jsonArray.map { element ->
            val device = element.jsonObject
            DeviceInfo(
                id = device.string("id"),
                address = device.string("address"),
                name = device.string("name"),
                connected = device.getValue("connected").jsonPrimitive.boolean,
                radio = device.getValue("radio").jsonPrimitive.boolean,
            )
        }

    /** The peripheral serving the profile named [id]. */
    public fun device(id: String): PhantomDevice = PhantomDevice(this, id)

    /** The only peripheral, when `phantom run` serves a single profile. */
    public fun device(): PhantomDevice {
        val devices = devices()
        val only = devices.singleOrNull()
            ?: throw PhantomException("phantom serves ${devices.map { it.id }}, so name the device")
        return device(only.id)
    }

    /** Disarms runtime faults, restores values and the radio on every peripheral. */
    public fun reset() {
        request("reset")
    }

    /** Where the event log ends now: pass it as `since` to wait only for what happens next. */
    public fun cursor(): Long = request("cursor").getValue("next").jsonPrimitive.long

    /** Events after [since] from every peripheral, waiting up to [wait] for the first one. */
    public fun events(since: Long = 0, wait: Duration = Duration.ZERO): EventPage = readEvents(null, since, wait)

    override fun close() {
        synchronized(lock) {
            connection?.socket?.close()
            connection = null
        }
    }

    internal fun readEvents(device: String?, since: Long, wait: Duration): EventPage {
        val response = request("events", wait) {
            device?.let { put("device", JsonPrimitive(it)) }
            put("since", JsonPrimitive(since))
            put("waitMs", JsonPrimitive(wait.inWholeMilliseconds))
        }
        return EventPage(
            events = response.getValue("events").jsonArray.map { Event.of(it.jsonObject) },
            next = response.getValue("next").jsonPrimitive.long,
            dropped = response.getValue("dropped").jsonPrimitive.long,
        )
    }

    /**
     * Sends one request and returns its answer. A test's connection can break under it, as when the emulator
     * switches its default network, so a dead connection is replaced: a request that could not be written
     * never arrived and is sent again, and a read-only one whose answer was lost is asked again.
     */
    internal fun request(
        op: String,
        wait: Duration = Duration.ZERO,
        fields: MutableMap<String, JsonElement>.() -> Unit = {},
    ): JsonObject {
        val body = buildMap { put("op", JsonPrimitive(op)); fields() }
        val line = Json.encodeToString(JsonObject.serializer(), JsonObject(body))
        synchronized(lock) {
            val answer = try {
                try {
                    exchange(line, wait)
                } catch (lost: LostAnswer) {
                    if (op !in READ_ONLY) {
                        throw PhantomException("lost the connection to phantom while it handled $op: ${lost.message}")
                    }
                    exchange(line, wait)
                }
            } catch (unreachable: IOException) {
                throw PhantomException("cannot reach phantom on $host:$port: ${unreachable.message}")
            }
            val response = Json.parseToJsonElement(answer).jsonObject
            if (!response.getValue("ok").jsonPrimitive.boolean) {
                throw PhantomException(response.getValue("error").jsonPrimitive.content)
            }
            return response
        }
    }

    private class LostAnswer(message: String?) : IOException(message)

    private fun exchange(line: String, wait: Duration): String {
        val sent = try {
            send(connection ?: reconnect(), line)
        } catch (unsent: IOException) {
            send(reconnect(), line)
        }
        try {
            sent.socket.soTimeout = (wait + RESPONSE_GRACE).inWholeMilliseconds.toInt()
            return sent.reader.readLine() ?: throw IOException("phantom closed the control connection")
        } catch (error: IOException) {
            drop()
            throw LostAnswer(error.message)
        }
    }

    private fun send(target: Connection, line: String): Connection {
        try {
            target.writer.write(line)
            target.writer.write("\n")
            target.writer.flush()
            return target
        } catch (error: IOException) {
            drop()
            throw error
        }
    }

    private fun reconnect(): Connection {
        drop()
        return open(host, port, RECONNECT_TIMEOUT).also { connection = it }
    }

    private fun drop() {
        runCatching { connection?.socket?.close() }
        connection = null
    }
}

/**
 * One peripheral served by `phantom run`: arm faults on it, act on its connection, and wait for what it
 * observed.
 */
public class PhantomDevice internal constructor(private val phantom: Phantom, public val id: String) {

    /** Arms [fault] and returns its id for [disarm]. */
    public fun arm(fault: Fault): Int =
        request("arm") { put("fault", fault.toJson()) }.getValue("faultId").jsonPrimitive.int

    /** Disarms the fault [faultId], or every fault armed at runtime; the profile's own faults stay. */
    public fun disarm(faultId: Int? = null): List<Int> =
        request("disarm") { faultId?.let { put("faultId", JsonPrimitive(it)) } }
            .getValue("disarmed").jsonArray.map { it.jsonPrimitive.int }

    /** Disarms runtime faults and restores this peripheral's values and radio. */
    public fun reset() {
        request("reset")
    }

    /** Ends the current connection cleanly with [reason]. */
    public fun disconnect(reason: Int = DisconnectReason.REMOTE_USER_TERMINATED) {
        request("disconnect") { put("reason", JsonPrimitive(reason)) }
    }

    /** Silences the radio for [duration], which the central sees as a link loss. Needs `android-netsim`. */
    public fun linkLoss(duration: Duration) {
        request("linkLoss") { put("durationMs", JsonPrimitive(duration.inWholeMilliseconds)) }
    }

    /** Notifies (or indicates) [value] on [characteristic] to the subscribed central now. */
    public fun notify(characteristic: String, value: ByteArray) {
        request("notify") { characteristicValue(characteristic, value) }
    }

    /** Sets what a read of [characteristic] returns until a behaviour or a write changes it. */
    public fun setValue(characteristic: String, value: ByteArray) {
        request("setValue") { characteristicValue(characteristic, value) }
    }

    /** Starts an MTU exchange from the peripheral's side and returns the MTU agreed. */
    public fun requestMtu(mtu: Int): Int =
        request("requestMtu") { put("mtu", JsonPrimitive(mtu)) }.getValue("mtu").jsonPrimitive.int

    /** Asks the central for new connection parameters. [interval] steps in 1.25 ms. */
    public fun requestConnectionParameters(interval: Duration, latency: Int, timeout: Duration) {
        request("requestConnectionParameters") {
            put("intervalMs", JsonPrimitive(interval.inWholeMicroseconds / 1000.0))
            put("latency", JsonPrimitive(latency))
            put("timeoutMs", JsonPrimitive(timeout.inWholeMilliseconds))
        }
    }

    /** This peripheral's events after [since], waiting up to [wait] for the first one. */
    public fun events(since: Long = 0, wait: Duration = Duration.ZERO): EventPage = phantom.readEvents(id, since, wait)

    /**
     * Waits for the first event of [type] after [since] that satisfies [predicate].
     *
     * @throws AssertionError if none arrives within [timeout], listing what did, so a test reads as a failure.
     */
    public fun awaitEvent(
        type: String,
        since: Long,
        timeout: Duration = 5.seconds,
        predicate: (Event) -> Boolean = { true },
    ): Event {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        val seen = mutableListOf<Event>()
        var cursor = since
        while (true) {
            val remaining = -deadline.elapsedNow()
            val page = events(cursor, remaining.coerceIn(Duration.ZERO, 60.seconds))
            page.events.firstOrNull { it.type == type && predicate(it) }?.let { return it }
            seen += page.events
            cursor = page.next
            if (deadline.hasPassedNow()) {
                val recent = seen.takeLast(10).joinToString("\n  ") { "${it.type} ${it.fields}" }
                throw AssertionError("no matching $type event on $id within $timeout; saw:\n  $recent")
            }
        }
    }

    /** Waits for a write to [characteristic] after [since] and returns the bytes written. */
    public fun awaitWrite(characteristic: String, since: Long, timeout: Duration = 5.seconds): ByteArray =
        awaitEvent("write", since, timeout) { it.characteristic == characteristic }.value!!

    /** Waits for a central to connect after [since]. */
    public fun awaitConnected(since: Long, timeout: Duration = 10.seconds): Event = awaitEvent("connected", since, timeout)

    /** Waits for the link to end after [since]; the event's [Event.reason] says how. */
    public fun awaitDisconnected(since: Long, timeout: Duration = 10.seconds): Event =
        awaitEvent("disconnected", since, timeout)

    private fun request(op: String, fields: MutableMap<String, JsonElement>.() -> Unit = {}): JsonObject =
        phantom.request(op) {
            put("device", JsonPrimitive(id))
            fields()
        }

    private fun MutableMap<String, JsonElement>.characteristicValue(characteristic: String, value: ByteArray) {
        put("characteristic", JsonPrimitive(characteristic))
        put("hex", JsonPrimitive(value.toHex()))
    }
}

private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

