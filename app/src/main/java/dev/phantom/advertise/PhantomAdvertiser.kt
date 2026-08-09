package dev.phantom.advertise

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import dev.phantom.profile.AdvertiseModeChoice
import dev.phantom.profile.AdvertisingBudget
import dev.phantom.profile.AdvertisingPayload
import dev.phantom.profile.AdvertisingSpec

@SuppressLint("MissingPermission") // gated before start() by BlePermissions.allGranted
class PhantomAdvertiser(private val adapter: BluetoothAdapter) {

    sealed interface Result {
        data class Started(val advertisedName: String?) : Result
        data class Failed(val errorCode: Int, val explanation: String) : Result

        // Rejected here rather than by the stack, which would answer error code 1 with no detail.
        data class Refused(val breakdown: String) : Result
    }

    private var callback: AdvertiseCallback? = null

    fun start(spec: AdvertisingSpec, mode: AdvertiseModeChoice, onResult: (Result) -> Unit) {
        // A second start without a stop used to overwrite the callback, leaving the first advertisement
        // running with nothing able to stop it.
        stop()

        val advertiser = adapter.bluetoothLeAdvertiser ?: run {
            onResult(Result.Failed(-1, "No advertiser — this chipset has no peripheral mode."))
            return
        }

        val budget = AdvertisingBudget.measure(spec, adapter.name.orEmpty())
        if (!budget.fits) {
            onResult(Result.Refused(budget.errors().joinToString("\n") { it.message }))
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(mode.toAdvertiseMode())
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(spec.connectable)
            .setTimeout(0)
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
        advertiser.startAdvertising(settings, spec.payload.toData(), spec.scanResponse?.toData(), cb)
    }

    fun stop() {
        val cb = callback ?: return
        adapter.bluetoothLeAdvertiser?.stopAdvertising(cb)
        callback = null
    }

    private fun AdvertisingPayload.toData(): AdvertiseData {
        val builder = AdvertiseData.Builder()
            .setIncludeDeviceName(includeName)
            .setIncludeTxPowerLevel(includeTxPower)
        serviceUuids.forEach { builder.addServiceUuid(ParcelUuid(it)) }
        manufacturerData?.let { builder.addManufacturerData(it.id, it.data.value) }
        return builder.build()
    }

    private fun AdvertiseModeChoice.toAdvertiseMode(): Int = when (this) {
        AdvertiseModeChoice.LOW_LATENCY -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
        AdvertiseModeChoice.BALANCED -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
        AdvertiseModeChoice.LOW_POWER -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
    }

    private fun explain(errorCode: Int): String = when (errorCode) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE ->
            "Advertising data exceeds 31 bytes. The budget check passed, so this device's real ceiling is " +
                "lower than nominal — worth a COMPATIBILITY.md row."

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
