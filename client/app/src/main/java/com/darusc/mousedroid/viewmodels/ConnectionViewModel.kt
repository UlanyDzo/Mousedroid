package com.darusc.mousedroid.viewmodels

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.IdRes
import androidx.annotation.RequiresPermission
import androidx.lifecycle.viewModelScope
import com.darusc.mousedroid.getDeviceDetails
import com.darusc.mousedroid.networking.ComputerFinder
import com.darusc.mousedroid.networking.Connection
import com.darusc.mousedroid.networking.ConnectionManager
import com.darusc.mousedroid.networking.FoundComputer
import com.darusc.mousedroid.networking.Ipv4
import com.darusc.mousedroid.networking.ReconnectStore
import com.darusc.mousedroid.networking.bluetooth.BluetoothAdapterWrapper
import com.darusc.mousedroid.networking.getWifiAddress
import com.darusc.mousedroid.networking.hasUsbConnection
import com.darusc.mousedroid.networking.hasWifiConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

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

        /** No computer with the server on in this network */
        object ComputerNotFound : Event()

        /** More than one computer was found */
        data class ChooseComputer(val addresses: List<String>) : Event()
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

    // Changes when the search that is running isn't wanted anymore
    private val searchId = AtomicInteger()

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
        setState(State.Connecting("Reconnecting to ${ReconnectStore.lastWifiName}..."))

        // If the computer isn't there, it could have got a new address from the router.
        // Not checked in other networks (e.g. in a cafe): there it can't be the same computer.
        val phone = getWifiAddress(context)
        val phoneAddress = phone?.address?.hostAddress
        val neighbours =
            if (phoneAddress != null && Ipv4.sameNetwork(address, phoneAddress, phone.prefixLength)) {
                Ipv4.neighbours(phoneAddress, phone.prefixLength)
            } else {
                emptyList()
            }

        search(getDeviceDetails(context, Connection.Mode.WIFI), address, neighbours) { found, details ->
            if (found.size == 1) {
                connectionManager.connectWIFI(found[0].address, PORT, details, found[0])
            } else {
                found.forEach { it.close() }
                onConnectionFailed(Connection.Mode.WIFI)
            }
        }
        return true
    }

    /**
     * Find the computer in the phone's network and connect to it
     */
    @SuppressLint("MissingPermission")
    fun findComputer(context: Context) {
        if (state.value !is State.Idle) return
        val phone = if (hasWifiConnection(context)) getWifiAddress(context) else null
        val phoneAddress = phone?.address?.hostAddress
        if (phoneAddress == null) {
            sendEvent(Event.ComputerNotFound)
            return
        }

        setState(State.Connecting("Looking for the computer..."))
        val neighbours = Ipv4.neighbours(phoneAddress, phone.prefixLength)
        search(getDeviceDetails(context, Connection.Mode.WIFI), null, neighbours) { found, details ->
            if (found.size == 1) {
                connectionManager.connectWIFI(found[0].address, PORT, details, found[0])
            } else {
                found.forEach { it.close() }
                setState(State.Idle)
                sendEvent(
                    if (found.isEmpty()) Event.ComputerNotFound
                    else Event.ChooseComputer(found.map { it.address })
                )
            }
        }
    }

    /**
     * @param first Address to try before all the others
     * @param onFinished Must use or close the found computers. Not called if the search was cancelled.
     */
    private fun search(
        deviceDetails: String,
        first: String?,
        others: List<String>,
        onFinished: (List<FoundComputer>, String) -> Unit
    ) {
        val id = searchId.incrementAndGet()
        // Not in the viewModelScope: the found connections have to be closed even after it is cancelled
        CoroutineScope(Dispatchers.IO).launch {
            val firstTimeout = if (others.isEmpty()) ONLY_ADDRESS_TIMEOUT_MS else FIRST_ADDRESS_TIMEOUT_MS

            fun lookOnce(): List<FoundComputer> {
                val start = SystemClock.elapsedRealtime()
                val found = first
                    ?.let { ComputerFinder.tryAddress(it, PORT, deviceDetails, firstTimeout) }
                    ?.let { listOf(it) }
                    ?: ComputerFinder.find(others, PORT, deviceDetails)
                Log.d(
                    "Mousedroid", "Search: last=$first, others=${others.size}, " +
                            "found ${found.map { it.address }} in ${SystemClock.elapsedRealtime() - start} ms"
                )
                return found
            }

            val start = SystemClock.elapsedRealtime()
            var found = lookOnce()
            // Unused addresses don't answer at all. If all the attempts failed at once,
            // the network isn't ready yet (e.g. the phone has just been woken up).
            if (found.isEmpty() && SystemClock.elapsedRealtime() - start < QUICK_FAILURE_MS) {
                delay(QUICK_FAILURE_MS)
                if (searchId.get() == id) found = lookOnce()
            }

            if (searchId.get() == id) {
                onFinished(found, deviceDetails)
            } else {
                found.forEach { it.close() }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        searchId.incrementAndGet()
    }

    /**
     * Connect to one of the found computers
     */
    @SuppressLint("MissingPermission")
    fun connectTo(context: Context, address: String) {
        if (state.value !is State.Idle) return
        connectionManager.connectWIFI(address, PORT, getDeviceDetails(context, Connection.Mode.WIFI))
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
        searchId.incrementAndGet()
        viewModelScope.launch {
            connectionManager.disconnect()
            setState(State.Idle)
            sendEvent(Event.NavigateToMain)
        }
    }

    companion object {
        private const val PORT = 6969

        // The last known address answers in milliseconds if it is still valid
        private const val FIRST_ADDRESS_TIMEOUT_MS = 800
        private const val ONLY_ADDRESS_TIMEOUT_MS = 3000
        private const val QUICK_FAILURE_MS = 1000L

        // Don't start another automatic reconnect sooner than this after the previous one
        // (prevents a reconnect loop if the server keeps dropping the connection)
        private const val AUTO_RETRY_GUARD_MS = 4000L
    }
}
