package com.beprajwal.entercom.ble

import com.beprajwal.entercom.ble.LinkSelector.Decision
import com.beprajwal.entercom.ble.LinkSelector.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec §3: which BLE peers to hold central links to (Swift `LinkSelectorTests`, 25). */
class LinkSelectorTest {
    private fun connect(id: String) = Decision.Connect(id)

    private fun swap(drop: String, add: String) = Decision.Swap(drop, add)

    // Smoothing, minimum link age, two wins

    @Test
    fun defaults() {
        val s = LinkSelector<String>()
        assertEquals(3, s.maxLinks)
        assertEquals(6, s.hysteresisDb)
        assertEquals(10.0, s.evaluationInterval, 0.0)
        assertEquals(0.3, s.smoothing, 0.0)
        assertEquals(45.0, s.minLinkAge, 0.0)
        assertEquals(2, s.winsToSwap)
        assertEquals(25.0, s.lonelyAfter, 0.0)
        assertEquals(5, s.ceiling)
    }

    @Test
    fun admitsNewLinksOnlyBelowTheCap() {
        val s = LinkSelector<String>()
        assertTrue(s.admits(0))
        assertTrue(s.admits(2))
        assertFalse(s.admits(3))
        assertFalse(s.admits(4))
    }

    @Test
    fun belowTheCapConnectsTheStrongestCandidate() {
        assertEquals(connect("c"), step(bare(), 0.0, mapOf("a" to -60), mapOf("b" to -80, "c" to -70)))
    }

    @Test
    fun nothingToDoWithoutCandidates() {
        assertNull(step(bare(), 0.0, mapOf("a" to -90, "b" to -90, "c" to -90), emptyMap()))
    }

    @Test
    fun atTheCapSwapsOnlyWhenACandidateBeatsTheWeakestBySixDecibels() {
        val connected = mapOf("a" to -60, "b" to -70, "c" to -80)
        assertNull(step(bare(), 0.0, connected, mapOf("d" to -75))) // 5 dB better
        assertEquals(swap("c", "d"), step(bare(), 0.0, connected, mapOf("d" to -74, "e" to -90)))
    }

    @Test
    fun swapPicksTheStrongestCandidate() {
        assertEquals(swap("c", "e"), step(bare(), 0.0, mapOf("a" to -60, "b" to -70, "c" to -80), mapOf("d" to -72, "e" to -50)))
    }

    @Test
    fun pinnedLinksAreNeverDropped() {
        val connected = mapOf("a" to -60, "b" to -70, "c" to -90)
        // c is someone's only path: compare against the weakest unpinned link instead.
        assertEquals(swap("b", "d"), step(bare(), 0.0, connected, mapOf("d" to -64), pinned = setOf("c")))
        assertNull(step(bare(), 0.0, connected, mapOf("d" to -40), pinned = setOf("a", "b", "c")))
    }

    @Test
    fun evaluatesAtMostOncePerInterval() {
        val s = bare()
        val connected = mapOf("a" to -60, "b" to -70, "c" to -80)
        assertNull(step(s, 100.0, connected, emptyMap()))
        assertNull(step(s, 105.0, connected, mapOf("d" to -40))) // too soon
        assertEquals(swap("c", "d"), step(s, 110.0, connected, mapOf("d" to -40)))
    }

    @Test
    fun numbersAreInjectable() {
        val s = bare(maxLinks = 2, hysteresisDb = 10, evaluationInterval = 1.0)
        assertFalse(s.admits(2))
        assertNull(step(s, 0.0, mapOf("a" to -60, "b" to -70), mapOf("c" to -61)))
        assertEquals(swap("b", "c"), step(s, 1.0, mapOf("a" to -60, "b" to -70), mapOf("c" to -60)))
    }

    /** After a swap, the dropped peer is a candidate ≥ 6 dB weaker than the link that replaced it. */
    @Test
    fun aSwapIsNotUndoneByTheSameReadings() {
        val s = bare()
        val rssi = mapOf("a" to -60, "b" to -65, "c" to -85, "d" to -70)
        assertEquals(swap("c", "d"), step(s, 0.0, rssi - "d", mapOf("d" to -70)))
        assertNull(step(s, 10.0, rssi - "c", mapOf("c" to -85)))
    }

