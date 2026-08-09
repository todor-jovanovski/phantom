package dev.phantom.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context

// Android has no per-advertisement local name, so the only way to advertise one is a system-wide,
// persistent rename of the phone's Bluetooth identity.
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT above API 31, BLUETOOTH_ADMIN below, both declared
class AdapterName(context: Context, private val adapter: BluetoothAdapter) {

    private val store = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    val current: String? get() = adapter.name

    fun apply(localName: String?): String? {
        if (localName == null || localName == adapter.name) return null

        val original = adapter.name ?: return null
        // commit() not apply(): apply() writes on a background thread, and a crash before it lands leaves
        // the phone renamed with no record of what it was called.
        store.edit().putString(ORIGINAL_NAME, original).commit()
        adapter.name = localName
        return original
    }

    fun restore(): String? {
        val original = store.getString(ORIGINAL_NAME, null) ?: return null
        adapter.name = original
        store.edit().remove(ORIGINAL_NAME).commit()
        return original
    }

    private companion object {
        const val STORE = "phantom.adapter-name"
        const val ORIGINAL_NAME = "originalName"
    }
}
