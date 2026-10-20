package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Swift `BLEPolicySimTests` (8); the Swift names say "rider", these say member. */
class BlePolicySimTest {
    private val ceiling = LinkSelector<NodeId>().ceiling

    @Test
    fun aHighIdMemberHeardOnlyByBusyLowerNodesIsNotStranded() {
        val sim = BlePolicySim(strandedHighMember)
        sim.run(12)
        assertTrue("links: ${sim.links}", sim.isConnected)
        for (id in sim.ids) assertTrue(sim.centrals(id).size <= ceiling)
    }

    /** The lonely fallback alone rescues it: 9 becomes central to a lower node. */
    @Test
    fun theLonelyFallbackAloneReachesThatMember() {
        val sim = BlePolicySim(strandedHighMember) { LinkSelector(solePathExtra = 0) }
        sim.run(12)
        assertTrue("links: ${sim.links}", sim.isConnected)
        assertTrue(sim.centrals(NodeId(9u)).isNotEmpty())
        for (id in sim.ids) assertTrue(sim.centrals(id).size <= 3)
    }

    /** Without either exception to the cap, 9 is cut off for good — the bug. */
    @Test
    fun withoutTheExceptionsThatMemberIsStranded() {
        val sim = BlePolicySim(strandedHighMember) { LinkSelector(lonelyAfter = Double.POSITIVE_INFINITY, solePathExtra = 0) }
        sim.run(12)
        assertTrue(sim.neighbours(NodeId(9u)).isEmpty())
    }

    @Test
    fun theOnlyBridgeBetweenTwoGroupsIsLinkedBeyondTheCap() {
        val sim = BlePolicySim(bridgedGroups)
        sim.run(12)
        assertTrue("links: ${sim.links}", sim.isConnected)
        assertNotNull(sim.links[BlePolicySim.Pair(NodeId(1u), NodeId(2u))])
        for (id in sim.ids) assertTrue(sim.centrals(id).size <= ceiling)
    }

    @Test
    fun solePathAdmissionAloneBridgesThem() {
        val sim = BlePolicySim(bridgedGroups) { LinkSelector(lonelyAfter = Double.POSITIVE_INFINITY) }
        sim.run(12)
        assertTrue("links: ${sim.links}", sim.isConnected)
    }

    @Test
    fun withoutTheExceptionsTheGroupsStayApart() {
        val sim = BlePolicySim(bridgedGroups) { LinkSelector(lonelyAfter = Double.POSITIVE_INFINITY, solePathExtra = 0) }
        sim.run(12)
        assertFalse(sim.isConnected)
    }

    /**
     * Random groups (seeded): 6–14 members, each pair in range with
     * probability ½ at −90…−45 dBm. Whenever the radios could connect
     * everyone, the links do, within the caps.
     */
    @Test
    fun randomGroupsEndUpConnectedWithinTheCaps() {
        var checked = 0
        for (seed in 1uL..40uL) {
            val rng = SplitMix64(seed)
            val n = rng.nextInt(6..14).toULong()
            val pairs = mutableListOf<Triple<ULong, ULong, Int>>()
            for (a in 1uL until n) {
                for (b in (a + 1uL)..n) if (rng.nextBoolean()) pairs += Triple(a, b, rng.nextInt(-90..-45))
            }
            val sim = BlePolicySim(pairs)
            if (sim.ids.size != n.toInt()) continue // someone hears nobody
            // Could the radios connect everyone at all?
            val inRange = BlePolicySim(pairs)
            for ((a, b, _) in pairs) inRange.links[BlePolicySim.Pair(NodeId(a), NodeId(b))] = NodeId(a)
            if (!inRange.isConnected) continue
            checked += 1
            sim.run(20)
            assertTrue("seed $seed: ${sim.links}", sim.isConnected)
            for (id in sim.ids) assertTrue("seed $seed", sim.centrals(id).size <= ceiling)
        }
        println("BLE policy: $checked random connectable groups, all connected")
        assertTrue(checked >= 20)
    }

    /** Once both groups are joined, the extra links stay put: no churn. */
    @Test
    fun joinedGroupsSettle() {
        val sim = BlePolicySim(bridgedGroups)
        sim.run(12)
        val settled = HashMap(sim.links)
        sim.run(30)
        assertEquals(settled, sim.links)
    }

    companion object {
        /**
         * Nodes 1–6 hear each other strongly; node 9 hears only 1, 2 and 3,
         * weakly. Every one of 1–3 has three stronger higher-ID peers to be
         * central to, and 9 is higher than all of them.
         */
        val strandedHighMember: List<Triple<ULong, ULong, Int>> = buildList {
            for (a in 1uL..5uL) for (b in (a + 1uL)..6uL) add(Triple(a, b, -50 - b.toInt()))
            add(Triple(1uL, 9uL, -85))
            add(Triple(2uL, 9uL, -86))
            add(Triple(3uL, 9uL, -87))
        }

        /**
         * Two groups of four, each fully linked and each node at its cap,
         * with one weak bridge between node 1 ({1, 5, 6, 7}) and node 2
         * ({2, 3, 4, 8}): the only path between the groups.
         */
        val bridgedGroups: List<Triple<ULong, ULong, Int>> = buildList {
            for (group in listOf(listOf(1uL, 5uL, 6uL, 7uL), listOf(2uL, 3uL, 4uL, 8uL))) {
                for ((i, a) in group.withIndex()) for (b in group.drop(i + 1)) add(Triple(a, b, -50))
            }
            add(Triple(1uL, 2uL, -90))
        }
    }
}