    @Test
    fun rssiIsAnExponentialAverage() {
        val s = LinkSelector<String>()
        assertNull(s.rssi("x"))
        s.observe("x", -70, Source.SCAN) // the first sample seeds it
        assertEquals(-70.0, s.rssi("x")!!, 0.0)
        // A plain mean while 1/n is above the 0.3 weight…
        s.observe("x", -60, Source.SCAN)
        assertEquals(-65.0, s.rssi("x")!!, 1e-9)
        s.observe("x", -80, Source.SCAN)
        assertEquals(-70.0, s.rssi("x")!!, 1e-9)
        // …then 0.3 × −60 + 0.7 × −70.
        s.observe("x", -60, Source.SCAN)
        assertEquals(-67.0, s.rssi("x")!!, 1e-9)
    }

    /** Scan RSSI of a linked peer comes from its advertising; the connection's own reading is the one used. */
    @Test
    fun linkedPeersIgnoreScanReadings() {
        val s = LinkSelector<String>()
        s.observe("a", -60, Source.SCAN)
        s.linkUp("a", 0.0)
        s.observe("a", -95, Source.SCAN)
        assertEquals(-60.0, s.rssi("a")!!, 0.0)
        s.observe("a", -50, Source.READ)
        assertEquals(-55.0, s.rssi("a")!!, 1e-9)
        s.linkDown("a")
        s.observe("a", -70, Source.SCAN)
        assertEquals(-60.0, s.rssi("a")!!, 1e-9)
    }

    @Test
    fun aNewLinkIsNotDroppedBeforeItsMinimumAge() {
        val s = LinkSelector<String>(smoothing = 1.0, winsToSwap = 1)
        for (id in listOf("a", "b", "c")) s.linkUp(id, 0.0)
        val connected = mapOf("a" to -60, "b" to -62, "c" to -80)
        assertNull(step(s, 10.0, connected, mapOf("d" to -50)))
        assertNull(step(s, 40.0, connected, mapOf("d" to -50)))
        assertEquals(swap("c", "d"), step(s, 50.0, connected, mapOf("d" to -50)))
    }

    @Test
    fun aYoungLinkIsSkippedForAnOlderWeakOne() {
        val s = LinkSelector<String>(smoothing = 1.0, winsToSwap = 1)
        s.linkUp("a", 0.0)
        s.linkUp("b", 0.0)
        s.linkUp("c", 40.0) // weakest, but only 10 s old
        assertEquals(swap("b", "d"), step(s, 50.0, mapOf("a" to -60, "b" to -70, "c" to -90), mapOf("d" to -55)))
    }

    @Test
    fun aCandidateMustWinTwiceInARow() {
        val s = LinkSelector<String>(smoothing = 1.0, minLinkAge = 0.0)
        val connected = mapOf("a" to -60, "b" to -62, "c" to -80)
        assertNull(step(s, 0.0, connected, mapOf("d" to -60))) // first win
        assertNull(step(s, 10.0, connected, mapOf("d" to -78))) // lost: streak reset
        assertNull(step(s, 20.0, connected, mapOf("d" to -60))) // first win again
        assertEquals(swap("c", "d"), step(s, 30.0, connected, mapOf("d" to -60)))
    }

    @Test
    fun aDifferentWinnerRestartsTheStreak() {
        val s = LinkSelector<String>(smoothing = 1.0, minLinkAge = 0.0)
        val connected = mapOf("a" to -60, "b" to -62, "c" to -80)
        assertNull(step(s, 0.0, connected, mapOf("d" to -60, "e" to -70)))
        assertNull(step(s, 10.0, connected, mapOf("d" to -70, "e" to -60)))
        assertEquals(swap("c", "e"), step(s, 20.0, connected, mapOf("d" to -70, "e" to -60)))
    }

