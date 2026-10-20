package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PairingGuestTest {
    private val code = PairingCode.parse("K7QM-4XRD-P2AB")!!
    private val real = PairingPeer("real")
    private val decoy = PairingPeer("decoy")
    private val realLink = LinkId("link-real")
    private val decoyLink = LinkId("link-decoy")
    private fun secret(nonce: Int = 0) = PairingSecret(code, ByteArray(8) { (nonce + it).toByte() }, 1000)
    private class Radio : PairingRadio {
        override val events = Channel<PairingRadioEvent>(Channel.UNLIMITED)
        val connects = mutableListOf<PairingPeer>()
        val sent = mutableListOf<Pair<LinkId, ByteArray>>()
        var onConnect: (PairingPeer) -> Unit = {}
        var onSend: (LinkId, ByteArray) -> Unit = { _, _ -> }
        override fun start() = Unit
        override fun stop() { events.close() }
        fun emit(event: PairingRadioEvent) { events.trySend(event) }
        override fun connect(to: PairingPeer) { connects += to; onConnect(to) }
        override suspend fun send(frame: ByteArray, to: LinkId) { sent += to to frame.copyOf(); onSend(to, frame) }
    }
    private class Rig(val radio: Radio, val guest: PairingGuest, val job: Job)
    private fun TestScope.rig(
        linkTimeout: Long = 10_000, pairTimeout: Long = 20_000, overallTimeout: Long = 600_000,
        derive: suspend (PairingCode, ByteArray, Int) -> PairingSecret = { c, n, i -> PairingSecret(c, n, i) },
    ): Rig {
        val radio = Radio()
        val guest = PairingGuest(code, radio, StandardTestDispatcher(testScheduler), backgroundScope,
            iterations = 1000, linkUpTimeoutMillis = linkTimeout, pair2TimeoutMillis = pairTimeout,
            overallTimeoutMillis = overallTimeout, derive = derive)
        return Rig(radio, guest, backgroundScope.launch { guest.run() })
    }
    private fun wireReal(rig: Rig, secret: PairingSecret) {
        val inviter = PairingInviter(LoopFixtures.loop, secret, 0)
        rig.radio.onConnect = { if (it == real) rig.radio.emit(PairingRadioEvent.LinkUp(realLink, real)) }
        rig.radio.onSend = { link, bytes ->
            if (link == realLink && PairingFrame.decode(bytes) is PairingFrame.Pair1) {
                val pair1 = PairingFrame.decode(bytes) as PairingFrame.Pair1
                val reply = inviter.receivePair1(pair1.body, 0)
                rig.radio.emit(PairingRadioEvent.Frame(link, PairingFrame.Pair2(reply.pair2).encoded))
            }
        }
    }
    private fun discover(rig: Rig, secret: PairingSecret, peer: PairingPeer) =
        rig.radio.emit(PairingRadioEvent.Discovered(peer, secret.advertisement))
    private fun drain(rig: Rig): List<PairingGuest.Event> = buildList {
        while (true) add(rig.guest.events.tryReceive().getOrNull() ?: break)
    }
    private fun assertOffer(rig: Rig) {
        val events = drain(rig)
        assertEquals(LoopFixtures.loop, events.filterIsInstance<PairingGuest.Event.Invite>().single().loop)
        assertTrue(events.none { it is PairingGuest.Event.Failed })
        assertEquals(listOf(decoy, real), rig.radio.connects)
    }
    @Test fun aDecoyThatNeverAnswersTimesOutAndTheRealInviterPairs() = runTest {
        val rig = rig(pairTimeout = 80); val secret = secret(); wireReal(rig, secret)
        val realConnect = rig.radio.onConnect
        rig.radio.onConnect = { if (it == decoy) rig.radio.emit(PairingRadioEvent.LinkUp(decoyLink, decoy)) else realConnect(it) }
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent()
        advanceTimeBy(80); runCurrent(); assertOffer(rig)
    }
    @Test fun aDecoyWhosePair2DoesNotOpenIsSkipped() = runTest {
        val rig = rig(); val secret = secret(); wireReal(rig, secret)
        val realConnect = rig.radio.onConnect; val realSend = rig.radio.onSend
        rig.radio.onConnect = { if (it == decoy) rig.radio.emit(PairingRadioEvent.LinkUp(decoyLink, decoy)) else realConnect(it) }
        rig.radio.onSend = { link, frame -> if (link == decoyLink)
            rig.radio.emit(PairingRadioEvent.Frame(link, PairingFrame.Pair2(ByteArray(120) { 7 }).encoded)) else realSend(link, frame) }
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent(); assertOffer(rig)
    }
    @Test fun aDroppedLinkMovesOnToTheNextMatch() = runTest {
        val rig = rig(); val secret = secret(); wireReal(rig, secret)
        val realConnect = rig.radio.onConnect; val realSend = rig.radio.onSend
        rig.radio.onConnect = { if (it == decoy) rig.radio.emit(PairingRadioEvent.LinkUp(decoyLink, decoy)) else realConnect(it) }
        rig.radio.onSend = { link, frame -> if (link == decoyLink) rig.radio.emit(PairingRadioEvent.LinkDown(link)) else realSend(link, frame) }
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent(); assertOffer(rig)
    }
    @Test fun aFailedConnectMovesOnToTheNextMatch() = runTest {
        val rig = rig(); val secret = secret(); wireReal(rig, secret)
        val realConnect = rig.radio.onConnect
        rig.radio.onConnect = { if (it == decoy) rig.radio.emit(PairingRadioEvent.ConnectFailed(it)) else realConnect(it) }
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent(); assertOffer(rig)
    }
    @Test fun aLinkThatNeverComesUpTimesOut() = runTest {
        val rig = rig(linkTimeout = 80); val secret = secret(); wireReal(rig, secret)
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent()
        advanceTimeBy(80); runCurrent(); assertOffer(rig)
    }
    @Test fun aRealInviterDiscoveredLaterIsStillPicked() = runTest {
        val rig = rig(); val secret = secret(); wireReal(rig, secret)
        val realConnect = rig.radio.onConnect
        rig.radio.onConnect = { if (it == decoy) rig.radio.emit(PairingRadioEvent.ConnectFailed(it)) else realConnect(it) }
        discover(rig, secret, decoy); runCurrent(); advanceTimeBy(50); runCurrent()
        assertEquals(listOf(decoy), rig.radio.connects)
        assertTrue(drain(rig).none { it is PairingGuest.Event.Failed })
        discover(rig, secret, real); runCurrent(); assertOffer(rig)
    }
    @Test fun busyRetriesStopAtTheOverallDeadline() = runTest {
        val rig = rig(overallTimeout = 6_000)
        rig.radio.onConnect = { rig.radio.emit(PairingRadioEvent.LinkUp(realLink, real)) }
        rig.radio.onSend = { link, _ -> rig.radio.emit(PairingRadioEvent.Frame(link, PairingFrame.Refused(PairingError.BUSY).encoded)) }
        discover(rig, secret(), real); runCurrent(); advanceTimeBy(6_000); runCurrent()
        assertTrue(drain(rig).contains(PairingGuest.Event.Failed(PairingError.EXPIRED)))
        val count = rig.radio.sent.size
        assertEquals(3, count)
        advanceTimeBy(10_000); runCurrent(); assertEquals(count, rig.radio.sent.size)
        assertFalse(rig.radio.sent[0].second.contentEquals(rig.radio.sent[1].second))
    }
    @Test fun pbkdf2DerivationsAreCappedInFlightAndInTotal() = runTest {
        var running = 0; var maxRunning = 0; var total = 0
        val rig = rig { c, n, i ->
            running++; total++; maxRunning = maxOf(maxRunning, running)
            try { delay(20); PairingSecret(c, n, i) } finally { running-- }
        }
        for (i in 0 until 40) {
            val other = PairingSecret(PairingCode.parse("K7QM-4XRD-P2AC")!!, ByteArray(8) { (i * 4 + it).toByte() }, 1)
            rig.radio.emit(PairingRadioEvent.Discovered(PairingPeer("p$i"), other.advertisement))
        }
        runCurrent(); assertEquals(2, total)
        advanceTimeBy(400); runCurrent()
        assertEquals(16, total); assertTrue(maxRunning <= 2)
        assertTrue(rig.radio.connects.isEmpty())
    }
    @Test fun cancelledDerivationsCannotConnectOrOfferEvenIfTheyReturnLate() = runTest {
        val rig = rig { c, n, i -> withContext(NonCancellable) { delay(50); PairingSecret(c, n, i) } }
        discover(rig, secret(), real); runCurrent()
        rig.guest.cancel(); advanceTimeBy(100); runCurrent()
        assertTrue(rig.radio.connects.isEmpty()); assertTrue(drain(rig).isEmpty())
        try { rig.guest.confirm(); fail("Cancelled offer confirmed") } catch (e: PairingException) { assertEquals(PairingError.AUTH_FAILED, e.error) }
    }
    @Test fun busyTimerForReplacedTargetCannotSendOnReusedLink() = runTest {
        val rig = rig(); val secret = secret()
        rig.radio.onConnect = { rig.radio.emit(PairingRadioEvent.LinkUp(realLink, it)) }
        discover(rig, secret, decoy); discover(rig, secret, real); runCurrent()
        rig.radio.emit(PairingRadioEvent.Frame(realLink, PairingFrame.Refused(PairingError.BUSY).encoded)); runCurrent()
        rig.radio.emit(PairingRadioEvent.LinkDown(realLink)); runCurrent()
        assertEquals(listOf(decoy, real), rig.radio.connects)
        val count = rig.radio.sent.size
        advanceTimeBy(2_000); runCurrent(); assertEquals(count, rig.radio.sent.size)
    }
    @Test fun repeatedRunNeverAddsConsumerAndRadioStopClosesEvents() = runTest {
        val rig = rig(); runCurrent(); rig.guest.run()
        val secret = secret(); wireReal(rig, secret); discover(rig, secret, real); runCurrent()
        assertEquals(1, rig.radio.connects.size)
        assertEquals(1, drain(rig).filterIsInstance<PairingGuest.Event.Invite>().size)
        rig.radio.stop(); runCurrent()
        assertTrue(rig.guest.events.receiveCatching().isClosed)
        rig.guest.run()
    }
    @Test fun offerSurvivesLinkLossAndConfirmSendsNoFurtherPair1() = runTest {
        val rig = rig(); val secret = secret(); wireReal(rig, secret)
        discover(rig, secret, real); runCurrent()
        val offer = drain(rig).filterIsInstance<PairingGuest.Event.Invite>().single().loop
        assertEquals("JOIN SUNDAY RIDE (RIDE)?", offer.preview.confirmPrompt)
        rig.radio.emit(PairingRadioEvent.LinkDown(realLink)); runCurrent()
        val count = rig.radio.sent.size
        advanceTimeBy(700_000); runCurrent()
        assertEquals(offer, rig.guest.confirm()); assertEquals(count, rig.radio.sent.size)
        assertEquals(listOf(PairingGuest.Event.Joined), drain(rig))
    }
    @Test fun invalidAdvertisementsDoNotDeriveAndPeersPerNonceAreBounded() = runTest {
        var calls = 0
        val rig = rig { c, n, i -> calls++; delay(20); PairingSecret(c, n, i) }
        rig.radio.emit(PairingRadioEvent.Discovered(real, ByteArray(11)))
        val secret = secret()
        for (i in 0 until 10) discover(rig, secret, PairingPeer("p$i"))
        runCurrent(); advanceTimeBy(20); runCurrent(); assertEquals(1, calls)
        repeat(8) { advanceTimeBy(10_000); runCurrent() }
        assertEquals((0 until 8).map { PairingPeer("p$it") }, rig.radio.connects)
    }
}
