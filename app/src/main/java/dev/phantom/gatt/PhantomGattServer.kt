package dev.phantom.gatt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import dev.phantom.platform.Notifier
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// Every on* callback below arrives on a binder thread, so all mutable state is either held in a
// concurrent collection or confined to registrationLock, and everything outbound goes through a flow.
@SuppressLint("MissingPermission") // gated before start() by BlePermissions.allGranted
class PhantomGattServer(private val context: Context) {

    class Write(val characteristic: UUID, val value: ByteArray)

    private class Central(val device: BluetoothDevice) {
        @Volatile
        var mtu: Int = DEFAULT_ATT_MTU

        val subscriptions = ConcurrentHashMap<UUID, Boolean>()

        val payloadCeiling: Int
            get() = mtu - PhantomEvent.ATT_HEADER_BYTES
    }

    private val _events = MutableSharedFlow<PhantomEvent>(
        replay = 256,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<PhantomEvent> = _events.asSharedFlow()

    private val _connectedCount = MutableStateFlow(0)
    val connectedCount: StateFlow<Int> = _connectedCount.asStateFlow()

    private val _subscriberCount = MutableStateFlow(0)
    val subscriberCount: StateFlow<Int> = _subscriberCount.asStateFlow()

    private val _subscribedCharacteristics = MutableStateFlow<Set<UUID>>(emptySet())
    val subscribedCharacteristics: StateFlow<Set<UUID>> = _subscribedCharacteristics.asStateFlow()

    // Separate from `events` because that replays: a replayed write would fire an echo for something that
    // happened in a previous run.
    private val _writes = MutableSharedFlow<Write>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val writes: SharedFlow<Write> = _writes.asSharedFlow()

    private var server: BluetoothGattServer? = null

    private val centrals = ConcurrentHashMap<String, Central>()

    private val characteristics = ConcurrentHashMap<UUID, BluetoothGattCharacteristic>()

    // From API 33 notifyCharacteristicChanged no longer writes back to characteristic.value, so a read
    // served from there returns the initial bytes forever on a new phone and correct ones on an old one.
    private val currentValues = ConcurrentHashMap<UUID, ByteArray>()

    // addService is asynchronous and does not queue: a second call before onServiceAdded is dropped
    // silently, with no exception and no error status. This queue serialises registration.
    private val registrationLock = Any()
    private val pendingServices = ArrayDeque<BluetoothGattService>()
    private var servicesTotal = 0
    private var servicesRegistered = 0

    fun start(spec: PeripheralSpec): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (manager == null) {
            emit(PhantomEvent.Warning(now(), "no BluetoothManager"))
            return false
        }

        val opened = manager.openGattServer(context, callback)
        if (opened == null) {
            emit(PhantomEvent.Warning(now(), "openGattServer returned null"))
            return false
        }

        server = opened
        emit(PhantomEvent.ServerOpened(now()))

        characteristics.clear()
        currentValues.clear()

        val built = spec.services.map { buildService(it) }
        synchronized(registrationLock) {
            pendingServices.clear()
            pendingServices.addAll(built)
            servicesTotal = built.size
            servicesRegistered = 0
        }
        registerNextService()
        return true
    }

    private fun buildService(spec: ServiceSpec): BluetoothGattService {
        val type = if (spec.primary) {
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        } else {
            BluetoothGattService.SERVICE_TYPE_SECONDARY
        }
        val service = BluetoothGattService(spec.uuid, type)

        for (charSpec in spec.characteristics) {
            val characteristic = BluetoothGattCharacteristic(
                charSpec.uuid,
                charSpec.properties,
                charSpec.permissions,
            )

            // Android does not create the CCCD for you, and without it a subscription is accepted
            // and then silently delivers nothing.
            if (charSpec.supportsSubscription) {
                characteristic.addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    )
                )
            }

            service.addCharacteristic(characteristic)

