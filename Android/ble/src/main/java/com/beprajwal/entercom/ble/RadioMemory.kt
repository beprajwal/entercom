package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId

/**
 * Phones found to be in another loop (CTRL tag mismatch), which
 * [BleTransport] doesn't connect to again — for a while, and only while our
 * own advertised tag stays the same: at UTC midnight (or with a new loop) the
 * tags move on, and a phone refused yesterday may be one of ours today (a
 * member whose clock was a day off, say).
 *
 * The first ban is short ([TTL], 30 s) because the commonest "foreign" phone
 * is a member about to join: seen with its old loop's tag while scanning the
 * QR, one of ours seconds later. A phone found foreign again backs off per
 * address — 30 s, 2 min, then 10 min — so a real stranger nearby isn't
 * reconnected every half minute all ride. [clear] forgets a phone, back-off
 * included, the moment it proves otherwise (its CTRL write to us carries our
 * tag). Time is passed in. Swift `ForeignPeers`; not thread-safe (the
 * transport's thread only).
 *
 * Android keys this by Bluetooth address, and an iPhone rotates its random
 * address about every 15 minutes: a rotated phone is a new entry here (a ban
 * can end early). [clear] also matches by node, which survives rotation.
 */
class ForeignPeers<ID : Any>(private var tag: UInt?) {
    companion object {
        val BACK_OFF = listOf(30.0, 2 * 60.0, 10 * 60.0)

        /** The first ban. */
        val TTL = BACK_OFF.first()

        /** How long a strike is remembered: the longest ban. */
        val STRIKE_MEMORY = BACK_OFF.last()

        /**
         * A central with our tag wrote CTRL as [node]: forget it in [foreign]
         * and lift [ignored] only for the addresses that were marked foreign.
         * Others stay ignored — the normal back-off (the peer should be
         * central) must hold, or every pair would reconnect in a loop.
         */
        fun <ID : Any> forgetJoined(id: ID, node: NodeId, foreign: ForeignPeers<ID>, ignored: MutableSet<ID>) {
            for (gone in foreign.clear(id, node)) ignored.remove(gone)
        }
    }

    private class Strike(val count: Int, val at: Double)

    private val since = LinkedHashMap<ID, Double>()

    /** The node each entry's CTRL named, when it named one. */
    private val nodes = HashMap<ID, NodeId>()

    /**
     * Times each address was found foreign and when last (kept past its ban,
     * so the next one is longer); reset by [clear] or a new tag, and dropped
     * [STRIKE_MEMORY] after the last one.
     */
    private val strikes = HashMap<ID, Strike>()

    val strikeCount: Int get() = strikes.size

    val count: Int get() = since.size

    private fun ban(id: ID): Double = BACK_OFF[minOf(maxOf(strikes[id]?.count ?: 1, 1), BACK_OFF.size) - 1]

    fun insert(id: ID, node: NodeId? = null, now: Double) {
        strikes.values.removeAll { now - it.at > STRIKE_MEMORY }
        since.entries.removeAll { (key, at) -> now - at > ban(key) }
        nodes.keys.retainAll(since.keys)
        since[id] = now
        if (node != null) nodes[id] = node else nodes.remove(id)
        strikes[id] = Strike((strikes[id]?.count ?: 0) + 1, now)
    }

    /**
     * [id] — or whichever entries named [node] (the same phone, seen in the
     * other BLE role under another address) — turned out to be in our loop:
     * forgotten now, back-off included. Returns the addresses that were
     * marked foreign.
     */
    fun clear(id: ID, node: NodeId?): List<ID> {
        val gone = since.keys.filter { it == id || (node != null && nodes[it] == node) }
        for (key in gone) {
            since.remove(key)
            nodes.remove(key)
            strikes.remove(key)
        }
        strikes.remove(id)
        return gone
    }

    fun contains(id: ID, now: Double): Boolean {
        val at = since[id] ?: return false
        return now - at <= ban(id)
    }

    /** Our advertised tag now; a change forgets everyone. */
    fun note(newTag: UInt?) {
        if (newTag == tag) return
        tag = newTag
        since.clear()
        nodes.clear()
        strikes.clear()
    }
}

/**
 * Phones whose pairing advertisement a joining pairing radio has read (or is
 * reading), so it doesn't reconnect to each one on every scan report — but
 * only for [TTL]: the same phone may show a new code (a new nonce) a moment
 * later, and must be read again. Time is passed in. Swift `ProbeLog` (A4's
 * pairing joiner uses it).
 */
class ProbeLog<ID : Any> {
    companion object {
        const val TTL = 15.0
    }

    private val probedAt = HashMap<ID, Double>()

    /** True (and records the probe) unless [id] was probed within [TTL]. */
    fun shouldProbe(id: ID, now: Double): Boolean {
        probedAt.values.removeAll { now - it >= TTL }
        if (id in probedAt) return false
        probedAt[id] = now
        return true
    }

    /** Lets the next scan report probe [id] again (its probe failed). */
    fun forget(id: ID) {
        probedAt.remove(id)
    }
}
