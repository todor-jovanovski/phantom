package dev.phantom.gatt

import android.bluetooth.BluetoothGattCharacteristic
import java.util.UUID

// The GATT layer's own input shape, not the profile format: `profile/` parses JSON into this, which is
// what keeps JSON concerns out of the radio layer.
data class PeripheralSpec(
    val services: List<ServiceSpec>,
)

data class ServiceSpec(
    val uuid: UUID,
    val primary: Boolean = true,
    val characteristics: List<CharacteristicSpec>,
)

data class CharacteristicSpec(
    val uuid: UUID,
    val name: String,
    val properties: Int,
    val permissions: Int,
    val initialValue: ByteArray = ByteArray(0),
) {
    val supportsSubscription: Boolean
        get() = properties and
            (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0

    // A data class compares ByteArray by reference, so two identical specs would be unequal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CharacteristicSpec) return false
        return uuid == other.uuid &&
            name == other.name &&
            properties == other.properties &&
            permissions == other.permissions &&
            initialValue.contentEquals(other.initialValue)
    }

    override fun hashCode(): Int {
        var result = uuid.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + properties
        result = 31 * result + permissions
        result = 31 * result + initialValue.contentHashCode()
        return result
    }
}
