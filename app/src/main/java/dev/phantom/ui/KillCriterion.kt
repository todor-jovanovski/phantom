package dev.phantom.ui

import android.bluetooth.BluetoothGattCharacteristic
import dev.phantom.gatt.CharacteristicSpec
import dev.phantom.gatt.PeripheralSpec
import dev.phantom.gatt.ServiceSpec
import java.util.UUID

// Hard-coded rather than driven by `profile/` so a failure here has exactly one possible cause.
object KillCriterion {

    // Nordic UART base. A genuine 128-bit UUID, where a 16-bit SIG one would cost 4 advertising bytes
    // instead of 18 and dodge the budget question the criterion exists to answer.
    val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val COUNTER_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

    const val TICK_MS = 500L

    val spec = PeripheralSpec(
        services = listOf(
            ServiceSpec(
                uuid = SERVICE_UUID,
                primary = true,
                characteristics = listOf(
                    CharacteristicSpec(
                        uuid = COUNTER_UUID,
                        name = "counter",
                        properties = BluetoothGattCharacteristic.PROPERTY_READ or
                            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                        permissions = BluetoothGattCharacteristic.PERMISSION_READ,
                        initialValue = byteArrayOf(0, 0, 0, 0),
                    ),
                ),
            ),
        ),
    )

    fun encodeCounterLe(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )
}
