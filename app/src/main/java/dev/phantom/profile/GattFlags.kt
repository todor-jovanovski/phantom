package dev.phantom.profile

import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_BROADCAST
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_INDICATE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE

// The only place `profile/` touches Android: the profile's string vocabulary mapped onto the
// BluetoothGattCharacteristic bitmasks.
object GattFlags {

    val properties: Map<String, Int> = linkedMapOf(
        "broadcast" to PROPERTY_BROADCAST,
        "read" to PROPERTY_READ,
        "writeNoResponse" to PROPERTY_WRITE_NO_RESPONSE,
        "write" to PROPERTY_WRITE,
        "notify" to PROPERTY_NOTIFY,
        "indicate" to PROPERTY_INDICATE,
        "signedWrite" to PROPERTY_SIGNED_WRITE,
        "extendedProps" to PROPERTY_EXTENDED_PROPS,
    )

    val permissions: Map<String, Int> = linkedMapOf(
        "read" to PERMISSION_READ,
        "write" to PERMISSION_WRITE,
    )

    // Named so they can be rejected with the reason rather than as unknown tokens: bonding behaviour is
    // platform-controlled and out of scope, and `errorResponse` is how an auth failure gets simulated.
    val bondingPermissions: Set<String> = linkedSetOf(
        "readEncrypted",
        "readEncryptedMitm",
        "writeEncrypted",
        "writeEncryptedMitm",
        "writeSigned",
        "writeSignedMitm",
    )

    const val WRITE_PROPERTIES = PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE or PROPERTY_SIGNED_WRITE
    const val SUBSCRIBE_PROPERTIES = PROPERTY_NOTIFY or PROPERTY_INDICATE

    fun impliedPermissions(properties: Int): Int {
        var implied = 0
        if (properties and PROPERTY_READ != 0) implied = implied or PERMISSION_READ
        if (properties and WRITE_PROPERTIES != 0) implied = implied or PERMISSION_WRITE
        return implied
    }
}
