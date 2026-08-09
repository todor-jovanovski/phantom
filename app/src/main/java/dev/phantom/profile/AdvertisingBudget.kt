package dev.phantom.profile

import java.util.UUID

// One AD structure as it goes on the air: a length byte, a type byte, then the payload.
// `field` is the profile key it came from, so a breakdown can point at the line to edit.
data class AdStructure(val type: Int, val field: String, val payloadBytes: Int) {
    val totalBytes: Int get() = payloadBytes + HEADER_BYTES

    companion object {
        const val HEADER_BYTES = 2
    }
}

data class PacketBudget(
    val pointer: String,
    val structures: List<AdStructure>,
    val limitBytes: Int,
) {
    val usedBytes: Int get() = structures.sumOf { it.totalBytes }
    val remainingBytes: Int get() = limitBytes - usedBytes
    val fits: Boolean get() = remainingBytes >= 0
}

// The advertisement and the scan response each get their own budget, and neither is knowable from the
// profile alone: `includeName` costs whatever this phone happens to be called. The same profile fits on a
// "Pixel" and overflows on a "Galaxy S21 Ultra 5G", so the device name is an input and appears in the
// rejection.
data class AdvertisingBudget(
    val deviceName: String,
    val advertisement: PacketBudget,
    val scanResponse: PacketBudget?,
) {
    val fits: Boolean get() = advertisement.fits && scanResponse?.fits != false

    fun errors(): List<ProfileIssue> =
        listOfNotNull(advertisement, scanResponse)
            .filterNot { it.fits }
            .map { packet ->
                val breakdown = packet.structures.joinToString("\n") { structure ->
                    "  ${structure.field}: ${structure.totalBytes} bytes " +
                        "(${AdStructure.HEADER_BYTES} header + ${structure.payloadBytes})"
                }
                ProfileIssue(
                    packet.pointer,
                    "over the ${packet.limitBytes}-byte budget by ${-packet.remainingBytes} " +
                        "on a device named \"$deviceName\"\n$breakdown\n" +
                        "  total: ${packet.usedBytes} of ${packet.limitBytes}",
                )
            }

    companion object {
        // Legacy advertising. `selftest` measures the real ceiling per COMPATIBILITY.md, because the
        // nominal figure is not always the one the stack enforces.
        const val LEGACY_LIMIT_BYTES = 31

        private const val AD_FLAGS = 0x01
        private const val AD_COMPLETE_16_BIT_UUIDS = 0x03
        private const val AD_COMPLETE_32_BIT_UUIDS = 0x05
        private const val AD_COMPLETE_128_BIT_UUIDS = 0x07
        private const val AD_COMPLETE_LOCAL_NAME = 0x09
        private const val AD_TX_POWER_LEVEL = 0x0a
        private const val AD_MANUFACTURER_DATA = 0xff

        private const val COMPANY_ID_BYTES = 2

        fun measure(
            spec: AdvertisingSpec,
            deviceName: String,
            limitBytes: Int = LEGACY_LIMIT_BYTES,
        ): AdvertisingBudget = AdvertisingBudget(
            deviceName = deviceName,
            // Flags are emitted only for a connectable advertisement, and never in a scan response.
            advertisement = measurePacket(
                pointer = "advertise",
                payload = spec.payload,
                deviceName = deviceName,
                includeFlags = spec.connectable,
                limitBytes = limitBytes,
            ),
            scanResponse = spec.scanResponse?.let {
                measurePacket(
                    pointer = "advertise.scanResponse",
                    payload = it,
                    deviceName = deviceName,
                    includeFlags = false,
                    limitBytes = limitBytes,
                )
            },
        )

        private fun measurePacket(
            pointer: String,
            payload: AdvertisingPayload,
            deviceName: String,
            includeFlags: Boolean,
            limitBytes: Int,
        ): PacketBudget {
            val structures = buildList {
                if (includeFlags) add(AdStructure(AD_FLAGS, "flags", 1))
                addAll(serviceUuidStructures(payload.serviceUuids))
                if (payload.includeTxPower) add(AdStructure(AD_TX_POWER_LEVEL, "includeTxPower", 1))
                if (payload.includeName) {
                    // The name goes out as UTF-8, though Android's own pre-flight check counts chars.
                    // Counting bytes here means a non-ASCII name is caught before the controller rejects it.
                    add(AdStructure(AD_COMPLETE_LOCAL_NAME, "includeName", deviceName.toByteArray().size))
                }
                payload.manufacturerData?.let {
                    add(AdStructure(AD_MANUFACTURER_DATA, "manufacturerData", COMPANY_ID_BYTES + it.data.size))
                }
            }
            return PacketBudget(pointer, structures, limitBytes)
        }

        private fun serviceUuidStructures(uuids: List<UUID>): List<AdStructure> =
            uuids.groupBy { BluetoothUuid.encodedSize(it) }
                .toSortedMap()
                .map { (encodedSize, group) ->
                    AdStructure(
                        type = uuidListType(encodedSize),
                        field = "serviceUuids (${group.size} x ${encodedSize * 8}-bit)",
                        payloadBytes = encodedSize * group.size,
                    )
                }

        private fun uuidListType(encodedSize: Int): Int = when (encodedSize) {
            2 -> AD_COMPLETE_16_BIT_UUIDS
            4 -> AD_COMPLETE_32_BIT_UUIDS
            else -> AD_COMPLETE_128_BIT_UUIDS
        }
    }
}
