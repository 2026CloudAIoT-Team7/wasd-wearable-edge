package com.wasd.detection.glasses

import android.bluetooth.BluetoothAdapter
import android.content.Context
import com.wasd.detection.SettingCipher
import org.json.JSONObject

internal data class SavedGlasses(val address: String, val name: String)

internal class GlassesCredentials(val ssid: String, val password: String, val setupCode: String)

internal class GlassesSettings(context: Context) {
    private val prefs = context.getSharedPreferences("glasses_setup", Context.MODE_PRIVATE)
    private val cipher = SettingCipher("wasd-glasses-setup")

    fun devices(): List<SavedGlasses> = prefs.all.mapNotNull { (address, entry) ->
        if (!BluetoothAdapter.checkBluetoothAddress(address) || entry !is String) return@mapNotNull null
        runCatching { JSONObject(entry).getString("name") }.getOrNull()
            ?.takeIf { it.startsWith(BleGlassesConnection.NAME_PREFIX) }
            ?.let { SavedGlasses(address, it) }
    }.sortedBy { it.name }

    fun credentials(device: SavedGlasses): GlassesCredentials {
        val record = JSONObject(checkNotNull(prefs.getString(device.address, null)))
        check(record.getString("name") == device.name)
        val secret = cipher.decrypt(record.getString("iv"), record.getString("encrypted"))
        check(secret.getString("address") == device.address && secret.getString("name") == device.name)
        return GlassesCredentials(secret.getString("ssid"), secret.getString("password"), secret.getString("code"))
    }

    fun save(device: SavedGlasses, credentials: GlassesCredentials) {
        val secret = JSONObject()
            .put("address", device.address)
            .put("name", device.name)
            .put("ssid", credentials.ssid)
            .put("password", credentials.password)
            .put("code", credentials.setupCode)
        val encrypted = cipher.encrypt(secret)
        val record = JSONObject().put("name", device.name)
            .put("iv", encrypted.iv).put("encrypted", encrypted.encrypted)
        check(prefs.edit().putString(device.address, record.toString()).commit())
    }
}
