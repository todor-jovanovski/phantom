package dev.phantom.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

/** Which ATT request a request fault applies to. */
public enum class Operation(internal val token: String) { READ("read"), WRITE("write") }

/** Disconnect reasons a peripheral may send; any other is refused by the controller. */
public object DisconnectReason {
    public const val AUTHENTICATION_FAILURE: Int = 0x05
    public const val REMOTE_USER_TERMINATED: Int = 0x13
    public const val LOW_RESOURCES: Int = 0x14
    public const val POWER_OFF: Int = 0x15
    public const val UNSUPPORTED_REMOTE_FEATURE: Int = 0x1A
    public const val UNACCEPTABLE_CONNECTION_PARAMETERS: Int = 0x3B
}

/**
 * A rule that makes a peripheral misbehave, armed with [PhantomDevice.arm] and the same as a profile's
 * `faults` entry. It stays armed until disarmed and applies to every connection, counting its triggers
 * afresh on each one. A `characteristic` of `null` matches every characteristic.
 */
public sealed interface Fault {
    /** The fault as the JSON object the control surface and profiles use. */
    public fun toJson(): JsonObject

    /** Answers every [every]th matching request with ATT error [status], such as `0x0E` or `0x80`. */
    public data class ErrorResponse(
        val on: Operation,
        val status: Int,
        val characteristic: String? = null,
        val every: Int = 1,
    ) : Fault {
        override fun toJson(): JsonObject = fault("errorResponse") {
            put("on", on.token)
            put("status", status)
            put("characteristic", characteristic)
            put("every", every)
        }
    }

    /** Answers every [every]th matching request after [delay], like a peripheral under load. */
    public data class SlowResponse(
        val on: Operation,
        val delay: Duration,
        val characteristic: String? = null,
        val every: Int = 1,
    ) : Fault {
        override fun toJson(): JsonObject = fault("slowResponse") {
            put("on", on.token)
            put("delayMs", delay.inWholeMilliseconds)
            put("characteristic", characteristic)
            put("every", every)
        }
    }

    /** Never answers every [every]th matching request; Android gives up after its 30 s ATT timeout. */
    public data class NoResponse(
        val on: Operation,
        val characteristic: String? = null,
        val every: Int = 1,
    ) : Fault {
        override fun toJson(): JsonObject = fault("noResponse") {
            put("on", on.token)
            put("characteristic", characteristic)
            put("every", every)
        }
    }

    /** Drops the link after receiving the [count]th write and before answering it. */
    public data class DisconnectAfterWrite(
        val count: Int,
        val characteristic: String? = null,
        val reason: Int = DisconnectReason.REMOTE_USER_TERMINATED,
    ) : Fault {
        override fun toJson(): JsonObject = fault("disconnectAfterWrite") {
            put("count", count)
            put("characteristic", characteristic)
            put("reason", reason)
        }
    }

    /** Ends every connection [after] it starts, with [reason]. */
    public data class Disconnect(
        val after: Duration,
        val reason: Int = DisconnectReason.REMOTE_USER_TERMINATED,
    ) : Fault {
        override fun toJson(): JsonObject = fault("disconnect") {
            put("afterMs", after.inWholeMilliseconds)
            put("reason", reason)
        }
    }

    /**
     * Silences the radio [after] each connection starts, for [duration], so the central sees a supervision
     * timeout. Needs the `android-netsim` transport.
     */
    public data class LinkLoss(val after: Duration, val duration: Duration) : Fault {
        override fun toJson(): JsonObject = fault("linkLoss") {
            put("afterMs", after.inWholeMilliseconds)
            put("durationMs", duration.inWholeMilliseconds)
        }
    }

    /** Accepts each connection and ends it at once with [reason]. */
    public data class RefuseConnection(val reason: Int = DisconnectReason.REMOTE_USER_TERMINATED) : Fault {
        override fun toJson(): JsonObject = fault("refuseConnection") { put("reason", reason) }
    }

    /**
     * Stops notifying [characteristic] [after] a subscription starts or after [afterCount] notifications,
     * or at once when neither is given, without disconnecting.
     */
    public data class StopNotifying(
        val characteristic: String,
        val after: Duration? = null,
        val afterCount: Int? = null,
    ) : Fault {
        override fun toJson(): JsonObject = fault("stopNotifying") {
            put("characteristic", characteristic)
            put("afterMs", after?.inWholeMilliseconds)
            put("afterCount", afterCount)
        }
    }

    /** Loses every [every]th notification of [characteristic]. */
    public data class DropNotifications(val characteristic: String, val every: Int) : Fault {
        override fun toJson(): JsonObject = fault("dropNotifications") {
            put("characteristic", characteristic)
            put("every", every)
        }
    }

    /** Sends every [every]th notification of [characteristic] twice. */
    public data class DuplicateNotifications(val characteristic: String, val every: Int = 1) : Fault {
        override fun toJson(): JsonObject = fault("duplicateNotifications") {
            put("characteristic", characteristic)
            put("every", every)
        }
    }

    /** Cuts every [every]th notification of [characteristic] to its first [toBytes] bytes. */
    public data class TruncateNotifications(val characteristic: String, val toBytes: Int, val every: Int = 1) : Fault {
        override fun toJson(): JsonObject = fault("truncateNotifications") {
            put("characteristic", characteristic)
            put("toBytes", toBytes)
            put("every", every)
        }
    }

    /** Replaces every [every]th notification of [characteristic] with seeded random bytes of the same length. */
    public data class GarbageNotifications(val characteristic: String, val every: Int = 1, val seed: Long = 0) : Fault {
        override fun toJson(): JsonObject = fault("garbageNotifications") {
            put("characteristic", characteristic)
            put("every", every)
            put("seed", seed)
        }
    }

    /** Starts the MTU exchange itself, [delay] after each connection, so the central's own request comes too late. */
    public data class RequestMtu(val mtu: Int, val delay: Duration = Duration.ZERO) : Fault {
        override fun toJson(): JsonObject = fault("requestMtu") {
            put("mtu", mtu)
            put("delayMs", delay.inWholeMilliseconds)
        }
    }

    /** Asks for new connection parameters [delay] after each connection. [interval] steps in 1.25 ms. */
    public data class RequestConnectionParameters(
        val interval: Duration,
        val latency: Int,
        val timeout: Duration,
        val delay: Duration = Duration.ZERO,
    ) : Fault {
        override fun toJson(): JsonObject = fault("requestConnectionParameters") {
            put("intervalMs", interval.inWholeMicroseconds / 1000.0)
            put("latency", latency)
            put("timeoutMs", timeout.inWholeMilliseconds)
            put("delayMs", delay.inWholeMilliseconds)
        }
    }
}

private fun fault(type: String, fields: FaultFields.() -> Unit): JsonObject = buildJsonObject {
    put("type", type)
    FaultFields { key, value -> put(key, value) }.fields()
}

// Leaves out null optionals, so the peripheral applies its own default rather than rejecting a null.
private class FaultFields(private val emit: (String, JsonPrimitive) -> Unit) {
    fun put(key: String, value: String?) = value?.let { emit(key, JsonPrimitive(it)) }
    fun put(key: String, value: Number?) = value?.let { emit(key, JsonPrimitive(it)) }
}