    /** Two groups of three at about the same strength, every reading off by up to ±5 dB: over 60 evaluations at most one swap. */
    @Test
    fun noisySimilarGroupsDoNotFlap() {
        val truth = mapOf("a" to -70, "b" to -71, "c" to -70, "d" to -71, "e" to -70, "f" to -70)
        var worst = 0
        for (seed in 1uL..20uL) {
            val s = LinkSelector<String>()
            for (id in listOf("a", "b", "c")) s.linkUp(id, -100.0)
            val run = simulate(s, truth, setOf("a", "b", "c"), evaluations = 60, noise = 5, seed = seed)
            assertTrue("seed $seed: ${run.log}", run.swaps <= 1)
            worst = maxOf(worst, run.swaps)
        }
        // The same readings through the bare rule (no smoothing, no age, one win) flap.
        val bare = bare()
        for (id in listOf("a", "b", "c")) bare.linkUp(id, -100.0)
        val flapping = simulate(bare, truth, setOf("a", "b", "c"), evaluations = 60, noise = 5, seed = 1uL)
        println("noisy groups: worst $worst swaps over 60 evaluations; bare rule: ${flapping.swaps}")
        assertTrue(flapping.swaps > 1)
    }

    /**
     * A peer 10 dB stronger than the weakest link, through the same noise,
     * still takes its place within three evaluations once the link is old
     * enough to drop, in at least 95 % of 50 seeded runs.
     */
    @Test
    fun aGenuinelyStrongerCandidateStillSwapsPromptly() {
        val truth = mapOf("a" to -60, "b" to -62, "c" to -70, "d" to -60)
        var prompt = 0
        val seeds = 50
        for (seed in 1uL..seeds.toULong()) {
            val s = LinkSelector<String>()
            for (id in listOf("a", "b", "c")) s.linkUp(id, 0.0)
            val run = simulate(s, truth, setOf("a", "b", "c"), evaluations = 12, noise = 5, seed = seed)
            assertEquals("seed $seed: ${run.log}", listOf(swap("c", "d")), run.log.map { it.second })
            val at = run.log.firstOrNull()?.first ?: continue
            assertTrue("seed $seed: dropped a link younger than the minimum age", at >= 45)
            if (at <= 70) prompt += 1
        }
        println("10 dB stronger candidate: swapped within 3 evaluations of the minimum age in $prompt/$seeds runs")
        assertTrue(prompt * 100 >= seeds * 95)
    }

    // Lonely fallback and sole-path admission

    @Test
    fun aLonelyCandidateIsAdmittedAfterTheWait() {
        val s = bare()
        s.deferToPeer("low", 0.0)
        assertFalse(s.isLonely("low", 24.0))
        assertTrue(s.isLonely("low", 25.0))
        assertNull(step(s, 10.0, emptyMap(), mapOf("low" to -60), solePath = setOf("low")))
        assertNull(step(s, 20.0, emptyMap(), mapOf("low" to -60), solePath = setOf("low")))
        assertEquals(connect("low"), step(s, 30.0, emptyMap(), mapOf("low" to -60), solePath = setOf("low")))
    }

    @Test
    fun aLonelyPeerReachableAnotherWayStaysDeferred() {
        val s = bare()
        s.deferToPeer("low", 0.0)
        assertNull(step(s, 30.0, emptyMap(), mapOf("low" to -60)))
    }

    @Test
    fun deferringAgainKeepsTheFirstTime() {
        val s = bare()
        s.deferToPeer("low", 0.0)
        s.deferToPeer("low", 20.0)
        assertTrue(s.isLonely("low", 25.0))
    }

    @Test
    fun aDeferredPeerStillWaitsWhileOthersConnect() {
        val s = bare()
        s.deferToPeer("low", 0.0)
        assertEquals(connect("high"), step(s, 10.0, emptyMap(), mapOf("low" to -40, "high" to -80), solePath = setOf("low")))
    }

    @Test
    fun aSolePathCandidateIsAdmittedBeyondTheCapUpToTheCeiling() {
        // Links all younger than the minimum age, so none is trimmed meanwhile.
        val s = LinkSelector<String>(smoothing = 1.0, winsToSwap = 1)
        for (id in listOf("a", "b", "c")) s.linkUp(id, 0.0)
        val connected = mutableMapOf("a" to -50, "b" to -50, "c" to -50)
        assertNull(step(s, 0.0, connected, mapOf("x" to -90, "y" to -88, "z" to -85)))
        val sole = setOf("x", "y", "z")
        assertEquals(connect("z"), step(s, 10.0, connected, mapOf("x" to -90, "y" to -88, "z" to -85), solePath = sole))
        connected["z"] = -85
        // Once linked, a sole path is pinned.
        assertEquals(connect("y"), step(s, 20.0, connected, mapOf("x" to -90, "y" to -88), pinned = setOf("z"), solePath = sole))
        connected["y"] = -88
        assertNull(step(s, 30.0, connected, mapOf("x" to -90), pinned = setOf("y", "z"), solePath = sole))
    }

