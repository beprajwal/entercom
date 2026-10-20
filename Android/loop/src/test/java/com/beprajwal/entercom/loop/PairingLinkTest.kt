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
        override fun start() = Unit
        override fun stop() { events.close() }
        override fun connect(to: PairingPeer) = Unit
        override suspend fun send(frame: ByteArray, to: LinkId) {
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
}
