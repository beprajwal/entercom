package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PairingLinkTest {
    private val code = PairingCode.parse("K7QM-4XRD-P2AB")!!
    private val secret get() = PairingSecret(code, byteArrayOf(1,2,3,4,5,6,7,8), 1000)
    private class ScriptRadio : PairingRadio {
        override val events = Channel<PairingRadioEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<Pair<LinkId, PairingFrame>>()
        var failSend = false
        var adapterFailure = false
        override fun start() = Unit
        override fun stop() { events.close() }
        override fun connect(to: PairingPeer) = Unit
        override suspend fun send(frame: ByteArray, to: LinkId) {
            if (adapterFailure) throw IllegalStateException("Adapter unavailable")
            if (failSend) throw TransportException(TransportError.LINK_LOST)
            sent += to to PairingFrame.decode(frame)
        }
        fun frame(link: LinkId, bytes: ByteArray) { events.trySend(PairingRadioEvent.Frame(link, bytes)) }
    }
    private fun <T> drain(channel: kotlinx.coroutines.channels.ReceiveChannel<T>): List<T> = buildList {
        while (true) add(channel.tryReceive().getOrNull() ?: break)
    }

    @Test fun malformedAndWrongRoleFramesAreRefusedWithoutChargingAttempts() = runTest {
        val radio = ScriptRadio()
        val inviter = PairingInviter(LoopFixtures.loop, secret, 0)
        val host = PairingHost(inviter, radio, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        val link = LinkId("one")
        for (bytes in listOf(byteArrayOf(0xEE.toByte()), PairingFrame.Pair2(byteArrayOf(1)).encoded,
            PairingFrame.Refused(PairingError.BUSY).encoded)) radio.frame(link, bytes)
        runCurrent()
        assertEquals(List(3) { PairingHost.Event.Refused(PairingError.MALFORMED) }, drain(host.events))
        assertEquals(List(3) { link to PairingFrame.Refused(PairingError.MALFORMED) }, radio.sent)
        assertEquals(0, inviter.failedAttempts)
        radio.stop(); job.join()
    }

    @Test fun pair3WithoutSessionIsAuthFailedAndCostsNothing() = runTest {
        val radio = ScriptRadio()
        val inviter = PairingInviter(LoopFixtures.loop, secret, 0)
        val host = PairingHost(inviter, radio, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        radio.frame(LinkId("one"), PairingFrame.Pair3(ByteArray(32)).encoded)
        runCurrent()
        assertEquals(listOf(PairingHost.Event.Refused(PairingError.AUTH_FAILED)), drain(host.events))
        assertEquals(PairingInviter.Status.OPEN, host.status())
        assertEquals(0, inviter.failedAttempts)
        radio.stop(); job.join()
    }

    @Test fun sessionsCannotBeSwappedBetweenLinksAndAreConsumedBeforeVerification() = runTest {
        val radio = ScriptRadio()
        val clock = PairingTestClock()
        val inviter = PairingInviter(LoopFixtures.loop, secret, clock.now, pendingTimeoutMillis = 10)
        val host = PairingHost(inviter, radio, { clock.now }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        val a = PairingJoiner(secret); val b = PairingJoiner(secret)
        val first = LinkId("one"); val second = LinkId("two")
        radio.frame(first, PairingFrame.Pair1(a.pair1).encoded); runCurrent()
        val offerA = a.receivePair2((radio.sent.last().second as PairingFrame.Pair2).body)
        clock.now += 11
        radio.frame(second, PairingFrame.Pair1(b.pair1).encoded); runCurrent()
        val offerB = b.receivePair2((radio.sent.last().second as PairingFrame.Pair2).body)
        radio.frame(first, PairingFrame.Pair3(offerB.pair3).encoded); runCurrent()
        assertEquals(PairingFrame.Refused(PairingError.AUTH_FAILED), radio.sent.last().second)
        radio.frame(first, PairingFrame.Pair3(offerA.pair3).encoded); runCurrent()
        assertEquals(PairingFrame.Refused(PairingError.AUTH_FAILED), radio.sent.last().second)
        radio.frame(second, PairingFrame.Pair3(offerB.pair3).encoded); runCurrent()
        assertEquals(1, host.joinedCount())
        assertEquals(PairingInviter.Status.USED, host.status())
        radio.stop(); job.join()
    }

    @Test fun linkDownForgetsOnlyItsOwnSession() = runTest {
        val radio = ScriptRadio(); val clock = PairingTestClock()
        val host = PairingHost(PairingInviter(LoopFixtures.loop, secret, clock.now, 10), radio,
            { clock.now }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        val first = LinkId("one"); val second = LinkId("two")
        val a = PairingJoiner(secret); val b = PairingJoiner(secret)
        radio.frame(first, PairingFrame.Pair1(a.pair1).encoded); runCurrent()
        val offerA = a.receivePair2((radio.sent.last().second as PairingFrame.Pair2).body)
        clock.now += 11
        radio.frame(second, PairingFrame.Pair1(b.pair1).encoded); runCurrent()
        val offerB = b.receivePair2((radio.sent.last().second as PairingFrame.Pair2).body)
        radio.events.trySend(PairingRadioEvent.LinkDown(first))
        radio.frame(first, PairingFrame.Pair3(offerA.pair3).encoded)
        radio.frame(second, PairingFrame.Pair3(offerB.pair3).encoded); runCurrent()
        assertEquals(1, host.joinedCount())
        assertEquals(listOf(PairingHost.Event.Handshake(first), PairingHost.Event.Handshake(second),
            PairingHost.Event.Refused(PairingError.AUTH_FAILED), PairingHost.Event.Joined(1)), drain(host.events))
        radio.stop(); job.join()
    }

    @Test fun stopClosesHostEventsAndRunNeverInstallsAnotherConsumer() = runTest {
        val radio = ScriptRadio()
        val host = PairingHost(PairingInviter(LoopFixtures.loop, secret, 0), radio, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }; runCurrent()
        host.run()
        radio.frame(LinkId("one"), byteArrayOf(0xEE.toByte())); runCurrent()
        assertEquals(1, radio.sent.size)
        radio.stop(); job.join()
        drain(host.events)
        assertTrue(host.events.receiveCatching().isClosed)
        host.run()
    }

    @Test fun unexpectedAdapterFailureDoesNotTerminateHost() = runTest {
        val radio = ScriptRadio().apply { adapterFailure = true }
        val host = PairingHost(PairingInviter(LoopFixtures.loop, secret, 0), radio, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        radio.frame(LinkId("one"), byteArrayOf(0xEE.toByte())); runCurrent()
        assertEquals(listOf(PairingHost.Event.Refused(PairingError.MALFORMED)), drain(host.events))
        assertTrue(job.isActive)
        radio.adapterFailure = false
        radio.frame(LinkId("one"), PairingFrame.Pair1(PairingJoiner(secret).pair1).encoded); runCurrent()
        assertEquals(listOf(PairingHost.Event.Handshake(LinkId("one"))), drain(host.events))
        assertTrue(radio.sent.last().second is PairingFrame.Pair2)
        radio.stop(); job.join()
    }

    @Test fun failedReplyIsBestEffortButCancellationClosesEvents() = runTest {
        val radio = ScriptRadio().apply { failSend = true }
        val host = PairingHost(PairingInviter(LoopFixtures.loop, secret, 0), radio, { 0 }, StandardTestDispatcher(testScheduler))
        val job = launch { host.run() }
        radio.frame(LinkId("one"), byteArrayOf(0xEE.toByte())); runCurrent()
        assertEquals(listOf(PairingHost.Event.Refused(PairingError.MALFORMED)), drain(host.events))
        assertTrue(job.isActive)
        job.cancelAndJoin()
        assertTrue(host.events.receiveCatching().isClosed)
    }
    private data class Inviting(val radio: FakePairingRadio, val host: PairingHost)
    private data class Joining(val radio: FakePairingRadio, val guest: PairingGuest)
    private fun TestScope.inviting(air: FakePairingAir, clock: PairingTestClock = PairingTestClock(),
        code: PairingCode = this@PairingLinkTest.code, loop: Loop = LoopFixtures.loop): Inviting {
        val secret = PairingSecret(code, PairingSecret.randomNonce(), 1000)
        val inviter = PairingInviter(loop, secret, clock.now)
        val radio = air.radio(PairingRole.Inviter(inviter.advertisement))
        val host = PairingHost(inviter, radio, { clock.now }, StandardTestDispatcher(testScheduler))
        backgroundScope.launch { host.run() }
        radio.start()
        return Inviting(radio, host)
    }
    private fun TestScope.joining(air: FakePairingAir): Joining {
        val radio = air.radio(PairingRole.Joiner)
        val guest = PairingGuest(code, radio, StandardTestDispatcher(testScheduler), backgroundScope,
            iterations = 1000, derive = { c, n, i -> PairingSecret(c, n, i) })
        backgroundScope.launch { guest.run() }
        radio.start()
        return Joining(radio, guest)
    }
    private fun pair3Count(air: FakePairingAir) = air.sent.count { PairingFrame.decode(it.frame) is PairingFrame.Pair3 }

    @Test fun inviterAndJoinerEndWithTheIdenticalLoop() = runTest {
        val air = FakePairingAir(); val inviting = inviting(air); val joining = joining(air)
        runCurrent()
        val offer = drain(joining.guest.events).filterIsInstance<PairingGuest.Event.Invite>().single().loop
        assertEquals(LoopFixtures.loop, offer)
        assertEquals("JOIN SUNDAY RIDE (RIDE)?", offer.preview.confirmPrompt)
        assertEquals(0, inviting.host.joinedCount()); assertEquals(0, pair3Count(air))
        assertEquals(LoopFixtures.loop, joining.guest.confirm()); runCurrent()
        assertTrue(drain(inviting.host.events).contains(PairingHost.Event.Joined(1)))
        assertEquals(PairingInviter.Status.USED, inviting.host.status())
        assertTrue(drain(joining.guest.events).contains(PairingGuest.Event.Joined))
        inviting.radio.stop(); joining.radio.stop(); runCurrent()
    }
    @Test fun joinerPicksTheInviterShowingItsCode() = runTest {
        val air = FakePairingAir()
        val decoy = inviting(air, code = PairingCode.parse("K7QM-4XRD-P2AC")!!)
        val right = inviting(air); val joining = joining(air); runCurrent()
        assertEquals(LoopFixtures.loop, drain(joining.guest.events).filterIsInstance<PairingGuest.Event.Invite>().single().loop)
        assertEquals(listOf(right.radio.peer), joining.radio.connects)
        assertTrue(drain(decoy.host.events).isEmpty())
        for (radio in listOf(decoy.radio, right.radio, joining.radio)) radio.stop()
        runCurrent()
    }
    @Test fun aBusyInviterIsRetriedUntilItsPendingHandshakeTimesOut() = runTest {
        val air = FakePairingAir(); val clock = PairingTestClock()
        val inviting = inviting(air, clock); val first = joining(air); runCurrent()
        assertEquals(1, drain(first.guest.events).filterIsInstance<PairingGuest.Event.Invite>().size)
        val second = joining(air); runCurrent()
        assertTrue(drain(inviting.host.events).contains(PairingHost.Event.Refused(PairingError.BUSY)))
        assertTrue(drain(second.guest.events).none { it is PairingGuest.Event.Invite || it is PairingGuest.Event.Failed })
        clock.now += PairingInviter.DEFAULT_PENDING_TIMEOUT_MILLIS + 1000
        advanceTimeBy(2000); runCurrent()
        assertEquals(1, drain(second.guest.events).filterIsInstance<PairingGuest.Event.Invite>().size)
        assertEquals(LoopFixtures.loop, second.guest.confirm()); runCurrent()
        assertTrue(drain(inviting.host.events).contains(PairingHost.Event.Joined(1)))
        assertEquals(LoopFixtures.loop, first.guest.confirm()); runCurrent()
        assertTrue(drain(inviting.host.events).contains(PairingHost.Event.Refused(PairingError.USED)))
        assertEquals(1, inviting.host.joinedCount())
        for (radio in listOf(inviting.radio, first.radio, second.radio)) radio.stop()
        runCurrent()
    }
    @Test fun cancellingSendsNoPair3AndLeavesTheCodeOpen() = runTest {
        val air = FakePairingAir(); val inviting = inviting(air); val joining = joining(air); runCurrent()
        assertEquals(1, drain(joining.guest.events).filterIsInstance<PairingGuest.Event.Invite>().size)
        joining.guest.cancel()
        assertEquals(0, pair3Count(air))
        try { joining.guest.confirm(); fail("Cancelled invite confirmed") } catch (e: PairingException) { assertEquals(PairingError.AUTH_FAILED, e.error) }
        assertEquals(PairingInviter.Status.OPEN, inviting.host.status()); assertEquals(0, inviting.host.joinedCount())
        inviting.radio.stop(); joining.radio.stop(); runCurrent()
    }
    @Test fun junkOverFakeAirIsRefusedWithoutChargingAttempt() = runTest {
        val air = FakePairingAir(); val inviting = inviting(air)
        val radio = air.radio(PairingRole.Joiner); radio.start(); radio.connect(inviting.radio.peer)
        radio.send(byteArrayOf(0xEE.toByte()), LinkId(inviting.radio.peer.raw)); runCurrent()
        val replies = drain(radio.events).filterIsInstance<PairingRadioEvent.Frame>()
        assertEquals(listOf(PairingFrame.Refused(PairingError.MALFORMED)), replies.map { PairingFrame.decode(it.bytes) })
        radio.send(PairingFrame.Pair3(ByteArray(32)).encoded, LinkId(inviting.radio.peer.raw)); runCurrent()
        assertTrue(drain(inviting.host.events).contains(PairingHost.Event.Refused(PairingError.AUTH_FAILED)))
        assertEquals(PairingInviter.Status.OPEN, inviting.host.status())
        inviting.radio.stop(); radio.stop(); runCurrent()
    }

}
