package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoopCoordinatorTest {
    private val node = NodeId(7u)
    private fun loop(name: String = "SUNDAY RIDE") = Loop.create(name, LoopTemplate.RIDE, node, "RIDER", 1000)
    private class Store(var library: LoopLibrary = LoopLibrary()) : LoopStore {
        val saves = mutableListOf<LoopLibrary>()
        var failLoad = false; var failSave = false
        var peekResult: LoopLibrary? = null
        var peekHook: () -> Unit = {}
        override fun load(): LoopLibrary { if (failLoad) throw IOException("unavailable"); return library }
        override fun peek(): LoopLibrary { val result = peekResult ?: library; peekHook(); return result }
        override fun save(library: LoopLibrary) { if (failSave) throw IOException("disk full"); saves += library; this.library = library }
    }
    private class Runtime : LoopRuntime {
        val starts = mutableListOf<Loop>()
        val sends = mutableListOf<Pair<MessageType, ByteArray>>()
        var stops = 0; var clears = 0
        override fun start(loop: Loop, callSign: String) { starts += loop }
        override fun stop() { stops++ }
        override fun clearTraffic() { clears++ }
        override suspend fun broadcast(type: MessageType, payload: ByteArray): BroadcastResult {
            sends += type to payload
            return BroadcastResult(42u, 0, 0)
        }
    }
    private data class Rig(val coordinator: LoopCoordinator, val store: Store, val runtime: Runtime)
    private fun TestScope.rig(library: LoopLibrary = LoopLibrary(), log: (String) -> Unit = {}, eligible: () -> Boolean = { true }): Rig {
        val store = Store(library); val runtime = Runtime()
        val coordinator = LoopCoordinator(store, { node }, { "RIDER" }, runtime,
            StandardTestDispatcher(testScheduler), StandardTestDispatcher(testScheduler), backgroundScope,
            wallClockMillis = { 1_760_000_000_000L + testScheduler.currentTime },
            monotonicMillis = { testScheduler.currentTime }, canStart = eligible, log = log)
        return Rig(coordinator, store, runtime)
    }
    private fun received(config: LoopConfig, sender: NodeId = config.editor) = MessengerEvent.Received(
        Envelope(MessageType.LOOP_CONFIG, msgId = 9u, senderId = sender, timestampMillis = 1000u,
            payload = LoopConfigMessage.payload(config)), Peer(LinkId("one"), sender, "MEMBER"))

    @Test fun activeLoadStartsOnceWhileEmptyLoadKeepsRadiosOff() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop, 1000))
        assertTrue(rig.coordinator.load()); assertTrue(rig.coordinator.load())
        assertEquals(listOf(loop), rig.runtime.starts)
        assertEquals(LoopRoute.Talk, rig.coordinator.state.value.route)
        val empty = rig(); assertTrue(empty.coordinator.load())
        assertTrue(empty.runtime.starts.isEmpty()); assertEquals(LoopRoute.NoLoop, empty.coordinator.state.value.route)
    }
    @Test fun unreadableLoadIsRetryableAndNeverDeletesOrStarts() = runTest {
        val loop = loop(); val rig = rig(LoopLibrary().add(loop, 1000))
        rig.store.failLoad = true
        assertFalse(rig.coordinator.load()); assertTrue(rig.coordinator.state.value.load is LoopLoad.Failed)
        assertTrue(rig.runtime.starts.isEmpty()); assertTrue(rig.store.saves.isEmpty())
        rig.store.failLoad = false; assertTrue(rig.coordinator.load())
        assertEquals(loop, rig.coordinator.state.value.library.active!!.loop)
    }
    @Test fun createPersistsBeforeStartingAndNormalizesName() = runTest {
        val rig = rig(); rig.coordinator.load()
        assertTrue(rig.coordinator.create("  sunday ride  ", LoopTemplate.RIDE))
        val saved = rig.store.saves.single().active!!.loop
        assertEquals("SUNDAY RIDE", saved.name); assertTrue(saved.isStarter)
        assertEquals(listOf(saved), rig.runtime.starts)
        assertEquals(LoopRoute.Invite, rig.coordinator.state.value.route)
    }
    @Test fun failedCreateDoesNotReplaceLibraryOrRuntime() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        rig.store.failSave = true
        assertFalse(rig.coordinator.create("NEW", LoopTemplate.HOME))
        assertEquals(old, rig.coordinator.state.value.library.active!!.loop)
        assertEquals(listOf(old), rig.runtime.starts); assertEquals(0, rig.runtime.stops)
    }
    @Test fun switchPreservesSavedLoopsAndSameActiveOnlyRoutesTalk() = runTest {
        val a = loop(); val b = loop("TREK")
        val rig = rig(LoopLibrary().add(a, 1000).add(b, 2000)); rig.coordinator.load()
        assertTrue(rig.coordinator.switchTo(a.loopId))
        assertEquals(listOf(b, a), rig.runtime.starts); assertEquals(1, rig.runtime.stops)
        assertEquals(listOf(a.loopId,b.loopId), rig.coordinator.state.value.library.saved.map { it.loop.loopId })
        val saves = rig.store.saves.size
        assertTrue(rig.coordinator.switchTo(a.loopId)); assertEquals(saves, rig.store.saves.size)
        assertEquals(2, rig.runtime.starts.size)
    }
    @Test fun failedLeaveStaysActiveAndSuccessfulLeaveIsLocalOnly() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        rig.store.failSave = true; assertFalse(rig.coordinator.leave())
        assertEquals(old.loopId, rig.coordinator.state.value.library.activeId); assertEquals(0, rig.runtime.stops)
        rig.store.failSave = false; assertTrue(rig.coordinator.leave())
        assertNull(rig.coordinator.state.value.library.activeId); assertEquals(1, rig.runtime.stops)
        assertTrue(rig.runtime.sends.isEmpty())
        assertEquals(PastReason.Left, rig.coordinator.state.value.library.past.single().reason)
    }
    @Test fun pastPrefillCreatesFreshIdentityAndSecrets() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000).retire(old.loopId, PastReason.Left, 2000))
        rig.coordinator.load(); rig.coordinator.openStart(old.loopId)
        val draft = rig.coordinator.state.value.startDraft!!
        assertEquals(old.name, draft.name); assertEquals(old.template, draft.template)
        assertTrue(rig.coordinator.create(draft.name, draft.template))
        val fresh = rig.coordinator.state.value.library.active!!.loop
        assertNotEquals(old.loopId, fresh.loopId); assertFalse(old.keyData.contentEquals(fresh.keyData))
        assertFalse(old.signingKey!!.contentEquals(fresh.signingKey!!))
    }
    @Test fun localConfigPersistsThenBroadcastsAndUnchangedEditDoesNeither() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        assertTrue(rig.coordinator.editKeys(old.name, old.template))
        assertTrue(rig.store.saves.isEmpty()); assertTrue(rig.runtime.sends.isEmpty())
        rig.store.failSave = true; assertFalse(rig.coordinator.editKeys("NEW", LoopTemplate.HOME))
        assertEquals(old.config, rig.coordinator.state.value.library.active!!.loop.config); assertTrue(rig.runtime.sends.isEmpty())
        rig.store.failSave = false; assertTrue(rig.coordinator.editKeys("NEW", LoopTemplate.HOME))
        val config = rig.coordinator.state.value.library.active!!.loop.config
        assertEquals(2u, config.version); assertEquals(node, config.editor)
        assertEquals(MessageType.LOOP_CONFIG, rig.runtime.sends.single().first)
        assertEquals(config, LoopConfigMessage.decode(rig.runtime.sends.single().second))
    }
    @Test fun receivedConfigValidatesSenderAndVersionBeforeAnyMutation() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        val edited = old.config.edited(NodeId(9u), name = "NEW")
        rig.coordinator.onEvent(received(edited, NodeId(8u)), rig.coordinator.generation)
        rig.coordinator.onEvent(received(LoopConfig("JUMP", old.template, 1002u, NodeId(9u))), rig.coordinator.generation)
        assertEquals(old.config, rig.coordinator.state.value.library.active!!.loop.config); assertTrue(rig.store.saves.isEmpty())
        rig.coordinator.onEvent(received(edited), rig.coordinator.generation)
        assertEquals(edited, rig.coordinator.state.value.library.active!!.loop.config)
    }
    @Test fun receivedConfigSurvivesSaveErrorAndNextSaveCoversLatestState() = runTest {
        val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        val edited = old.config.edited(NodeId(9u), name = "NEW")
        rig.store.failSave = true; rig.coordinator.onEvent(received(edited), rig.coordinator.generation)
        assertEquals(edited, rig.coordinator.state.value.library.active!!.loop.config)
        assertNotNull(rig.coordinator.state.value.error)
        rig.store.failSave = false
        rig.coordinator.onEvent(MessengerEvent.RosterChanged(listOf(RosterEntry(NodeId(9u), "ANA", 1, 0.0))), rig.coordinator.generation)
        assertEquals(edited, rig.store.library.active!!.loop.config)
        assertEquals(listOf("ANA"), rig.store.library.active!!.membersSeen)
    }
    @Test fun oldRuntimeEventsCannotOverwriteNewSelection() = runTest {
        val a = loop(); val b = loop("B"); val rig = rig(LoopLibrary().add(a, 1000).add(b, 2000)); rig.coordinator.load()
        val stale = rig.coordinator.generation; rig.coordinator.switchTo(a.loopId)
        rig.coordinator.onEvent(received(b.config.edited(NodeId(9u), name = "STALE")), stale)
        assertEquals(a.config, rig.coordinator.state.value.library.active!!.loop.config)
        assertTrue(rig.store.library.saved(b.loopId)!!.membersSeen.isEmpty())
    }
    @Test fun permissionOrBluetoothIneligibilityPreservesActiveSelectionForRetry() = runTest {
        var eligible = false; val old = loop(); val rig = rig(LoopLibrary().add(old, 1000)) { eligible }
        rig.coordinator.load(); assertEquals(old.loopId, rig.coordinator.state.value.library.activeId)
        assertTrue(rig.runtime.starts.isEmpty()); assertTrue(rig.store.saves.isEmpty())
        eligible = true; rig.coordinator.resume()
        assertEquals(listOf(old), rig.runtime.starts)
    }
    @Test fun joiningSavesBeforeRuntimeAndRejectsEndedInvites() = runTest {
        val old = loop(); val incoming = loop("INCOMING"); val rig = rig(LoopLibrary().add(old, 1000)); rig.coordinator.load()
        rig.store.failSave = true; assertFalse(rig.coordinator.saveJoined(incoming.withoutSigningKey))
        assertEquals(listOf(old), rig.runtime.starts)
        rig.store.failSave = false; assertTrue(rig.coordinator.saveJoined(incoming.withoutSigningKey))
        assertEquals(listOf(old), rig.runtime.starts)
        rig.coordinator.finishJoin(); assertEquals(listOf(old, incoming.withoutSigningKey), rig.runtime.starts)
        val ended = loop("ENDED"); val denied = rig(LoopLibrary().add(ended, 1000).retire(ended.loopId, PastReason.EndedBy("RIDER"), 2000).removePast(ended.loopId))
        denied.coordinator.load(); assertFalse(denied.coordinator.saveJoined(ended.withoutSigningKey))
        assertTrue(denied.runtime.starts.isEmpty())
    }
    @Test fun signingPeekMergesOnlySeedAndRetainsCurrentConfig() = runTest {
        val starter = loop(); val member = starter.withoutSigningKey
        val rig = rig(LoopLibrary().add(member, 1000)); rig.coordinator.load()
        assertTrue(rig.coordinator.editKeys("EDITED", LoopTemplate.HOME))
        rig.store.peekResult = LoopLibrary().add(starter, 1000)
        rig.coordinator.reloadSigningKeys()
        val current = rig.coordinator.state.value.library.active!!.loop
        assertEquals("EDITED", current.name); assertTrue(current.isStarter)
        assertEquals(2u, current.config.version)
    }
    @Test fun pendingSavedJoinNeverAppliesOldRuntimeConfigOrRosterToNewLoop() = runTest {
        val a = loop("A"); val b = loop("B"); val rig = rig(LoopLibrary().add(a, 1000)); rig.coordinator.load()
        val oldGeneration = rig.coordinator.generation
        assertTrue(rig.coordinator.saveJoined(b.withoutSigningKey))
        rig.coordinator.onEvent(received(a.config.edited(NodeId(9u), name = "A UPDATE")), oldGeneration)
        rig.coordinator.onEvent(MessengerEvent.RosterChanged(listOf(RosterEntry(NodeId(9u), "A MEMBER", 1, 0.0))), oldGeneration)
        val selected = rig.coordinator.state.value.library.active!!
        assertEquals(b.config, selected.loop.config); assertTrue(selected.membersSeen.isEmpty()); assertTrue(selected.nodesSeen.isEmpty())
        rig.coordinator.finishJoin()
        assertEquals(listOf(a, b.withoutSigningKey), rig.runtime.starts)
    }
    @Test fun relayedConfigLogNamesOriginalEditorRatherThanRelay() = runTest {
        val old = loop(); val lines = mutableListOf<String>()
        val rig = rig(LoopLibrary().add(old, 1000), log = lines::add); rig.coordinator.load()
        val editor = NodeId(9u); val relay = NodeId(8u)
        rig.coordinator.onEvent(MessengerEvent.RosterChanged(listOf(RosterEntry(editor, "ANA", 2, 0.0), RosterEntry(relay, "RELAY", 1, 0.0))), rig.coordinator.generation)
        val config = old.config.edited(editor, name = "NEW")
        val event = received(config).let { it.copy(from = Peer(LinkId("relay"), relay, "RELAY")) }
        rig.coordinator.onEvent(event, rig.coordinator.generation)
        assertEquals("KEYS UPDATED BY ANA", lines.last())
    }
    @Test fun staleSigningPeekAcrossConcurrentEditKeepsWinningConfig() = runTest {
        val starter = loop(); val rig = rig(LoopLibrary().add(starter.withoutSigningKey, 1000)); rig.coordinator.load()
        rig.store.peekResult = LoopLibrary().add(starter, 1000)
        var edit: Job? = null
        rig.store.peekHook = { edit = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.coordinator.editKeys("NEWEST", LoopTemplate.HOME) } }
        rig.coordinator.reloadSigningKeys(); runCurrent(); edit!!.join()
        val current = rig.coordinator.state.value.library.active!!.loop
        assertEquals("NEWEST", current.name); assertTrue(current.isStarter)
        assertEquals(2u, current.config.version)
    }
    @Test fun staleSigningPeekAcrossConcurrentLeaveNeverResurrectsLoop() = runTest {
        val starter = loop(); val rig = rig(LoopLibrary().add(starter.withoutSigningKey, 1000)); rig.coordinator.load()
        rig.store.peekResult = LoopLibrary().add(starter, 1000)
        var leave: Job? = null
        rig.store.peekHook = { leave = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.coordinator.leave() } }
        rig.coordinator.reloadSigningKeys(); runCurrent(); leave!!.join()
        assertNull(rig.coordinator.state.value.library.saved(starter.loopId))
        assertNull(rig.coordinator.state.value.library.active)
        assertEquals(1, rig.coordinator.state.value.library.past.size)
    }
    @Test fun staleSigningPeekAcrossFailedSaveDoesNotAttachSeedOrOverwriteState() = runTest {
        val starter = loop(); val member = starter.withoutSigningKey
        val rig = rig(LoopLibrary().add(member, 1000)); rig.coordinator.load()
        rig.store.peekResult = LoopLibrary().add(starter, 1000); rig.store.failSave = true
        var edit: Job? = null
        rig.store.peekHook = { edit = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.coordinator.editKeys("FAILED", LoopTemplate.HOME) } }
        rig.coordinator.reloadSigningKeys(); runCurrent(); edit!!.join()
        val current = rig.coordinator.state.value.library.active!!.loop
        assertEquals(member.config, current.config); assertFalse(current.isStarter)
        assertNotNull(rig.coordinator.state.value.error)
    }

}
