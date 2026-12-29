package com.darusc.mousedroid.viewmodels

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import androidx.annotation.IdRes
import androidx.annotation.RequiresPermission
import androidx.lifecycle.viewModelScope
import com.darusc.mousedroid.getDeviceDetails
import com.darusc.mousedroid.networking.Connection
import com.darusc.mousedroid.networking.ConnectionManager
import com.darusc.mousedroid.networking.ReconnectStore
import com.darusc.mousedroid.networking.bluetooth.BluetoothAdapterWrapper
import com.darusc.mousedroid.networking.hasUsbConnection
import com.darusc.mousedroid.networking.hasWifiConnection
import kotlinx.coroutines.launch

class ConnectionViewModel :
    BaseViewModel<ConnectionViewModel.State, ConnectionViewModel.Event>(State.Idle),
    ConnectionManager.ConnectionStateCallback {

    sealed class State : BaseViewModel.State() {
        object Idle : State()
        data class Connecting(val message: String) : State()
        data class Connected(val connectionMode: Connection.Mode, val hostName: String) : State()
    }

    sealed class Event : BaseViewModel.Event() {
        data class Navigate(@IdRes val id: Int) : Event()
        object NavigateToInput : Event()
        object NavigateToMain : Event()
        data class NavigateToDeviceList(val mode: Connection.Mode) : Event()

        object EnableBluetooth : Event()

        data class ConnectionFailed(val connectionMode: Connection.Mode) : Event()
        data class ConnectionDisconnected(val connectionMode: Connection.Mode, val hostName: String) : Event()

        /** An automatic reconnect to the last WIFI computer did not succeed */
        data class AutoReconnectFailed(val hostName: String) : Event()
    }

    private val connectionManager = ConnectionManager.getInstance(this)

    // Automatic reconnect bookkeeping
    @Volatile private var inForeground = false
    @Volatile private var lostInBackground = false
    @Volatile private var autoAttemptInProgress = false
    @Volatile private var lastAutoAttemptAt = 0L
    @Volatile private var pendingMessage: String? = null

    /** Set while the user is choosing another computer (scanning its IP address) */
    var autoReconnectPaused = false

    override fun onConnectionInitiated(mode: Connection.Mode) {
        val message = pendingMessage
            ?: if (mode == Connection.Mode.BLUETOOTH) "Waiting for bluetooth connection..." else "Connecting..."
        pendingMessage = null
        if (state.value is State.Idle) {
            setState(State.Connecting(message))
        }
    }

    override fun onConnectionSuccessful(connectionMode: Connection.Mode, hostName: String) {
        autoAttemptInProgress = false
        lostInBackground = false
        if (connectionMode == Connection.Mode.WIFI) {
            // Remember this computer for automatic reconnects
            ReconnectStore.saveWifi(hostName)
        } else {
            // User chose Bluetooth/USB this time: don't jump back to WIFI on our own
            ReconnectStore.autoReconnect = false
        }
        setState(State.Connected(connectionMode, hostName))
        sendEvent(Event.NavigateToInput)
    }

    override fun onConnectionFailed(connectionMode: Connection.Mode) {
        setState(State.Idle)
        if (autoAttemptInProgress) {
            autoAttemptInProgress = false
            lostInBackground = false
            sendEvent(Event.AutoReconnectFailed(ReconnectStore.lastWifiName ?: ""))
        } else {
            sendEvent(Event.ConnectionFailed(connectionMode))
        }
    }

    override fun onDisconnected(connectionMode: Connection.Mode, hostName: String) {
        setState(State.Idle)

        val canAutoReconnect = connectionMode == Connection.Mode.WIFI &&
                ReconnectStore.autoReconnect &&
                ReconnectStore.lastWifiAddress != null

        if (canAutoReconnect) {
            if (!inForeground) {
                // The app is in the background: stay on the current screen,
                // onAppForeground() reconnects as soon as the app is opened again
                lostInBackground = true
                return
            }
            // Connection dropped while the app is open (e.g. WIFI blinked)
            // -> silently connect again to the same computer
            val recentlyTried = SystemClock.elapsedRealtime() - lastAutoAttemptAt < AUTO_RETRY_GUARD_MS
            if (!recentlyTried && tryAutoReconnect()) {
                return
            }
        }

        // Hardware link was lost (e.g host device's bluetooth was turned off)
        sendEvent(Event.ConnectionDisconnected(connectionMode, hostName))
        sendEvent(Event.NavigateToMain)
    }

    /**
     * Called by the activity every time the app comes to the foreground
     * (opened, returned to from another app, screen turned on)
     */
    fun onAppForeground() {
        inForeground = true

        if (state.value is State.Idle && ReconnectStore.autoReconnect && !autoReconnectPaused) {
            val started = tryAutoReconnect()
            if (!started && lostInBackground) {
                // Can't reconnect (e.g. phone is not on WIFI) -> go back to the main screen
                lostInBackground = false
                sendEvent(Event.AutoReconnectFailed(ReconnectStore.lastWifiName ?: ""))
            }
        }
    }

    fun onAppBackground() {
        inForeground = false
    }

    /**
     * Connect to the last WIFI computer without the user choosing it again
     */
    @SuppressLint("MissingPermission")
    private fun tryAutoReconnect(): Boolean {
        val context = ReconnectStore.context ?: return false
        val address = ReconnectStore.lastWifiAddress ?: return false
        if (autoAttemptInProgress || !hasWifiConnection(context)) {
            return false
        }

        autoAttemptInProgress = true
        lastAutoAttemptAt = SystemClock.elapsedRealtime()
        pendingMessage = "Reconnecting to ${ReconnectStore.lastWifiName}..."
        connectionManager.connectWIFI(address, PORT, getDeviceDetails(context, Connection.Mode.WIFI))
        return true
    }

    /**
     * One tap reconnect from the main screen
     */
    @SuppressLint("MissingPermission")
    fun connectToLastWifi(context: Context) {
        val address = ReconnectStore.lastWifiAddress ?: return
        if (state.value !is State.Idle) return
        pendingMessage = "Connecting to ${ReconnectStore.lastWifiName}..."
        connectionManager.connectWIFI(address, PORT, getDeviceDetails(context, Connection.Mode.WIFI))
    }

    /**
     * Start server mode with autodetect
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startServerMode(context: Context) {
        // sendEvent(Event.NavigateToDeviceList)
        if (hasUsbConnection(context)) {
            // If app starts in server mode, check if there is a USB connection
            // If it is attempt to connect in USB mode (over ADB)
            connectionManager.connectUSB(PORT, getDeviceDetails(context, Connection.Mode.USB))
        } else if (hasWifiConnection(context)) {
            // Otherwise if it has an active wifi connection, go to the
            // device list fragment to allow the user to choose the device to connect to
            sendEvent(Event.NavigateToDeviceList(Connection.Mode.WIFI))
        }
    }

    /**
     * Start bluetooth mode. Either starts a bluetooth enable intent
     * or redirects to the bluetooth device list
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startBluetoothMode(context: Context, afterEnableIntent: Boolean = false) {
        if (afterEnableIntent || BluetoothAdapterWrapper.getInstance()?.isEnabled!!) {
            connectionManager.registerBluetoothHID(context)
            sendEvent(Event.NavigateToDeviceList(Connection.Mode.BLUETOOTH))
        } else {
            // Notify the fragment to start the bluetooth enable intent
            sendEvent(Event.EnableBluetooth)
        }
    }

    /**
     * Close the connection.
     * @param userInitiated true when the user pressed "Disconnect": the app then stops
     * reconnecting by itself until a computer is chosen again.
     */
    fun disconnect(userInitiated: Boolean = true) {
        if (userInitiated) {
            ReconnectStore.autoReconnect = false
        }
        autoAttemptInProgress = false
        lostInBackground = false
        viewModelScope.launch {
            connectionManager.disconnect()
            setState(State.Idle)
            sendEvent(Event.NavigateToMain)
        }
    }

    companion object {
        private const val PORT = 6969

        // Don't start another automatic reconnect sooner than this after the previous one
        // (prevents a reconnect loop if the server keeps dropping the connection)
        private const val AUTO_RETRY_GUARD_MS = 4000L
    }
}
