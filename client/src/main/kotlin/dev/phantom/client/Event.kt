package dev.phantom.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.long

/**
 * Something a peripheral observed or did: `connected`, `disconnected`, `read`, `write`, `subscribed`,
 * `notified`, `mtu`, `fault` and others. Type-specific values are in [fields].
 */
public data class Event(
    /** Position in the event log; every event has a distinct, increasing one. */
    val seq: Long,
    /** Milliseconds since the peripheral process started. */
    val atMs: Long,
    val device: String,
    val type: String,
    val fields: JsonObject,
) {
    public val characteristic: String? get() = string("characteristic")

    /** The bytes a `read`, `write` or `notified` event carried. */
    public val value: ByteArray? get() = string("hex")?.let(::bytesOfHex)

    /** The HCI reason of a `disconnected` event. */
    public val reason: Int? get() = (fields["reason"] as? JsonPrimitive)?.intOrNull

    /** The ATT error a `read` or `writeRejected` event answered with. */
    public val error: Int? get() = (fields["error"] as? JsonPrimitive)?.intOrNull

    private fun string(key: String): String? = (fields[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal companion object {
        fun of(json: JsonObject): Event = Event(
            seq = (json.getValue("seq") as JsonPrimitive).long,
            atMs = (json.getValue("atMs") as JsonPrimitive).long,
            device = (json.getValue("device") as JsonPrimitive).content,
            type = (json.getValue("type") as JsonPrimitive).content,
            fields = JsonObject(json - setOf("seq", "atMs", "device", "type")),
        )
    }
}

/** Events read from the log, and where to continue reading from. */
public data class EventPage(
    val events: List<Event>,
    /** Pass as `since` to read only what happened after this page. */
    val next: Long,
    /** Events lost to the log's capacity before they could be read. */
    val dropped: Long,
)

internal fun bytesOfHex(hex: String): ByteArray =
    ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
