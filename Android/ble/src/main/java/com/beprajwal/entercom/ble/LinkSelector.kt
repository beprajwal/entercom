package com.beprajwal.entercom.ble

/**
 * Decides which BLE peers to hold central-role links to: at most [maxLinks],
 * the strongest by RSSI, swapping only for a clear and lasting gain. Swift
 * `LinkSelector`, rule for rule.
 *
 * Why a cap: each central link costs connection-interval airtime, and a phone
 * in a loop of ten can't serve nine links well. Three strong links keep the
 * mesh connected (relays carry the rest) without starving them.
 *
 * Why so reluctant to swap: RSSI jitters by several dB from one reading to
 * the next, and every swap costs a reconnect, a hello, a presence and a
 * replay. Four defences: smoothing (an exponential average, a plain mean over
 * the first few samples; a linked peer is fed only connection readings),
 * hysteresis ([hysteresisDb]), a minimum link age ([minLinkAge]) and
 * [winsToSwap] wins in a row.
 *
 * The exceptions to the cap, so it never cuts a member off: the lonely
 * fallback (a lower-ID peer we deferred to that still has no link to us after
 * [lonelyAfter], and is a sole path, becomes a candidate again) and sole-path
 * admission (a candidate that is our only way to its node is connected even
 * at the cap, up to [ceiling]; over the cap, links whose node has another path
 * again are let go, weakest first, once old enough).
 *
 * Pure: the transport feeds it readings and carries out its decisions. Time
 * is passed in. Not thread-safe (the transport's thread only).
 */
