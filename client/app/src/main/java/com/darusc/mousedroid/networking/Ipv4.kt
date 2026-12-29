package com.darusc.mousedroid.networking

/**
 * IPv4 address arithmetic
 */
object Ipv4 {

    // Home networks have up to 254 addresses (/24). In a bigger network
    // only the part around the phone is searched.
    private const val LARGEST_SEARCHED_PREFIX = 24

    fun sameNetwork(first: String, second: String, prefixLength: Int): Boolean {
        val shift = 32 - prefixLength.coerceIn(1, 32)
        return (toInt(first) ushr shift) == (toInt(second) ushr shift)
    }

    /**
     * All the other addresses in the phone's network
     */
    fun neighbours(phoneAddress: String, prefixLength: Int): List<String> {
        val hostBits = 32 - prefixLength.coerceIn(LARGEST_SEARCHED_PREFIX, 32)
        val phone = toInt(phoneAddress)
        val network = (phone ushr hostBits) shl hostBits
        // The first one is the network's address and the last one is broadcast
        return (1..(1 shl hostBits) - 2)
            .map { network or it }
            .filter { it != phone }
            .map { toText(it) }
    }

    private fun toInt(address: String): Int =
        address.split('.').fold(0) { acc, octet -> (acc shl 8) or octet.toInt() }

    private fun toText(address: Int): String =
        listOf(24, 16, 8, 0).joinToString(".") { ((address ushr it) and 0xFF).toString() }
}
