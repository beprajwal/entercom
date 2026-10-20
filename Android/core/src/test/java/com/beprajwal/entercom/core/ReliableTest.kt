package com.beprajwal.entercom.core

import com.beprajwal.entercom.core.MessengerTest.Companion.unknownFrame
import com.beprajwal.entercom.core.MessengerTest.Companion.up
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** ACKs, sender delivery tracking and store-and-forward replay, on the mesh simulator and on a scripted transport. */
class ReliableTest {
    data class Delivery(val msgId: ULong, val acked: Int, val expected: Int)

    companion object {
        fun deliveries(events: List<MessengerEvent>, msgId: ULong? = null): List<Delivery> =
            events.filterIsInstance<MessengerEvent.Delivery>()
                .filter { msgId == null || it.msgId == msgId }
                .map { Delivery(it.msgId, it.acked, it.expected) }

        class Scripted(val t: ScriptedTransport, val m: Messenger, val rec: EventRecorder<MessengerEvent>)

        /** Node 1 ("Alice") on a scripted transport with a manual clock, zero relay delay and zero replay pacing. */
        fun TestScope.scripted(clock: ManualClock = ManualClock(), ackWindow: Long = 0, replayPacing: Long = 0): Scripted {
            val t = ScriptedTransport()
            val m = Messenger(
                NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                relayDelay = { 0 }, linkUpPresenceDelay = 20, runsPresenceTimer = false, replayPacing = replayPacing,
                ackWindow = ackWindow, ackJitter = { 0 }, dispatcher = StandardTestDispatcher(testScheduler),
            )
            val rec = EventRecorder(mesh(), m.events)
            mesh().launch { m.run() }
            onTeardown { t.stop() }
            return Scripted(t, m, rec)
        }

        fun frame(
            type: MessageType = MessageType.PRESET, msgId: ULong, sender: ULong, ttl: UByte = 8u, payload: ByteArray? = null,
            flags: UByte = 0u, timestampMillis: Long = wallNowMillis(),
        ): ByteArray {
            val body = payload ?: when (type) {
                MessageType.HELLO, MessageType.PRESENCE -> Hello.payload("N$sender")
                MessageType.VOICE_CLIP -> VoiceClip(packets = listOf(byteArrayOf(1, 2, 3))).encoded()
                else -> Presets.left.payload
            }
            return Envelope(
                type = type, ttl = ttl, flags = flags, msgId = msgId, senderId = NodeId(sender),
                timestampMillis = timestampMillis.toULong(), payload = body,
            ).encoded()
        }

        fun ackFrame(msgId: ULong, acking: ULong, sender: ULong, ttl: UByte = 8u): ByteArray =
            frame(MessageType.ACK, msgId = msgId, sender = sender, ttl = ttl, payload = Ack.payload(acking))

        /** Our own ACKs among the frames sent, as acked msgIds by link. */
        fun ownAcks(t: ScriptedTransport): List<Pair<LinkId, ULong>> = t.sent.flatMap { (link, frame) ->
            val e = runCatching { Envelope.decode(frame) }.getOrNull()
            if (e == null || e.type != MessageType.ACK || e.senderId != NodeId(1u)) return@flatMap emptyList()
            val acked = runCatching { Ack.decode(e.payload) }.getOrNull() ?: return@flatMap emptyList()
            acked.map { link to it }
        }

        fun senderOf(frame: ByteArray): ULong? = runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.senderId?.raw

        /** Our frames sent on [link] of [type], in send order. */
        fun sent(t: ScriptedTransport, link: LinkId, type: MessageType): List<Envelope> =
            t.sent.filter { it.first == link }.mapNotNull { runCatching { Envelope.decode(it.second) }.getOrNull() }.filter { it.type == type }

        /** Raises [link] and has its peer [peer] say hello on it. */
        suspend fun TestScope.upWithHello(link: LinkId, peer: ULong, t: ScriptedTransport, m: Messenger): Boolean {
            if (!up(listOf(link), t, m)) return false
            t.emit(TransportEvent.Frame(link, frame(MessageType.HELLO, msgId = Random.nextLong().toULong() or 1uL, sender = peer, ttl = 1u)))
            return until { m.currentPeers().any { it.link == link && it.nodeId == NodeId(peer) } }
        }

        /** Our own ACKs of [msgId], as distinct ACK envelopes (by their msgId). */
        fun ownAckEnvelopes(t: ScriptedTransport, msgId: ULong): Set<ULong> = t.sent.mapNotNull { (_, frame) ->
            val e = runCatching { Envelope.decode(frame) }.getOrNull() ?: return@mapNotNull null
            if (e.type != MessageType.ACK || e.senderId != NodeId(1u)) return@mapNotNull null
            if (runCatching { Ack.decode(e.payload) }.getOrNull()?.contains(msgId) != true) return@mapNotNull null
            e.msgId
        }.toSet()

        suspend fun hops(node: ULong, m: Messenger): Int? = m.currentRoster().firstOrNull { it.nodeId == NodeId(node) }?.hops

        fun receivedAt(node: MeshSim.Node): List<Envelope> = received(node.events.events)

        /** ACK envelopes acknowledging [msgId] that crossed the simulated air (relayed copies included). */
        fun ackTransmissions(sim: MeshSim, msgId: ULong): List<Pair<SimRadio.Transmission, Envelope>> =
            sim.radio.transmissions.mapNotNull { tx ->
                val envelope = MeshSim.opened(tx.frame) ?: return@mapNotNull null
                if (envelope.type != MessageType.ACK) return@mapNotNull null
                if (runCatching { Ack.decode(envelope.payload) }.getOrNull()?.contains(msgId) != true) return@mapNotNull null
                tx to envelope
            }

        /** Waits until [node]'s roster lists exactly [nodes]. */
        suspend fun TestScope.rosterLists(node: MeshSim.Node, nodes: Set<Int>): Boolean =
            until { node.messenger.currentRoster().map { it.nodeId.raw.toInt() }.toSet() == nodes }

        /** ACK envelopes that crossed the air acknowledging any of [msgIds]. */
        fun ackTransmissionCount(sim: MeshSim, msgIds: Set<ULong>): Int = sim.radio.transmissions.count { tx ->
            val e = MeshSim.opened(tx.frame)
            e != null && e.type == MessageType.ACK && (runCatching { Ack.decode(e.payload) }.getOrNull() ?: emptyList()).any { it in msgIds }
        }

        /** Node 1 sends a preset once every node knows every other; returns its ACK transmissions once all members have acked. */
        suspend fun TestScope.ackCostOfOnePreset(sim: MeshSim, members: Int): Int {
            assertTrue(sim.settle())
            assertTrue(rosterLists(sim[1], (2..members + 1).toSet()))
            assertTrue(sim.idle())
            val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
            assertTrue(waitFor(sim[1].events) { deliveries(it, result.msgId).lastOrNull()?.acked == members })
            assertTrue(sim.idle())
            assertEquals(Delivery(result.msgId, members, members), deliveries(sim[1].events.events, result.msgId).last())
            return ackTransmissionCount(sim, setOf(result.msgId))
        }

        /**
         * Line 1 – … – n, preset from 1: member k is k − 1 hops out. Member 2
         * acks straight back (1 transmission). Member k ≥ 3 floods with ttl k:
         * k − 1 transmissions back to 1 and min(n − k, k) onward. For n = 6: 21.
         */
        fun lineAckBound(n: Int): Int = 1 + (3..n).sumOf { (it - 1) + minOf(n - it, it) }
    }

