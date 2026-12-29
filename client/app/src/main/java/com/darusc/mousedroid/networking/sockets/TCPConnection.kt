package com.darusc.mousedroid.networking.sockets

import android.util.Log
import com.darusc.mousedroid.mkinput.InputEvent
import com.darusc.mousedroid.networking.Connection
import com.darusc.mousedroid.networking.toSocketReport
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wrapper around a socket to manage the TCP connection
 * @param ipAddress Remote endpoint's IPv4 address
 * @param port Remote endpoint's port
 * @param listener The registered listener for callbacks
 * @param openSocket A socket already connected to the endpoint, if there is one
 */
class TCPConnection(
    ipAddress: String,
    port: Int,
    private val isOverAdb: Boolean,
    private val listener: Listener,
    openSocket: Socket? = null
) : Connection() {

    private val TAG = "Mousedroid"

    override val maxPacketSize = 65472

    private var socket: Socket
    private var outputStream: OutputStream? = null
    private var inputStream: InputStream? = null

    private var thread: Thread
    private val running = AtomicBoolean(true)

    init {
        try {
            // Short timeout: on a home network a server answers in milliseconds,
            // and a computer that is off shouldn't keep the app waiting for half a minute
            socket = openSocket ?: Socket()
            if (openSocket == null) {
                socket.connect(InetSocketAddress(ipAddress, port), CONNECT_TIMEOUT_MS)
            }

            outputStream = socket.getOutputStream()
            inputStream = socket.getInputStream()

            Log.d(TAG, "TCP Connected to $ipAddress:$port")

            thread = Thread { startReceiveBytesLoop() }
            thread.start()
        } catch (e: Exception) {
            throw ConnectionFailedException("$ipAddress:$port")
        }
    }

    override fun send(event: InputEvent) {
        val reportList = event.toSocketReport()
        reportList.forEach {
            socket.getOutputStream().write(it)
            // Send data immediately and add a small delay, otherwise all bytes will be merged
            // (fix for multiple keypress events for one character)
            socket.getOutputStream().flush()
            Thread.sleep(10)
        }
    }

    fun sendBytes(bytes: ByteArray) {
        socket.getOutputStream().write(bytes)
    }

    private fun startReceiveBytesLoop() {
        val buf = ByteArray(15)
        while (running.get()) {
            try {
                val bytes = inputStream?.read(buf) ?: -1
                // End of stream: the server closed the connection (WIFI) or ADB dropped (USB).
                // Previously only handled for ADB, so over WIFI the loop spun forever
                // and the app never noticed the server was gone.
                if (bytes == -1) {
                    if (running.get()) onDisconnected()
                    break
                }
                listener.onBytesReceived(buf, bytes)
            } catch (e: Exception) {
                // Only report it if we didn't close the socket ourselves
                if (running.get()) {
                    Log.e(TAG, "Error while reading. Closing socket. ${e.message}")
                    onDisconnected()
                }
                break
            }
        }
    }

    override fun close() {
        running.set(false)
        try { socket.close() } catch (_: Exception) {}
        if (Thread.currentThread() != thread) {
            thread.join(1000)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 3000
    }

    private fun onDisconnected() {
        val host = socket.inetAddress.hostAddress ?: "x.x.x.x"
        val mode = if (host == "127.0.0.1") Mode.USB else Mode.WIFI
        listener.onDisconnected(mode, host)
    }
}