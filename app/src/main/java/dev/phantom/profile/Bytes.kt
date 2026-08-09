package dev.phantom.profile

import java.util.Locale

// A wrapper rather than a bare ByteArray because a data class holding one compares by reference, and
// profiles are compared in tests and deduplicated by value.
class Bytes(val value: ByteArray) {

    val size: Int get() = value.size

    override fun equals(other: Any?): Boolean =
        this === other || (other is Bytes && value.contentEquals(other.value))

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String =
        value.joinToString("") { "%02x".format(Locale.ROOT, it) }

    companion object {
        val EMPTY = Bytes(ByteArray(0))

        fun ofHex(hex: String): Bytes? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val high = Character.digit(hex[i * 2], 16)
                val low = Character.digit(hex[i * 2 + 1], 16)
                if (high < 0 || low < 0) return null
                out[i] = ((high shl 4) or low).toByte()
            }
            return Bytes(out)
        }
    }
}
