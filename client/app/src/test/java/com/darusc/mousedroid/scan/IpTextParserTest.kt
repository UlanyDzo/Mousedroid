package com.darusc.mousedroid.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IpTextParserTest {

    private fun assertFound(line: String, vararg expected: String) =
        assertEquals(line, expected.toList(), IpTextParser.findAddresses(line))

    @Test
    fun readsTypicalLinuxOutput() {
        assertFound("inet 192.168.1.15/24 brd 192.168.1.255 scope global dynamic wlan0", "192.168.1.15")
        assertFound("inet 127.0.0.1/8 scope host lo")
        assertFound("inet 192.168.0.104 netmask 255.255.255.0 broadcast 192.168.0.255", "192.168.0.104")
        assertFound("192.168.1.15 172.17.0.1", "192.168.1.15", "172.17.0.1")
        assertFound("Adres IPv4: 10.0.0.7", "10.0.0.7")
        assertFound("IPv4 192.168.1.15, 10.0.0.7.", "192.168.1.15", "10.0.0.7")
    }

    @Test
    fun fixesTypicalMisreadCharacters() {
        assertFound("192.168.l.I5", "192.168.1.15")
        assertFound("I92.I68.O.1O4", "192.168.0.104")
        assertFound("192. 168.1 .15", "192.168.1.15")
        assertFound("192,168.1.15", "192.168.1.15")
        assertFound("inet192.168.1.15", "192.168.1.15")
    }

    @Test
    fun handlesOneReadTwice() {
        // Real readings of a terminal font (DejaVu Sans Mono)
        assertFound("inet l10.0.2. 2/24", "10.0.2.2")
        assertFound("inet l0.0.0.111/24", "10.0.0.111")
        assertFound("inet 192. 168. 100.117/24", "192.168.100.117")
        assertFound("inet l192.168.1.15/24", "192.168.1.15")
        // Can't be told apart, so both are offered
        assertFound("192.168.1.l15", "192.168.1.15", "192.168.1.115")
        assertFound("192.168.1.l104", "192.168.1.104")
    }

    @Test
    fun skipsWhatIsNotAComputerAddress() {
        assertFound("DNS 8.8.8.8")
        assertFound("Linux 6.8.0.41-generic")
        assertFound("192.168.1.300")
        assertFound("192.168.1")
        assertFound("192.168.1.0/24 dev wlan0")
        assertFound("1192.168.1.15")
        assertFound("10.192.168.1.15")
        assertFound("172.32.0.1")
    }

    @Test
    fun doesNotGuessCutOffAddress() {
        // The last digit was misread as a letter
        assertFound("192.168.1.1S")
        assertFound("192.168.1.1511")
    }

    @Test
    fun phoneNetworkGoesFirst() {
        assertEquals(
            listOf("192.168.1.15", "172.17.0.1", "10.0.0.7"),
            IpTextParser.rank(listOf("172.17.0.1", "10.0.0.7", "192.168.1.20", "192.168.1.15"), "192.168.1.20", 24)
        )
        assertEquals(listOf("10.0.0.7"), IpTextParser.rank(listOf("10.0.0.7"), null, 24))
    }

    @Test
    fun addressMustBeReadInAFewFrames() {
        val votes = IpVotes()
        assertNull(votes.addFrame(listOf("192.168.1.15")))
        assertNull(votes.addFrame(listOf("192.168.1.16")))
        assertNull(votes.addFrame(listOf("192.168.1.15")))
        assertNull(votes.addFrame(emptyList()))
        assertNull(votes.addFrame(listOf("192.168.1.15", "192.168.1.15")))
        assertEquals(listOf("192.168.1.15"), votes.addFrame(listOf("192.168.1.15")))
    }
}
