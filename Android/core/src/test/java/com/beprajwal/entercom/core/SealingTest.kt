package com.beprajwal.entercom.core

import com.beprajwal.entercom.core.MessengerTest.Companion.named
import com.beprajwal.entercom.core.MessengerTest.Companion.up
import com.beprajwal.entercom.core.VerificationTest.Companion.verified
import com.beprajwal.entercom.loop.LoopCipher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Every payload sealed with the loop key; frames that don't open are dropped,
 * counted by reason, never relayed and never touch the roster. Uses the real
 * [LoopCipher] (core itself only sees the [PayloadSealer] interface).
 */
class SealingTest {
    companion object {
        val cipherA = LoopCipher(ByteArray(32) { 0xA1.toByte() })
        val cipherB = LoopCipher(ByteArray(32) { 0xB2.toByte() })
        val caps = LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 1_000, reliable = true)
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")

        /** A frame as a sealed node would send it: header with the sealed length, payload sealed under [cipher]. */
        fun sealedFrame(
            type: MessageType = MessageType.PRESET, msgId: ULong, sender: ULong, ttl: UByte = 8u,
            payload: ByteArray = Presets.left.payload, cipher: LoopCipher = cipherA, timestampMillis: Long = wallNowMillis(),
        ): ByteArray {
            val raw = RawEnvelope(type.raw, ttl, 0u, msgId, NodeId(sender), timestampMillis.toULong(), ByteArray(payload.size + LoopCipher.OVERHEAD))
            val header = raw.encoded().copyOf(Envelope.HEADER_SIZE)
            return raw.copy(payload = cipher.seal(payload, header)).encoded()
        }

        class Scripted(val t: ScriptedTransport, val m: Messenger, val rec: EventRecorder<MessengerEvent>)

        /** A sealed messenger (node 1, loop A) on a scripted transport. Hello retries are off unless [helloRetry] is given. */
        fun TestScope.scripted(clock: ManualClock = ManualClock(), helloRetry: Long? = null): Scripted {
            val t = ScriptedTransport()
            val m = Messenger(
                NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                relayDelay = { 0 }, linkUpPresenceDelay = 20, runsPresenceTimer = false, replayPacing = 0,
                ackWindow = 0, ackJitter = { 0 }, sealer = cipherA, helloRetry = helloRetry,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            val rec = EventRecorder(mesh(), m.events)
            mesh().launch { m.run() }
            onTeardown { t.stop() }
            return Scripted(t, m, rec)
        }

        /** Raises L1 and L2, named by the radio as nodes 3 and 4, and verifies both with their nodes' hellos. */
        suspend fun TestScope.verifiedUp(t: ScriptedTransport, m: Messenger): Boolean {
            val one = verified(l1, 3u, t, m)
            val two = verified(l2, 4u, t, m)
            return one && two
        }

        fun open(frame: ByteArray, cipher: LoopCipher = cipherA): Pair<RawEnvelope, ByteArray> {
            val raw = Envelope.decodeHeader(frame)
            return raw to cipher.open(raw.payload, frame.copyOf(Envelope.HEADER_SIZE), wallNowMillis())
        }

        fun ByteArray.contains(other: ByteArray): Boolean =
            (0..size - other.size).any { start -> other.indices.all { this[start + it] == other[it] } }
    }

