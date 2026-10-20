package com.beprajwal.entercom.core

import com.beprajwal.entercom.core.SealingTest.Companion.scripted
import com.beprajwal.entercom.core.VerificationTest.Companion.verified
import com.beprajwal.entercom.loop.LoopCipher
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Hello retry" (Messenger): a lost hello must not leave a link unverified. */
class HelloRetryTest {
    companion object {
        fun isHello(frame: ByteArray): Boolean = runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.rawType == MessageType.HELLO.raw

        /** Lets through everything but the first [count] hellos it is asked about. */
        class HelloDropper(private var left: Int) {
            @Synchronized
            fun drop(frame: ByteArray): Boolean {
                if (!isHello(frame) || left <= 0) return false
                left -= 1
                return true
            }
        }

        /** Keeps the messengers' clock (hello answer rate limit) in step with virtual time for [seconds]. */
        fun ticking(sim: MeshSim, seconds: Int = 200) {
            sim.spawn(0) {
                repeat(2 * seconds) {
                    delay(500)
                    sim.clock.advance(0.5)
                }
            }
        }

        fun ids(sim: MeshSim, node: Int): Set<ULong> = received(sim[node].events.events).map { it.msgId }.toSet()

        suspend fun TestScope.has(sim: MeshSim, node: Int, wanted: Set<ULong>): Boolean = until { ids(sim, node).containsAll(wanted) }

        /** Another loop's key, for a stranger in range. */
        val otherLoop = LoopCipher(ByteArray(32) { 0x0B })
    }

    @Test
    fun aLostFirstHelloStillVerifiesBothSidesWithinSeconds() = runMeshTest {
        val sim = MeshSim(this, 2)
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame -> from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        assertTrue(sim.settle()) // both list each other: both verified
        assertTrue(sim[1].messenger.isVerified(NodeId(2u)))
        assertTrue(sim[2].messenger.isVerified(NodeId(1u)))
        // 2 never got 1's hello: it resent its own, and 1 answered.
        assertTrue(sim[2].messenger.helloRetries >= 1)
        assertEquals(1, sim[1].messenger.helloAnswersSent)
        // Verified at the 1 s retry; the clock may run on to the answer's quiet check, no further.
        assertTrue(sim.now <= Messenger.HELLO_RETRY_INTERVAL_MS + Messenger.HELLO_QUIET_INTERVAL_MS)
        assertTrue(sim.idle()) // retries stop once verified
    }

    @Test
    fun storedMessagesStillReachAPeerWhoseFirstHelloFromUsWasLost() = runMeshTest {
        // Node 1 holds a preset and a loop config from before the link. Its hello
        // to 2 is lost, so 2 drops the catch-up replayed right after (unverified
        // link) — the replay must run again once 2 verifies us.
        val sim = MeshSim(this, 2)
        val preset = sim[1].messenger.broadcast(MessageType.PRESET, "HAZARD".encodeToByteArray())
        val config = sim[1].messenger.broadcast(MessageType.LOOP_CONFIG, "CFG".encodeToByteArray())
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame -> from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(has(sim, 2, setOf(preset.msgId, config.msgId)))
        assertTrue(sim[2].messenger.unverifiedFrames > 0) // the first replay was dropped
        assertTrue(sim.idle())
    }

