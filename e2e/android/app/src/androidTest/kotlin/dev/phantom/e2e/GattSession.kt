package dev.phantom.e2e

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

val SERVICE: UUID = UUID.fromString("7e1a0001-5f3b-4c2a-9d6e-0b1c2d3e4f50")
val VALUE: UUID = UUID.fromString("7e1a0002-5f3b-4c2a-9d6e-0b1c2d3e4f50")
val RX: UUID = UUID.fromString("7e1a0003-5f3b-4c2a-9d6e-0b1c2d3e4f50")
val TX: UUID = UUID.fromString("7e1a0004-5f3b-4c2a-9d6e-0b1c2d3e4f50")
val NUS: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
val NUS_TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** What the app under test was told by Android, in the order Android said it. */
sealed interface GattEvent {
    val atMs: Long

    data class ConnectionState(val status: Int, val newState: Int, override val atMs: Long) : GattEvent
    data class ServicesDiscovered(val status: Int, override val atMs: Long) : GattEvent
    data class Read(val status: Int, val value: ByteArray, override val atMs: Long) : GattEvent
    data class Write(val status: Int, override val atMs: Long) : GattEvent
    data class DescriptorWrite(val status: Int, override val atMs: Long) : GattEvent
    data class Notification(val characteristic: UUID, val value: ByteArray, override val atMs: Long) : GattEvent
    data class MtuChanged(val mtu: Int, val status: Int, override val atMs: Long) : GattEvent
    data class ConnectionUpdated(val interval: Int, val latency: Int, val timeout: Int, val status: Int, override val atMs: Long) :
        GattEvent
}

fun now(): Long = System.nanoTime() / 1_000_000

/** A connection made the way an app makes one, recording every callback per type. */
@SuppressLint("MissingPermission")
class GattSession(context: Context, device: BluetoothDevice) : AutoCloseable {
    private val queues = ConcurrentHashMap<KClass<out GattEvent>, LinkedBlockingQueue<GattEvent>>()
    private val gatt: BluetoothGatt

    private fun record(event: GattEvent) {
        queues.getOrPut(event::class) { LinkedBlockingQueue() }.put(event)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
            record(GattEvent.ConnectionState(status, newState, now()))

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = record(GattEvent.ServicesDiscovered(status, now()))

        override fun onCharacteristicRead(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            record(GattEvent.Read(status, value, now()))

        override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            record(GattEvent.Write(status, now()))

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            record(GattEvent.DescriptorWrite(status, now()))

        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            record(GattEvent.Notification(c.uuid, value, now()))

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = record(GattEvent.MtuChanged(mtu, status, now()))

        // Public only from API 37.2, but the framework has always dispatched to it virtually.
        @Suppress("unused")
        fun onConnectionUpdated(gatt: BluetoothGatt, interval: Int, latency: Int, timeout: Int, status: Int) =
            record(GattEvent.ConnectionUpdated(interval, latency, timeout, status, now()))
    }

    init {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun <T : GattEvent> await(type: KClass<T>, timeoutMs: Long): T {
        val event = queues.getOrPut(type) { LinkedBlockingQueue() }.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: throw AssertionError("no ${type.simpleName} within $timeoutMs ms")
        @Suppress("UNCHECKED_CAST")
        return event as T
    }

    fun <T : GattEvent> drain(type: KClass<T>): List<T> {
        val drained = mutableListOf<GattEvent>()
        queues[type]?.drainTo(drained)
        @Suppress("UNCHECKED_CAST")
        return drained as List<T>
    }

    fun awaitConnected(): GattEvent.ConnectionState {
        val state = await(GattEvent.ConnectionState::class, 10_000)
        check(state.newState == BluetoothProfile.STATE_CONNECTED) { "not connected: $state" }
        return state
    }

    fun discover(service: UUID) {
        check(gatt.discoverServices())
        val discovered = await(GattEvent.ServicesDiscovered::class, 10_000)
        check(discovered.status == BluetoothGatt.GATT_SUCCESS && gatt.getService(service) != null) {
            "discovery failed: $discovered"
        }
    }

    fun characteristic(service: UUID, uuid: UUID): BluetoothGattCharacteristic = gatt.getService(service).getCharacteristic(uuid)

    fun read(c: BluetoothGattCharacteristic): Boolean = gatt.readCharacteristic(c)

    fun write(c: BluetoothGattCharacteristic, bytes: ByteArray): Int =
        gatt.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)

    fun requestMtu(mtu: Int): Boolean = gatt.requestMtu(mtu)

    fun subscribe(c: BluetoothGattCharacteristic) {
        check(gatt.setCharacteristicNotification(c, true))
        val status = gatt.writeDescriptor(c.getDescriptor(CCCD), BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        check(status == BluetoothGatt.GATT_SUCCESS) { "writeDescriptor returned $status" }
        val written = await(GattEvent.DescriptorWrite::class, 5_000)
        check(written.status == BluetoothGatt.GATT_SUCCESS) { "CCCD write failed: $written" }
    }

    override fun close() {
        gatt.disconnect()
        queues[GattEvent.ConnectionState::class]?.poll(5_000, TimeUnit.MILLISECONDS)
        gatt.close()
    }
}

/** Scans once for every address wanted, because Android silently refuses a sixth scan start within 30 s. */
@SuppressLint("MissingPermission")
fun scanFor(context: Context, addresses: Set<String>, timeoutMs: Long = 20_000): Map<String, ScanResult> {
    val scanner = context.getSystemService(BluetoothManager::class.java).adapter.bluetoothLeScanner
    val found = ConcurrentHashMap<String, ScanResult>()
    val failure = LinkedBlockingQueue<Int>()
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device.address.uppercase()
            if (address in addresses) found.putIfAbsent(address, result)
        }

        override fun onScanFailed(errorCode: Int) {
            failure.put(errorCode)
        }
    }
    scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
    try {
        val deadline = now() + timeoutMs
        while (found.keys != addresses && now() < deadline) {
            failure.poll(100, TimeUnit.MILLISECONDS)?.let { throw AssertionError("scan failed with error $it") }
        }
    } finally {
        scanner.stopScan(callback)
    }
    check(found.keys == addresses) { "found ${found.keys} of $addresses" }
    return found
}
