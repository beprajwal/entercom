package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.google.crypto.tink.subtle.Ed25519Sign
import org.junit.Assert.*
import org.junit.Test

/** The sixteen Swift LoopLibraryTests, plus immutable-snapshot regressions. */
class LoopLibraryTest {
    private val id = LoopFixtures.loopId

    @Test fun addingALoopPutsItOnAirAndKeepsTheOthersSaved() {
        val empty = LoopLibrary()
        assertNull(empty.active)
        val first = empty.add(LoopFixtures.memberLoop, at(0))
        assertEquals(id, first.activeId)
        assertEquals(at(0), first.active!!.joinedAtMillis)
        val library = first.add(trek(), at(5))
        assertEquals(trek().loopId, library.activeId)
        assertEquals(listOf(id, trek().loopId), library.saved.map { it.loop.loopId })
        assertEquals(at(5), library.saved(id)!!.lastOnAirMillis)
        assertNull(library.active!!.lastOnAirMillis)
    }

    @Test fun switchingRemembersWhenTheOldOneWasLastOnAir() {
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0)).add(trek(), at(5))
        val switched = library.activate(id, at(9))
        assertEquals(id, switched.activeId)
        assertEquals(at(9), switched.saved(trek().loopId)!!.lastOnAirMillis)
        assertSame(switched, switched.activate(unknownId, at(10)))
        assertEquals(id, switched.activeId)
    }

    @Test fun joiningASavedLoopAgainKeepsItsHistoryAndNewestConfig() {
        val edited = LoopFixtures.memberLoop.also { it.config = it.config.edited(NodeId(9u), name = "EDITED") }
        val library = LoopLibrary().add(edited, at(0)).noteMembers(listOf("CY"), id)
            .add(trek(), at(1)).add(LoopFixtures.memberLoop, at(2))
        assertEquals(2, library.saved.size)
        assertEquals(id, library.activeId)
        assertEquals(edited.config, library.active!!.loop.config)
        assertEquals(at(0), library.active!!.joinedAtMillis)
        assertEquals(listOf("CY"), library.active!!.membersSeen)
    }

    @Test fun membersSeenAccumulateOnceEach() {
        val initial = LoopLibrary().add(LoopFixtures.memberLoop, at(0))
        val first = initial.noteMembers(listOf("ANA", "BO"), id)
        assertNotEquals(initial, first)
        val repeats = first.noteMembers(listOf("bo", "ANA", "", "  "), id)
        assertSame(first, repeats)
        val newcomer = repeats.noteMembers(listOf("CY"), id)
        assertNotEquals(repeats, newcomer)
        assertEquals(listOf("ANA", "BO", "CY"), newcomer.active!!.membersSeen)
        assertSame(newcomer, newcomer.noteMembers(listOf("DI"), unknownId))
    }

    @Test fun leavingMovesTheLoopToPastWithoutItsKey() {
        val library = LoopLibrary().add(trek(), at(0)).add(LoopFixtures.memberLoop, at(1))
            .noteMembers(listOf("ANA", "BO"), id).retire(id, PastReason.Left, at(30))
        val past = library.past.single()
        assertNull(library.activeId)
        assertEquals(listOf(trek().loopId), library.saved.map { it.loop.loopId })
        assertEquals(listOf(past), library.past)
        assertEquals(id, past.loopId)
        assertEquals("SUNDAY RIDE", past.name)
        assertEquals(TemplateId.RIDE, past.templateId)
        assertEquals(LoopTemplate.RIDE.keys, past.keys)
        assertEquals("ANA", past.starterName)
        assertFalse(past.startedByYou)
        assertEquals(at(1), past.joinedAtMillis)
        assertEquals(at(30), past.endedAtMillis)
        assertEquals(PastReason.Left, past.reason)
        assertEquals(listOf("ANA", "BO"), past.members)
        assertEquals(LoopTemplate.RIDE, past.template)
        assertFalse(past.wasEnded)
        assertSame(library, library.retire(id, PastReason.Left, at(31)))
    }

    @Test fun pastIsNewestFirstAndCanBeRemoved() {
        val trek = trek()
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0)).add(trek, at(1))
            .retire(id, PastReason.Left, at(2)).retire(trek.loopId, PastReason.EndedBy("BO"), at(3))
        assertEquals(listOf(trek.loopId, id), library.past.map { it.loopId })
        assertTrue(library.past.first().startedByYou)
        val removed = library.removePast(trek.loopId)
        assertEquals(listOf(id), removed.past.map { it.loopId })
    }

    @Test fun aValidEndMovesTheLoopToPastEndedByTheStarter() {
        val library = LoopLibrary().add(trek(), at(0)).add(LoopFixtures.memberLoop, at(1))
        val end = LoopEndMessage.payload(LoopFixtures.starterLoop, at(20))
        val ended = library.applyEnd(end, id)
        val past = ended.past.single()
        assertEquals(PastReason.EndedBy("ANA"), past.reason)
        assertEquals(at(20), past.endedAtMillis)
        assertTrue(past.wasEnded)
        assertNull(ended.activeId)
        assertEquals(listOf(trek().loopId), ended.saved.map { it.loop.loopId })
        assertSame(ended, ended.applyEnd(end, id))
    }

    @Test fun aForgedEndChangesNothing() {
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0))
        val before = LoopLibrary(library.saved, library.activeId, library.past, library.endedLoopIds)
        val forged = id.bytes + ByteArray(8) + Ed25519Sign(ByteArray(32) { (0x70 + it).toByte() })
            .sign(LoopEndMessage.signedBytes(id, 0u))
        val rejection = assertThrows(LoopEndRejectionException::class.java) { library.applyEnd(forged, id) }
        assertEquals(LoopEndRejection.BAD_SIGNATURE, rejection.rejection)
        assertEquals(before, library)
        val v1 = LoopLibrary().add(LoopFixtures.loop, at(0))
        val genuine = LoopEndMessage.payload(LoopFixtures.starterLoop, at(1))
        val noStarter = assertThrows(LoopEndRejectionException::class.java) { v1.applyEnd(genuine, id) }
        assertEquals(LoopEndRejection.NO_STARTER, noStarter.rejection)
        assertNotNull(v1.active)
    }

    @Test fun anEndedLoopCannotBeJoinedAgainButALeftOneCan() {
        val ended = LoopLibrary().add(LoopFixtures.memberLoop, at(0)).retire(id, PastReason.EndedBy("ANA"), at(1))
        assertEnded { ended.add(LoopFixtures.memberLoop, at(2)) }
        assertTrue(ended.saved.isEmpty())
        val trek = trek()
        val rejoined = ended.add(trek, at(3)).retire(trek.loopId, PastReason.Left, at(4)).add(trek, at(5))
        assertEquals(trek.loopId, rejoined.activeId)
        assertEquals(listOf(id), rejoined.past.map { it.loopId })
    }

    @Test fun anEndedLoopStaysRefusedAfterRemoveFromHistory() {
        val end = LoopEndMessage.payload(LoopFixtures.starterLoop, at(1))
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0)).applyEnd(end, id).removePast(id)
        assertTrue(library.past.isEmpty())
        assertTrue(library.hasEnded(id))
        assertEnded { library.add(LoopFixtures.memberLoop, at(2)) }
        val trek = trek()
        val left = library.add(trek, at(3)).retire(trek.loopId, PastReason.Left, at(4)).removePast(trek.loopId)
        assertFalse(left.hasEnded(trek.loopId))
    }

    @Test fun endedIdsAlsoComeFromPast() {
        val library = LoopLibrary(past = listOf(
            PastLoop(id, "A", TemplateId.RIDE, emptyList(), "ANA", false, at(0), at(0), PastReason.EndedBy("ANA"), emptyList()),
            PastLoop(trek().loopId, "B", TemplateId.TREK, emptyList(), null, false, at(0), at(0), PastReason.Left, emptyList()),
        ))
        assertEquals(setOf(id), library.endedLoopIds)
        assertNull(library.past.first().template)
    }

    @Test fun aV1LoopAdoptsTheStarterFromALaterInviteWithTheSameKey() {
        val v1 = LoopLibrary().add(LoopFixtures.loop, at(0))
        assertNull(v1.active!!.loop.starter)
        val adopted = v1.noteNodes(listOf(LoopFixtures.starterNode), id).add(LoopFixtures.memberLoop, at(1))
        assertEquals(LoopFixtures.starter, adopted.active!!.loop.starter)
        assertFalse(adopted.active!!.loop.isStarter)
        assertEquals(at(0), adopted.active!!.joinedAtMillis)
        val end = LoopEndMessage.payload(LoopFixtures.starterLoop, at(2))
        assertNotNull(adopted.applyEnd(end, id).past.single())
    }

    @Test fun aStarterNeverHeardOnTheLoopIsNotAdopted() {
        val library = LoopLibrary().add(LoopFixtures.loop, at(0)).noteNodes(listOf(NodeId(42u)), id)
            .add(LoopFixtures.memberLoop, at(1))
        assertNull(library.active!!.loop.starter)
    }

    @Test fun aStarterFromAnInviteWithAnotherKeyIsNotAdopted() {
        val forged = Loop(id, ByteArray(32) { (0x10 + it).toByte() }, LoopFixtures.config(), LoopFixtures.starter)
        val library = LoopLibrary().add(LoopFixtures.loop, at(0)).noteNodes(listOf(LoopFixtures.starterNode), id)
            .add(forged, at(1))
        assertNull(library.active!!.loop.starter)
        assertArrayEquals(LoopFixtures.keyBytes, library.active!!.loop.keyData)
    }

    @Test fun aSavedStarterIsNeverReplaced() {
        val other = LoopStarter(Loop.publicKeyFor(ByteArray(32) { (0x20 + it).toByte() }), NodeId(9u), "EVE", at(0).toULong())
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0))
            .add(Loop(id, LoopFixtures.keyBytes, LoopFixtures.config(), other), at(1))
        assertEquals(LoopFixtures.starter, library.active!!.loop.starter)
    }

    @Test fun configEditsReplaceTheSavedLoop() {
        val library = LoopLibrary().add(LoopFixtures.memberLoop, at(0))
        val edited = LoopFixtures.memberLoop.also { it.config = it.config.edited(NodeId(9u), template = LoopTemplate.TREK) }
        val updated = library.update(edited)
        assertEquals(edited, updated.active!!.loop)
        assertSame(updated, updated.update(trek()))
    }

    @Test fun endingTombstoneSurvivesHistoryRemoval() {
        val loop = LoopFixtures.starterLoop
        val removed = LoopLibrary().add(loop, BASE).retire(id, PastReason.EndedBy("ANA"), BASE + 30_000).removePast(id)
        assertTrue(removed.past.isEmpty())
        assertTrue(removed.hasEnded(id))
        assertTrue(removed.saved.isEmpty())
        assertNull(removed.activeId)
        assertEnded { removed.add(loop.withoutSigningKey, BASE + 40_000) }
    }

    @Test fun configUpdateDoesNotMutateCommittedSnapshot() {
        val loop = LoopFixtures.loop
        val old = LoopLibrary().add(loop, 1000L)
        val edited = loop.config.edited(NodeId(9u), template = LoopTemplate.TREK)
        val next = old.update(Loop(id, loop.keyData, edited, loop.starter, loop.signingKey))
        assertEquals(LoopTemplate.RIDE, old.active!!.loop.template)
        assertEquals(LoopTemplate.TREK, next.active!!.loop.template)
        assertArrayEquals(old.active!!.loop.keyData, next.active!!.loop.keyData)
    }

    @Test fun leavingPermitsRejoinWithItsSameInvite() {
        val loop = LoopFixtures.loop
        val left = LoopLibrary().add(loop, 1000L).retire(id, PastReason.Left, 2000L)
        assertFalse(left.hasEnded(id))
        assertEquals(1, left.past.size)
        val rejoined = left.add(loop, 3000L)
        assertEquals(id, rejoined.activeId)
        assertTrue(rejoined.past.isEmpty())
    }

    @Test fun rejoinUpdateAndHistoryChangesLeaveEarlierSnapshotsUnchanged() {
        val input = LoopFixtures.starterLoop
        val old = LoopLibrary().add(input, at(0)).noteMembers(listOf("ANA"), id)
            .noteNodes(listOf(LoopFixtures.starterNode), id)
        val edited = LoopFixtures.memberLoop.also { it.config = it.config.edited(NodeId(9u), name = "NEW NAME") }
        val next = old.add(edited, at(1)).noteMembers(listOf("BO"), id).noteNodes(listOf(NodeId(42u)), id)
        assertEquals("SUNDAY RIDE", old.active!!.loop.name)
        assertEquals(listOf("ANA"), old.active!!.membersSeen)
        assertEquals(setOf(LoopFixtures.starterNode), old.active!!.nodesSeen)
        assertEquals("NEW NAME", next.active!!.loop.name)
        assertEquals(listOf("ANA", "BO"), next.active!!.membersSeen)
        assertArrayEquals(input.keyData, next.active!!.loop.keyData)
        assertArrayEquals(input.signingKey, next.active!!.loop.signingKey)
        assertEquals(old.saved.size, next.retire(id, PastReason.Left, at(2)).past.size)
        assertEquals(1, old.saved.size)
    }

    @Test fun constructorAndQueriesDoNotExposeMutableLoopOrHistoryAliases() {
        val input = LoopFixtures.memberLoop
        val members = mutableListOf("ANA")
        val nodes = mutableSetOf(NodeId(3u))
        val entries = mutableListOf(SavedLoop(input, at(0), membersSeen = members, nodesSeen = nodes))
        val ended = mutableSetOf(unknownId)
        val library = LoopLibrary(entries, id, endedLoopIds = ended)
        input.config = input.config.edited(NodeId(9u), name = "EXTERNAL")
        members += "BO"
        nodes += NodeId(4u)
        entries.clear()
        ended.clear()
        library.active!!.loop.config = LoopFixtures.config(name = "RETURNED")
        assertEquals("SUNDAY RIDE", library.active!!.loop.name)
        assertEquals(listOf("ANA"), library.active!!.membersSeen)
        assertEquals(setOf(NodeId(3u)), library.active!!.nodesSeen)
        assertEquals(setOf(unknownId), library.endedLoopIds)
        assertNull(LoopLibrary(activeId = id).activeId)
    }

    @Test fun memberAndNodeNormalizationIsStableAndMissingTargetsAreNoOps() {
        val first = LoopLibrary().add(LoopFixtures.loop, at(0))
            .noteMembers(listOf("\t ANA \n", "BO", "ana", "\u00a0"), id)
            .noteNodes(listOf(NodeId(3u), NodeId(3u)), id)
        assertEquals(listOf("ANA", "BO"), first.active!!.membersSeen)
        assertEquals(setOf(NodeId(3u)), first.active!!.nodesSeen)
        assertSame(first, first.noteNodes(listOf(NodeId(3u)), id))
        assertSame(first, first.noteNodes(listOf(NodeId(4u)), unknownId))
        assertSame(first, first.removePast(unknownId))
        assertSame(first, first.applyEnd(byteArrayOf(1), unknownId))
        assertSame(first, first.activate(id, at(2)))
    }

    @Test fun memberNamesMatchSwiftCaseInsensitiveComparisonAcrossUnicode() {
        val library = LoopLibrary().add(LoopFixtures.loop, at(0)).noteMembers(
            listOf("STRASSE", "straße", "ẞ", "ß", "ı", "I", "i", "İ", "é", "e\u0301", "Σ", "ς", "ﬀ", "FF"), id)
        // Foundation caseInsensitiveCompare folds expansions/canonical equivalents,
        // while Turkish dotless i remains distinct from Latin I without a locale.
        assertEquals(listOf("STRASSE", "ẞ", "ı", "I", "İ", "é", "Σ", "ﬀ"), library.active!!.membersSeen)
    }

    private fun assertEnded(block: () -> Unit) {
        assertEquals(LoopLibraryError.ENDED, assertThrows(LoopLibraryException::class.java) { block() }.error)
    }

    companion object {
        private const val BASE = 1_760_000_000_000L
        private fun at(minutes: Int) = BASE + minutes * 60_000L
        private val unknownId = LoopId.of(ByteArray(16) { 0x7f })!!
        private fun trek(): Loop {
            val seed = ByteArray(32) { (0x60 + it).toByte() }
            val starter = LoopStarter(Loop.publicKeyFor(seed), NodeId(3u), "BO", BASE.toULong())
            return Loop(LoopId.of(ByteArray(16) { (0x20 + it).toByte() })!!, ByteArray(32) { (0x40 + it).toByte() },
                LoopConfig("TREK DAY", LoopTemplate.TREK, 1u, NodeId(3u)), starter, seed)
        }
    }
}
