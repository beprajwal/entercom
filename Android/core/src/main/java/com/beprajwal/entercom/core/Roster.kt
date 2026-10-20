package com.beprajwal.entercom.core

import java.text.Normalizer

/** One member somewhere in the mesh, as last heard. */
data class RosterEntry(
    val nodeId: NodeId,
    /** From that node's presence or hello; null until one arrives. */
    val name: String?,
    /** Fewest hops any recent envelope from this node travelled; 1 = direct neighbour. */
    val hops: Int,
    /** Monotonic seconds when any envelope from this node last arrived. */
    val lastHeard: Double,
) {
    /** Signal-age bars (of 4): 4 within [Roster.FRESH_AGE], 2 up to a minute, 1 beyond. */
    fun segments(now: Double): Int {
        val age = now - lastHeard
        return when {
            age < Roster.FRESH_AGE -> 4
            age <= 60 -> 2
            else -> 1
        }
    }
}

/** Everyone the local node has heard from, directly or over relays. Time is passed in. */
class Roster(val localNode: NodeId) {
    private val byNode = HashMap<NodeId, RosterEntry>()

    /** When each node's current (minimum) hops was last heard. */
    private val hopsConfirmedAt = HashMap<NodeId, Double>()

    /**
     * Records an envelope from [node] (duplicates too). A null [name] keeps the
     * last known one; the local node is ignored. Hops keep the minimum heard
     * while it is fresh: fewer or equal hops replace it at once, more hops only
     * once the current value was last confirmed over [FRESH_AGE] ago. A new
     * node beyond [MAX_ENTRIES] evicts the longest-silent entry.
     */
    fun heard(node: NodeId, name: String?, hops: Int, at: Double) {
        if (node == localNode) return
        val previous = byNode[node]
        if (previous == null && byNode.size >= MAX_ENTRIES) {
            byNode.values.minByOrNull { it.lastHeard }?.let { remove(it.nodeId) }
        }
        var bestHops = hops
        val confirmed = hopsConfirmedAt[node]
        if (previous != null && previous.hops < hops && confirmed != null && at - confirmed <= FRESH_AGE) {
            bestHops = previous.hops
        } else {
            hopsConfirmedAt[node] = at
        }
        byNode[node] = RosterEntry(node, name ?: previous?.name, bestHops, at)
    }

    private fun remove(node: NodeId) {
        byNode.remove(node)
        hopsConfirmedAt.remove(node)
    }

    fun segments(node: NodeId, now: Double): Int? = byNode[node]?.segments(now)

    /** Drops entries older than [MAX_AGE]; returns whether any were removed. */
    fun sweep(now: Double): Boolean {
        val stale = byNode.values.filter { now - it.lastHeard > MAX_AGE }.map { it.nodeId }
        stale.forEach(::remove)
        return stale.isNotEmpty()
    }

    /** Live entries, nearest first, then by name, then node ID (entries past [MAX_AGE] are hidden). */
    fun entries(now: Double): List<RosterEntry> =
        byNode.values
            .filter { now - it.lastHeard <= MAX_AGE }
            .sortedWith(
                compareBy<RosterEntry> { it.hops }
                    .thenComparator { a, b -> swiftCompare(a.name ?: "", b.name ?: "") }
                    .thenBy { it.nodeId },
            )

    companion object {
        /** Entries silent for longer than this are dropped by [sweep]. */
        const val MAX_AGE = 5.0 * 60

        /** How often a node floods its presence. Moves to `Messenger` in A2. */
        const val PRESENCE_INTERVAL_SECONDS = 10.0

        /** 1.5 × the presence interval: one presence may arrive late before a node counts as less than fresh. */
        const val FRESH_AGE = 1.5 * PRESENCE_INTERVAL_SECONDS

        /** Most members kept; beyond this the longest-silent entry is evicted. */
        const val MAX_ENTRIES = 64

        /**
         * Swift's `String <` (display order only): canonically equivalent
         * strings are equal and the rest order by Unicode scalars, so compare
         * NFC code points rather than UTF-16 units.
         */
        private fun swiftCompare(x: String, y: String): Int {
            val a = Normalizer.normalize(x, Normalizer.Form.NFC)
            val b = Normalizer.normalize(y, Normalizer.Form.NFC)
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val ca = a.codePointAt(i)
                val cb = b.codePointAt(j)
                if (ca != cb) return ca.compareTo(cb)
                i += Character.charCount(ca)
                j += Character.charCount(cb)
            }
            return (a.length - i).compareTo(b.length - j)
        }
    }
}
