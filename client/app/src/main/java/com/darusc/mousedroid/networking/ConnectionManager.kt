package com.darusc.mousedroid.networking

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.darusc.mousedroid.BatteryMonitor
import com.darusc.mousedroid.mkinput.InputEvent
import com.darusc.mousedroid.networking.bluetooth.BluetoothConnection
import com.darusc.mousedroid.networking.sockets.TCPConnection
import com.darusc.mousedroid.networking.sockets.UDPConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

class ConnectionManager private constructor() : Connection.Listener, BatteryMonitor.Listener {

    private val TAG = "Mousedroid"

    companion object {
        @Volatile
        private var instance: ConnectionManager? = null

        fun getInstance(): ConnectionManager {
            synchronized(this) {
                return instance ?: ConnectionManager().also { instance = it }
            }
        }

        fun getInstance(connectionStateCallback: ConnectionStateCallback): ConnectionManager {
            synchronized(this) {
                if (instance == null) {
                    instance = ConnectionManager()
                }
                instance!!.setConnectionStateCallback(connectionStateCallback)
                return instance!!
            }
        }
    }
    
    init {
        BatteryMonitor.getInstance().addListener(this)
    }

    private var connectionStateCallback: ConnectionStateCallback? = null

    @Volatile private var tcpConn: TCPConnection? = null
    @Volatile private var udpConn: UDPConnection? = null
    @Volatile private var btConn: BluetoothConnection? = null

    /**
     * Active connection. UDP is prioritized over TCP
     */
    private val connection: Connection?
        get() = udpConn ?: tcpConn ?: btConn

    private var connected = false

    interface ConnectionStateCallback {
        fun onConnectionInitiated(mode: Connection.Mode) {}
        fun onConnectionSuccessful(connectionMode: Connection.Mode, hostName: String) {}
        fun onConnectionFailed(connectionMode: Connection.Mode) {}
        fun onDisconnected(connectionMode: Connection.Mode, hostName: String) {}
    }

    private fun setConnectionStateCallback(connectionStateCallback: ConnectionStateCallback) {
        this.connectionStateCallback = connectionStateCallback
    }

    override fun onConnected(connectionMode: Connection.Mode, hostName: String) {
        connected = true
        connectionStateCallback?.onConnectionSuccessful(connectionMode, hostName)
    }

    override fun onConnectionFailed(connectionMode: Connection.Mode) {
        connectionStateCallback?.onConnectionFailed(connectionMode)
    }

    override fun onBytesReceived(buffer: ByteArray, bytes: Int) {}

    override fun onDisconnected(connectionMode: Connection.Mode, hostName: String) {
        disconnect()
        connectionStateCallback?.onDisconnected(connectionMode, hostName)
    }

    override fun onBatteryPercentChanged(percentage: Int) {
        if (connected) {
            connection?.send(InputEvent.BatteryEvent(percentage))
        }
    }

    /**
     * Connect in WIFI mode.
     * Tcp socket is used only for connections, commands are sent using Udp
     * @param found The computer found by [ComputerFinder]: its open connection is used,
     * the device details were already sent
     */
    fun connectWIFI(ipAddress: String, port: Int, deviceDetails: String, found: FoundComputer? = null) {
        connectionStateCallback?.onConnectionInitiated(Connection.Mode.WIFI)
        CoroutineScope(Dispatchers.IO).launch {
            var tcp: TCPConnection? = null
            var udp: UDPConnection? = null
            try {
                tcp = TCPConnection(ipAddress, port, false, this@ConnectionManager, found?.socket)
                udp = UDPConnection(ipAddress, port)
                if (found == null) {
                    tcp.sendBytes(deviceDetails.toByteArray())
                }
            } catch (e: Exception) {
                Log.e(TAG, "Connection manager: ${e.message}")
                try { udp?.close() } catch (_: Exception) {}
                try { tcp?.close() } catch (_: Exception) {}
                found?.close()
                connectionStateCallback?.onConnectionFailed(Connection.Mode.WIFI)
                return@launch
            }
            tcpConn = tcp
            udpConn = udp
            onConnected(Connection.Mode.WIFI, ipAddress)
        }
    }

    /**
     * Connect in USB mode (through adb)
     * Tcp socket is used both for connection and sending commands (adb doesn't allow Udp port forwarding)
     */
    fun connectUSB(port: Int, deviceDetails: String) {
        connectionStateCallback?.onConnectionInitiated(Connection.Mode.USB)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                tcpConn = TCPConnection("127.0.0.1", port, true, this@ConnectionManager)
                tcpConn!!.sendBytes(deviceDetails.toByteArray())
                onConnected(Connection.Mode.USB, "127.0.0.1")
            } catch (e: Connection.ConnectionFailedException) {
                Log.e(TAG, "Connection manager: ${e.message}")
                connectionStateCallback?.onConnectionFailed(Connection.Mode.USB)
            }
        }
    }

    /**
     * Register the bluetooth HID profile
     */
    fun registerBluetoothHID(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            btConn = BluetoothConnection(context, this@ConnectionManager)
        }
    }

    /**
     * Connect in bluetooth mode
     */
    fun connectBluetooth(macAddress: String) {
        connectionStateCallback?.onConnectionInitiated(Connection.Mode.BLUETOOTH)
        btConn?.connect(macAddress)
    }

    /**
     * Close active connection
     */
    fun disconnect() {
        // Detach the current connections right away and close them in the background,
        // so a quick reconnect can't have its new connection closed by this call
        connected = false
        val udp = udpConn
        val tcp = tcpConn
        val bt = btConn
        udpConn = null
        tcpConn = null
        btConn = null

        CoroutineScope(Dispatchers.IO).launch {
            try { udp?.close() } catch (e: Exception) { Log.e(TAG, "UDP close: ${e.message}") }
            try { tcp?.close() } catch (e: Exception) { Log.e(TAG, "TCP close: ${e.message}") }
            try { bt?.close() } catch (e: Exception) { Log.e(TAG, "BT close: ${e.message}") }
        }
    }

    /**
     * Single thread for mouse button press/release events so they always
     * reach the computer in the order they happened (a release must never
     * overtake its press, or the button would stay stuck down).
     */
    private val orderedExecutor = Executors.newSingleThreadExecutor()

    fun sendOrdered(event: InputEvent, delayMillis: Long = 0) {
        orderedExecutor.execute {
            try {
                if (delayMillis > 0) Thread.sleep(delayMillis)
                connection?.send(event)
            } catch (e: Exception) {
                Log.e(TAG, "Send failed: ${e.message}")
            }
        }
    }

    fun send(event: InputEvent, withCoroutine: Boolean = true) {
        if (connection == null) {
            return;
        }

        when (withCoroutine) {
            false -> connection?.send(event)
            true -> CoroutineScope(Dispatchers.IO).launch { connection?.send(event) }
        }
    }
}