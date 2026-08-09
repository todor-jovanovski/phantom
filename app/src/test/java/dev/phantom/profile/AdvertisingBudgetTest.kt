package dev.phantom.profile

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdvertisingBudgetTest {

    private val custom128 = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val otherCustom128 = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val batteryService = BluetoothUuid.parse("180f")!!
    private val heartRateService = BluetoothUuid.parse("180d")!!

    @Test
    fun `a connectable advertisement pays three bytes for flags`() {
        val budget = measure(AdvertisingPayload())

        assertEquals(3, budget.advertisement.usedBytes)
        assertEquals(28, budget.advertisement.remainingBytes)
    }

    @Test
    fun `a non-connectable advertisement carries no flags`() {
        val budget = measure(AdvertisingPayload(), connectable = false)

        assertEquals(0, budget.advertisement.usedBytes)
    }

    @Test
    fun `a 128-bit service UUID costs eighteen bytes`() {
        val budget = measure(AdvertisingPayload(serviceUuids = listOf(custom128)), connectable = false)

        assertEquals(18, budget.advertisement.usedBytes)
    }

    @Test
    fun `flags plus one 128-bit UUID is twenty-one of the thirty-one bytes`() {
        val budget = measure(AdvertisingPayload(serviceUuids = listOf(custom128)))

        assertEquals(21, budget.advertisement.usedBytes)
        assertEquals(10, budget.advertisement.remainingBytes)
        assertTrue(budget.fits)
    }

    @Test
    fun `two 128-bit UUIDs share one structure and overflow the budget`() {
        val budget = measure(AdvertisingPayload(serviceUuids = listOf(custom128, otherCustom128)))

        assertEquals(37, budget.advertisement.usedBytes)
        assertFalse(budget.fits)
    }

    @Test
    fun `a 16-bit service UUID costs four bytes`() {
        val budget = measure(AdvertisingPayload(serviceUuids = listOf(batteryService)), connectable = false)

        assertEquals(4, budget.advertisement.usedBytes)
    }

    // The whole reason BluetoothUuid exists: an adopted UUID written out in full still travels as two bytes,
    // and a calculator that misses this rejects a profile the stack would have accepted.
    @Test
    fun `an adopted UUID written in full form compresses to two payload bytes`() {
        val written = BluetoothUuid.parse("0000180f-0000-1000-8000-00805f9b34fb")!!
        val shorthand = BluetoothUuid.parse("180f")!!

        assertEquals(shorthand, written)
        assertEquals(4, measure(AdvertisingPayload(serviceUuids = listOf(written)), connectable = false).advertisement.usedBytes)
    }

    @Test
    fun `UUIDs of different sizes are grouped into one structure each`() {
        val payload = AdvertisingPayload(serviceUuids = listOf(batteryService, custom128, heartRateService))
        val budget = measure(payload, connectable = false)

        val sizes = budget.advertisement.structures.map { it.payloadBytes }
        assertEquals(listOf(4, 16), sizes)
        assertEquals(24, budget.advertisement.usedBytes)
    }

    @Test
    fun `including tx power costs three bytes`() {
        val budget = measure(AdvertisingPayload(includeTxPower = true), connectable = false)

        assertEquals(3, budget.advertisement.usedBytes)
    }

    @Test
    fun `manufacturer data costs two header bytes plus the company id plus the payload`() {
        val payload = AdvertisingPayload(manufacturerData = ManufacturerData(0xffff, Bytes.ofHex("0102ff")!!))
        val budget = measure(payload, connectable = false)

        assertEquals(7, budget.advertisement.usedBytes)
    }

    @Test
    fun `the device name costs two bytes plus its utf-8 length`() {
        val budget = measure(AdvertisingPayload(includeName = true), deviceName = "Pixel", connectable = false)

        assertEquals(7, budget.advertisement.usedBytes)
    }

    // Android's own pre-flight check counts chars rather than bytes, so it would pass this and let the
    // controller reject it later.
    @Test
    fun `a non-ascii device name is measured in bytes not characters`() {
        val budget = measure(AdvertisingPayload(includeName = true), deviceName = "Bjørn", connectable = false)

        assertEquals(8, budget.advertisement.usedBytes)
    }

    // The same profile is not portable between phones, because the name is the phone's, not the profile's.
    @Test
    fun `a long device name pushes an otherwise fitting profile over budget`() {
        val payload = AdvertisingPayload(serviceUuids = listOf(custom128), includeName = true)

        assertTrue(measure(payload, deviceName = "Pixel").fits)
        assertFalse(measure(payload, deviceName = "Galaxy S21 Ultra 5G").fits)
    }

    @Test
    fun `the scan response is measured against its own budget and never carries flags`() {
        val budget = AdvertisingBudget.measure(
            spec = spec(AdvertisingPayload(serviceUuids = listOf(custom128)), scanResponse = AdvertisingPayload(includeName = true)),
            deviceName = "Pixel",
        )

        assertEquals(21, budget.advertisement.usedBytes)
        assertEquals(7, budget.scanResponse!!.usedBytes)
        assertTrue(budget.fits)
    }

    @Test
    fun `an over-budget scan response fails the whole profile`() {
        val budget = AdvertisingBudget.measure(
            spec = spec(AdvertisingPayload(), scanResponse = AdvertisingPayload(serviceUuids = listOf(custom128, otherCustom128))),
            deviceName = "Pixel",
        )

        assertTrue(budget.advertisement.fits)
        assertFalse(budget.fits)
        assertEquals("advertise.scanResponse", budget.errors().single().pointer)
    }

    @Test
    fun `the limit is a parameter so selftest can supply a measured ceiling`() {
        val payload = AdvertisingPayload(serviceUuids = listOf(custom128))

        assertTrue(measure(payload).fits)
        assertFalse(AdvertisingBudget.measure(spec(payload), "Pixel", limitBytes = 20).fits)
    }

    @Test
    fun `the rejection names the device and breaks the cost down field by field`() {
        val payload = AdvertisingPayload(serviceUuids = listOf(custom128), includeName = true)
        val error = measure(payload, deviceName = "Galaxy S21 Ultra 5G").errors().single()

        assertEquals("advertise", error.pointer)
        assertTrue(error.message.contains("Galaxy S21 Ultra 5G"), error.message)
        assertTrue(error.message.contains("over the 31-byte budget by 11"), error.message)
        assertTrue(error.message.contains("flags: 3 bytes"), error.message)
        assertTrue(error.message.contains("serviceUuids (1 x 128-bit): 18 bytes"), error.message)
        assertTrue(error.message.contains("includeName: 21 bytes"), error.message)
        assertTrue(error.message.contains("total: 42 of 31"), error.message)
    }

    @Test
    fun `a profile that fits reports no errors`() {
        assertEquals(emptyList(), measure(AdvertisingPayload(serviceUuids = listOf(custom128))).errors())
    }

    private fun measure(
        payload: AdvertisingPayload,
        deviceName: String = "Pixel",
        connectable: Boolean = true,
    ) = AdvertisingBudget.measure(spec(payload, connectable = connectable), deviceName)

    private fun spec(
        payload: AdvertisingPayload,
        scanResponse: AdvertisingPayload? = null,
        connectable: Boolean = true,
    ) = AdvertisingSpec(
        payload = payload,
        scanResponse = scanResponse,
        localName = null,
        intervalMs = 100,
        connectable = connectable,
    )
}
