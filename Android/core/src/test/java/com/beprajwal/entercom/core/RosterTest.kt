package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from RosterTests.swift. */
class RosterTest {
    private val me = NodeId(1u)
    private val bob = NodeId(2u)
    private val cara = NodeId(3u)

    @Test
    fun heardInsertsThenUpdates() {
        val roster = Roster(me)
        roster.heard(bob, "Bob", 2, 5.0)
        assertEquals(listOf(RosterEntry(bob, "Bob", 2, 5.0)), roster.entries(5.0))
        roster.heard(bob, null, 1, 7.0)
        assertEquals(listOf(RosterEntry(bob, "Bob", 1, 7.0)), roster.entries(7.0))
        roster.heard(bob, "Robert", 3, 8.0)
        assertEquals(listOf(RosterEntry(bob, "Robert", 1, 8.0)), roster.entries(8.0))
    }

    @Test
    fun nodeHeardWithoutANameHasNone() {
        val roster = Roster(me)
        roster.heard(bob, null, 4, 0.0)
        assertEquals(listOf<String?>(null), roster.entries(0.0).map { it.name })
    }

    @Test
    fun localNodeIsNeverStored() {
        val roster = Roster(me)
        roster.heard(me, "Me", 1, 0.0)
        assertTrue(roster.entries(0.0).isEmpty())
    }

    @Test
    fun segmentBoundaries() {
        val roster = Roster(me)
        roster.heard(bob, "Bob", 1, 100.0)
        assertEquals(15.0, Roster.FRESH_AGE, 0.0)
        assertEquals(4, roster.segments(bob, 100.0))
        assertEquals(4, roster.segments(bob, 114.9))
        assertEquals(2, roster.segments(bob, 115.0))
        assertEquals(2, roster.segments(bob, 160.0))
        assertEquals(1, roster.segments(bob, 160.1))
        assertNull(roster.segments(cara, 100.0))
        assertEquals(1, RosterEntry(bob, null, 1, 0.0).segments(61.0))
    }

    @Test
    fun sweepRemovesEntriesOlderThanFiveMinutes() {
        val roster = Roster(me)
        roster.heard(bob, "Bob", 1, 0.0)
        roster.heard(cara, "Cara", 1, 100.0)
        assertFalse(roster.sweep(300.0))
        assertEquals(2, roster.entries(300.0).size)
        assertTrue(roster.sweep(300.5))
        assertEquals(listOf(cara), roster.entries(300.5).map { it.nodeId })
        assertFalse(roster.sweep(300.5))
    }

    @Test
    fun entriesSortByHopsThenNameThenNode() {
        val roster = Roster(me)
        roster.heard(NodeId(10u), "Zed", 1, 0.0)
        roster.heard(NodeId(11u), "Amy", 2, 0.0)
        roster.heard(NodeId(12u), "Ben", 1, 0.0)
        roster.heard(NodeId(13u), null, 1, 0.0)
        roster.heard(NodeId(ULong.MAX_VALUE), "Ben", 1, 0.0)
        assertEquals(
            listOf(NodeId(13u), NodeId(12u), NodeId(ULong.MAX_VALUE), NodeId(10u), NodeId(11u)),
            roster.entries(0.0).map { it.nodeId },
        )
    }

    @Test
    fun entriesHideStaleButUnsweptNodes() {
        val roster = Roster(me)
        roster.heard(bob, "Bob", 1, 0.0)
        assertTrue(roster.entries(301.0).isEmpty())
    }

    @Test
    fun moreHopsWaitUntilTheShorterPathGoesStale() {
        val roster = Roster(me)
        roster.heard(bob, "Bob", 2, 0.0)
        roster.heard(bob, null, 4, 10.0)
        assertEquals(2, roster.entries(10.0).first().hops)
        assertEquals(10.0, roster.entries(10.0).first().lastHeard, 0.0)
        roster.heard(bob, null, 4, 15.0)
        assertEquals(2, roster.entries(15.0).first().hops)
        roster.heard(bob, null, 4, 15.5)
        assertEquals(4, roster.entries(15.5).first().hops)
        roster.heard(bob, null, 4, 25.0)
        roster.heard(bob, null, 5, 35.0)
        assertEquals(4, roster.entries(35.0).first().hops)
    }

    @Test
    fun rosterKeepsAtMost64EvictingTheLongestSilent() {
        val roster = Roster(me)
        assertEquals(64, Roster.MAX_ENTRIES)
        for (i in 0 until 64) roster.heard(NodeId((100 + i).toULong()), null, 1, i.toDouble())
        roster.heard(NodeId(100u), null, 1, 64.0)
        assertEquals(64, roster.entries(64.0).size)
        roster.heard(NodeId(999u), null, 1, 65.0)
        val ids = roster.entries(65.0).map { it.nodeId }.toSet()
        assertEquals(64, ids.size)
        assertTrue(NodeId(999u) in ids)
        assertTrue(NodeId(100u) in ids)
        assertFalse(NodeId(101u) in ids)
    }

    @Test
    fun constantsMatchIos() {
        assertEquals(300.0, Roster.MAX_AGE, 0.0)
        assertEquals(10.0, Roster.PRESENCE_INTERVAL_SECONDS, 0.0)
    }
}
