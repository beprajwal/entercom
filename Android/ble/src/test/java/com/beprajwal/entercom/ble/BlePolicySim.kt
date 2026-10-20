package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId

/**
 * The BLE connection rules of [BleTransport], played out over a whole loop
 * without radios (Swift `BLEPolicySim`): each node runs a real
 * [LinkSelector] and the shared [BleLinkRules]; links form instantly;
 * presence is modelled as perfect knowledge of the current link graph.
 *
 * Per round (one evaluation interval), each node in ID order: hears every
 * in-range peer (scan, or a connection reading for its central links),
 * connects newly heard peers while below the cap (as `onScanResult` does),
 * then evaluates. A connect attempt follows the CTRL handshake: toward a
 * lower-ID peer it backs off (`deferToPeer`) unless that peer has become
 * lonely. Swift copies one value-type selector per node; here [selector] is
 * a factory.
 */
class BlePolicySim(rssi: List<Triple<ULong, ULong, Int>>, selector: () -> LinkSelector<NodeId> = { LinkSelector() }) {
    /** An unordered pair of nodes. */
    class Pair(a: NodeId, b: NodeId) {
        val low: NodeId = minOf(a, b)
        val high: NodeId = maxOf(a, b)

        override fun equals(other: Any?): Boolean = other is Pair && low == other.low && high == other.high

        override fun hashCode(): Int = low.hashCode() * 31 + high.hashCode()

        override fun toString(): String = "($low, $high)"
    }

    /** Static RSSI between each pair in range; absent pairs can't hear each other. */
    val rssi: Map<Pair, Int>
    val ids: List<NodeId>
    val selectors: Map<NodeId, LinkSelector<NodeId>>

    /** Live links, by pair: which end is central. */
    val links = HashMap<Pair, NodeId>()

    /** Peers each node has abandoned at CTRL (`BleTransport.ignored`). */
    val ignored = HashMap<NodeId, MutableSet<NodeId>>()
    var now = 0.0

    init {
        val table = HashMap<Pair, Int>()
        val nodes = HashSet<NodeId>()
        for ((a, b, value) in rssi) {
            table[Pair(NodeId(a), NodeId(b))] = value
            nodes += NodeId(a)
            nodes += NodeId(b)
        }
        this.rssi = table
        ids = nodes.sorted()
        selectors = ids.associateWith { selector() }
    }

    /** Strongest first, as scans tend to report. */
    fun inRange(u: NodeId): List<NodeId> =
        ids.filter { it != u && rssi[Pair(u, it)] != null }.sortedByDescending { rssi.getValue(Pair(u, it)) }

    fun neighbours(u: NodeId): Set<NodeId> =
        links.keys.mapNotNullTo(HashSet()) { if (it.low == u) it.high else if (it.high == u) it.low else null }

    fun centrals(u: NodeId): Set<NodeId> =
        links.entries.mapNotNullTo(HashSet()) { (pair, central) -> if (central == u) (if (pair.low == u) pair.high else pair.low) else null }

    fun reachable(u: NodeId): Set<NodeId> {
        val seen = hashSetOf(u)
        val queue = ArrayDeque(listOf(u))
        while (queue.isNotEmpty()) {
            val next = queue.removeLast()
            for (n in neighbours(next)) if (seen.add(n)) queue.addLast(n)
        }
        return seen
    }

    /** What `Messenger.isSolePath` tells [u] about [x]: x is unreachable, or no direct neighbour of u other than x lists x. */
    fun isSolePath(u: NodeId, x: NodeId): Boolean {
        if (x !in reachable(u)) return true
        return neighbours(u).none { it != x && x in neighbours(it) }
    }

    val isConnected: Boolean get() = reachable(ids[0]).size == ids.size

    /** [u] tries to become central to [p] (connect, read CTRL, write ours, subscribe). */
    fun attempt(u: NodeId, p: NodeId) {
        if (links[Pair(u, p)] != null) return
        val selector = selectors.getValue(u)
        if (!BleLinkRules.centralIsExpected(u, p)) {
            // Lower peer: it should be central. Unless it's left us alone too long.
            if (!selector.isLonely(p, now)) {
                selector.deferToPeer(p, now)
                ignored.getOrPut(u) { HashSet() } += p
                return
            }
        }
        // Peripheral side: does p take u as central?
        if (!BleLinkRules.acceptsCentral(p, u, linkedToCentral = links[Pair(u, p)] != null)) return
        links[Pair(u, p)] = u
        selector.linkUp(p, now)
    }

    fun drop(u: NodeId, p: NodeId) {
        if (links[Pair(u, p)] != u) return
        links.remove(Pair(u, p))
        selectors.getValue(u).linkDown(p)
    }

    fun round() {
        for (u in ids) {
            val selector = selectors.getValue(u)
            val heard = inRange(u)
            val mine = centrals(u)
            for (p in heard) {
                selector.observe(p, rssi.getValue(Pair(u, p)), if (p in mine) LinkSelector.Source.READ else LinkSelector.Source.SCAN)
            }
            // onScanResult: connect at once while below the cap.
            for (p in heard) {
                if (links[Pair(u, p)] == null && ignored[u]?.contains(p) != true && selector.admits(centrals(u).size)) attempt(u, p)
            }
            val connected = centrals(u)
            val candidates = heard.filterTo(HashSet()) { links[Pair(u, it)] == null }
            val pinned = connected.filterTo(HashSet()) { isSolePath(u, it) }
            val solePath = candidates.filterTo(HashSet()) { isSolePath(u, it) }
            when (val d = selector.evaluate(now, connected, candidates, pinned, solePath)) {
                is LinkSelector.Decision.Connect -> attempt(u, d.id)
                is LinkSelector.Decision.Swap -> {
                    // Re-checked right before cancelling, as BleTransport does.
                    if (!isSolePath(u, d.drop)) {
                        drop(u, d.drop)
                        attempt(u, d.connect)
                    }
                }
                is LinkSelector.Decision.Disconnect -> if (!isSolePath(u, d.id)) drop(u, d.id)
                null -> {}
            }
        }
        now += 10
    }

    fun run(rounds: Int) {
        repeat(rounds) { round() }
    }
}
