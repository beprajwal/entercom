package com.beprajwal.entercom.core

import com.beprajwal.entercom.core.SealingTest.Companion.scripted
import com.beprajwal.entercom.core.SealingTest.Companion.sealedFrame
import com.beprajwal.entercom.core.VerificationTest.Companion.verified
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replay of authentic non-reliable frames: the cipher opens anything up to
 * 14 min old, so the messenger itself drops hello, presence, ACK and voice
 * older than the live window (2 min), and only presences newer than the
 * sender's last one touch the roster or coverage.
 */
class FreshnessTest {
    private val l1 = SealingTest.l1

    /** A sealed messenger (node 1) whose L1 is verified as node 3. */
    private suspend fun TestScope.rig(clock: ManualClock): SealingTest.Companion.Scripted {
        val s = scripted(clock)
        assertTrue(verified(l1, 3u, s.t, s.m))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        return s
    }

    private fun presence(sender: ULong, msgId: ULong, name: String? = null, neighbours: List<ULong> = emptyList(), ttl: UByte = 7u, millis: Long) =
        sealedFrame(
            MessageType.PRESENCE, msgId = msgId, sender = sender, ttl = ttl,
            payload = Presence.payload(name ?: "N$sender", neighbours.map { NodeId(it) }), timestampMillis = millis,
        )

    private fun clip(sender: ULong, msgId: ULong, millis: Long) = sealedFrame(
        MessageType.VOICE_CLIP, msgId = msgId, sender = sender, ttl = 7u,
        payload = VoiceClip(packets = listOf(byteArrayOf(1, 2))).encoded(), timestampMillis = millis,
    )

    @Test
    fun authenticPresenceAndClipReplayedThreeMinutesLaterAreDropped() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = rig(clock).let { Triple(it.t, it.m, it.rec) }
        val threeMinutesAgo = clock.wallMillis - 3 * 60_000
        t.emit(TransportEvent.Frame(l1, presence(9u, 70u, millis = threeMinutesAgo)))
        t.emit(TransportEvent.Frame(l1, clip(9u, 71u, threeMinutesAgo)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(received(rec.events).isEmpty())
        assertFalse(m.currentRoster().any { it.nodeId == NodeId(9u) })
        assertTrue(t.sent(70u).isEmpty() && t.sent(71u).isEmpty())
        assertEquals(2, m.staleFrames)
        // They didn't open as stale (the cipher's window is 14 min): the messenger dropped them.
        assertTrue(m.sealFailures.isEmpty())
    }

    @Test
    fun framesWithinTwoMinutesAreHandledNormally() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = rig(clock).let { Triple(it.t, it.m, it.rec) }
        val ninetySecondsAgo = clock.wallMillis - 90_000
        t.emit(TransportEvent.Frame(l1, presence(9u, 72u, millis = ninetySecondsAgo)))
        t.emit(TransportEvent.Frame(l1, clip(9u, 73u, ninetySecondsAgo)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(73uL) })
        assertTrue(until { m.currentRoster().any { it.nodeId == NodeId(9u) } })
        assertEquals(0, m.staleFrames)
    }

    @Test
    fun aStalePresenceFromADirectPeerLeavesItsCoverageAlone() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = rig(clock).let { it.t to it.m }
        // Node 4 is heard (two hops away), so it isn't unknown.
        t.emit(TransportEvent.Frame(l1, presence(4u, 74u, millis = clock.wallMillis)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.isSolePath(NodeId(4u)))
        // Node 3's presence from three minutes ago, listing 4.
        t.emit(TransportEvent.Frame(l1, presence(3u, 75u, neighbours = listOf(1u, 4u), ttl = 8u, millis = clock.wallMillis - 3 * 60_000)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.isSolePath(NodeId(4u)))
        // A current one counts.
        t.emit(TransportEvent.Frame(l1, presence(3u, 76u, neighbours = listOf(1u, 4u), ttl = 8u, millis = clock.wallMillis)))
        assertTrue(idle(m) { t.emittedFrames })
        assertFalse(m.isSolePath(NodeId(4u)))
    }

    @Test
    fun anOlderPresenceNeverRefreshesTheRoster() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = rig(clock).let { it.t to it.m }
        val now = clock.wallMillis
        t.emit(TransportEvent.Frame(l1, presence(9u, 77u, name = "NINE", millis = now - 5_000)))
        assertTrue(idle(m) { t.emittedFrames })
        // An authentic presence 9 sent earlier, never seen here: it says nothing
        // newer about 9, so it neither renames nor refreshes it.
        clock.advance(30.0)
        t.emit(TransportEvent.Frame(l1, presence(9u, 78u, name = "OLD NINE", millis = now - 20_000)))
        assertTrue(idle(m) { t.emittedFrames })
        val entry = m.currentRoster().first { it.nodeId == NodeId(9u) }
        assertEquals("NINE", entry.name)
        assertEquals(0.0, entry.lastHeard, 0.0)
    }

    @Test
    fun reliableFramesKeepTheirTenAndAHalfMinuteRule() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = rig(clock).let { Triple(it.t, it.m, it.rec) }
        // Carried for five minutes: still news, but no sign of life.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 79u, sender = 9u, ttl = 7u, timestampMillis = clock.wallMillis - 5 * 60_000)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(79uL) })
        assertTrue(idle(m) { t.emittedFrames })
        assertFalse(m.currentRoster().any { it.nodeId == NodeId(9u) })
        // Ninety seconds old: live (2 min allows for clock skew).
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 80u, sender = 9u, ttl = 7u, timestampMillis = clock.wallMillis - 90_000)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(79uL, 80uL) })
        assertTrue(until { m.currentRoster().any { it.nodeId == NodeId(9u) } })
        // Eleven minutes: dead, dropped and counted.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 81u, sender = 9u, ttl = 7u, timestampMillis = clock.wallMillis - 11 * 60_000)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(79uL, 80uL), received(rec.events).map { it.msgId })
        assertEquals(1, m.staleFrames)
    }

    @Test
    fun theLiveWindowIsInjectableAndCountsSealerStaleToo() = runMeshTest {
        val clock = ManualClock()
        val t = ScriptedTransport()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis }, relayDelay = { 0 },
            linkUpPresenceDelay = 20, runsPresenceTimer = false, replayPacing = 0, ackWindow = 0, ackJitter = { 0 },
            sealer = SealingTest.cipherA, liveMaxOriginAge = 10.0, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val rec = EventRecorder(mesh(), m.events)
        mesh().launch { m.run() }
        onTeardown { t.stop() }
        assertTrue(verified(l1, 3u, t, m))
        t.emit(TransportEvent.Frame(l1, clip(9u, 82u, clock.wallMillis - 20_000)))
        // Fifteen minutes: past the cipher's own window.
        t.emit(TransportEvent.Frame(l1, clip(9u, 83u, clock.wallMillis - 15 * 60_000)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(received(rec.events).isEmpty())
        assertEquals(2, m.staleFrames)
        assertEquals(mapOf(PayloadSealError.STALE to 1), m.sealFailures)
    }
}
