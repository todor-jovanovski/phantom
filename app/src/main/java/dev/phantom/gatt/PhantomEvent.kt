package dev.phantom.gatt

import java.util.UUID

sealed interface PhantomEvent {

    // elapsedRealtime, not wall clock: a capture has to survive the clock moving under it.
    val atMillis: Long

    fun render(): String

    data class ServerOpened(override val atMillis: Long) : PhantomEvent {
        override fun render() = "GATT server opened"
    }

    data class ServiceRegistered(
        override val atMillis: Long,
        val uuid: UUID,
        val index: Int,
        val total: Int,
    ) : PhantomEvent {
        override fun render() = "service ${index + 1}/$total registered  $uuid"
    }

    data class ServiceRegistrationFailed(
        override val atMillis: Long,
        val uuid: UUID,
        val status: Int,
    ) : PhantomEvent {
        override fun render() = "service registration FAILED status=$status  $uuid"
    }

    data class AdvertisingStarted(
        override val atMillis: Long,
        val advertisedName: String?,
        val serviceUuid: UUID?,
    ) : PhantomEvent {
        override fun render() =
            "advertising as ${advertisedName ?: "(no name)"}  ${serviceUuid ?: "(no service UUID)"}"
    }

    data class AdvertisingFailed(
        override val atMillis: Long,
        val errorCode: Int,
        val explanation: String,
    ) : PhantomEvent {
        override fun render() = "advertising FAILED ($errorCode) $explanation"
    }

    data class CentralConnected(
        override val atMillis: Long,
        val address: String,
    ) : PhantomEvent {
        override fun render() = "central connected  $address"
    }

    data class CentralDisconnected(
        override val atMillis: Long,
        val address: String,
        val status: Int,
    ) : PhantomEvent {
        override fun render() = "central disconnected  $address  status=$status"
    }

    data class MtuChanged(
        override val atMillis: Long,
        val address: String,
        val mtu: Int,
    ) : PhantomEvent {
        override fun render() = "MTU $mtu ($address) — payload ceiling ${mtu - ATT_HEADER_BYTES} bytes"
    }

    data class Subscribed(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
        val indicate: Boolean,
    ) : PhantomEvent {
        override fun render() =
            "subscribed (${if (indicate) "indicate" else "notify"})  $address  $characteristic"
    }

    data class Unsubscribed(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
    ) : PhantomEvent {
        override fun render() = "unsubscribed  $address  $characteristic"
    }

    data class ReadServed(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
        val offset: Int,
        val bytes: Int,
    ) : PhantomEvent {
        override fun render() = "read served  $bytes bytes @$offset  $characteristic"
    }

    data class NotificationSent(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
        val payload: ByteArray,
    ) : PhantomEvent {
        override fun render() = "notify -> ${payload.toHex()} (${payload.size}B)  $address"

        // A data class compares ByteArray by reference, so two identical events would be unequal.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NotificationSent) return false
            return atMillis == other.atMillis &&
                address == other.address &&
                characteristic == other.characteristic &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = atMillis.hashCode()
            result = 31 * result + address.hashCode()
            result = 31 * result + characteristic.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class WriteReceived(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
        val value: ByteArray,
    ) : PhantomEvent {
        override fun render() = "write <- ${value.toHex()} (${value.size}B)  $address  $characteristic"

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is WriteReceived) return false
            return atMillis == other.atMillis &&
                address == other.address &&
                characteristic == other.characteristic &&
                value.contentEquals(other.value)
        }

        override fun hashCode(): Int {
            var result = atMillis.hashCode()
            result = 31 * result + address.hashCode()
            result = 31 * result + characteristic.hashCode()
            result = 31 * result + value.contentHashCode()
            return result
        }
    }

    data class ScheduleSlipped(
        override val atMillis: Long,
        val characteristic: UUID,
        val slipMs: Long,
    ) : PhantomEvent {
        override fun render() = "schedule slipped ${slipMs}ms behind  $characteristic"
    }

    data class AdvertiseIntervalApproximated(
        override val atMillis: Long,
        val requestedMs: Int,
        val nominalMs: Int,
        val mode: String,
    ) : PhantomEvent {
        override fun render() =
            "interval ${requestedMs}ms requested -> $mode, nominally ${nominalMs}ms"
    }

    data class AdvertisingRefused(
        override val atMillis: Long,
        val reason: String,
    ) : PhantomEvent {
        override fun render() = "advertising REFUSED before start\n$reason"
    }

    data class AdapterRenamed(
        override val atMillis: Long,
        val from: String?,
        val to: String,
    ) : PhantomEvent {
        override fun render() = "adapter renamed ${from ?: "(unknown)"} -> $to, restored on stop"
    }

    data class AdapterNameRestored(
        override val atMillis: Long,
        val to: String,
    ) : PhantomEvent {
        override fun render() = "adapter name restored to $to"
    }

    data class NotificationRefused(
        override val atMillis: Long,
        val address: String,
        val characteristic: UUID,
        val reason: String,
    ) : PhantomEvent {
        override fun render() = "notify REFUSED ($reason)  $address"
    }

    data class PayloadClamped(
        override val atMillis: Long,
        val address: String,
        val from: Int,
        val to: Int,
    ) : PhantomEvent {
        override fun render() = "payload clamped $from -> $to bytes (MTU limit)  $address"
    }

    data class Warning(
        override val atMillis: Long,
        val text: String,
    ) : PhantomEvent {
        override fun render() = "WARNING  $text"
    }

    companion object {
        // ATT opcode plus handle, so a notification carries mtu - 3 bytes and never mtu.
        const val ATT_HEADER_BYTES = 3
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
