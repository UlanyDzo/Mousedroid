package com.darusc.mousedroid.scan

/**
 * Finds the IPv4 address of a computer in text read by the camera,
 * e.g. in the output of "ip a" or in the network settings window.
 */
object IpTextParser {

    // Text recognition easily mixes up 0/O and 1/l/I/|, reads a dot as a comma
    // or adds a space next to it
    private const val OCTET = "[0-9OolI|]{1,3}"
    private const val DOT = " ?[.,·] ?"

    // Must not be a part of a longer number. A letter right after the last digit is
    // most likely a misread digit, so such a text is skipped: the next frame will be better.
    private val ADDRESS = Regex("(?<![0-9.,])$OCTET(?:$DOT$OCTET){3}(?![A-Za-z0-9|]|[.,·][0-9])")

    fun findAddresses(line: String): List<String> =
        ADDRESS.findAll(line)
            .mapNotNull { toAddress(it.value) }
            .filter { isComputerAddress(it) }
            .distinct()
            .toList()

    /**
     * Addresses from the phone's own network first, the order is otherwise kept
     * @param phoneAddress The phone's address, never offered as a computer
     */
    fun rank(addresses: List<String>, phoneAddress: String?, prefixLength: Int): List<String> {
        if (phoneAddress == null) return addresses
        return addresses
            .filter { it != phoneAddress }
            .sortedByDescending { sameNetwork(it, phoneAddress, prefixLength) }
    }

    private fun toAddress(match: String): String? {
        val octets = match.split('.', ',', '·').map { part ->
            part.trim()
                .replace(Regex("[Oo]"), "0")
                .replace(Regex("[lI|]"), "1")
                .toInt()
        }
        return if (octets.all { it <= 255 }) octets.joinToString(".") else null
    }

    /**
     * Only private addresses are accepted. This skips localhost, network masks, public DNS
     * servers and version numbers, and the last octet check skips network and broadcast addresses.
     */
    private fun isComputerAddress(address: String): Boolean {
        val (a, b, _, d) = address.split('.').map { it.toInt() }
        val isPrivate = a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        return isPrivate && d != 0 && d != 255
    }

    private fun sameNetwork(first: String, second: String, prefixLength: Int): Boolean {
        val shift = 32 - prefixLength.coerceIn(1, 32)
        return (toInt(first) ushr shift) == (toInt(second) ushr shift)
    }

    private fun toInt(address: String): Int =
        address.split('.').fold(0) { acc, octet -> (acc shl 8) or octet.toInt() }
}
