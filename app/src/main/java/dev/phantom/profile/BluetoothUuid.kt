package dev.phantom.profile

import java.util.UUID

// Adopted UUIDs are written out in full in a profile but travel as 2 or 4 bytes, because the stack
// compresses anything derived from the base UUID before it reaches the air. Without this the advertising
// budget over-reports by 14 bytes per adopted UUID and rejects profiles that would have advertised fine.
object BluetoothUuid {

    private val BASE = UUID.fromString("00000000-0000-1000-8000-00805f9b34fb")

    private val FULL_FORM = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    private val SHORT_FORM = Regex("[0-9a-fA-F]{4}([0-9a-fA-F]{4})?")

    fun parse(text: String): UUID? = when {
        FULL_FORM.matches(text) -> UUID.fromString(text)
        SHORT_FORM.matches(text) -> expand(text.toLong(16))
        else -> null
    }

    fun encodedSize(uuid: UUID): Int = when {
        !isAdopted(uuid) -> 16
        shortForm(uuid) <= 0xffffL -> 2
        else -> 4
    }

    private fun expand(shortForm: Long): UUID =
        UUID((shortForm shl 32) or BASE.mostSignificantBits, BASE.leastSignificantBits)

    private fun isAdopted(uuid: UUID): Boolean =
        uuid.leastSignificantBits == BASE.leastSignificantBits &&
            (uuid.mostSignificantBits and 0xffffffffL) == BASE.mostSignificantBits

    private fun shortForm(uuid: UUID): Long = uuid.mostSignificantBits ushr 32
}