            if (characteristics.putIfAbsent(charSpec.uuid, characteristic) != null) {
                emit(
                    PhantomEvent.Warning(
                        now(),
                        "duplicate characteristic UUID ${charSpec.uuid} — notifications will address the first",
                    )
                )
            }
            currentValues[charSpec.uuid] = charSpec.initialValue
        }
        return service
    }

    private fun registerNextService() {
        val next = synchronized(registrationLock) { pendingServices.firstOrNull() } ?: return
        val accepted = server?.addService(next) ?: false
        if (!accepted) {
            synchronized(registrationLock) { pendingServices.removeFirstOrNull() }
            emit(PhantomEvent.ServiceRegistrationFailed(now(), next.uuid, status = -1))
            registerNextService()
        }
    }

    fun stop() {
        val current = server ?: return
        centrals.values.forEach { current.cancelConnection(it.device) }
        centrals.clear()
        characteristics.clear()
        currentValues.clear()
        synchronized(registrationLock) {
            pendingServices.clear()
            servicesTotal = 0
            servicesRegistered = 0
        }
        current.clearServices()
        current.close()
        server = null
        _connectedCount.value = 0
        _subscriberCount.value = 0
        _subscribedCharacteristics.value = emptySet()
    }

    fun notifySubscribers(characteristicUuid: UUID, value: ByteArray) {
        val current = server ?: return
        val characteristic = characteristics[characteristicUuid] ?: return

        // Outside the loop so a read still returns the last published value with nobody subscribed.
        currentValues[characteristicUuid] = value

        for (central in centrals.values) {
            val indicate = central.subscriptions[characteristicUuid] ?: continue

            // The stack truncates anything longer rather than rejecting it, so the loss has to be
            // made visible here.
            val payload = if (value.size > central.payloadCeiling) {
                emit(
                    PhantomEvent.PayloadClamped(
                        now(),
                        central.device.address,
                        from = value.size,
                        to = central.payloadCeiling,
                    )
                )
                value.copyOf(central.payloadCeiling)
            } else {
                value
            }

            val refusal = when (val outcome =
                Notifier.notify(current, central.device, characteristic, payload, indicate)) {
                Notifier.NotifyOutcome.Accepted -> null
                Notifier.NotifyOutcome.Busy -> "stack busy — previous notification not yet drained"
                Notifier.NotifyOutcome.RefusedWithoutReason ->
                    "legacy API returned false (no reason available below API 33)"
                is Notifier.NotifyOutcome.Rejected -> outcome.reason
            }

            val address = central.device.address
            emit(
                if (refusal == null) {
                    PhantomEvent.NotificationSent(now(), address, characteristicUuid, payload)
                } else {
                    PhantomEvent.NotificationRefused(now(), address, characteristicUuid, refusal)
                }
            )
        }
    }

    private val callback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            val registered: Int
            val total: Int
            synchronized(registrationLock) {
                pendingServices.removeFirstOrNull()
                if (status == BluetoothGatt.GATT_SUCCESS) servicesRegistered++
                registered = servicesRegistered
                total = servicesTotal
            }

            if (status == BluetoothGatt.GATT_SUCCESS) {
                emit(PhantomEvent.ServiceRegistered(now(), service.uuid, registered - 1, total))
            } else {
                emit(PhantomEvent.ServiceRegistrationFailed(now(), service.uuid, status))
            }

            registerNextService()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    centrals[device.address] = Central(device)
                    emit(PhantomEvent.CentralConnected(now(), device.address))
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    centrals.remove(device.address)
                    emit(PhantomEvent.CentralDisconnected(now(), device.address, status))
                }
            }
            publishState()
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            centrals[device.address]?.let {
                it.mtu = mtu
                emit(PhantomEvent.MtuChanged(now(), device.address, mtu))
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val full = currentValues[characteristic.uuid] ?: ByteArray(0)

            if (offset > full.size) {
                server?.sendResponse(
                    device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null,
                )
                return
            }

            val slice = full.copyOfRange(offset, full.size)
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            emit(
                PhantomEvent.ReadServed(now(), device.address, characteristic.uuid, offset, slice.size)
            )
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            // Long writes arrive as fragments to assemble in onExecuteWrite. Refusing explicitly is worse
            // than supporting them and better than the silent timeout of having no override at all.
            if (preparedWrite) {
                respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, responseNeeded)
                emit(
                    PhantomEvent.Warning(
                        now(),
                        "prepared write refused on ${characteristic.uuid} — long writes are not supported",
                    )
                )
                return
            }

            if (offset != 0) {
                respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, responseNeeded)
                return
            }

            currentValues[characteristic.uuid] = value
            emit(PhantomEvent.WriteReceived(now(), device.address, characteristic.uuid, value))
            _writes.tryEmit(Write(characteristic.uuid, value))

            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            if (descriptor.uuid != CCCD_UUID) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }

            // The descriptor object is shared by every connected central, so a per-link answer cannot
            // come from it.
            val charUuid = descriptor.characteristic.uuid
            val indicate = centrals[device.address]?.subscriptions?.get(charUuid)
            val value = when (indicate) {
                null -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                true -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                false -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (descriptor.uuid != CCCD_UUID) {
                if (responseNeeded) {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }

            val charUuid = descriptor.characteristic.uuid
            val central = centrals[device.address]

            when {
                value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) -> {
                    central?.subscriptions?.put(charUuid, false)
                    emit(PhantomEvent.Subscribed(now(), device.address, charUuid, indicate = false))
                }

                value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) -> {
                    central?.subscriptions?.put(charUuid, true)
                    emit(PhantomEvent.Subscribed(now(), device.address, charUuid, indicate = true))
                }

                value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) -> {
                    central?.subscriptions?.remove(charUuid)
                    emit(PhantomEvent.Unsubscribed(now(), device.address, charUuid))
                }

                else -> emit(
                    PhantomEvent.Warning(now(), "unrecognised CCCD value ${value.toHex()} from ${device.address}")
                )
            }

            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            publishState()
        }
    }

    private fun respond(
        device: BluetoothDevice,
        requestId: Int,
        status: Int,
        offset: Int,
        responseNeeded: Boolean,
    ) {
        if (responseNeeded) server?.sendResponse(device, requestId, status, offset, null)
    }

    private fun publishState() {
        _connectedCount.value = centrals.size
        _subscriberCount.value = centrals.values.count { it.subscriptions.isNotEmpty() }
        _subscribedCharacteristics.value = centrals.values.flatMapTo(mutableSetOf()) { it.subscriptions.keys }
    }

    private fun emit(event: PhantomEvent) {
        _events.tryEmit(event)
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val DEFAULT_ATT_MTU = 23
    }
}
