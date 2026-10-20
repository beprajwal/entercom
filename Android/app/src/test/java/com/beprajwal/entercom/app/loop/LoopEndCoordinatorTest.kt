package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoopEndCoordinatorTest {
    private val node = NodeId(7u)
    private fun loop(name: String = "SUNDAY RIDE") = Loop.create(name, LoopTemplate.RIDE, node, "ANA", 1000)
    private class Store(var library: LoopLibrary) : LoopStore {
        var fail = false; var saves = 0
        val attempts = mutableListOf<LoopLibrary>()
        override fun load() = library
        override fun peek() = library
        override fun save(library: LoopLibrary) { saves++; attempts += library; if (fail) throw IOException("disk full"); this.library = library }
    }
    private class Runtime : LoopRuntime {
        val starts = mutableListOf<Loop>()
        val sent = mutableListOf<Pair<MessageType, ByteArray>>()
        var stops = 0; var clears = 0; var pairingCloses = 0
        var sendHook: suspend () -> Unit = {}
        override fun start(loop: Loop, callSign: String) { starts += loop }
        override fun stop() { stops++ }
        override fun clearTraffic() { clears++ }
        override suspend fun broadcast(type: MessageType, payload: ByteArray): BroadcastResult {
            sent += type to payload; sendHook(); return BroadcastResult(42u, 3, 3)
        }
    }
    private data class Rig(val coordinator: LoopCoordinator, val store: Store, val runtime: Runtime)
    private fun TestScope.rig(library: LoopLibrary, unlocked: () -> Boolean = { true }): Rig {
        val store = Store(library); val runtime = Runtime()
        val coordinator = LoopCoordinator(store, { node }, { "ANA" }, runtime,
            StandardTestDispatcher(testScheduler), StandardTestDispatcher(testScheduler), backgroundScope,
            wallClockMillis = { 1_760_000_000_000L + testScheduler.currentTime }, monotonicMillis = { testScheduler.currentTime },
            isUnlocked = unlocked, closePairing = { runtime.pairingCloses++ })
        return Rig(coordinator, store, runtime)
    }
    private fun endEvent(payload: ByteArray, sender: NodeId = NodeId(99u)) = MessengerEvent.Received(
        Envelope(MessageType.LOOP_END, msgId = 5u, senderId = sender, timestampMillis = 1000u, payload = payload),
        Peer(LinkId("relay"), sender, "RELAY"))

    @Test fun onlyUnlockedStarterCanEndAndFailedSaveSendsNothing() = runTest {
        val loop = loop(); val member = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); member.coordinator.load()
        assertFalse(member.coordinator.end()); assertTrue(member.runtime.sent.isEmpty()); assertEquals(0, member.store.saves)
        val locked = rig(LoopLibrary().add(loop, 1000)) { false }; locked.coordinator.load()
        assertFalse(locked.coordinator.end()); assertTrue(locked.runtime.sent.isEmpty()); assertEquals(0, locked.store.saves)
        val starter = rig(LoopLibrary().add(loop, 1000)); starter.coordinator.load(); starter.store.fail = true
        assertFalse(starter.coordinator.end()); runCurrent()
        assertEquals(loop.loopId, starter.coordinator.state.value.library.activeId)
        assertTrue(starter.runtime.sent.isEmpty()); assertEquals(0, starter.runtime.stops)
    }
    @Test fun localEndCommitsTombstoneBeforeBroadcastAndNeverTreatsTransportAsAck() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop, 1000)); rig.coordinator.load()
        rig.runtime.sendHook = {
            assertNull(rig.store.library.saved(loop.loopId)); assertTrue(rig.store.library.hasEnded(loop.loopId))
        }
        assertTrue(rig.coordinator.end()); runCurrent()
        val state = rig.coordinator.state.value
        assertNull(state.library.active); assertEquals(LoopRoute.MyLoops, state.route)
        assertEquals(MessageType.LOOP_END, rig.runtime.sent.single().first)
        assertEquals(loop.loopId, loop.verifyEnd(rig.runtime.sent.single().second).loopId)
        assertEquals(42uL, state.endReport!!.msgId); assertEquals(0, state.endReport.heard)
        assertFalse(rig.coordinator.canSend); assertFalse(rig.coordinator.editKeys("NEW", LoopTemplate.HOME))
        assertEquals(0, rig.runtime.stops)
        advanceTimeBy(29_999); runCurrent(); assertEquals(0, rig.runtime.stops)
        advanceTimeBy(1); runCurrent(); assertEquals(1, rig.runtime.stops)
        assertNull(rig.coordinator.state.value.endingUntilMillis)
    }
    @Test fun invalidEndsOnlyIncrementRejectionAndNeverMutateMembership() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load()
        val signature = LoopEndMessage.payload(loop, 1000).also { it[it.lastIndex] = (it.last() + 1).toByte() }
        val wrong = LoopEndMessage.payload(loop("OTHER"), 1000)
        for (payload in listOf(byteArrayOf(1), signature, wrong)) rig.coordinator.onEvent(endEvent(payload), rig.coordinator.generation)
        assertEquals(3, rig.coordinator.state.value.rejectedEnds)
        assertEquals(loop.withoutSigningKey, rig.coordinator.state.value.library.active!!.loop)
        assertTrue(rig.store.attempts.isEmpty()); assertEquals(0, rig.runtime.stops)
        val v1 = Loop(loop.loopId, loop.keyData, loop.config)
        val noStarter = rig(LoopLibrary().add(v1, 1000)); noStarter.coordinator.load()
        noStarter.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1000)), noStarter.coordinator.generation)
        assertEquals(1, noStarter.coordinator.state.value.rejectedEnds); assertEquals(v1, noStarter.coordinator.state.value.library.active!!.loop)
    }
    @Test fun validRelayedEndRetiresAtSignedTimeAndHoldsRuntimeForThirtySeconds() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load()
        rig.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1234)), rig.coordinator.generation)
        val state = rig.coordinator.state.value
        assertEquals(LoopRoute.Ended(loop.loopId), state.route)
        assertEquals(1234, state.library.past.single().endedAtMillis)
        assertEquals(PastReason.EndedBy("ANA"), state.library.past.single().reason)
        assertTrue(state.library.hasEnded(loop.loopId)); assertFalse(rig.coordinator.canSend)
        assertEquals(0, rig.runtime.stops); assertTrue(rig.runtime.sent.isEmpty())
        advanceTimeBy(30_000); runCurrent(); assertEquals(1, rig.runtime.stops)
    }
    @Test fun receivedEndSaveFailureKeepsLiveTombstoneAndRetriesLatestSnapshot() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load()
        rig.store.fail = true
        rig.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1234)), rig.coordinator.generation)
        assertTrue(rig.coordinator.state.value.library.hasEnded(loop.loopId)); assertFalse(rig.coordinator.canSend)
        assertEquals("KEY NOT DELETED YET · STORAGE ERROR", rig.coordinator.state.value.error)
        assertNotNull(rig.store.library.saved(loop.loopId))
        val initial = rig.store.saves
        advanceTimeBy(999); runCurrent(); assertEquals(initial, rig.store.saves)
        advanceTimeBy(1); runCurrent(); assertEquals(initial + 1, rig.store.saves)
        rig.store.fail = false
        advanceTimeBy(2000); runCurrent()
        assertTrue(rig.store.library.hasEnded(loop.loopId)); assertNull(rig.store.library.saved(loop.loopId))
        assertNull(rig.coordinator.state.value.error)
        val saves = rig.store.saves
        advanceTimeBy(100_000); runCurrent(); assertEquals(saves, rig.store.saves)
    }
    @Test fun retryBackoffStopsAfterSixAttemptsAndResumeRetriesAgain() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load(); rig.store.fail = true
        rig.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1000)), rig.coordinator.generation)
        advanceTimeBy(100_000); runCurrent(); assertEquals(7, rig.store.saves)
        assertNotNull(rig.coordinator.state.value.error)
        rig.store.fail = false; rig.coordinator.resume()
        assertTrue(rig.store.library.hasEnded(loop.loopId)); assertNull(rig.coordinator.state.value.error)
        assertTrue(rig.runtime.starts.size == 1)
    }
    @Test fun laterSuccessfulFullSaveCoversEndAndCancelsRetryWithoutStaleOverwrite() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load(); rig.store.fail = true
        rig.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1000)), rig.coordinator.generation)
        rig.store.fail = false
        assertTrue(rig.coordinator.create("NEXT", LoopTemplate.HOME))
        val next = rig.coordinator.state.value.library.active!!.loop
        val saves = rig.store.saves
        advanceTimeBy(100_000); runCurrent()
        assertEquals(saves, rig.store.saves); assertEquals(next.loopId, rig.store.library.activeId)
        assertTrue(rig.store.library.hasEnded(loop.loopId)); assertNotEquals(loop.loopId, next.loopId)
    }
    @Test fun switchDuringGraceCannotBeStoppedByOldTimerAndEarlyAckIsRetained() = runTest {
        val a = loop(); val b = loop("B"); val rig = rig(LoopLibrary().add(b, 1000).add(a, 2000)); rig.coordinator.load()
        val generation = rig.coordinator.generation
        rig.runtime.sendHook = { rig.coordinator.onEvent(MessengerEvent.Delivery(42u, 2, 3), generation) }
        assertTrue(rig.coordinator.end()); runCurrent()
        assertEquals(2, rig.coordinator.state.value.endReport!!.heard)
        assertTrue(rig.coordinator.switchTo(b.loopId)); assertTrue(rig.coordinator.canSend)
        assertNull(rig.coordinator.state.value.endReport)
        val stops = rig.runtime.stops
        advanceTimeBy(30_000); runCurrent()
        assertEquals(stops, rig.runtime.stops); assertEquals(b.loopId, rig.coordinator.state.value.library.activeId)
    }
    @Test fun endedInviteRemainsRejectedAfterHistoryRemovalAndRelaunch() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop, 1000)); rig.coordinator.load()
        rig.coordinator.end(); runCurrent(); assertTrue(rig.coordinator.removePast(loop.loopId))
        val relaunched = rig(rig.store.library); relaunched.coordinator.load()
        assertTrue(relaunched.coordinator.state.value.library.past.isEmpty())
        assertFalse(relaunched.coordinator.saveJoined(loop.withoutSigningKey))
        assertTrue(relaunched.runtime.starts.isEmpty())
    }
    @Test fun reportCopyIsHonestAtZeroTwentyNineAndThirtySecondsAndUsesSingularPlural() {
        val zero = EndReport("RIDE", untilMillis = 30_000)
        assertEquals(listOf("NOBODY HEARD THE END YET", "PHONES IN RANGE IN THE NEXT 30 S GET IT"), zero.lines(0))
        assertEquals("PHONES IN RANGE IN THE NEXT 1 S GET IT", zero.lines(29_000)[1])
        assertEquals(listOf("NOBODY HEARD THE END", "THE OTHERS STILL HAVE THE LOOP · THEY CAN LEAVE IT"), zero.lines(30_000))
        assertEquals(listOf("RIDE ENDED · 1 PHONE HEARD IT", "ON AIR 30 S MORE FOR PHONES COMING IN RANGE"), zero.copy(heard = 1).lines(0))
        assertEquals(listOf("ENDED · 2 PHONES HEARD IT", "PHONES OUT OF RANGE STILL HAVE THE LOOP"), zero.copy(heard = 2).lines(30_000))
    }
    @Test fun replacingRuntimeCancelsAnUnfinishedOldEndBroadcast() = runTest {
        val a = loop(); val b = loop("B"); val rig = rig(LoopLibrary().add(b, 1000).add(a, 2000)); rig.coordinator.load()
        var cancelled = false
        rig.runtime.sendHook = { try { awaitCancellation() } finally { cancelled = true } }
        assertTrue(rig.coordinator.end()); runCurrent()
        assertTrue(rig.coordinator.switchTo(b.loopId)); runCurrent()
        assertTrue(cancelled)
        assertNull(rig.coordinator.state.value.endReport)
    }

    @Test fun navigationAndFailedCommandsCannotHidePendingKeyDeletion() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop.withoutSigningKey, 1000)); rig.coordinator.load(); rig.store.fail = true
        rig.coordinator.onEvent(endEvent(LoopEndMessage.payload(loop, 1000)), rig.coordinator.generation)
        rig.coordinator.navigate(LoopRoute.MyLoops)
        assertEquals("KEY NOT DELETED YET · STORAGE ERROR", rig.coordinator.state.value.error)
        rig.coordinator.openStart()
        assertEquals("KEY NOT DELETED YET · STORAGE ERROR", rig.coordinator.state.value.error)
        assertFalse(rig.coordinator.create("NEXT", LoopTemplate.HOME))
        assertEquals("KEY NOT DELETED YET · STORAGE ERROR", rig.coordinator.state.value.error)
        rig.store.fail = false; rig.coordinator.resume(); assertNull(rig.coordinator.state.value.error)
    }
    @Test fun graceStillStopsOriginalRuntimeWhenJoinSelectionIsSavedButNotFinished() = runTest {
        val a = loop(); val b = loop("B"); val rig = rig(LoopLibrary().add(a, 1000)); rig.coordinator.load()
        assertTrue(rig.coordinator.end()); runCurrent()
        assertTrue(rig.coordinator.saveJoined(b.withoutSigningKey))
        val closes = rig.runtime.pairingCloses
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, rig.runtime.stops)
        assertEquals(closes, rig.runtime.pairingCloses)
        assertEquals(b.loopId, rig.coordinator.state.value.library.activeId)
        rig.coordinator.finishJoin(); assertEquals(listOf(a,b.withoutSigningKey), rig.runtime.starts)
    }

}
