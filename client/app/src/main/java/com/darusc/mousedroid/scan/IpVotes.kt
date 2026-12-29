package com.darusc.mousedroid.scan

/**
 * A single camera frame can be misread, so an address counts
 * only after it was read the same way in a few frames.
 */
class IpVotes {

    private val votes = LinkedHashMap<String, Int>()

    /**
     * Add the addresses read in one frame
     * @return The addresses to show, or null if more frames are needed
     */
    fun addFrame(addresses: Collection<String>): List<String>? {
        addresses.toSet().forEach { votes[it] = (votes[it] ?: 0) + 1 }
        if (votes.values.none { it >= VOTES_TO_FINISH }) return null
        return votes.entries
            .filter { it.value >= VOTES_TO_SHOW }
            .sortedByDescending { it.value }
            .map { it.key }
    }

    fun clear() = votes.clear()

    private companion object {
        const val VOTES_TO_FINISH = 4
        const val VOTES_TO_SHOW = 3
    }
}