    @Test
    fun everyMessageTypeGoesOutSealed() = runMeshTest {
        val (endA, endB) = LoopbackTransport.pair(NodeId(1u), NodeId(2u))
        val clock = ManualClock()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val a = Messenger(
            NodeId(1u), "Alice", endA, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
            linkUpPresenceDelay = 20, ackWindow = 0, sealer = cipherA, dispatcher = dispatcher,
        )
        val b = Messenger(
            NodeId(2u), "Bob", endB, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
            linkUpPresenceDelay = 20, ackWindow = 0, sealer = cipherA, dispatcher = dispatcher,
        )
        val eventsA = EventRecorder(mesh(), a.events)
        val eventsB = EventRecorder(mesh(), b.events)
        mesh().launch { a.run() }
        mesh().launch { b.run() }
        onTeardown { endA.stop(); endB.stop() }
        endA.connect()
        // Hellos open on the other side: each learns the other's name.
        assertTrue(waitFor(eventsA, named("Bob", 2u)))
        assertTrue(waitFor(eventsB, named("Alice", 1u)))

        val result = a.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(waitFor(eventsB) { events -> received(events).map { it.payload.toList() } == listOf(Presets.hazard.payload.toList()) })
        assertTrue(waitFor(eventsA) { ReliableTest.deliveries(it, result.msgId).lastOrNull()?.acked == 1 })
        a.broadcast(MessageType.VOICE_CLIP, VoiceClip(packets = listOf(byteArrayOf(1, 2, 3))).encoded())
        b.broadcast(MessageType.LOOP_CONFIG, "config".encodeToByteArray())
        a.tickPresence()
        assertTrue(waitFor(eventsB) { received(it).size == 2 })
        assertTrue(waitFor(eventsA) { events -> received(events).map { it.type } == listOf(MessageType.LOOP_CONFIG) })
        assertTrue(waitFor(eventsB) { events -> events.any { e -> e is MessengerEvent.RosterChanged && e.entries.any { it.name == "Alice" } } })

        val types = mutableSetOf<MessageType>()
        for (frame in endA.sentFrames + endB.sentFrames) {
            val (raw, plaintext) = open(frame)
            types += MessageType.fromRaw(raw.rawType)!!
            assertEquals(plaintext.size + LoopCipher.OVERHEAD, raw.payload.size)
            if (plaintext.size >= 4) assertFalse(raw.payload.contains(plaintext))
            // And nobody else can read it.
            val e = assertThrows(PayloadSealException::class.java) {
                cipherB.open(raw.payload, frame.copyOf(Envelope.HEADER_SIZE), wallNowMillis())
            }
            assertEquals(PayloadSealError.FOREIGN_LOOP, e.error)
        }
        assertEquals(
            setOf(MessageType.HELLO, MessageType.PRESENCE, MessageType.PRESET, MessageType.ACK, MessageType.VOICE_CLIP, MessageType.LOOP_CONFIG),
            types,
        )
    }

    @Test
    fun replayedStoredFramesGoOutSealedAndStillOpen() = runMeshTest {
        // 1 – 2 send a preset and a config; 3 links to 2 later and gets both
        // replayed: the stored sealed bytes, flagged, ttl − 1.
        val sim = MeshSim(this, 3, replayPacing = 0)
        sim.link(listOf(1 to 2))
        assertTrue(sim.idle())
        sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        sim[1].messenger.broadcast(MessageType.LOOP_CONFIG, "config".encodeToByteArray())
        assertTrue(sim.idle())
        sim.link(listOf(2 to 3))
        assertTrue(sim.idle())
        assertEquals(setOf(MessageType.PRESET, MessageType.LOOP_CONFIG), received(sim[3].events.events).map { it.type }.toSet())

        val replayed = sim.radio.transmissions.filter { it.from == 2 && it.to == 3 }
            .map { it.frame to Envelope.decodeHeader(it.frame) }
            .filter { it.second.isReplayed }
        assertEquals(setOf(MessageType.PRESET, MessageType.LOOP_CONFIG), replayed.mapNotNull { MessageType.fromRaw(it.second.rawType) }.toSet())
        for ((frame, raw) in replayed) {
            assertEquals(Messenger.DEFAULT_TTL.toInt() - 1, raw.ttl.toInt())
            val plaintext = MeshSim.loopSealer.open(raw.payload, frame.copyOf(Envelope.HEADER_SIZE), sim.clock.wallMillis)
            assertEquals(plaintext.size + LoopCipher.OVERHEAD, raw.payload.size)
            assertFalse(raw.payload.contains(plaintext))
        }
    }