    @Test
    fun aLivePresetSentBeforeThePeerVerifiedUsStillReachesIt() = runMeshTest {
        // 1's hello to 2 is lost. 1 has verified 2 (2's hello arrived) and sends a
        // preset live at 0.5 s; 2, still unverified, drops it. Once 2's retry is
        // answered (1 s), the preset must be replayed.
        val sim = MeshSim(this, 2)
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame -> from == 1 && to == 2 && dropper.drop(frame) }
        var sent: ULong? = null
        sim.radio.connect(1, 2)
        sim.spawn(500) { sent = sim[1].messenger.broadcast(MessageType.PRESET, "HAZARD".encodeToByteArray()).msgId }
        assertTrue(sim.settle())
        assertTrue(until { sent?.let { it in ids(sim, 2) } == true })
        assertTrue(sim[2].messenger.unverifiedFrames > 0) // the live copy was dropped
        assertTrue(sim.idle())
    }

    @Test
    fun severalLostHellosAreStillRecovered() = runMeshTest {
        val sim = MeshSim(this, 2)
        val dropper = HelloDropper(4)
        sim.radio.dropFrames { _, _, frame -> dropper.drop(frame) }
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(sim[1].messenger.isVerified(NodeId(2u)) && sim[2].messenger.isVerified(NodeId(1u)))
        assertTrue(sim.idle())
    }

    @Test
    fun noRetriesWhenNothingIsLost() = runMeshTest {
        val sim = MeshSim(this, 2)
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(sim.idle())
        for (node in listOf(sim[1], sim[2])) {
            assertEquals(0, node.messenger.helloRetries)
            assertEquals(0, node.messenger.helloAnswersSent)
        }
    }

    @Test
    fun aStrangerIsTriedForTwoMinutesThenLeftAlone() = runMeshTest {
        // Node 2 is in another loop: its hellos never open for node 1, and 1's
        // never for 2. Each side gives up after the give-up time: the 1 s round,
        // then a few back-off resends.
        val sim = MeshSim(this, 2, sealer = { if (it == 1) MeshSim.loopSealer else otherLoop })
        sim.connect(1, 2)
        assertTrue(sim.idle())
        val waits = Messenger.helloRetryWaits(Messenger.HELLO_RETRY_INTERVAL_MS)
        assertEquals(Messenger.HELLO_ATTEMPTS - 1 + 6, waits.size) // back-off: 2, 4, 8, 16, 30, 30 s
        assertTrue(waits.sum() <= Messenger.HELLO_GIVE_UP_MS)
        assertEquals(waits.size, sim[1].messenger.helloRetries)
        assertEquals(waits.size + 1, sim.radio.transmissions.count { it.from == 1 && isHello(it.frame) })
        assertTrue(sim[1].messenger.currentPeers().isEmpty())
    }

    @Test
    fun aLinkWhoseHellosAreAllLostFor15sStillVerifiesBothSides() = runMeshTest {
        // Every hello, both ways, is lost for the first 15 s — longer than the
        // 1 s round. The link stays up, so the back-off retries must still
        // verify it on both sides afterwards.
        val sim = MeshSim(this, 2)
        sim.radio.dropFrames { _, _, frame -> isHello(frame) && sim.now <= 15_000 }
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(sim[1].messenger.isVerified(NodeId(2u)))
        assertTrue(sim[2].messenger.isVerified(NodeId(1u)))
        assertTrue(sim.now > 15_000)
        assertTrue(sim.now <= 45_000)
        assertTrue(sim.idle()) // retries stop once verified and confirmed
    }

    @Test
    fun aVerifiedButUnconfirmedLinkKeepsSayingHello() = runMeshTest {
        // 2's first hello reaches 1 (1 verifies 2 at once); its later ones are
        // all lost, so 1 never answers them. Everything 1 sends 2 is lost for
        // 15 s. Only 1's own back-off resend — verified, not confirmed — can
        // then verify the link at 2.
        val sim = MeshSim(this, 2)
        var seenFromTwo = false
        sim.radio.dropFrames { from, to, frame ->
            if (from == 1 && to == 2) return@dropFrames sim.now <= 15_000
            if (from != 2 || to != 1 || !isHello(frame)) return@dropFrames false
            if (!seenFromTwo) {
                seenFromTwo = true
                return@dropFrames false
            }
            true
        }
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(sim[1].messenger.isVerified(NodeId(2u)))
        assertTrue(sim[2].messenger.isVerified(NodeId(1u)))
        // 1 resent its hello on back-off (none in the 1 s round: it was verified).
        assertTrue(sim[1].messenger.helloRetries >= 1)
        assertEquals(0, sim[1].messenger.helloAnswersSent)
        assertTrue(sim.now > 15_000)
        assertTrue(sim.now <= 45_000)
        assertTrue(sim.idle())
        // Delivered only after 15 s, so past the 9 s round.
        assertTrue(sim.radio.transmissions.any { it.from == 1 && isHello(it.frame) })
    }

    @Test
    fun linkDownStopsTheBackOffMidway() = runMeshTest {
        // All hellos are lost: the link stays unverified into the back-off. At
        // 12 s (after the first back-off resend, at 11 s) it goes down.
        val sim = MeshSim(this, 2)
        sim.radio.dropFrames { _, _, frame -> isHello(frame) }
        var atDown: Int? = null
        sim.spawn(12_000) {
            sim.radio.disconnect(1, 2)
            atDown = sim[1].messenger.helloRetries
        }
        sim.connect(1, 2)
        assertTrue(sim.idle())
        assertEquals(Messenger.HELLO_ATTEMPTS, atDown) // the 1 s round and one back-off resend
        assertEquals(Messenger.HELLO_ATTEMPTS, sim[1].messenger.helloRetries)
        assertTrue(sim.now < 30_000) // nowhere near the give-up time
    }

    @Test
    fun linkDownCancelsTheRetryTaskAtOnce() = runMeshTest {
        // A cancelled retry stops at once: the task is gone long before its 5 s wait would have ended.
        val (t, m) = scripted(helloRetry = 5000).let { it.t to it.m }
        t.emit(TransportEvent.LinkUp(LinkInfo(VerificationTest.l1, VerificationTest.caps, NodeId(9u))))
        testScheduler.runCurrent()
        assertEquals(1, m.pendingTasks) // the retry loop, asleep
        t.emit(TransportEvent.LinkDown(VerificationTest.l1))
        testScheduler.runCurrent()
        assertEquals(0, m.pendingTasks)
        assertEquals(0, m.helloRetries)
        assertTrue(testScheduler.currentTime < 5000)
    }

    @Test
    fun aCatchUpDroppedBeforeThePeerVerifiedUsIsRunAgain() = runMeshTest {
        // 1 holds 20 presets. Its first hello to 2 is lost, so 2 drops the start
        // of the paced catch-up (unverified link). 2's retry hello arrives
        // mid-catch-up; once 2 verifies, every preset must still get there —
        // the newest, sent first, included.
        val sim = MeshSim(this, 2, replayPacing = 100)
        val wanted = (0 until 20).map { sim[1].messenger.broadcast(MessageType.PRESET, "P$it".encodeToByteArray()).msgId }.toSet()
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame -> from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(has(sim, 2, wanted))
        assertTrue(sim[2].messenger.unverifiedFrames > 0) // the start of the first catch-up was dropped
        assertTrue(sim.idle())
    }

    @Test
    fun storedPresetsStillArriveAfterA25sOneWayLoss() = runMeshTest {
        // 1 holds 5 presets; everything 1 sends 2 is lost for 25 s, so 2 verifies
        // 1 only from a back-off hello. All presets must still reach 2 once the
        // link recovers.
        val sim = MeshSim(this, 2)
        val wanted = (0 until 5).map { sim[1].messenger.broadcast(MessageType.PRESET, "P$it".encodeToByteArray()).msgId }.toSet()
        sim.radio.dropFrames { from, to, _ -> from == 1 && to == 2 && sim.now <= 25_000 }
        ticking(sim, seconds = 150)
        sim.connect(1, 2)
        assertTrue(sim.idle())
        assertTrue(sim[2].messenger.isVerified(NodeId(1u)))
        assertTrue(has(sim, 2, wanted))
    }

    @Test
    fun aOneWayLinkRunsABoundedNumberOfCatchUps() = runMeshTest {
        // 1 holds 20 presets and replays them 1 s apart to 2, but nothing 1 sends
        // reaches 2 (one-way). 2 keeps saying hello and 1 keeps answering (and
        // resending on back-off); the catch-up is re-run, but a bounded number of
        // times over the ~2 min of retries.
        val count = 20
        val sim = MeshSim(this, 2, replayPacing = 1000)
        repeat(count) { sim[1].messenger.broadcast(MessageType.PRESET, "P$it".encodeToByteArray()) }
        var replayed = 0
        sim.radio.dropFrames { from, to, frame ->
            if (from != 1 || to != 2) return@dropFrames false
            if (runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.isReplayed == true) replayed += 1
            true
        }
        // The messengers' clock (hello answer rate limit) follows virtual time.
        ticking(sim, seconds = 150)
        sim.connect(1, 2)
        assertTrue(sim.idle())
        val one = sim[1].messenger
        assertTrue(one.helloAnswersSent >= 3)
        assertTrue(replayed > count) // run again after answers…
        // At most one catch-up per answer or back-off resend (plus the first),
        // coalesced while one runs.
        val catchUps = one.catchUpsStarted
        println("one-way link: ${one.helloAnswersSent} answers, ${one.helloRetries} retries, $catchUps catch-ups, $replayed replayed")
        assertTrue(catchUps <= 1 + one.helloAnswersSent + one.helloRetries)
        assertTrue(catchUps <= 12)
        assertTrue(replayed <= count * catchUps)
    }

    @Test
    fun bothSidesCatchUpAfterEverythingIsLostBothWaysFor40s() = runMeshTest {
        // Both nodes hold presets; every frame, both ways, is lost for 40 s.
        // Afterwards both verify and each gets the other's presets.
        val sim = MeshSim(this, 2)
        val fromOne = (0 until 5).map { sim[1].messenger.broadcast(MessageType.PRESET, "A$it".encodeToByteArray()).msgId }.toSet()
        val fromTwo = (0 until 3).map { sim[2].messenger.broadcast(MessageType.PRESET, "B$it".encodeToByteArray()).msgId }.toSet()
        sim.radio.dropFrames { _, _, _ -> sim.now <= 40_000 }
        ticking(sim)
        sim.connect(1, 2)
        assertTrue(sim.idle())
        assertTrue(sim[1].messenger.isVerified(NodeId(2u)) && sim[2].messenger.isVerified(NodeId(1u)))
        assertTrue(has(sim, 2, fromOne))
        assertTrue(has(sim, 1, fromTwo))
    }

    @Test
    fun aLinkThatFlapsMidCatchUpStillDeliversEverything() = runMeshTest {
        // 1's first hello is lost, so 2 drops the start of a paced catch-up; the
        // link then drops at 1.2 s and comes back at 1.5 s. All 20 presets must
        // still reach 2.
        val sim = MeshSim(this, 2, replayPacing = 100)
        val wanted = (0 until 20).map { sim[1].messenger.broadcast(MessageType.PRESET, "A$it".encodeToByteArray()).msgId }.toSet()
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame -> from == 1 && to == 2 && dropper.drop(frame) }
        ticking(sim)
        sim.spawn(1200) { sim.radio.disconnect(1, 2) }
        sim.spawn(1500) { sim.radio.connect(1, 2) }
        sim.connect(1, 2)
        assertTrue(sim.idle())
        assertTrue(has(sim, 2, wanted))
    }

    @Test
    fun presetsRelayedOverAStrandedHopStillArrive() = runMeshTest {
        // Line 1 – 2 – 3, with everything 2 sends 3 lost for 25 s. 1's presets
        // at 3 s reach 2 but not 3; once the stranded 2 – 3 link recovers, 3
        // must still get all of them.
        val sim = MeshSim(this, 3)
        sim.radio.dropFrames { from, to, _ -> from == 2 && to == 3 && sim.now <= 25_000 }
        ticking(sim)
        sim.spawn(3000) {
            repeat(3) { sim[1].messenger.broadcast(MessageType.PRESET, "L$it".encodeToByteArray()) }
        }
        sim.connectLine()
        assertTrue(sim.idle())
        assertTrue(until { received(sim[3].events.events).count { it.type == MessageType.PRESET } >= 3 })
    }

    @Test
    fun aOneWayLinkWithAFullStoreRunsFewCatchUps() = runMeshTest {
        // 1 holds 200 presets; nothing it sends reaches 2. While 1's retry task
        // runs unconfirmed, answers to 2's hellos only undo claims: catch-ups
        // start at verification and at 1's back-off resends.
        val sim = MeshSim(this, 2)
        repeat(Messenger.RELIABLE_CAPACITY) { sim[1].messenger.broadcast(MessageType.PRESET, "S$it".encodeToByteArray()) }
        sim.radio.dropFrames { from, to, _ -> from == 1 && to == 2 }
        ticking(sim)
        sim.connect(1, 2)
        assertTrue(sim.idle())
        // The first, one per back-off resend (6), and one when the retry task
        // ends for the answers since its last resend: 8, not ~18.
        val catchUps = sim[1].messenger.catchUpsStarted
        println("one-way link, full store: $catchUps catch-ups")
        assertTrue(catchUps <= 2 + Messenger.helloRetryWaits(Messenger.HELLO_RETRY_INTERVAL_MS).size - (Messenger.HELLO_ATTEMPTS - 1))
    }

    /**
     * 1 holds 5 presets; its first hello is lost, so 2 drops the first
     * catch-up. 2's retry (1 s) is answered and 2 verifies 1 — then goes
     * quiet. With [dropPresence], 2's presences are lost too, so 1 never sees
     * 2 confirm: the catch-up must start once 2's hellos stop, not at 1's
     * next back-off resend.
     */
    private fun peerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptly(dropPresence: Boolean) = runMeshTest {
        val sim = MeshSim(this, 2)
        val wanted = (0 until 5).map { sim[1].messenger.broadcast(MessageType.PRESET, "A$it".encodeToByteArray()).msgId }.toSet()
        val dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame ->
            if (from == 1 && to == 2) return@dropFrames dropper.drop(frame)
            dropPresence && runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.rawType == MessageType.PRESENCE.raw
        }
        ticking(sim)
        sim.connect(1, 2)
        testScheduler.advanceTimeBy(3600)
        testScheduler.runCurrent()
        val byDeadline = ids(sim, 2).containsAll(wanted) // by about 3.5 s
        assertTrue(sim.idle())
        assertTrue(has(sim, 2, wanted))
        assertTrue(byDeadline)
    }

    @Test
    fun aPeerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptly() = peerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptly(dropPresence = false)

    @Test
    fun aPeerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptlyWithItsPresencesLost() =
        peerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptly(dropPresence = true)

    @Test
    fun replayClaimsStayBoundedOnALinkThatNeverConfirms() = runMeshTest {
        // 1 verifies 2 (2's hello arrives) but nothing 1 sends ever reaches 2:
        // the link never confirms, and every reliable message 1 sends is claimed
        // for it. The claims must not outgrow what can be replayed.
        val sim = MeshSim(this, 2)
        sim.radio.dropFrames { from, to, _ -> from == 1 && to == 2 }
        sim.connect(1, 2)
        assertTrue(until { sim[1].messenger.isVerified(NodeId(2u)) })
        // The broadcasts run at one instant: no retry (and so no answer clearing claims) meanwhile.
        val start = sim.now
        repeat(3 * Messenger.RELIABLE_CAPACITY) { sim[1].messenger.broadcast(MessageType.PRESET, "P$it".encodeToByteArray()) }
        assertEquals(start, sim.now)
        val claims = sim[1].messenger.replayClaimCount(SimTransport.link(2))
        assertTrue(claims > 0)
        assertTrue(claims <= Messenger.RELIABLE_CAPACITY)
    }

    @Test
    fun helloRetriesStopWithTheTransportAndDontKeepTheMessengerAlive() = runMeshTest {
        val (t, m) = scripted(helloRetry = 20).let { it.t to it.m }
        // Node 9 never answers: the link stays unverified.
        t.emit(TransportEvent.LinkUp(LinkInfo(VerificationTest.l1, VerificationTest.caps, NodeId(9u))))
        testScheduler.advanceTimeBy(50)
        assertTrue(m.helloRetries >= 1)
        t.stop() // the app's stopTransport
        testScheduler.runCurrent()
        assertEquals(0, m.pendingTasks)
        // The Swift test checks the messenger is freed; here: run() returned and its scope is cancelled.
        assertTrue(m.isStopped)
        val retries = m.helloRetries
        testScheduler.advanceTimeBy(150)
        assertEquals(retries, m.helloRetries)
        assertTrue(retries < Messenger.HELLO_ATTEMPTS - 1)
    }

    @Test
    fun helloAnswersAreRateLimitedPerLink() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = scripted(clock).let { it.t to it.m }
        val link = VerificationTest.l1
        assertTrue(verified(link, 5u, t, m))
        fun hellosSent() = t.sent.count { it.first == link && isHello(it.second) }
        assertTrue(idle(m) { t.emittedFrames })
        val base = hellosSent()
        // 5 says hello again: it hasn't heard ours. Answered once…
        t.emit(TransportEvent.Frame(link, VerificationTest.hello(5u, 1u, 901u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(base + 1, hellosSent())
        t.emit(TransportEvent.Frame(link, VerificationTest.hello(5u, 1u, 902u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(base + 1, hellosSent()) // …not again within 2 s
        clock.advance(Messenger.HELLO_ANSWER_INTERVAL_SECONDS)
        t.emit(TransportEvent.Frame(link, VerificationTest.hello(5u, 1u, 903u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(base + 2, hellosSent())
        assertEquals(2, m.helloAnswersSent)
        assertFalse(t.sent.isEmpty())
    }
}
