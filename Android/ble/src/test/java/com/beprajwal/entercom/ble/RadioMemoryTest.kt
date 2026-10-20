package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the BLE radios remember about peers, and for how long (Swift `RadioMemoryTests`, 11). */
class RadioMemoryTest {
    // Other loops' phones (BleTransport)

    @Test
    fun aForeignPhoneIsIgnoredForThirtySeconds() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("a", now = 0.0)
        assertTrue(foreign.contains("a", 1.0))
        assertTrue(foreign.contains("a", ForeignPeers.TTL - 1))
        assertFalse(foreign.contains("a", ForeignPeers.TTL + 1))
        assertFalse(foreign.contains("b", 1.0))
        assertEquals(30.0, ForeignPeers.TTL, 0.0)
    }

    @Test
    fun aPhoneThatJoinedOurLoopIsForgottenAtOnce() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("peripheral-a", NodeId(7u), 0.0)
        foreign.insert("b", NodeId(8u), 0.0)
        // The same phone writes CTRL with our tag as a central (another
        // address for it): matched by its node.
        assertEquals(listOf("peripheral-a"), foreign.clear("central-a", NodeId(7u)))
        assertFalse(foreign.contains("peripheral-a", 1.0))
        assertTrue(foreign.contains("b", 1.0))
        // By its address too, node or not.
        foreign.insert("c", now = 2.0)
        assertEquals(listOf("c"), foreign.clear("c", null))
        assertFalse(foreign.contains("c", 3.0))
        assertTrue(foreign.clear("nobody", NodeId(9u)).isEmpty())
        assertEquals(1, foreign.count)
    }

    @Test
    fun expiredEntriesTakeTheirNodesWithThem() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("a", NodeId(7u), 0.0)
        foreign.insert("b", now = ForeignPeers.TTL + 1)
        // "a" expired: a clear by its node finds nothing.
        assertTrue(foreign.clear("x", NodeId(7u)).isEmpty())
    }

    @Test
    fun aPhoneFoundForeignAgainIsLeftAloneLonger() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("a", now = 0.0)
        assertFalse(foreign.contains("a", 31.0)) // 30 s
        foreign.insert("a", now = 40.0)
        assertTrue(foreign.contains("a", 40.0 + 119))
        assertFalse(foreign.contains("a", 40.0 + 121)) // then 2 min
        foreign.insert("a", now = 200.0)
        assertTrue(foreign.contains("a", 200.0 + 599))
        assertFalse(foreign.contains("a", 200.0 + 601)) // then 10 min
        foreign.insert("a", now = 700.0) // within 10 min of the last strike
        assertTrue(foreign.contains("a", 700.0 + 599)) // and stays there
        assertFalse(foreign.contains("a", 700.0 + 601))
        // Other phones start at 30 s.
        foreign.insert("b", now = 700.0)
        assertFalse(foreign.contains("b", 731.0))
    }

    @Test
    fun strikesOlderThanTenMinutesArePruned() {
        val foreign = ForeignPeers<Int>(1u)
        for (i in 0 until 100) foreign.insert(i, now = 0.0)
        assertEquals(100, foreign.strikeCount)
        foreign.insert(1000, now = 10.0 * 60 + 1)
        assertEquals(1, foreign.strikeCount) // the old ones don't pile up all ride
        // A phone seen foreign long ago starts over at 30 s.
        foreign.insert(5, now = 2000.0)
        foreign.insert(5, now = 2000.0 + 10 * 60 + 1)
        assertFalse(foreign.contains(5, 2000.0 + 10 * 60 + 32))
    }

    @Test
    fun clearingAPhoneResetsItsBackOff() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("a", now = 0.0)
        foreign.insert("a", now = 40.0)
        foreign.clear("a", null)
        foreign.insert("a", now = 100.0)
        assertFalse(foreign.contains("a", 131.0)) // back to 30 s
    }

    @Test
    fun aCtrlWriteWithOurTagUnignoresOnlyWhatWasForeign() {
        // Node 7's phone: one address marked foreign (old loop's tag),
        // another ignored by the normal back-off (7 should be central).
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("p-foreign", NodeId(7u), 0.0)
        val ignored = mutableSetOf("p-foreign", "p-backoff", "other")
        ForeignPeers.forgetJoined("central-7", NodeId(7u), foreign, ignored)
        assertFalse(foreign.contains("p-foreign", 1.0))
        assertEquals(setOf("p-backoff", "other"), ignored) // the back-off stays, no reconnect loop
    }

    @Test
    fun aNewLoopTagForgetsEveryForeignPhone() {
        val foreign = ForeignPeers<String>(1u)
        foreign.insert("a", now = 0.0)
        foreign.note(1u)
        assertTrue(foreign.contains("a", 1.0))
        // UTC midnight (or a new loop): yesterday's strangers may match now.
        foreign.note(2u)
        assertFalse(foreign.contains("a", 1.0))
    }

    @Test
    fun expiredEntriesAreDropped() {
        val foreign = ForeignPeers<Int>(null)
        for (i in 0 until 100) foreign.insert(i, now = 0.0)
        foreign.insert(1000, now = ForeignPeers.TTL + 1)
        assertEquals(1, foreign.count)
    }

    // Advertisements read (the pairing radio's joiner, A4)

    @Test
    fun aProbedPhoneIsReadAgainAfterFifteenSeconds() {
        val probes = ProbeLog<String>()
        assertTrue(probes.shouldProbe("a", 0.0))
        assertFalse(probes.shouldProbe("a", 1.0))
        assertFalse(probes.shouldProbe("a", ProbeLog.TTL - 0.5))
        // A new code on the same phone gets read.
        assertTrue(probes.shouldProbe("a", ProbeLog.TTL + 0.5))
        assertFalse(probes.shouldProbe("a", ProbeLog.TTL + 1))
        assertEquals(15.0, ProbeLog.TTL, 0.0)
    }

    @Test
    fun aFailedProbeCanBeRetriedAtOnce() {
        val probes = ProbeLog<String>()
        assertTrue(probes.shouldProbe("a", 0.0))
        probes.forget("a")
        assertTrue(probes.shouldProbe("a", 0.1))
    }
}