    // ACKs (scripted)

    @Test
    fun onlyAFirstDeliveryOfAReliableMessageIsAcked() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), t, m))
        val preset = frame(msgId = 960u, sender = 9u)
        t.emit(TransportEvent.Frame(l1, preset))
        t.emit(TransportEvent.Frame(l2, preset)) // duplicate: no second ACK
        t.emit(TransportEvent.Frame(l1, frame(MessageType.VOICE_CLIP, msgId = 961u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, frame(MessageType.PRESENCE, msgId = 962u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 963u, acking = 5u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, unknownFrame(msgId = 964u, sender = 9u)))

        assertTrue(until { received(rec.events).size == 2 })
        assertTrue(idle(m) { t.emittedFrames })
        val acks = ownAcks(t)
        // One ACK, flooded to every link like any message of ours.
        assertEquals(listOf(960uL, 960uL), acks.map { it.second })
        assertEquals(setOf(l1, l2), acks.map { it.first }.toSet())
        val ownAckFrames = t.sent.filter { typeOf(it.second) == MessageType.ACK && senderOf(it.second) == 1uL }
        assertEquals(1, ownAckFrames.mapNotNull { msgIdOf(it.second) }.toSet().size)
    }

    @Test
    fun senderCountsEachAckerOnceAndNeverAcksAnAck() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), t, m))
        val result = m.broadcast(MessageType.PRESET, Presets.puncture.payload)
        // Nobody in the roster yet: nothing expected.
        assertTrue(until { deliveries(rec.events) == listOf(Delivery(result.msgId, 0, 0)) })

        // Member 9 acks twice (two ACK msgIds); member 8's ACK comes in over both links.
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 970u, acking = result.msgId, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 971u, acking = result.msgId, sender = 9u)))
        t.emit(TransportEvent.Frame(l2, ackFrame(msgId = 972u, acking = result.msgId, sender = 8u, ttl = 6u)))
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 972u, acking = result.msgId, sender = 8u, ttl = 6u)))
        // An ACK for someone else's message is only relayed.
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 973u, acking = 12345u, sender = 7u)))

        assertTrue(idle(m) { t.emittedFrames })
        // A member who acks was a recipient even if the roster didn't expect it.
        assertEquals(
            listOf(Delivery(result.msgId, 0, 0), Delivery(result.msgId, 1, 1), Delivery(result.msgId, 2, 2)),
            deliveries(rec.events),
        )
        assertTrue(ownAcks(t).isEmpty())
        assertEquals(listOf(l2), t.sent(973u)) // relayed like any message
        assertEquals(listOf(l2), t.sent(970u))
        assertTrue(received(rec.events).isEmpty())
    }

    @Test
    fun voiceIsNotTracked() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(up(listOf(LinkId("L1")), t, m))
        val result = m.broadcast(MessageType.VOICE_CLIP, VoiceClip(packets = listOf(byteArrayOf(1))).encoded())
        t.emit(TransportEvent.Frame(LinkId("L1"), ackFrame(msgId = 980u, acking = result.msgId, sender = 9u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(deliveries(rec.events).isEmpty())
    }

    @Test
    fun malformedAckIsDroppedAndNotRelayed() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), t, m))
        t.emit(TransportEvent.Frame(l1, frame(MessageType.ACK, msgId = 990u, sender = 9u, payload = byteArrayOf(1, 2))))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(1, m.droppedFrames)
        assertTrue(t.sent(990u).isEmpty())
    }

    // Store-and-forward (scripted)

    @Test
    fun replayDropsMessagesOlderThanTenMinutes() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = scripted(clock).let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 801u, sender = 9u, timestampMillis = clock.wallMillis)))
        assertTrue(until { received(rec.events).size == 1 })
        clock.advance(300.0)
        t.emit(TransportEvent.Frame(l1, frame(msgId = 802u, sender = 9u, timestampMillis = clock.wallMillis)))
        assertTrue(until { received(rec.events).size == 2 })
        assertTrue(idle(m) { t.emittedFrames })
        // 801 is 631 s old (past retention plus the 30 s skew allowance), 802 is 331 s old.
        clock.advance(331.0)

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        val replayed = sent(t, l2, MessageType.PRESET)
        assertEquals(listOf(802uL), replayed.map { it.msgId })
        assertEquals(listOf(Messenger.DEFAULT_TTL.toInt() - 1), replayed.map { it.ttl.toInt() })
        assertEquals(listOf(l2), t.sent(802u)) // the new link only
    }

    @Test
    fun replayKeepsTheNewestTwoHundredNewestFirst() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        val ids = (1000uL until 1205uL).toList()
        for (id in ids) t.emit(TransportEvent.Frame(l1, frame(msgId = id, sender = 9u)))
        assertTrue(until { received(rec.events).size == ids.size })
        assertTrue(idle(m) { t.emittedFrames })

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(ids.takeLast(200).reversed(), sent(t, l2, MessageType.PRESET).map { it.msgId })
        // Hello first: the peer learns who we are before the catch-up.
        assertEquals(MessageType.HELLO, t.sent.first { it.first == l2 }.let { typeOf(it.second) })
    }

    @Test
    fun ownReliableMessagesReplayAsRelays() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        val result = m.broadcast(MessageType.PRESET, Presets.right.payload)
        assertTrue(idle(m) { t.emittedFrames })

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        val replayed = sent(t, l2, MessageType.PRESET)
        assertEquals(listOf(result.msgId), replayed.map { it.msgId })
        assertEquals(listOf(Messenger.DEFAULT_TTL.toInt() - 1), replayed.map { it.ttl.toInt() })
        assertEquals(listOf(NodeId(1u)), replayed.map { it.senderId })
        assertTrue(replayed.all { it.isReplayed })
    }

    @Test
    fun onlyReliableMessagesAreStored() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        t.emit(TransportEvent.Frame(l1, frame(MessageType.HELLO, msgId = 900u, sender = 9u, ttl = 1u)))
        t.emit(TransportEvent.Frame(l1, frame(MessageType.VOICE_CLIP, msgId = 901u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, frame(MessageType.PRESENCE, msgId = 902u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, ackFrame(msgId = 903u, acking = 5u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, unknownFrame(msgId = 904u, sender = 9u)))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 905u, sender = 9u)))
        assertTrue(until { received(rec.events).size == 2 })
        val voice = m.broadcast(MessageType.VOICE_CLIP, VoiceClip(packets = listOf(byteArrayOf(1))).encoded())
        assertTrue(idle(m) { t.emittedFrames })
        val ownAckIds = t.sent.filter { typeOf(it.second) == MessageType.ACK }.mapNotNull { msgIdOf(it.second) }.toSet()
        assertEquals(1, ownAckIds.size)

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        val onL2 = t.sent.filter { it.first == l2 }.map { Envelope.decodeHeader(it.second) }
        val notStored = setOf(900uL, 901uL, 902uL, 903uL, 904uL, voice.msgId) + ownAckIds
        assertTrue(onL2.none { it.msgId in notStored })
        assertEquals(listOf(905uL), onL2.filter { it.rawType == MessageType.PRESET.raw }.map { it.msgId })
        // What else crossed: our hello and the coalesced link-up presence.
        assertEquals(
            listOf(MessageType.PRESET, MessageType.HELLO, MessageType.PRESENCE).map { it.raw.toInt() }.sorted(),
            onL2.map { it.rawType.toInt() }.sorted(),
        )
    }

    /** Unsealed, the delivered envelope's payload is the app's own copy: changing it can't change what is stored and replayed. */
    @Test
    fun theDeliveredPayloadIsACopy() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 940u, sender = 9u)))
        assertTrue(until { received(rec.events).size == 1 })
        received(rec.events).single().payload.fill(0x58)
        assertTrue(idle(m) { t.emittedFrames })

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        val replayed = sent(t, l2, MessageType.PRESET).single()
        assertTrue(replayed.payload.contentEquals(Presets.left.payload))
    }

    @Test
    fun storedFrameWithTTLOneIsNotReplayed() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 951u, sender = 9u, ttl = 1u)))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 952u, sender = 9u, ttl = 2u)))
        assertTrue(until { received(rec.events).size == 2 })
        assertTrue(idle(m) { t.emittedFrames })

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        val replayed = sent(t, l2, MessageType.PRESET)
        assertEquals(listOf(952uL), replayed.map { it.msgId })
        assertEquals(listOf(1), replayed.map { it.ttl.toInt() })
    }

    @Test
    fun replayStopsWhenTheLinkDrops() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        for (id in 1300uL until 1303uL) t.emit(TransportEvent.Frame(l1, frame(msgId = id, sender = 9u)))
        assertTrue(until { received(rec.events).size == 3 })
        assertTrue(idle(m) { t.emittedFrames })

        t.hold(l2) // our hello parks, so the replay (which follows it) hasn't started
        assertTrue(upWithHello(l2, 7u, t, m))
        t.emit(TransportEvent.LinkDown(l2))
        assertTrue(until { m.currentPeers().all { it.link != l2 } })
        t.release(l2)
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(sent(t, l2, MessageType.PRESET).isEmpty())
    }

    // Stale re-delivery

    @Test
    fun presetForgottenBySharedDedupIsNotDeliveredAgain() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        assertTrue(up(listOf(l1), t, m))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 700u, sender = 9u)))
        assertTrue(until { received(rec.events).size == 1 })
        // Other traffic (more than M2's 500-entry dedup held; today's holds 16 384,
        // so the reliable dedup and the replay store are what this pins).
        for (id in 10_000uL until 10_600uL) t.emit(TransportEvent.Frame(l1, frame(MessageType.PRESENCE, msgId = id, sender = 8u)))
        assertTrue(idle(m) { t.emittedFrames })

        // A neighbour replays it (one hop further on).
        t.emit(TransportEvent.Frame(l1, frame(msgId = 700u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(700uL), received(rec.events).map { it.msgId })
        assertEquals(1, ownAckEnvelopes(t, 700u).size)
    }

    @Test
    fun presetPastRetentionByOriginAgeIsDroppedEntirely() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = scripted(clock).let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        assertTrue(up(listOf(l1, l2), t, m))
        clock.advance(700.0)
        val stale = clock.wallMillis - 631_000 // retention + 30 s skew + 1 s
        t.emit(TransportEvent.Frame(l1, frame(msgId = 710u, sender = 9u, timestampMillis = stale)))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 711u, sender = 9u, timestampMillis = clock.wallMillis - 620_000)))
        assertTrue(until { received(rec.events).size == 1 })
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(711uL), received(rec.events).map { it.msgId }) // within the skew allowance
        assertTrue(t.sent(710u).isEmpty()) // not relayed
        assertTrue(ownAckEnvelopes(t, 710u).isEmpty())

        assertTrue(upWithHello(l3, 5u, t, m))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(t.sent(710u).isEmpty()) // not stored, so not replayed
    }

    // Replayed frames and the roster

    @Test
    fun replayedOrOldPresetLeavesTheRosterAlone() = runMeshTest {
        val clock = ManualClock()
        val (t, m, rec) = scripted(clock).let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        assertTrue(up(listOf(l1), t, m))
        // Member 9 is three hops away, last heard at 0.
        t.emit(TransportEvent.Frame(l1, frame(MessageType.PRESENCE, msgId = 600u, sender = 9u, ttl = 6u, timestampMillis = clock.wallMillis)))
        assertTrue(until { hops(9u, m) == 3 })
        clock.advance(61.0)
        assertEquals(1, m.currentRoster().first { it.nodeId == NodeId(9u) }.segments(clock.now))

        // A replayed preset (fresh timestamp, flagged) and an unflagged one carried for
        // three minutes (past the 2-min live window), both arriving over one hop.
        t.emit(TransportEvent.Frame(l1, frame(msgId = 601u, sender = 9u, ttl = 8u, flags = Envelope.REPLAYED_FLAG, timestampMillis = clock.wallMillis)))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 602u, sender = 9u, ttl = 8u, timestampMillis = clock.wallMillis - 180_000)))
        // A duplicate of the replayed one too.
        t.emit(TransportEvent.Frame(l1, frame(msgId = 601u, sender = 9u, ttl = 7u, flags = Envelope.REPLAYED_FLAG, timestampMillis = clock.wallMillis)))
        assertTrue(until { received(rec.events).size == 2 })
        assertTrue(idle(m) { t.emittedFrames })

        val entry = m.currentRoster().firstOrNull { it.nodeId == NodeId(9u) }
        assertNotNull(entry)
        assertEquals(0.0, entry!!.lastHeard, 0.0)
        assertEquals(3, entry.hops)
        assertEquals(1, entry.segments(clock.now))
        // Still silent for over a minute, so our own preset doesn't expect it.
        val result = m.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(until { deliveries(rec.events, result.msgId) == listOf(Delivery(result.msgId, 0, 0)) })
    }

    // ACK routing and batching

    @Test
    fun ackToADirectPeerGoesOverItsLinkOnlyWithTTLOne() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(upWithHello(l1, 9u, t, m))
        assertTrue(upWithHello(l2, 8u, t, m))
        // 9's preset reaches us the long way round, via 8: still acked straight to 9.
        t.emit(TransportEvent.Frame(l2, frame(msgId = 720u, sender = 9u, ttl = 7u)))
        assertTrue(until { received(rec.events).size == 1 })
        assertTrue(idle(m) { t.emittedFrames })
        val acks = sent(t, l1, MessageType.ACK) + sent(t, l2, MessageType.ACK)
        assertEquals(1, acks.size)
        assertEquals(listOf(1), sent(t, l1, MessageType.ACK).map { it.ttl.toInt() })
        assertEquals(listOf(listOf(720uL)), acks.map { Ack.decode(it.payload) })
    }

    @Test
    fun ackFloodTTLIsHopsTravelledPlusOne() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), t, m))
        t.emit(TransportEvent.Frame(l1, frame(msgId = 730u, sender = 9u, ttl = 5u))) // 4 hops
        assertTrue(until { received(rec.events).size == 1 })
        assertTrue(idle(m) { t.emittedFrames })
        val acks = sent(t, l1, MessageType.ACK) + sent(t, l2, MessageType.ACK)
        assertEquals(listOf(5, 5), acks.map { it.ttl.toInt() })
        assertEquals(1, acks.map { it.msgId }.toSet().size)
    }

    @Test
    fun acksWithinTheWindowShareEnvelopesOfAtMost32() = runMeshTest {
        val (t, m, rec) = scripted(ackWindow = 300).let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), t, m))
        val ids = (2000uL until 2040uL).toList()
        // Two hops and eight: the batch floods at the larger ttl.
        for (id in ids) t.emit(TransportEvent.Frame(l1, frame(msgId = id, sender = 9u, ttl = if (id == 2000uL) 1u else 7u)))
        assertTrue(until { received(rec.events).size == ids.size })
        assertTrue(idle(m) { t.emittedFrames })
        val acks = sent(t, l2, MessageType.ACK)
        assertEquals(2, acks.size)
        val batches = acks.map { Ack.decode(it.payload) }
        assertEquals(listOf(8, 32), batches.map { it.size }.sorted())
        assertEquals(ids.toSet(), batches.flatten().toSet())
        assertTrue(acks.all { it.ttl == Messenger.DEFAULT_TTL })
        assertEquals(2, sent(t, l1, MessageType.ACK).size)
    }

    // Replay: holders and per-link generation

    @Test
    fun staleReplayStopsWhenItsLinkFlapsMidReplay() = runMeshTest {
        val (t, m, rec) = scripted(replayPacing = 200).let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1), t, m))
        val ids = (1400uL until 1404uL).toList()
        for (id in ids) t.emit(TransportEvent.Frame(l1, frame(msgId = id, sender = 9u)))
        assertTrue(until { received(rec.events).size == ids.size })
        assertTrue(idle(m) { t.emittedFrames })

        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(until { sent(t, l2, MessageType.PRESET).size == 1 })
        // Down and straight back up while the first replay sleeps between frames.
        t.emit(TransportEvent.LinkDown(l2))
        assertTrue(until { m.currentPeers().all { it.link != l2 } })
        val mark = t.sent.size
        assertTrue(upWithHello(l2, 7u, t, m))
        assertTrue(idle(m) { t.emittedFrames })

        val after = t.sent.drop(mark).filter { it.first == l2 }
            .mapNotNull { runCatching { Envelope.decode(it.second) }.getOrNull() }.filter { it.type == MessageType.PRESET }.map { it.msgId }
        assertEquals("sent twice after the re-link: $after", after.toSet().size, after.size)
    }

    @Test
    fun flappingLinkReplaysEachMessageOncePerPeer() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(upWithHello(l1, 8u, t, m))
        val ids = (1500uL until 1503uL).toList()
        for (id in ids) t.emit(TransportEvent.Frame(l1, frame(msgId = id, sender = 9u, ttl = 7u)))
        assertTrue(until { received(rec.events).size == ids.size })
        assertTrue(idle(m) { t.emittedFrames })

        repeat(10) {
            assertTrue(upWithHello(l2, 7u, t, m))
            assertTrue(idle(m) { t.emittedFrames })
            t.emit(TransportEvent.LinkDown(l2))
            assertTrue(until { m.currentPeers().all { it.link != l2 } })
        }
        val replayed = sent(t, l2, MessageType.PRESET).map { it.msgId }
        println("replayed over a link flapping 10 times: ${replayed.size} frames for ${ids.size} msgIds")
        assertEquals(ids, replayed.sorted())
        // Never back to the neighbour it came from, nor its originator.
        assertTrue(sent(t, l1, MessageType.PRESET).isEmpty())
    }

    // ACKs and sender tracking (simulator)

    @Test
    fun lineOfFourAcksBackToTheSender() = runMeshTest {
        val sim = MeshSim.line(this, 4)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3, 4)))
        assertTrue(sim.idle())

        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        val done = Delivery(result.msgId, 3, 3)
        assertTrue(waitFor(sim[1].events) { deliveries(it).lastOrNull() == done })
        assertTrue(sim.idle())

        // Once at send with nothing acked, then once per new ACK.
        val seen = deliveries(sim[1].events.events, result.msgId)
        assertEquals(listOf(0, 1, 2, 3), seen.map { it.acked })
        assertTrue(seen.all { it.expected == 3 })
        for (i in 2..4) assertEquals("node $i", listOf(result.msgId), receivedAt(sim[i]).map { it.msgId })
        // Each member originated exactly one ACK for it: the direct peer at ttl 1
        // to the sender only, the others at (hops travelled + 1).
        val acks = ackTransmissions(sim, result.msgId)
        val ackIds = acks.groupBy({ it.second.senderId }, { it.second.msgId }).mapValues { it.value.toSet() }
        assertEquals(setOf(NodeId(2u), NodeId(3u), NodeId(4u)), ackIds.keys)
        assertTrue(ackIds.values.all { it.size == 1 })
        val originals = acks.filter { it.first.from == it.second.senderId.raw.toInt() }
        val ttls = originals.groupBy({ it.first.from }, { it.second.ttl.toInt() }).mapValues { it.value.toSet() }
        assertEquals(mapOf(2 to setOf(1), 3 to setOf(3), 4 to setOf(4)), ttls)
        assertEquals(listOf(1), originals.filter { it.first.from == 2 }.map { it.first.to })
    }

    @Test
    fun expectedExcludesMembersSilentForOverAMinute() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3)))
        assertTrue(sim.idle())

        // Member 3 drops off and goes silent; member 2 stays fresh.
        sim.disconnect(2, 3)
        assertTrue(sim.settle())
        assertTrue(sim.idle())
        sim.advance(61.0)
        sim[2].messenger.tickPresence()
        assertTrue(sim.idle())
        assertEquals(2, sim[1].messenger.currentRoster().size) // 3 is still listed, just stale

        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.stopping.payload)
        assertTrue(waitFor(sim[1].events) { deliveries(it, result.msgId).size == 2 })
        assertTrue(sim.idle())
        assertEquals(
            listOf(Delivery(result.msgId, 0, 1), Delivery(result.msgId, 1, 1)),
            deliveries(sim[1].events.events, result.msgId),
        )
    }

    @Test
    fun acksAreRelayedButNeverDeliveredOrTrackedElsewhere() = runMeshTest {
        val sim = MeshSim.line(this, 4)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3, 4)))
        assertTrue(sim.idle())

        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.regroup.payload)
        assertTrue(waitFor(sim[1].events) { deliveries(it).lastOrNull()?.acked == 3 })
        assertTrue(sim.idle())

        // Member 4's ACK reached member 1 only through relays at 3 and 2.
        val fromFour = ackTransmissions(sim, result.msgId).filter { it.second.senderId == NodeId(4u) }
        assertEquals(setOf("4>3", "3>2", "2>1"), fromFour.map { "${it.first.from}>${it.first.to}" }.toSet())
        for (node in sim.nodes) {
            assertTrue("node ${node.number}", receivedAt(node).all { it.type == MessageType.PRESET })
            if (node.number != 1) assertTrue("node ${node.number}", deliveries(node.events.events).isEmpty())
        }
    }

    // Store-and-forward (simulator)

    @Test
    fun partitionCatchesUpOnReconnect() = runMeshTest {
        val sim = MeshSim.line(this, 4)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3, 4)))
        assertTrue(sim.idle())

        sim.disconnect(2, 3) // {1, 2} | {3, 4}
        assertTrue(sim.settle())
        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(2)) })
        assertTrue(sim.idle())
        assertTrue(receivedAt(sim[3]).isEmpty())
        assertTrue(receivedAt(sim[4]).isEmpty())
        assertEquals(Delivery(result.msgId, 1, 3), deliveries(sim[1].events.events).last())

        sim.connect(2, 3)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(3, 4)) })
        assertTrue(waitFor(sim[1].events) { deliveries(it).lastOrNull()?.acked == 3 })
        assertTrue(sim.idle())
        for (i in 2..4) assertEquals("node $i", listOf(result.msgId), receivedAt(sim[i]).map { it.msgId })
        assertEquals(listOf(0, 1, 2, 3), deliveries(sim[1].events.events, result.msgId).map { it.acked })
        // Node 2 stored it as it arrived straight from 1 (ttl 8) and replays it
        // over the new link as a relay (ttl − 1); node 3 relays it on to 4.
        val tx = sim.transmissions(result.msgId)
        val replayed = Envelope.decodeHeader(tx.first { it.from == 2 && it.to == 3 }.frame)
        assertEquals(Messenger.DEFAULT_TTL.toInt() - 1, replayed.ttl.toInt())
        assertTrue(replayed.isReplayed)
        // The relay of a replayed frame stays marked as replayed.
        assertTrue(Envelope.decodeHeader(tx.first { it.from == 3 && it.to == 4 }.frame).isReplayed)
        // So it never refreshed the originator in 3's or 4's roster.
        assertTrue(tx.filter { it.from == 1 }.none { Envelope.decodeHeader(it.frame).isReplayed })
    }

    /** A loop config message is reliable like a preset — delivered, acked, stored and replayed to a member who was cut off when it went out. */
    @Test
    fun loopConfigIsDeliveredAckedStoredAndReplayed() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3)))
        assertTrue(sim.idle())

        sim.disconnect(2, 3)
        assertTrue(sim.settle())
        val config = "opaque config bytes".encodeToByteArray()
        val result = sim[1].messenger.broadcast(MessageType.LOOP_CONFIG, config)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(2)) })
        assertTrue(waitFor(sim[1].events) { deliveries(it, result.msgId).lastOrNull()?.acked == 1 })
        assertTrue(sim.idle())
        assertTrue(receivedAt(sim[3]).isEmpty())

        sim.connect(2, 3)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(3)) })
        assertTrue(waitFor(sim[1].events) { deliveries(it, result.msgId).lastOrNull()?.acked == 2 })
        assertTrue(sim.idle())
        for (i in 2..3) {
            val got = receivedAt(sim[i])
            assertEquals("node $i", listOf(result.msgId), got.map { it.msgId })
            assertEquals(MessageType.LOOP_CONFIG, got.first().type)
            assertTrue(got.first().payload.contentEquals(config))
            assertEquals(NodeId(1u), got.first().senderId) // the editor check needs the originator
        }
        assertTrue(Envelope.decodeHeader(sim.transmissions(result.msgId).first { it.from == 2 && it.to == 3 }.frame).isReplayed)
    }

    /** In-sync peers re-linking replay nothing: each knows the other holds it. */
    @Test
    fun inSyncPeersRelinkingReplayNothing() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3)))
        assertTrue(sim.idle())
        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.left.payload)
        assertTrue(waitFor(sim[1].events) { deliveries(it).lastOrNull()?.acked == 2 })
        assertTrue(sim.idle())
        val before = sim.transmissions(result.msgId).size

        // Both ends of a flapped link replay what they hold to each other.
        sim.disconnect(1, 2)
        assertTrue(sim.settle())
        sim.connect(1, 2)
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        val replays = sim.transmissions(result.msgId).drop(before).map { "${it.from}>${it.to}" }
        assertTrue(replays.toString(), replays.isEmpty())
        for (i in 1..3) {
            val expected = if (i == 1) emptyList() else listOf(result.msgId)
            assertEquals("node $i", expected, receivedAt(sim[i]).map { it.msgId })
        }
        assertEquals(listOf(0, 1, 2), deliveries(sim[1].events.events, result.msgId).map { it.acked })
    }

    @Test
    fun carriedPresetExpiresByOriginAgeNotLocalStoreTime() = runMeshTest {
        val sim = MeshSim(this, 3)
        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        sim.advance(9.0 * 60)
        // 1 carries it to 2 at 9 min: still fresh, so 2 delivers and stores it.
        sim.connect(1, 2)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(2)) })
        assertTrue(sim.idle())
        sim.disconnect(1, 2)
        assertTrue(sim.settle())
        sim.advance(2.0 * 60) // 11 min since 1 sent it, 2 min since 2 stored it
        sim.connect(2, 3)
        assertTrue(sim.settle())
        assertTrue(sim.idle())
        assertEquals(listOf(result.msgId), receivedAt(sim[2]).map { it.msgId })
        assertTrue(receivedAt(sim[3]).isEmpty())
        assertTrue(sim.transmissions(result.msgId).all { it.to != 3 })
    }

    // ACK cost

    @Test
    fun fullMeshOfSixAcksOverDirectLinksOnly() = runMeshTest {
        val sim = MeshSim(this, 6)
        sim.connectFullMesh()
        val count = ackCostOfOnePreset(sim, members = 5)
        println("ACK transmissions, full mesh of 6: $count")
        // Every member is the sender's direct peer: one ttl-1 ACK each.
        assertEquals(5, count)
    }

    @Test
    fun lineOfSixAcksWithinTheHopLimitedBound() = runMeshTest {
        val sim = MeshSim.line(this, 6)
        val count = ackCostOfOnePreset(sim, members = 5)
        println("ACK transmissions, line of 6: $count bound ${lineAckBound(6)}")
        assertEquals(21, lineAckBound(6))
        assertTrue(count <= lineAckBound(6))
    }

    /**
     * {1, 2} and {3, 4, 5, 6} (both lines) merge over 2 – 3 while 1 holds
     * S = 20 presets the right side missed. Each of the |B| = 4 members batches
     * its ACKs into ⌈S/32⌉ = 1 envelope; an envelope floods at most once over
     * each link in each direction, so its cost is ≤ 2E = 10 for the merged
     * line's E = 5 links. Bound: 4 × 1 × 10 = 40.
     */
    @Test
    fun partitionMergeBatchesAcks() = runMeshTest {
        val sim = MeshSim(this, 6, replayPacing = 0, ackWindow = 300)
        sim.connect(1, 2)
        for (i in 3 until 6) sim.connect(i, i + 1)
        assertTrue(sim.settle())
        assertTrue(sim.idle())
        val ids = mutableSetOf<ULong>()
        repeat(20) { ids += sim[1].messenger.broadcast(MessageType.PRESET, Presets.regroup.payload).msgId }
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(2), 20) })
        assertTrue(sim.idle())
        val before = ackTransmissionCount(sim, ids)

        sim.connect(2, 3)
        assertTrue(RelayTest.run { waitForReceived(sim, 3..6, 20) })
        assertTrue(waitFor(sim[1].events) { events -> ids.all { deliveries(events, it).lastOrNull()?.acked == 5 } })
        assertTrue(sim.idle())
        val merge = ackTransmissionCount(sim, ids) - before
        val bound = 4 * ((20 + 31) / 32) * (2 * 5)
        println("ACK transmissions, partition merge S=20 |B|=4: $merge bound $bound")
        assertTrue(merge <= bound)
    }

    @Test
    fun joiningNodeGetsEachMissingPresetOncePerNeighbour() = runMeshTest {
        val sim = MeshSim(this, 4)
        sim.connect(1, 2)
        sim.connect(1, 3)
        sim.connect(2, 3)
        assertTrue(sim.settle())
        assertTrue(rosterLists(sim[1], setOf(2, 3)))
        assertTrue(sim.idle())
        val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(waitFor(sim[1].events) { deliveries(it).lastOrNull()?.acked == 2 })
        assertTrue(sim.idle())
        val amongThree = sim.transmissions(result.msgId).size

        // Member 4 arrives within range of all three at once.
        for (i in 1..3) sim.connect(i, 4)
        assertTrue(RelayTest.run { waitForReceived(sim, listOf(4)) })
        assertTrue(sim.idle())
        val toFour = sim.transmissions(result.msgId).filter { it.to == 4 }.map { it.from }
        println("copies of the missing preset sent to the joining node (K = 3): ${toFour.size}")
        assertTrue(toFour.size <= 3)
        assertEquals(toFour.toSet().size, toFour.size) // each neighbour at most once
        assertEquals(listOf(result.msgId), receivedAt(sim[4]).map { it.msgId })
        // And nobody replays it among 1, 2, 3, who all hold it.
        assertEquals(amongThree, sim.transmissions(result.msgId).count { it.to != 4 && it.from != 4 })
    }
}