    @Test
    fun aFrameSealedJustBeforeUtcMidnightOpensJustAfter() = runMeshTest {
        // 23:59:59 UTC on day D, received at 00:00:01 on day D + 1: sealed under
        // D's loop tag, which the receiver still accepts as yesterday's.
        val midnight = 20_000L * 86_400_000
        val receiverNow = midnight + 1_000
        val t = ScriptedTransport()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { 0.0 }, wallClockMillis = { receiverNow }, relayDelay = { 0 },
            linkUpPresenceDelay = 20, runsPresenceTimer = false, replayPacing = 0, ackWindow = 0, ackJitter = { 0 },
            sealer = cipherA, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val rec = EventRecorder(mesh(), m.events)
        mesh().launch { m.run() }
        onTeardown { t.stop() }
        t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(3u))))
        t.emit(
            TransportEvent.Frame(
                l1,
                sealedFrame(MessageType.HELLO, msgId = 1u, sender = 3u, ttl = 1u, payload = Hello.payload("N3", NodeId(1u)), timestampMillis = midnight - 2_000),
            ),
        )
        val beforeMidnight = midnight - 1_000
        assertEquals(19_999u, LoopCipher.epochDay(beforeMidnight))
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 2u, sender = 3u, timestampMillis = beforeMidnight)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(2uL) })
        assertTrue(m.sealFailures.isEmpty())
    }

    @Test
    fun dedupOutlastsTheSealingWindowFromTheEarliestFirstSight() = runMeshTest {
        // A clip stamped 2 min ahead (the most the cipher allows) is first seen
        // at once and replayed 16 min later, when it is 14 min old by its stamp
        // — the oldest the cipher still opens. Dedup must still know it. (The
        // live window is widened so the clip reaches dedup.)
        val clock = ManualClock()
        val t = ScriptedTransport()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis }, relayDelay = { 0 },
            linkUpPresenceDelay = 20, runsPresenceTimer = false, replayPacing = 0, ackWindow = 0, ackJitter = { 0 },
            sealer = cipherA, liveMaxOriginAge = 30.0 * 60, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val rec = EventRecorder(mesh(), m.events)
        mesh().launch { m.run() }
        onTeardown { t.stop() }
        assertTrue(verified(l1, 3u, t, m))
        val clip = sealedFrame(
            MessageType.VOICE_CLIP, msgId = 30u, sender = 9u, ttl = 7u,
            payload = VoiceClip(packets = listOf(byteArrayOf(1))).encoded(), timestampMillis = clock.wallMillis + 119_500,
        )
        t.emit(TransportEvent.Frame(l1, clip))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(30uL) })
        clock.advance(16.0 * 60 - 1)
        // It does still open…
        val raw = Envelope.decodeHeader(clip)
        cipherA.open(raw.payload, clip.copyOf(Envelope.HEADER_SIZE), clock.wallMillis)
        // …but isn't delivered twice.
        t.emit(TransportEvent.Frame(l1, clip))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(30uL), received(rec.events).map { it.msgId })
        assertTrue(m.sealFailures.isEmpty())
    }

    @Test
    fun foreignLoopFramesAreDroppedCountedAndNeverRelayed() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(verifiedUp(t, m))
        // Another loop's hello, presence and preset, as its members would send them.
        t.emit(TransportEvent.Frame(l1, sealedFrame(MessageType.HELLO, msgId = 1u, sender = 9u, ttl = 1u, payload = Hello.payload("Mallory"), cipher = cipherB)))
        t.emit(TransportEvent.Frame(l1, sealedFrame(MessageType.PRESENCE, msgId = 2u, sender = 9u, payload = Presence.payload("Mallory", emptyList()), cipher = cipherB)))
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 3u, sender = 9u, cipher = cipherB)))
        assertTrue(idle(m) { t.emittedFrames })

        assertEquals(mapOf(PayloadSealError.FOREIGN_LOOP to 3), m.sealFailures)
        assertEquals(0, m.droppedFrames)
        assertTrue(received(rec.events).isEmpty())
        assertFalse(m.currentRoster().any { it.nodeId == NodeId(9u) })
        assertEquals(listOf("N3", "N4"), m.currentPeers().map { it.name })
        for (msgId in 1uL..3uL) assertTrue(t.sent(msgId).isEmpty())
    }

    @Test
    fun tamperedStaleAndPlaintextFramesAreDroppedByReason() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = scripted(clock).let { Triple(it.t, it.m, it.rec) }
        assertTrue(verifiedUp(t, m))

        // Tampered ciphertext (last byte of the GCM tag).
        val tampered = sealedFrame(msgId = 10u, sender = 9u)
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        t.emit(TransportEvent.Frame(l1, tampered))
        // A changed authenticated header field (msgId), CRC fixed up.
        val spliced = Envelope.decodeHeader(sealedFrame(msgId = 11u, sender = 9u)).copy(msgId = 12u)
        t.emit(TransportEvent.Frame(l1, spliced.encoded()))
        // Authentic but 15 minutes old: a captured frame replayed later.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 13u, sender = 9u, timestampMillis = clock.wallMillis - 15 * 60_000)))
        // An unsealed frame: too short to hold the framing.
        t.emit(TransportEvent.Frame(l1, MessengerTest.frame(msgId = 14u, sender = 9u)))
        assertTrue(idle(m) { t.emittedFrames })

        assertEquals(mapOf(PayloadSealError.AUTH_FAILED to 2, PayloadSealError.STALE to 1, PayloadSealError.MALFORMED to 1), m.sealFailures)
        assertTrue(received(rec.events).isEmpty())
        assertFalse(m.currentRoster().any { it.nodeId == NodeId(9u) })
        for (msgId in 10uL..14uL) assertTrue(t.sent(msgId).isEmpty())

        // A rejected copy doesn't burn the msgId: the genuine frame still lands.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 10u, sender = 9u)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(10uL) })
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(l2), t.sent(10u))
    }

    @Test
    fun relayedAndReplayedCopiesStillOpen() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(verifiedUp(t, m))
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 20u, sender = 9u, ttl = 5u)))
        assertTrue(waitFor(rec) { received(it).size == 1 })
        assertTrue(idle(m) { t.emittedFrames })
        // Our relay: ttl − 1 and a fresh CRC, payload untouched, still opens.
        val relayed = t.sent.first { it.first == l2 && msgIdOf(it.second) == 20uL }
        val (raw, plaintext) = open(relayed.second)
        assertEquals(4, raw.ttl.toInt())
        assertArrayEquals(Presets.left.payload, plaintext)
        // The delivered envelope carries the plaintext.
        assertArrayEquals(Presets.left.payload, received(rec.events).first().payload)
    }

    @Test
    fun payloadLimitLeavesRoomForTheSealingOverhead() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        assertEquals(Envelope.MAX_PAYLOAD - LoopCipher.OVERHEAD, m.maxPayload)
        assertTrue(verifiedUp(t, m))
        m.broadcast(MessageType.VOICE_CLIP, ByteArray(m.maxPayload))
        try {
            m.broadcast(MessageType.VOICE_CLIP, ByteArray(m.maxPayload + 1))
            fail("a payload over maxPayload was sent")
        } catch (e: EnvelopeEncodeException) {
            assertEquals(Envelope.EncodeError.PayloadTooLarge(m.maxPayload + 1), e.error)
        }
        // Unsealed, the whole envelope payload is available.
        val plain = Messenger(NodeId(5u), "P", ScriptedTransport(), dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals(Envelope.MAX_PAYLOAD, plain.maxPayload)
    }

    @Test
    fun busyMeshDedupRemembersFourteenMinutesOfMsgIds() = runMeshTest {
        // Unsealed: dedup is independent of sealing. 5 000 messages in 14
        // minutes (≈ 6/s) and the first one replayed at the end must still be
        // recognised.
        val clock = ManualClock()
        val t = ScriptedTransport()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis }, relayDelay = { 0 },
            linkUpPresenceDelay = 20, runsPresenceTimer = false, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val rec = EventRecorder(mesh(), m.events)
        mesh().launch { m.run() }
        onTeardown { t.stop() }
        assertTrue(up(listOf(l1), t, m))
        val first = MessengerTest.frame(MessageType.VOICE_CLIP, msgId = 1u, sender = 9u, ttl = 1u)
        t.emit(TransportEvent.Frame(l1, first))
        for (i in 2uL..5_000uL) {
            if (i % 6uL == 0uL) clock.advance(1.0)
            t.emit(TransportEvent.Frame(l1, MessengerTest.frame(MessageType.VOICE_CLIP, msgId = i, sender = 9u, ttl = 1u)))
        }
        assertTrue(clock.now < 14 * 60)
        t.emit(TransportEvent.Frame(l1, first))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(5_000, received(rec.events).size)
    }
}
