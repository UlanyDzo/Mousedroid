package com.darusc.mousedroid.networking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Real connections to 127.0.1.x, all of these addresses belong to the test machine
 */
class ComputerFinderTest {

    private val servers = mutableListOf<ServerSocket>()
    private val received = LinkedBlockingQueue<String>()

    @After
    fun closeServers() = servers.forEach { it.close() }

    private fun startServer(address: String, port: Int = 0): Int {
        val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName(address), port)) }
        servers.add(server)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val client = server.accept()
                    val buffer = ByteArray(128)
                    val count = client.getInputStream().read(buffer)
                    // This would crash the real server
                    received.add(if (count <= 0) "NOTHING" else String(buffer, 0, count))
                } catch (_: Exception) { }
            }
        }
        return server.localPort
    }

    private val network = Ipv4.neighbours("127.0.1.20", 24)

    @Test
    fun findsTheOnlyComputer() {
        val port = startServer("127.0.1.137")
        val found = ComputerFinder.find(network, port, DETAILS)
        assertEquals(listOf("127.0.1.137"), found.map { it.address })
        assertEquals(DETAILS, received.poll(2, TimeUnit.SECONDS))
        // Ready to be used as the actual connection
        assertTrue(found[0].socket.isConnected)
        assertFalse(found[0].socket.isClosed)
        found[0].close()
        assertTrue("connected more than once", received.isEmpty())
    }

    @Test
    fun findsAllComputers() {
        val port = startServer("127.0.1.5")
        startServer("127.0.1.250", port)
        val found = ComputerFinder.find(network, port, DETAILS)
        assertEquals(setOf("127.0.1.5", "127.0.1.250"), found.map { it.address }.toSet())
        repeat(2) { assertEquals(DETAILS, received.poll(2, TimeUnit.SECONDS)) }
        found.forEach { it.close() }
    }

    @Test
    fun findsNothing() {
        val port = startServer("127.0.2.1") // another network
        assertTrue(ComputerFinder.find(network, port, DETAILS).isEmpty())
        assertTrue(ComputerFinder.find(emptyList(), port, DETAILS).isEmpty())
        assertTrue(received.isEmpty())
    }

    @Test
    fun neighboursOfThePhone() {
        val home = Ipv4.neighbours("192.168.1.20", 24)
        assertEquals(253, home.size)
        assertEquals("192.168.1.1", home.first())
        assertEquals("192.168.1.254", home.last())
        assertFalse("192.168.1.20" in home)

        // Phone hotspot
        assertEquals(13, Ipv4.neighbours("172.20.10.2", 28).size)
        // A big network: only the part around the phone
        val big = Ipv4.neighbours("10.1.200.3", 16)
        assertEquals(253, big.size)
        assertTrue(big.all { it.startsWith("10.1.200.") })
        // No neighbours at all
        assertTrue(Ipv4.neighbours("10.0.0.1", 32).isEmpty())
        assertTrue(Ipv4.neighbours("10.0.0.1", 31).isEmpty())
    }

    @Test
    fun recognizesTheSameNetwork() {
        assertTrue(Ipv4.sameNetwork("192.168.1.15", "192.168.1.200", 24))
        assertFalse(Ipv4.sameNetwork("192.168.1.15", "192.168.0.200", 24))
        assertTrue(Ipv4.sameNetwork("192.168.1.15", "192.168.0.200", 16))
    }

    private companion object {
        const val DETAILS = "samsung/S25/SM-S931B/1"
    }
}
