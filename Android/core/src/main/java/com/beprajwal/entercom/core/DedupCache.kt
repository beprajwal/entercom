package com.beprajwal.entercom.core

/**
 * Remembers recently seen message IDs so a message arriving twice (over two
 * links, or re-sent by a transport) is handed up once. Bounded by count and
 * by age, whichever bites first. Time is injected (seconds on any monotonic
 * clock) so tests control it.
 *
 * Inserts and evictions are amortised O(1) (a FIFO with a moving head).
 */
class DedupCache(val capacity: Int = 500, val maxAge: Double = 15.0 * 60) {
    private val seenAt = HashMap<ULong, Double>()

    /** Insertion order, oldest first, from [head] on; earlier slots are already forgotten. */
    private val order = ArrayList<ULong>()
    private var head = 0

    val count: Int get() = seenAt.size

    /** True (and records [id]) if it hasn't been seen within the limits; false for a duplicate. */
    fun insertIfNew(id: ULong, now: Double): Boolean {
        evict(now)
        if (seenAt.containsKey(id)) return false
        seenAt[id] = now
        order.add(id)
        if (seenAt.size > capacity) forgetOldest()
        compact()
        return true
    }

    private fun evict(now: Double) {
        while (head < order.size) {
            val t = seenAt[order[head]] ?: break
            if (now - t <= maxAge) break
            forgetOldest()
        }
    }

    private fun forgetOldest() {
        seenAt.remove(order[head])
        head += 1
    }

    private fun compact() {
        if (head < 256 || head * 2 < order.size) return
        order.subList(0, head).clear()
        head = 0
    }

    /** Slots held in the FIFO, forgotten ones included (for the compaction test). */
    internal val storedSlots: Int get() = order.size
}
