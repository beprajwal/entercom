package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PairingCoordinatorTest {
    private val node = NodeId(7u)
    private val base = 1_760_000_000_000L
    private fun loop(name: String = "RIDE") = Loop.create(name, LoopTemplate.RIDE, node, "RIDER", base)
    private class Store(var library: LoopLibrary) : LoopStore {
        var fail = false
        var saveHook: () -> Unit = {}
        val order = mutableListOf<String>()
        override fun load() = library
        override fun peek() = library
        override fun save(library: LoopLibrary) { order += "save"; if (fail) throw IOException("disk full"); this.library = library; saveHook() }
    }
    private class Runtime(val order: MutableList<String>) : LoopRuntime {
        val starts = mutableListOf<Loop>()
        override fun start(loop: Loop, callSign: String) { starts += loop; order += "start" }
        override fun stop() { order += "stop" }
        override fun clearTraffic() = Unit
        override suspend fun broadcast(type: MessageType, payload: ByteArray) = BroadcastResult(1u, 0, 0)
    }
    private class Radio : PairingRadio {
        override val events = Channel<PairingRadioEvent>(Channel.UNLIMITED)
        var starts = 0; var stops = 0
        var failStart = false
        val connects = mutableListOf<PairingPeer>()
        val sends = mutableListOf<ByteArray>()
        override fun start() { starts++; if (failStart) throw SecurityException("revoked") }
        override fun stop() { stops++; events.close() }
        override fun connect(to: PairingPeer) { connects += to }
        override suspend fun send(frame: ByteArray, to: LinkId) { sends += frame }
    }
    private class Host : PairingHostSession {
        override val events = Channel<PairingHost.Event>(Channel.UNLIMITED)
        override suspend fun run() { awaitCancellation() }
    }
    private class Guest(val order: MutableList<String>) : PairingGuestSession {
        override val events = Channel<PairingGuest.Event>(Channel.UNLIMITED)
        var confirms = 0; var cancels = 0
        var confirmFailure = false
        override suspend fun run() { awaitCancellation() }
        override suspend fun confirm() { confirms++; order += "pair3"; if (confirmFailure) throw IOException("gone") }
        override suspend fun cancel() { cancels++ }
    }
    private data class Rig(val pairing: PairingCoordinator, val loops: LoopCoordinator, val store: Store,
        val runtime: Runtime, val radios: MutableList<Radio>, val hosts: MutableList<Host>, val guests: MutableList<Guest>)
    private suspend fun TestScope.rig(library: LoopLibrary = LoopLibrary(),
        derive: suspend (PairingCode, ByteArray) -> PairingSecret = { c, n -> PairingSecret(c, n, 1) },
        realGuest: Boolean = false, failStart: Boolean = false, failFactory: Boolean = false, cpu: CoroutineDispatcher = StandardTestDispatcher(testScheduler)): Rig {
        val main = StandardTestDispatcher(testScheduler)
        val store = Store(library); val runtime = Runtime(store.order)
        val loops = LoopCoordinator(store, { node }, { "RIDER" }, runtime, main, main, backgroundScope,
            wallClockMillis = { base + testScheduler.currentTime }, monotonicMillis = { testScheduler.currentTime })
        loops.load()
        val radios = mutableListOf<Radio>(); val hosts = mutableListOf<Host>(); val guests = mutableListOf<Guest>()
        var next = 1uL
        val pairing = PairingCoordinator(loops, { if (failFactory) throw SecurityException("revoked")
            Radio().also { it.failStart = failStart; radios += it } }, main, cpu, backgroundScope,
            wallClockMillis = { base + testScheduler.currentTime }, freshCode = { PairingCode.fromBits(next++) },
            freshNonce = { ByteArray(8) { next.toByte() } }, derive = derive,
            hostFactory = { _, _ -> Host().also { hosts += it } },
            guestFactory = if (realGuest) null else { _, _ -> Guest(store.order).also { guests += it } })
        return Rig(pairing, loops, store, runtime, radios, hosts, guests)
    }

    @Test fun codeSessionExpiryAndSpentStates() {
        val code = PairingCode.fromBits(1u)
        for (status in CodeSession.State.entries) {
            val session = CodeSession(code, base, status)
            assertEquals(base + 600_000, session.expiresAtMillis)
            assertEquals(status in setOf(CodeSession.State.USED, CodeSession.State.LOCKED, CodeSession.State.EXPIRED), session.isSpent)
        }
    }
    @Test fun preparationUsesCpuAndCancelledVisitCannotStartHost() = runTest {
        val cpu = StandardTestDispatcher(testScheduler, "cpu")
        val release = CompletableDeferred<Unit>(); var derived = false
        val rig = rig(LoopLibrary().add(loop(), base), derive = { c, n ->
            assertSame(cpu, currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor]); derived = true
            withContext(NonCancellable) { release.await() }; PairingSecret(c, n, 1)
        }, cpu = cpu)
        rig.pairing.openCode(LoopRoute.Talk); runCurrent()
        assertTrue(derived); assertTrue(rig.radios.isEmpty())
        assertEquals(CodeSession.State.PREPARING, rig.pairing.state.value.codeSession!!.state)
        rig.pairing.closeCode(); release.complete(Unit); runCurrent()
        assertTrue(rig.radios.isEmpty()); assertNull(rig.pairing.state.value.codeSession)
    }
    @Test fun externalRouteChangeDuringLateDerivationCannotStartHost() = runTest {
        val release = CompletableDeferred<Unit>()
        val rig = rig(LoopLibrary().add(loop(), base), derive = { c, n -> release.await(); PairingSecret(c, n, 1) })
        rig.pairing.openCode(LoopRoute.Talk); runCurrent()
        rig.loops.navigate(LoopRoute.MyLoops); release.complete(Unit); runCurrent()
        assertTrue(rig.radios.isEmpty())
    }
    @Test fun visitsAndRegenerationAlwaysUseFreshCodeAndNonce() = runTest {
        val nonces = mutableListOf<List<Byte>>()
        val rig = rig(LoopLibrary().add(loop(), base), derive = { c,n -> nonces += n.toList(); PairingSecret(c,n,1) })
        rig.pairing.openCode(LoopRoute.Talk); runCurrent(); val first = rig.pairing.state.value.codeSession!!.code
        rig.pairing.newCode(); runCurrent(); val second = rig.pairing.state.value.codeSession!!.code
        rig.pairing.closeCode(); rig.pairing.openCode(LoopRoute.Talk); runCurrent()
        assertEquals(3, nonces.distinct().size); assertNotEquals(first, second)
        assertNotEquals(second, rig.pairing.state.value.codeSession!!.code)
        assertEquals(listOf(1,1,0), rig.radios.map { it.stops })
    }
    @Test fun expiryIncludesDerivationTimeAndKeepsExactlyFifteenSecondGrace() = runTest {
        val rig = rig(LoopLibrary().add(loop(), base), derive = { c,n -> delay(10_000); PairingSecret(c,n,1) })
        rig.pairing.openCode(LoopRoute.Talk); advanceTimeBy(10_000); runCurrent()
        assertEquals(CodeSession.State.OPEN, rig.pairing.state.value.codeSession!!.state)
        advanceTimeBy(590_000); runCurrent()
        assertEquals(CodeSession.State.EXPIRED, rig.pairing.state.value.codeSession!!.state)
        assertEquals(0, rig.radios.single().stops)
        advanceTimeBy(14_999); runCurrent(); assertEquals(0, rig.radios.single().stops)
        advanceTimeBy(1); runCurrent(); assertEquals(1, rig.radios.single().stops)
        assertEquals(LoopRoute.Invite, rig.loops.state.value.route)
    }
    @Test fun lockedGraceCannotStopRegeneratedHostAndUsedStopsImmediately() = runTest {
        val rig = rig(LoopLibrary().add(loop(), base)); rig.pairing.openCode(LoopRoute.Talk); runCurrent()
        rig.hosts[0].events.send(PairingHost.Event.Refused(PairingError.LOCKED)); runCurrent()
        assertEquals(CodeSession.State.LOCKED, rig.pairing.state.value.codeSession!!.state)
        advanceTimeBy(5_000); rig.pairing.newCode(); runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals(0, rig.radios[1].stops)
        rig.hosts[1].events.send(PairingHost.Event.Joined(1)); runCurrent()
        assertEquals(CodeSession.State.USED, rig.pairing.state.value.codeSession!!.state)
        assertEquals(1, rig.radios[1].stops); assertEquals(1, rig.pairing.state.value.joinedCount)
    }
    @Test fun hostStopsWhenInviteRouteLeaves() = runTest {
        val rig = rig(LoopLibrary().add(loop(), base)); rig.pairing.openCode(LoopRoute.Talk); runCurrent()
        rig.loops.navigate(LoopRoute.Talk); runCurrent()
        assertEquals(1, rig.radios.single().stops); assertNull(rig.pairing.state.value.codeSession)
    }
    @Test fun typedInvalidAndCameraInvalidHaveDistinctCopyAndNoRadio() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop)
        rig.pairing.join("bad"); assertEquals(JoinPhase.Failed(Strings.CHECK_CODE), rig.pairing.state.value.joinPhase)
        rig.pairing.scanned("bad"); assertEquals(JoinPhase.Failed(Strings.NOT_QR), rig.pairing.state.value.joinPhase)
        assertTrue(rig.radios.isEmpty())
    }
    @Test fun searchAndFoundDeadlinesAreThirtyAndFortyFiveSeconds() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        assertEquals(JoinPhase.Searching, rig.pairing.state.value.joinPhase)
        advanceTimeBy(29_999); runCurrent(); assertEquals(0, rig.radios[0].stops)
        advanceTimeBy(1); runCurrent(); assertEquals(JoinPhase.Failed(Strings.NOT_FOUND), rig.pairing.state.value.joinPhase)
        rig.pairing.join("K7QM4XRDP2AB"); runCurrent(); advanceTimeBy(20_000)
        rig.guests[1].events.send(PairingGuest.Event.Found(PairingPeer("one"))); runCurrent()
        advanceTimeBy(44_999); runCurrent(); assertEquals(JoinPhase.Found, rig.pairing.state.value.joinPhase)
        advanceTimeBy(1); runCurrent(); assertEquals(JoinPhase.Failed(Strings.NO_ANSWER), rig.pairing.state.value.joinPhase)
    }
    @Test fun allProtocolErrorsMapToExactCopyAndReleaseRadio() = runTest {
        val expected = listOf("WRONG CODE · CHECK AND TRY AGAIN", "CODE EXPIRED · ASK FOR A NEW ONE",
            "CODE LOCKED · ASK FOR A NEW ONE", "CODE ALREADY USED · ASK FOR A NEW ONE",
            "INVITER BUSY · TRY AGAIN", "PAIRING FAILED · TRY AGAIN")
        val errors = listOf(PairingError.AUTH_FAILED, PairingError.EXPIRED, PairingError.LOCKED, PairingError.USED, PairingError.BUSY, PairingError.MALFORMED)
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop)
        errors.zip(expected).forEach { (error, message) ->
            rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
            rig.guests.last().events.send(PairingGuest.Event.Failed(error)); runCurrent()
            assertEquals(JoinPhase.Failed(message), rig.pairing.state.value.joinPhase)
            assertEquals(1, rig.radios.last().stops)
        }
    }
    @Test fun busyTapForwardsFrameToSingleGuestConsumer() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Found(PairingPeer("one"))); runCurrent()
        rig.radios.single().events.send(PairingRadioEvent.Frame(LinkId("one"), PairingFrame.Refused(PairingError.BUSY).encoded)); runCurrent()
        assertEquals(JoinPhase.Busy, rig.pairing.state.value.joinPhase)
        advanceTimeBy(45_000); runCurrent(); assertEquals(JoinPhase.Failed(Strings.NO_ANSWER), rig.pairing.state.value.joinPhase)
    }
    @Test fun offerCancelsDeadlineAndRetainsOnlyPublicPreview() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        val offered = loop(); rig.guests.single().events.send(PairingGuest.Event.Invite(offered)); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(JoinPhase.Confirm(offered.preview), rig.pairing.state.value.joinPhase)
        assertTrue(rig.store.order.isEmpty())
    }
    @Test fun confirmSavesThenPair3ThenStartsAndHoldsRadioForTwoSeconds() = runTest {
        val old = loop("OLD"); val offered = loop("NEW")
        val rig = rig(LoopLibrary().add(old, base)); rig.pairing.openJoin(LoopRoute.Talk)
        rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(offered)); runCurrent()
        rig.store.order.clear(); assertEquals(listOf(old), rig.runtime.starts)
        rig.pairing.confirmJoin(); runCurrent()
        assertEquals(listOf("save", "pair3", "stop", "start"), rig.store.order)
        assertFalse(rig.store.library.active!!.loop.isStarter)
        assertEquals(LoopRoute.Talk, rig.loops.state.value.route)
        assertEquals(0, rig.radios.single().stops)
        advanceTimeBy(1_999); runCurrent(); assertEquals(0, rig.radios.single().stops)
        advanceTimeBy(1); runCurrent(); assertEquals(1, rig.radios.single().stops)
    }
    @Test fun failedSaveNeverConfirmsOrReplacesRuntime() = runTest {
        val old = loop("OLD"); val rig = rig(LoopLibrary().add(old, base))
        rig.pairing.openJoin(LoopRoute.Talk); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(loop("NEW"))); runCurrent()
        rig.store.fail = true; rig.pairing.confirmJoin(); runCurrent()
        assertEquals(0, rig.guests.single().confirms); assertEquals(listOf(old), rig.runtime.starts)
        assertTrue(rig.pairing.state.value.joinPhase is JoinPhase.Failed); assertEquals(1, rig.radios.single().stops)
    }
    @Test fun bestEffortConfirmationFailureStillStartsSavedLoop() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(loop())); runCurrent()
        rig.guests.single().confirmFailure = true; rig.pairing.confirmJoin()
        assertEquals(LoopRoute.Talk, rig.loops.state.value.route); assertEquals(1, rig.runtime.starts.size)
    }
    @Test fun cancelBackStopsAndReturnsCapturedOriginWithoutSavingOrPair3() = runTest {
        for (origin in listOf(LoopRoute.NoLoop, LoopRoute.MyLoops, LoopRoute.Talk)) {
            val rig = rig(); rig.pairing.openJoin(origin); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
            rig.guests.single().events.send(PairingGuest.Event.Invite(loop())); runCurrent()
            rig.pairing.closeJoin(); runCurrent()
            assertEquals(origin, rig.loops.state.value.route); assertEquals(0, rig.guests.single().confirms)
            assertTrue(rig.store.order.isEmpty()); assertEquals(1, rig.radios.single().stops)
        }
    }
    @Test fun pasteAndQrOfferWithoutSavingAndEndedInvitesAreRejectedEverywhere() = runTest {
        val ended = loop(); val library = LoopLibrary().add(ended, base).retire(ended.loopId, PastReason.EndedBy("RIDER"), base + 1)
        val rig = rig(library); rig.pairing.openJoin(LoopRoute.NoLoop)
        rig.pairing.join(LoopInvite.url(ended)); assertTrue(rig.pairing.state.value.joinPhase is JoinPhase.Failed)
        rig.pairing.scanned(LoopInvite.url(ended)); assertTrue(rig.pairing.state.value.joinPhase is JoinPhase.Failed)
        rig.pairing.join("K7QM4XRDP2AB"); runCurrent(); rig.guests.single().events.send(PairingGuest.Event.Invite(ended)); runCurrent()
        assertEquals(JoinPhase.Failed(Strings.ended(ended.name)), rig.pairing.state.value.joinPhase)
        assertTrue(rig.store.order.isEmpty())
        val fresh = loop("NEW"); rig.pairing.join(LoopInvite.url(fresh))
        assertEquals(JoinPhase.Confirm(fresh.preview), rig.pairing.state.value.joinPhase); assertTrue(rig.store.order.isEmpty())
        rig.pairing.confirmJoin(); assertEquals(fresh.loopId, rig.store.library.active!!.loop.loopId)
    }
    @Test fun visitCountUsesMaxNotSumAndUpdatesNamesWithoutDoubleCounting() = runTest {
        val old = NodeId(10u); val one = NodeId(11u); val two = NodeId(12u)
        val rig = rig(LoopLibrary().add(loop(), base)); rig.pairing.openCode(LoopRoute.Talk,
            peers = listOf(Peer(LinkId("old"), old, "OLD"))); runCurrent()
        rig.hosts.single().events.send(PairingHost.Event.Joined(1)); runCurrent()
        rig.pairing.onMembers(emptyList(), listOf(Peer(LinkId("a"), one, null), Peer(LinkId("old"),old,"OLD")))
        assertEquals(1, rig.pairing.state.value.joinedCount)
        rig.pairing.onMembers(emptyList(), listOf(Peer(LinkId("a"),one,"ANA"), Peer(LinkId("b"),two,"BO")))
        assertEquals(2, rig.pairing.state.value.joinedCount)
        assertEquals(listOf("ANA", "BO"), rig.pairing.state.value.visitJoiners.map { it.name })
        rig.pairing.onMembers(emptyList(), emptyList()); assertEquals(2, rig.pairing.state.value.joinedCount)
        rig.pairing.closeCode(); rig.pairing.openCode(LoopRoute.Talk); assertEquals(0, rig.pairing.state.value.joinedCount)
    }
    @Test fun realGuestRejectsWrongTagWithoutConnectionAndTimesOut() = runTest {
        val rig = rig(realGuest = true); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        val wrong = PairingSecret(PairingCode.parse("K7QM4XRDP2AC")!!, ByteArray(8), 1)
        rig.radios.single().events.send(PairingRadioEvent.Discovered(PairingPeer("decoy"), wrong.advertisement)); runCurrent()
        assertTrue(rig.radios.single().connects.isEmpty())
        advanceTimeBy(30_000); runCurrent(); assertEquals(JoinPhase.Failed(Strings.NOT_FOUND), rig.pairing.state.value.joinPhase)
    }
    @Test fun realGuestOfferAfterDisconnectStillSavesWithoutPair3() = runTest {
        val rig = rig(realGuest = true); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        val secret = PairingSecret(PairingCode.parse("K7QM4XRDP2AB")!!, ByteArray(8), 1)
        val inviter = PairingInviter(loop(), secret, base)
        val radio = rig.radios.single(); val peer = PairingPeer("host"); val link = LinkId("host")
        radio.events.send(PairingRadioEvent.Discovered(peer, secret.advertisement)); runCurrent()
        radio.events.send(PairingRadioEvent.LinkUp(link, peer)); runCurrent()
        val pair1 = PairingFrame.decode(radio.sends.single()) as PairingFrame.Pair1
        val reply = inviter.receivePair1(pair1.body, base)
        radio.events.send(PairingRadioEvent.Frame(link, PairingFrame.Pair2(reply.pair2).encoded)); runCurrent()
        radio.events.send(PairingRadioEvent.LinkDown(link)); runCurrent()
        assertTrue(rig.pairing.state.value.joinPhase is JoinPhase.Confirm)
        rig.pairing.confirmJoin(); assertEquals(1, radio.sends.size); assertEquals(1, rig.runtime.starts.size)
    }
    @Test fun closeDuringSaveCannotConfirmOrRestartRuntimeAfterTeardown() = runTest {
        val old = loop("OLD"); val rig = rig(LoopLibrary().add(old, base))
        rig.pairing.openJoin(LoopRoute.Talk); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(loop("NEW"))); runCurrent()
        rig.store.saveHook = { rig.pairing.close() }
        rig.pairing.confirmJoin(); runCurrent()
        assertEquals(0, rig.guests.single().confirms)
        assertEquals(listOf(old), rig.runtime.starts)
        assertEquals(1, rig.radios.single().stops)
    }
    @Test fun sessionTeardownDuringSaveCannotConfirmOrStartCancelledJoin() = runTest {
        val old = loop("OLD"); val rig = rig(LoopLibrary().add(old, base))
        rig.pairing.openJoin(LoopRoute.Talk); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(loop("NEW"))); runCurrent()
        rig.store.saveHook = { rig.pairing.closeSessions() }
        rig.pairing.confirmJoin(); runCurrent()
        assertEquals(0, rig.guests.single().confirms)
        assertEquals(listOf(old), rig.runtime.starts)
    }
    @Test fun runtimeReplacementPreservesFlushButFinalCloseImmediatelyReleasesIt() = runTest {
        val rig = rig(); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        rig.guests.single().events.send(PairingGuest.Event.Invite(loop())); runCurrent()
        rig.pairing.confirmJoin(); rig.pairing.closeSessions()
        assertEquals(0, rig.radios.single().stops)
        rig.pairing.close(); rig.pairing.close()
        assertEquals(1, rig.radios.single().stops)
        advanceTimeBy(2_000); runCurrent(); assertEquals(1, rig.radios.single().stops)
    }
    @Test fun cancelledParentScopeStillAllowsImmediateFinalRadioRelease() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val store = Store(LoopLibrary().add(loop(),base)); val runtime = Runtime(store.order)
        val loops = LoopCoordinator(store,{node},{"RIDER"},runtime,main,main,backgroundScope,
            wallClockMillis={base},monotonicMillis={testScheduler.currentTime})
        loops.load()
        val parent = SupervisorJob(); val owned = CoroutineScope(parent + main); val radio = Radio()
        val pairing = PairingCoordinator(loops,{radio},main,main,owned,
            derive={c,n->PairingSecret(c,n,1)},hostFactory={_,_->Host()})
        pairing.openCode(); runCurrent(); assertEquals(1,radio.starts)
        parent.cancel(); pairing.close(); pairing.close(); runCurrent()
        assertEquals(1,radio.stops)
    }
    @Test fun realGuestBusyFrameBothUpdatesUiAndCausesProtocolRetry() = runTest {
        val rig = rig(realGuest = true); rig.pairing.openJoin(LoopRoute.NoLoop); rig.pairing.join("K7QM4XRDP2AB"); runCurrent()
        val secret = PairingSecret(PairingCode.parse("K7QM4XRDP2AB")!!,ByteArray(8),1)
        val radio=rig.radios.single();val peer=PairingPeer("host");val link=LinkId("host")
        radio.events.send(PairingRadioEvent.Discovered(peer,secret.advertisement));runCurrent()
        radio.events.send(PairingRadioEvent.LinkUp(link,peer));runCurrent()
        assertEquals(1,radio.sends.size)
        radio.events.send(PairingRadioEvent.Frame(link,PairingFrame.Refused(PairingError.BUSY).encoded));runCurrent()
        assertEquals(JoinPhase.Busy,rig.pairing.state.value.joinPhase)
        advanceTimeBy(2_000);runCurrent();assertEquals(2,radio.sends.size)
        assertTrue(radio.sends.all { PairingFrame.decode(it) is PairingFrame.Pair1 })
    }
    @Test fun lockedHostAcceptsFinalConfirmationDuringGraceWithoutExtendingDeadline() = runTest {
        val rig=rig(LoopLibrary().add(loop(),base));rig.pairing.openCode();runCurrent()
        rig.hosts.single().events.send(PairingHost.Event.Refused(PairingError.LOCKED));runCurrent()
        advanceTimeBy(14_000)
        rig.hosts.single().events.send(PairingHost.Event.Refused(PairingError.LOCKED));runCurrent()
        advanceTimeBy(1_000);runCurrent();assertEquals(1,rig.radios.single().stops)
        rig.pairing.newCode();runCurrent()
        rig.hosts.last().events.send(PairingHost.Event.Refused(PairingError.EXPIRED));runCurrent()
        advanceTimeBy(14_999)
        rig.hosts.last().events.send(PairingHost.Event.Joined(1));runCurrent()
        assertEquals(CodeSession.State.USED,rig.pairing.state.value.codeSession!!.state)
        assertEquals(1,rig.radios.last().stops)
    }

    @Test fun unavailableShortCodeReleasesRadioButPreservesInviteAndAllowsRegeneration() = runTest {
        val loop=loop();val rig=rig(LoopLibrary().add(loop,base));rig.pairing.openCode();runCurrent()
        val code=rig.pairing.state.value.codeSession!!.code
        rig.pairing.reportUnavailable();runCurrent()
        assertEquals("PAIRING UNAVAILABLE",rig.pairing.state.value.radioError)
        assertEquals(code,rig.pairing.state.value.codeSession!!.code)
        assertTrue(rig.pairing.state.value.codeSession!!.isSpent)
        assertEquals(1,rig.radios.single().stops)
        assertEquals(LoopRoute.Invite,rig.loops.state.value.route)
        assertEquals(loop.loopId,LoopInvite.decodeText(LoopInvite.url(rig.loops.state.value.library.active!!.loop)).loopId)
        rig.pairing.newCode();runCurrent();assertNull(rig.pairing.state.value.radioError)
        assertEquals(CodeSession.State.OPEN,rig.pairing.state.value.codeSession!!.state)
    }
    @Test fun unavailableGuestShowsRecoverableFailureAndPastedInviteStillWorks() = runTest {
        val rig=rig();rig.pairing.openJoin(LoopRoute.NoLoop);rig.pairing.join("K7QM4XRDP2AB");runCurrent()
        rig.pairing.reportUnavailable();runCurrent()
        assertEquals(JoinPhase.Failed("PAIRING UNAVAILABLE"),rig.pairing.state.value.joinPhase)
        assertEquals(1,rig.radios.single().stops)
        val loop=loop();rig.pairing.join(LoopInvite.url(loop))
        assertNull(rig.pairing.state.value.radioError)
        assertEquals(JoinPhase.Confirm(loop.preview),rig.pairing.state.value.joinPhase)
    }
    @Test fun radioFactoryAndStartExceptionsArePresentationFailuresNeverUiCrashes() = runTest {
        for (factory in listOf(false,true)) {
            val rig=rig(LoopLibrary().add(loop(),base),failFactory=factory,failStart=!factory)
            rig.pairing.openCode();runCurrent()
            assertEquals("PAIRING UNAVAILABLE",rig.pairing.state.value.radioError)
            if(!factory)assertEquals(1,rig.radios.single().stops)
            rig.pairing.openJoin(LoopRoute.Talk);rig.pairing.join("K7QM4XRDP2AB");runCurrent()
            assertEquals(JoinPhase.Failed("PAIRING UNAVAILABLE"),rig.pairing.state.value.joinPhase)
            assertEquals(1,rig.runtime.starts.size)
            if(!factory)assertEquals(1,rig.radios.last().stops)
        }
    }

}
