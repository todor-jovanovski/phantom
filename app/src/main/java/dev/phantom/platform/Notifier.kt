package dev.phantom.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothStatusCodes
import android.os.Build

// API 33 changed the notifyCharacteristicChanged signature. Only the new form reports back-pressure;
// below it, an over-fast notification is dropped and reported as a bare `false`.
object Notifier {

    sealed interface NotifyOutcome {
        data object Accepted : NotifyOutcome

        data object Busy : NotifyOutcome

        data class Rejected(val reason: String) : NotifyOutcome

        // Pre-33 only: back-pressure here is indistinguishable from a vanished central.
        data object RefusedWithoutReason : NotifyOutcome
    }

    @SuppressLint("MissingPermission") // gated at startup by BlePermissions.allGranted
    @Suppress("DEPRECATION") // the pre-33 form is the only one that exists below 33
    fun notify(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        confirm: Boolean = false,
    ): NotifyOutcome =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (val status = server.notifyCharacteristicChanged(device, characteristic, confirm, value)) {
                BluetoothStatusCodes.SUCCESS -> NotifyOutcome.Accepted
                BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> NotifyOutcome.Busy
                else -> NotifyOutcome.Rejected(statusName(status))
            }
        } else {
            characteristic.value = value
            if (server.notifyCharacteristicChanged(device, characteristic, confirm)) {
                NotifyOutcome.Accepted
            } else {
                NotifyOutcome.RefusedWithoutReason
            }
        }

    private fun statusName(status: Int): String = when (status) {
        BluetoothStatusCodes.ERROR_UNKNOWN -> "ERROR_UNKNOWN"
        BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION ->
            "ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION"
        BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED -> "ERROR_DEVICE_NOT_BONDED"
        BluetoothStatusCodes.ERROR_PROFILE_SERVICE_NOT_BOUND -> "ERROR_PROFILE_SERVICE_NOT_BOUND"
        BluetoothStatusCodes.FEATURE_NOT_CONFIGURED -> "FEATURE_NOT_CONFIGURED"
        else -> "status=$status"
    }
}
