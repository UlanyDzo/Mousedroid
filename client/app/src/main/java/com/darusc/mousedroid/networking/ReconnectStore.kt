package com.darusc.mousedroid.networking

import android.content.Context
import android.content.SharedPreferences

/**
 * Remembers the last computer the app connected to over WIFI,
 * so the app can reconnect by itself when it comes back to the foreground.
 */
object ReconnectStore {

    private const val PREFS_NAME = "reconnect"
    private const val KEY_ADDRESS = "wifi_address"
    private const val KEY_NAME = "wifi_name"
    private const val KEY_AUTO = "auto_reconnect"

    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        if (prefs == null) {
            appContext = context.applicationContext
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    val context: Context?
        get() = appContext

    val lastWifiAddress: String?
        get() = prefs?.getString(KEY_ADDRESS, null)

    val lastWifiName: String?
        get() = prefs?.getString(KEY_NAME, null) ?: lastWifiAddress

    /**
     * True after a successful WIFI connection, false after the user pressed "Disconnect"
     */
    var autoReconnect: Boolean
        get() = prefs?.getBoolean(KEY_AUTO, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_AUTO, value)?.apply()
        }

    fun saveWifi(address: String) {
        prefs?.edit()
            ?.putString(KEY_ADDRESS, address)
            ?.putString(KEY_NAME, findSavedName(address) ?: address)
            ?.putBoolean(KEY_AUTO, true)
            ?.apply()
    }

    /**
     * Look up the name the user gave this address in the WIFI device list
     */
    private fun findSavedName(address: String): String? {
        val devices = appContext?.getSharedPreferences("devices", Context.MODE_PRIVATE) ?: return null
        for ((name, value) in devices.all) {
            if (value == address) return name
        }
        return null
    }
}
