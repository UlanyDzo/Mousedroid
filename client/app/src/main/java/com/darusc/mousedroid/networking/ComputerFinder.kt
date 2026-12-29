package com.darusc.mousedroid.networking

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A computer with the Mousedroid server on. The connection is already open
 * and the device details were sent, so it can be used right away.
 */
class FoundComputer(val address: String, val socket: Socket) {
    fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}

/**
 * Finds computers with the Mousedroid server on by trying to connect to the given addresses.
 *
 * IMPORTANT: the server crashes when somebody connects to it and leaves without sending
 * the device details (what an ordinary port scan does). That's why every connection
 * that was opened sends them immediately, also when it isn't needed anymore.
 */
object ComputerFinder {

    /**
     * Blocks until all the addresses were checked. After the first computer is found
     * waits only a moment more, in case there is another one.
     */
    fun find(
        addresses: List<String>,
        port: Int,
        deviceDetails: String,
        timeoutMillis: Int = 2000,
        otherComputersMillis: Long = 500
    ): List<FoundComputer> {
        if (addresses.isEmpty()) return emptyList()

        val results = Results(addresses.size)
        // All at once: most of the addresses are unused and only wait for the timeout
        val pool = Executors.newFixedThreadPool(addresses.size)
        addresses.forEach { address ->
            pool.execute { results.add(tryAddress(address, port, deviceDetails, timeoutMillis)) }
        }
        // Attempts still running are left to finish on their own, see above
        pool.shutdown()
        return results.await(otherComputersMillis)
    }

    fun tryAddress(address: String, port: Int, deviceDetails: String, timeoutMillis: Int): FoundComputer? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(address, port), timeoutMillis)
            socket.getOutputStream().write(deviceDetails.toByteArray())
            FoundComputer(address, socket)
        } catch (_: IOException) {
            try { socket.close() } catch (_: IOException) {}
            null
        }
    }

    private class Results(private var remaining: Int) {

        private val lock = Object()
        private val found = mutableListOf<FoundComputer>()
        private var finished = false

        fun add(computer: FoundComputer?) = synchronized(lock) {
            remaining--
            if (computer != null) {
                if (finished) computer.close() else found.add(computer)
            }
            lock.notifyAll()
        }

        fun await(otherComputersMillis: Long): List<FoundComputer> = synchronized(lock) {
            while (remaining > 0 && found.isEmpty()) {
                lock.wait()
            }
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(otherComputersMillis)
            while (remaining > 0) {
                val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
                if (left <= 0) break
                lock.wait(left)
            }
            finished = true
            found.toList()
        }
    }
}
