package com.darusc.mousedroid

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.darusc.mousedroid.networking.ReconnectStore
import com.darusc.mousedroid.networking.bluetooth.BluetoothAdapterWrapper
import com.darusc.mousedroid.viewmodels.ConnectionViewModel

class MainActivity : AppCompatActivity() {

    private val TAG = "Mousedroid"

    // Same instance the fragments get with activityViewModels()
    private val connectionViewModel: ConnectionViewModel by lazy {
        ViewModelProvider(this)[ConnectionViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ReconnectStore.initialize(applicationContext)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            if(ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1000)
            }
        }

        BluetoothAdapterWrapper.initialize(applicationContext)
        //BatteryMonitor.getInstance().start(applicationContext)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if(requestCode == 1000) {
            if(grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
                AlertDialog.Builder(this)
                    .setTitle("Bluetooth Permission Required")
                    .setMessage("Please enable bluetooth permission in settings and restart the app.")
                    .setPositiveButton("Go to settings") { _, _ ->
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                BluetoothAdapterWrapper.initialize(applicationContext)
            }
        }
    }

    // TEMP diagnostics for the emulator test (tag MDTEST)
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val pts = (0 until ev.pointerCount).joinToString(" ") { "id${ev.getPointerId(it)}@${ev.getX(it).toInt()},${ev.getY(it).toInt()}" }
        android.util.Log.d("MDTEST", "win ${android.view.MotionEvent.actionToString(ev.action)} $pts")
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        // Reconnect to the last WIFI computer if the connection was lost while the app was minimized.
        // Posted so it runs once the window is attached (the "Connecting..." popup needs it).
        window.decorView.post {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                connectionViewModel.onAppForeground()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        connectionViewModel.onAppBackground()
    }

    override fun onDestroy() {
        super.onDestroy()
        BatteryMonitor.getInstance().stop(applicationContext)
    }
}