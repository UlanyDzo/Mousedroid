package com.darusc.mousedroid

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Context.BLUETOOTH_SERVICE
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresPermission
import com.darusc.mousedroid.networking.Connection.Mode


@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
fun getDeviceDetails(context: Context, connectionMode: Mode): String {
    val manufacturer = Build.MANUFACTURER
    val model = Build.MODEL

    val deviceName = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            (context.getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter.name
        } else {
            Settings.Secure.getString(context.contentResolver, "bluetooth_name")
        }
    } catch (e: Exception) {
        // Bluetooth permission not granted or no adapter: fall back to the model name
        null
    } ?: model

    // The server splits these fields on '/', so a '/' inside a name would break it
    fun clean(s: String?) = (s ?: "Unknown").replace('/', '-')

    val deviceDetails = "${clean(manufacturer)}/${clean(deviceName)}/${clean(model)}/${connectionMode.ordinal}"
    return deviceDetails
}