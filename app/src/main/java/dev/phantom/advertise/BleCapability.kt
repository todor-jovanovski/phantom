package dev.phantom.advertise

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager

// Peripheral mode is not universal, and the failure otherwise surfaces as a null pointer three layers
// down at the moment of advertising.
sealed interface BleCapability {

    data class Ready(val adapter: BluetoothAdapter) : BleCapability

    data class Unavailable(val reason: String) : BleCapability

    companion object {
        fun probe(context: Context): BleCapability {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
                return Unavailable("This device reports no Bluetooth LE support at all.")
            }

            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return Unavailable("No BluetoothManager — the Bluetooth service is not available.")

            val adapter = manager.adapter
                ?: return Unavailable("No Bluetooth adapter on this device.")

            if (!adapter.isEnabled) {
                return Unavailable("Bluetooth is turned off. Enable it and reopen Phantom.")
            }

            if (!adapter.isMultipleAdvertisementSupported) {
                return Unavailable(
                    "This chipset reports no multiple-advertisement support, which usually means " +
                        "no peripheral mode. Phantom cannot run here."
                )
            }

            // Every check above can pass and this still return null.
            adapter.bluetoothLeAdvertiser
                ?: return Unavailable(
                    "getBluetoothLeAdvertiser() returned null: this chipset has no BLE advertiser, " +
                        "so the phone cannot act as a peripheral. This is a hardware/firmware limit, " +
                        "not a permission problem."
                )

            return Ready(adapter)
        }
    }
}