    @Test
    fun belowTheCapASolePathCandidateGoesFirst() {
        assertEquals(connect("x"), step(bare(), 0.0, emptyMap(), mapOf("x" to -90, "y" to -50), solePath = setOf("x")))
    }

    @Test
    fun overTheCapTheWeakestDroppableLinkIsLetGo() {
        val s = LinkSelector<String>(smoothing = 1.0)
        for (id in listOf("a", "b", "c")) s.linkUp(id, 0.0)
        s.linkUp("x", 30.0)
        val connected = mapOf("a" to -50, "b" to -55, "c" to -60, "x" to -90)
        // x is still sole-path (pinned); c is the weakest of the rest.
        assertEquals(Decision.Disconnect("c"), step(s, 50.0, connected, emptyMap(), pinned = setOf("x")))
        // Too young or pinned: nothing goes.
        val t = LinkSelector<String>(smoothing = 1.0)
        for (id in listOf("a", "b", "c", "x")) t.linkUp(id, 30.0)
        assertNull(step(t, 50.0, connected, emptyMap(), pinned = setOf("x")))
    }

    companion object {
        /** No smoothing, no minimum link age, a single win swaps: the bare cap-and-hysteresis rule. */
        fun bare(maxLinks: Int = 3, hysteresisDb: Int = 6, evaluationInterval: Double = 10.0) = LinkSelector<String>(
            maxLinks = maxLinks, hysteresisDb = hysteresisDb, evaluationInterval = evaluationInterval,
            smoothing = 1.0, minLinkAge = 0.0, winsToSwap = 1,
        )

        /** Feeds one reading per peer (connected: READ; candidates: SCAN, in key order), then evaluates. */
        fun step(
            s: LinkSelector<String>,
            now: Double,
            connected: Map<String, Int>,
            candidates: Map<String, Int>,
            pinned: Set<String> = emptySet(),
            solePath: Set<String> = emptySet(),
        ): Decision<String>? {
            for ((id, rssi) in connected.toSortedMap()) s.observe(id, rssi, Source.READ)
            for ((id, rssi) in candidates.toSortedMap()) s.observe(id, rssi, Source.SCAN)
            return s.evaluate(now, connected.keys, candidates.keys, pinned, solePath)
        }

        class Run(val swaps: Int, val linked: Set<String>, val log: List<Pair<Double, Decision<String>>>)

        /** Runs evaluations 10 s apart over peers whose true RSSI is [truth], each reading off by up to ±[noise] dB (seeded). */
        fun simulate(
            s: LinkSelector<String>,
            truth: Map<String, Int>,
            initial: Set<String>,
            start: Double = 0.0,
            evaluations: Int,
            noise: Int,
            seed: ULong,
        ): Run {
            val rng = SplitMix64(seed)
            val linked = initial.toMutableSet()
            val log = mutableListOf<Pair<Double, Decision<String>>>()
            for (i in 0 until evaluations) {
                val now = start + i * 10.0
                val connected = mutableMapOf<String, Int>()
                val candidates = mutableMapOf<String, Int>()
                for ((id, value) in truth.toSortedMap()) {
                    val reading = value + rng.nextInt(-noise..noise)
                    if (id in linked) connected[id] = reading else candidates[id] = reading
                }
                val d = step(s, now, connected, candidates) ?: continue
                log += now to d
                when (d) {
                    is Decision.Connect -> {
                        linked += d.id
                        s.linkUp(d.id, now)
                    }
                    is Decision.Swap -> {
                        linked -= d.drop
                        s.linkDown(d.drop)
                        linked += d.connect
                        s.linkUp(d.connect, now)
                    }
                    is Decision.Disconnect -> {
                        linked -= d.id
                        s.linkDown(d.id)
                    }
                }
            }
            return Run(log.count { it.second is Decision.Swap }, linked, log)
        }
    }
}
