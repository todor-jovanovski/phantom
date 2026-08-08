package dev.phantom.advertise

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import java.util.UUID

@SuppressLint("MissingPermission") // gated before start() by BlePermissions.allGranted
class PhantomAdvertiser(private val adapter: BluetoothAdapter) {

    sealed interface Result {
        data class Started(val advertisedName: String?) : Result
        data class Failed(val errorCode: Int, val explanation: String) : Result
    }

    private var callback: AdvertiseCallback? = null

    fun start(serviceUuid: UUID, onResult: (Result) -> Unit) {
        val advertiser = adapter.bluetoothLeAdvertiser ?: run {
            onResult(Result.Failed(-1, "No advertiser — this chipset has no peripheral mode."))
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        // Flags (3) plus a 128-bit service UUID (18) leaves 10 of the 31 bytes, which is only enough
        // because the name is not here — it goes in the scan response and its separate 31.
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(serviceUuid))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onResult(Result.Started(adapter.name))
            }

            override fun onStartFailure(errorCode: Int) {
                callback = null
                onResult(Result.Failed(errorCode, explain(errorCode)))
            }
        }

        callback = cb
        advertiser.startAdvertising(settings, advertiseData, scanResponse, cb)
    }

    fun stop() {
        val cb = callback ?: return
        adapter.bluetoothLeAdvertiser?.stopAdvertising(cb)
        callback = null
    }

    private fun explain(errorCode: Int): String = when (errorCode) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE ->
            "Advertising data exceeds 31 bytes. A 128-bit service UUID costs 18; the device name " +
                "belongs in the scan response, not the advertising packet."

        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS ->
            "No advertising slots left. Another app on this phone is already advertising."

        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED ->
            "Already advertising with this callback."

        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR ->
            "Internal stack error. Toggling Bluetooth off and on usually clears it."

        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED ->
            "This chipset does not support LE advertising — no peripheral mode."

        else -> "Unrecognised advertising error code."
    }
}