class LinkSelector<ID : Any>(
    val maxLinks: Int = 3,
    val hysteresisDb: Int = 6,
    val evaluationInterval: Double = 10.0,
    /** Weight of the newest sample in each peer's RSSI average (1 = no smoothing). */
    val smoothing: Double = 0.3,
    /** A link this young is never dropped for a swap. */
    val minLinkAge: Double = 45.0,
    winsToSwap: Int = 2,
    /** How long a lower-ID peer gets to connect to us before we connect to it. [Double.POSITIVE_INFINITY] disables the fallback. */
    val lonelyAfter: Double = 25.0,
    solePathExtra: Int = 2,
) {
    /** Consecutive evaluations the same candidate must win before a swap. */
    val winsToSwap: Int = maxOf(winsToSwap, 1)

    /** Links allowed over [maxLinks] for candidates that are a node's only path. */
    val solePathExtra: Int = maxOf(solePathExtra, 0)

    /** Hard limit on central links, sole paths included. */
    val ceiling: Int get() = maxLinks + solePathExtra

    sealed interface Decision<out ID> {
        /** Below the cap: open a link to this candidate. */
        data class Connect<ID>(val id: ID) : Decision<ID>

        /** At the cap: close [drop], then open [connect]. */
        data class Swap<ID>(val drop: ID, val connect: ID) : Decision<ID>

        /** Over the cap: close this link (its node has another path). */
        data class Disconnect<ID>(val id: ID) : Decision<ID>
    }

    /** Where an RSSI sample came from. */
    enum class Source {
        /** Scan (advertising) RSSI; ignored for peers we're linked to. */
        SCAN,

        /** A reading on a live connection. */
        READ,
    }

    private class Average(val value: Double, val samples: Int)

    private class Challenger<ID>(val id: ID, val wins: Int)

    private var lastEvaluation: Double? = null
    private val averages = HashMap<ID, Average>()

    /** When each held link came up ([linkUp]). */
    private val linkedSince = HashMap<ID, Double>()

    /** The candidate that won the last evaluation, and how many in a row. */
    private var challenger: Challenger<ID>? = null

    /** When we first backed off from each lower-ID peer. */
    private val deferredAt = HashMap<ID, Double>()

    /** Order peers were first heard in: the tie-break. */
    private val ordinals = HashMap<ID, Int>()
    private var nextOrdinal = 0

    /** Whether a newly discovered peer may be connected right away. */
    fun admits(connectedCount: Int): Boolean = connectedCount < maxLinks

    /** Feeds one RSSI sample (dBm). Scan samples of linked peers are ignored. */
    fun observe(id: ID, rssi: Int, source: Source) {
        noteHeard(id)
        if (source == Source.SCAN && id in linkedSince) return
        val sample = rssi.toDouble()
        val previous = averages[id]
        val samples = (previous?.samples ?: 0) + 1
        val weight = maxOf(smoothing, 1.0 / samples)
        averages[id] = Average(weight * sample + (1 - weight) * (previous?.value ?: sample), samples)
    }

    /** The smoothed RSSI of [id], if it has been heard. */
    fun rssi(id: ID): Double? = averages[id]?.value

    /** A link to [id] came up: from now on only READ samples feed its average, and it can't be dropped for [minLinkAge]. */
    fun linkUp(id: ID, now: Double) {
        noteHeard(id)
        linkedSince[id] = now
    }

    /** The link to [id] went down (or a connect to it failed). */
    fun linkDown(id: ID) {
        linkedSince.remove(id)
    }

    /** We backed off from [id] because it has the lower node ID and should connect to us. Only the first time counts. */
    fun deferToPeer(id: ID, now: Double) {
        noteHeard(id)
        if (id !in deferredAt) deferredAt[id] = now
    }

    /** Whether [id] was deferred to at least [lonelyAfter] ago (and so, if a sole path, a candidate again). */
    fun isLonely(id: ID, now: Double): Boolean {
        val since = deferredAt[id] ?: return false
        return now - since >= lonelyAfter
    }

    /** Forgets everything about a peer that has left. */
    fun forget(id: ID) {
        averages.remove(id)
        linkedSince.remove(id)
        deferredAt.remove(id)
        ordinals.remove(id)
        if (challenger?.id == id) challenger = null
    }

    /**
     * One periodic evaluation, first match wins:
     * 1. below the cap: connect the strongest candidate (sole paths first);
     * 2. below [ceiling]: connect the strongest sole-path candidate;
     * 3. over the cap: disconnect the weakest droppable link;
     * 4. at the cap: once the strongest candidate has beaten the weakest
     *    unpinned link by [hysteresisDb] on [winsToSwap] evaluations in a row,
     *    swap it for the weakest droppable link if it beats that too.
     * Droppable: unpinned and at least [minLinkAge] old. Candidates we
     * deferred to are left out until lonely and sole-path. Null when there's
     * nothing to do, or when called again within [evaluationInterval].
     */
    fun evaluate(
        now: Double,
        connected: Set<ID>,
        candidates: Set<ID>,
        pinned: Set<ID> = emptySet(),
        solePath: Set<ID> = emptySet(),
    ): Decision<ID>? {
        lastEvaluation?.let { if (now - it < evaluationInterval) return null }
        lastEvaluation = now
        val eligible = candidates.filterTo(HashSet()) { it !in deferredAt || (isLonely(it, now) && it in solePath) }
        val sole = eligible.intersect(solePath)
        val unpinned = connected - pinned
        val droppable = unpinned.filterTo(HashSet()) { now - (linkedSince[it] ?: now) >= minLinkAge }

        if (admits(connected.size)) {
            val best = strongest(sole) ?: strongest(eligible)
            if (best != null) {
                challenger = null
                return Decision.Connect(best)
            }
        }
        if (connected.size < ceiling) {
            val best = strongest(sole)
            if (best != null) {
                challenger = null
                return Decision.Connect(best)
            }
        }
        if (connected.size > maxLinks) {
            val drop = weakest(droppable)
            if (drop != null) {
                challenger = null
                return Decision.Disconnect(drop)
            }
        }
        val best = strongest(eligible)
        val weakestLink = weakest(unpinned)
        if (best == null || weakestLink == null || !beats(best, weakestLink)) {
            challenger = null
            return null
        }
        val wins = challenger?.takeIf { it.id == best }?.let { it.wins + 1 } ?: 1
        challenger = Challenger(best, wins)
        val drop = weakest(droppable)
        if (wins < winsToSwap || drop == null || !beats(best, drop)) return null
        challenger = null
        return Decision.Swap(drop, best)
    }

    private fun beats(candidate: ID, link: ID): Boolean = strength(candidate) - strength(link) >= hysteresisDb

    private fun strength(id: ID): Double = averages[id]?.value ?: UNKNOWN_RSSI

    private fun ordinal(id: ID): Int = ordinals[id] ?: Int.MAX_VALUE

    /** Equal strengths go to the peer heard first, so a decision never depends on set iteration order. */
    private fun strongest(ids: Set<ID>): ID? =
        ids.maxWithOrNull(compareBy<ID> { strength(it) }.thenByDescending { ordinal(it) })

    private fun weakest(ids: Set<ID>): ID? = ids.minWithOrNull(compareBy<ID> { strength(it) }.thenBy { ordinal(it) })

    private fun noteHeard(id: ID) {
        if (id !in ordinals) ordinals[id] = nextOrdinal++
    }

    companion object {
        /** What an unread peer counts as (the "unavailable" floor). */
        const val UNKNOWN_RSSI = -127.0
    }
}
