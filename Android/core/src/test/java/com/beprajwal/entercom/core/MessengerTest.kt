package com.beprajwal.entercom.core

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerTest {
    class Rig(
        val loopA: LoopbackTransport,
        val loopB: LoopbackTransport,
        val a: Messenger,
        val b: Messenger,
        val eventsA: EventRecorder<MessengerEvent>,
        val eventsB: EventRecorder<MessengerEvent>,
    )

    companion object {
        val caps = LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 1_000, reliable = true)
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        val l4 = LinkId("L4")

        /** Two messengers back to back over loopback, presence timer on, as Swift's `rig()`. */
        fun TestScope.rig(): Rig {
            val (loopA, loopB) = LoopbackTransport.pair()
            val clock = ManualClock()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val a = Messenger(
                NodeId(1u), "Alice", loopA, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                linkUpPresenceDelay = 20, dispatcher = dispatcher,
            )
            val b = Messenger(
                NodeId(2u), "Bob", loopB, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                linkUpPresenceDelay = 20, dispatcher = dispatcher,
            )
            onTeardown { loopA.stop(); loopB.stop() }
            val rig = Rig(loopA, loopB, a, b, EventRecorder(mesh(), a.events), EventRecorder(mesh(), b.events))
            mesh().launch { a.run() }
            mesh().launch { b.run() }
            return rig
        }

        fun named(name: String, node: ULong): (List<MessengerEvent>) -> Boolean = { events ->
            events.any { e -> e is MessengerEvent.PeersChanged && e.peers.any { it.name == name && it.nodeId == NodeId(node) } }
        }

        class Scripted(val t: ScriptedTransport, val m: Messenger, val rec: EventRecorder<MessengerEvent>, val clock: ManualClock)

        fun TestScope.scripted(
            relayDelay: Long = 0,
            linkUpPresenceDelay: Long = 20,
            presenceInterval: Long = Messenger.PRESENCE_INTERVAL_MS,
            runsPresenceTimer: Boolean = false,
            clock: ManualClock = ManualClock(),
        ): Scripted {
            val t = ScriptedTransport()
            val m = Messenger(
                NodeId(1u), "Alice", t, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                relayDelay = { relayDelay }, presenceInterval = presenceInterval,
                linkUpPresenceDelay = linkUpPresenceDelay, runsPresenceTimer = runsPresenceTimer,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            val rec = EventRecorder(mesh(), m.events)
            mesh().launch { m.run() }
            onTeardown { t.stop() }
            return Scripted(t, m, rec, clock)
        }

        fun frame(type: MessageType = MessageType.PRESET, msgId: ULong, sender: ULong, ttl: UByte = 8u): ByteArray {
            val payload = when (type) {
                MessageType.HELLO, MessageType.PRESENCE -> Hello.payload("N$sender")
                else -> Presets.left.payload
            }
            return Envelope(
                type = type, ttl = ttl, msgId = msgId, senderId = NodeId(sender),
                timestampMillis = wallNowMillis().toULong(), payload = payload,
            ).encoded()
        }

        /** Raises [links] and waits until the messenger lists them all. */
        suspend fun TestScope.up(links: List<LinkId>, t: ScriptedTransport, m: Messenger): Boolean {
            for (link in links) t.emit(TransportEvent.LinkUp(LinkInfo(link, caps)))
            return until { m.currentPeers().map { it.link }.containsAll(links) }
        }

        fun presence(sender: ULong, msgId: ULong, neighbours: List<ULong>, timestampMillis: Long? = null): ByteArray =
            Envelope(
                type = MessageType.PRESENCE, ttl = 8u, msgId = msgId, senderId = NodeId(sender),
                timestampMillis = (timestampMillis ?: wallNowMillis()).toULong(),
                payload = Presence.payload("N$sender", neighbours.map { NodeId(it) }),
            ).encoded()

        /** Us (node 1) with links L2, L3, L4 to nodes 2, 3, 4, all named by the radio. */
        suspend fun TestScope.coverageRig(clock: ManualClock = ManualClock()): Scripted {
            val s = scripted(clock = clock)
            for (n in 2..4) s.t.emit(TransportEvent.LinkUp(LinkInfo(LinkId("L$n"), caps, NodeId(n.toULong()))))
            until { s.m.currentPeers().size == 3 }
            idle(s.m) { s.t.emittedFrames }
            return s
        }

        suspend fun hops(node: ULong, m: Messenger): Int? = m.currentRoster().firstOrNull { it.nodeId == NodeId(node) }?.hops

        /** A frame of a type this build doesn't know (from a newer build). */
        fun unknownFrame(type: UByte = 9u, msgId: ULong, sender: ULong, ttl: UByte = 8u, timestampMillis: Long = 1234): ByteArray =
            RawEnvelope(type, ttl, 0u, msgId, NodeId(sender), timestampMillis.toULong(), byteArrayOf(0xCA.toByte(), 0xFE.toByte())).encoded()
    }

    @Test
    fun helloExchangeNamesBothPeers() = runMeshTest {
        val r = rig()
        r.loopA.connect()
        assertTrue(until { named("Bob", 2u)(r.eventsA.events) })
        assertTrue(until { named("Alice", 1u)(r.eventsB.events) })
    }

    @Test
    fun broadcastReachesPeerWithSenderInfo() = runMeshTest {
        val r = rig()
        r.loopA.connect()
        until { named("Bob", 2u)(r.eventsA.events) }

        val result = r.a.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(result.attempted == 1 && result.delivered == 1)

        assertTrue(until { received(r.eventsB.events).isNotEmpty() })
        val event = r.eventsB.events.filterIsInstance<MessengerEvent.Received>().last()
        assertEquals(MessageType.PRESET, event.envelope.type)
        assertEquals(Presets.hazard, TextPreset.decode(event.envelope.payload))
        assertEquals(NodeId(1u), event.envelope.senderId)
        assertEquals(result.msgId, event.envelope.msgId)
        assertEquals("Alice", event.from.name)
    }

    @Test
    fun duplicateFrameIsDeliveredOnce() = runMeshTest {
        val r = rig()
        r.loopA.connect()
        until { named("Alice", 1u)(r.eventsB.events) }

        val frame = Envelope(
            type = MessageType.PRESET, msgId = 99u, senderId = NodeId(1u),
            timestampMillis = wallNowMillis().toULong(), payload = Presets.left.payload,
        ).encoded()
        r.loopB.inject(frame)
        r.loopB.inject(frame)

        assertTrue(until { received(r.eventsB.events).size == 1 })
        assertTrue(quiet(r.b) { r.loopA.sentFrames.size + 2 })
        assertEquals(1, received(r.eventsB.events).size)
    }

    @Test
    fun garbageAndOwnEchoesAreDropped() = runMeshTest {
        val r = rig()
        r.loopA.connect()
        until { named("Alice", 1u)(r.eventsB.events) }

        r.loopB.inject(byteArrayOf(0xDE.toByte(), 0xAD.toByte()))
        val echo = Envelope(
            type = MessageType.PRESET, msgId = 5u, senderId = NodeId(2u),
            timestampMillis = wallNowMillis().toULong(), payload = Presets.left.payload,
        ).encoded()
        r.loopB.inject(echo)

        assertTrue(quiet(r.b) { r.loopA.sentFrames.size + 2 })
        assertEquals(1, r.b.droppedFrames)
        assertTrue(received(r.eventsB.events).isEmpty())
    }

    @Test
    fun linkDownEmptiesPeersAndBroadcastFindsNoTargets() = runMeshTest {
        val r = rig()
        r.loopA.connect()
        until { named("Bob", 2u)(r.eventsA.events) }

        r.loopA.disconnect()
        assertTrue(until { (r.eventsA.events.lastOrNull() as? MessengerEvent.PeersChanged)?.peers?.isEmpty() == true })
        val result = r.a.broadcast(MessageType.PRESET, Presets.stopping.payload)
        assertTrue(result.attempted == 0 && result.delivered == 0)
    }

    @Test
    fun stoppingTransportFinishesMessengerEvents() = runMeshTest {
        val (loopA, _) = LoopbackTransport.pair()
        val a = Messenger(NodeId(1u), "Alice", loopA, dispatcher = StandardTestDispatcher(testScheduler))
        val runner = mesh().launch { a.run() }
        loopA.stop()
        runner.join() // returns only once the transport channel closed
        assertNull(a.events.receiveCatching().getOrNull())
        assertTrue(a.events.isClosedForReceive)
    }

    // Scripted-transport tests

    @Test
    fun dedupAcrossLinks() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps)))
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l2, caps)))
        val frame = Envelope(
            type = MessageType.PRESET, msgId = 42u, senderId = NodeId(9u),
            timestampMillis = wallNowMillis().toULong(), payload = Presets.left.payload,
        ).encoded()
        s.t.emit(TransportEvent.Frame(l1, frame))
        s.t.emit(TransportEvent.Frame(l2, frame))

        assertTrue(until { received(s.rec.events).size == 1 })
        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(1, received(s.rec.events).size)
    }

    @Test
    fun failedSendReportsNotDelivered() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps)))
        assertTrue(until(2000) { s.m.currentPeers().any { it.link == l1 } })
        s.t.failSends = true
        val result = s.m.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(result.attempted == 1 && result.delivered == 0)
    }

    @Test
    fun frameOnUnknownLinkIsIgnoredWithoutPoisoningDedup() = runMeshTest {
        val s = scripted()
        val l9 = LinkId("L9")
        val frame = Envelope(
            type = MessageType.PRESET, msgId = 77u, senderId = NodeId(9u),
            timestampMillis = wallNowMillis().toULong(), payload = Presets.left.payload,
        ).encoded()
        s.t.emit(TransportEvent.Frame(l9, frame))
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l9, caps)))
        s.t.emit(TransportEvent.Frame(l9, frame))

        assertTrue(until { received(s.rec.events).size == 1 })
        assertTrue(idle(s.m) { s.t.emittedFrames })
        val events = s.rec.events
        assertEquals(1, received(events).size)
        assertEquals(0, s.m.droppedFrames)
        // The delivered copy is the post-linkUp one: the early frame was ignored, not delivered.
        val linkUpIndex = events.indexOfFirst { e -> e is MessengerEvent.PeersChanged && e.peers.any { it.link == l9 } }
        val receivedIndex = events.indexOfFirst { it is MessengerEvent.Received }
        assertTrue(linkUpIndex >= 0 && receivedIndex >= 0 && linkUpIndex < receivedIndex)
    }

    // Link identity

    @Test
    fun linkPeerNamesTheNodeBeforeHello() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        assertTrue(until { s.m.currentPeers().firstOrNull { it.link == l1 }?.nodeId == NodeId(9u) })
        assertNull(s.m.currentPeers().first().name) // the name still comes from hello
    }

    @Test
    fun helloNamesButDoesNotOverrideTheLinkPeer() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        s.t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        s.t.emit(TransportEvent.Frame(l1, frame(MessageType.HELLO, msgId = 1u, sender = 8u, ttl = 1u)))
        assertTrue(until { s.m.currentPeers().firstOrNull()?.name == "N8" })
        assertEquals(NodeId(9u), s.m.currentPeers().first().nodeId)
    }

    // Relay rules

    @Test
    fun relayNeverGoesBackToTheOriginator() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        assertTrue(up(listOf(l1, l2, l3), s.t, s.m))
        // L1's peer is node 9 itself...
        s.t.emit(TransportEvent.Frame(l1, frame(MessageType.HELLO, msgId = 1u, sender = 9u, ttl = 1u)))
        assertTrue(until { s.m.currentPeers().firstOrNull { it.link == l1 }?.nodeId == NodeId(9u) })
        // ...so node 9's message relayed to us over L2 must not go back to it.
        s.t.emit(TransportEvent.Frame(l2, frame(msgId = 500u, sender = 9u, ttl = 7u)))

        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(listOf(l3), s.t.sent(500u))
    }

    @Test
    fun relaySkipsEveryLinkACopyArrivedOn() = runMeshTest {
        val s = scripted(relayDelay = 150)
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        assertTrue(up(listOf(l1, l2, l3), s.t, s.m))
        val frame = frame(msgId = 501u, sender = 9u)
        s.t.emit(TransportEvent.Frame(l1, frame))
        s.t.emit(TransportEvent.Frame(l2, frame)) // a duplicate during the relay wait: L2 already has it

        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(listOf(l3), s.t.sent(501u))
    }

    @Test
    fun manyDuplicatesStillRelayToTheRemainingLink() = runMeshTest {
        val s = scripted(relayDelay = 150)
        val links = (1..4).map { LinkId("L$it") }
        assertTrue(up(links, s.t, s.m))
        val frame = frame(msgId = 502u, sender = 9u)
        s.t.emit(TransportEvent.Frame(links[0], frame))
        s.t.emit(TransportEvent.Frame(links[1], frame))
        s.t.emit(TransportEvent.Frame(links[2], frame)) // second duplicate: no cancellation, only more links served

        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(listOf(links[3]), s.t.sent(502u)) // L4 is only reachable through us
        assertEquals(1, received(s.rec.events).size) // still delivered locally once
    }

    @Test
    fun oneDuplicateDoesNotCancelTheRelay() = runMeshTest {
        val s = scripted(relayDelay = 150)
        val links = (1..4).map { LinkId("L$it") }
        assertTrue(up(links, s.t, s.m))
        val frame = frame(msgId = 503u, sender = 9u)
        s.t.emit(TransportEvent.Frame(links[0], frame))
        s.t.emit(TransportEvent.Frame(links[1], frame))

        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(listOf(links[2], links[3]), s.t.sent(503u).sortedBy { it.raw })
    }

    @Test
    fun ttlAboveDefaultIsCapped() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        s.t.emit(TransportEvent.Frame(l1, frame(msgId = 504u, sender = 9u, ttl = 200u)))
        s.t.emit(TransportEvent.Frame(l1, frame(msgId = 505u, sender = 9u, ttl = 9u)))

        assertTrue(idle(s.m) { s.t.emittedFrames })
        val relayed = s.t.sent.filter { it.first == l2 }.mapNotNull { runCatching { Envelope.decode(it.second) }.getOrNull() }
            .filter { it.type == MessageType.PRESET }
        assertEquals(listOf(504uL, 505uL), relayed.map { it.msgId }.sorted())
        assertTrue(relayed.all { it.ttl.toInt() == Messenger.DEFAULT_TTL.toInt() - 1 })
    }

    @Test
    fun linkDroppedDuringRelayWaitIsSkipped() = runMeshTest {
        val s = scripted(relayDelay = 150)
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        assertTrue(up(listOf(l1, l2, l3), s.t, s.m))
        s.t.emit(TransportEvent.Frame(l1, frame(msgId = 506u, sender = 9u)))
        s.t.emit(TransportEvent.LinkDown(l2))

        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(listOf(l3), s.t.sent(506u))
        assertEquals(0, s.m.droppedFrames)
    }

    @Test
    fun broadcastSendsToAllLinksConcurrently() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        s.t.hold(l1) // a link stuck in backpressure must not stall the others
        val sending = async { s.m.broadcast(MessageType.PRESET, Presets.left.payload) }

        assertTrue(until { s.t.sent.any { it.first == l2 && typeOf(it.second) == MessageType.PRESET } })
        s.t.release(l1)
        val result = sending.await()
        assertTrue(result.attempted == 2 && result.delivered == 2)
    }

    @Test
    fun relaySendsToAllLinksConcurrently() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        val l3 = LinkId("L3")
        assertTrue(up(listOf(l1, l2, l3), s.t, s.m))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        s.t.hold(l1)
        s.t.emit(TransportEvent.Frame(l3, frame(msgId = 507u, sender = 9u)))

        assertTrue(until { s.t.sent(507u) == listOf(l2) })
        s.t.release(l1)
        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(setOf(l1, l2), s.t.sent(507u).toSet())
    }

    /** A caller cancelled mid-send must not cut the frame off: every link still gets all of it. */
    @Test
    fun broadcastSurvivesItsCallerBeingCancelled() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        s.t.hold(l1) // a slow link: the send to it is still under way
        val caller = launch { s.m.broadcast(MessageType.PRESET, Presets.hazard.payload) }
        assertTrue(until { s.t.sent.any { it.first == l2 && typeOf(it.second) == MessageType.PRESET } })
        caller.cancel() // the screen that asked went away
        s.t.release(l1)
        assertTrue(idle(s.m) { s.t.emittedFrames })
        val presets = s.t.sent.filter { typeOf(it.second) == MessageType.PRESET }
        assertEquals(setOf(l1, l2), presets.map { it.first }.toSet())
        assertTrue(presets.all { Envelope.decode(it.second).payload.contentEquals(Presets.hazard.payload) })
        assertEquals(0, s.m.pendingTasks)
    }

    /** A burst of buffered frames doesn't hold every relay back until the last one is handled. */
    @Test
    fun aLongBurstLetsRelaysOutAsItGoes() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        val handledAtFirstRelay = mutableListOf<Int>()
        s.t.onSend = { link -> if (link == l2 && handledAtFirstRelay.isEmpty()) handledAtFirstRelay += s.m.framesHandled }
        val burst = 3 * Messenger.EVENTS_PER_YIELD
        for (id in 1..burst) s.t.emit(TransportEvent.Frame(l1, frame(MessageType.VOICE_CLIP, msgId = id.toULong() + 5000u, sender = 9u)))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(burst, s.t.sent.count { it.first == l2 && typeOf(it.second) == MessageType.VOICE_CLIP })
        // A relay spawned in the first stretch is let in at the first yield, but
        // its concurrent send is one more dispatch: it reaches the radio during
        // the second stretch, long before the burst ends.
        assertTrue("first relay after ${handledAtFirstRelay.single()} frames", handledAtFirstRelay.single() <= 2 * Messenger.EVENTS_PER_YIELD)
    }

    // Hops and unknown types

    @Test
    fun directPeerIsOneHopWhateverTheRelayedTTL() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        s.t.emit(TransportEvent.Frame(l1, frame(MessageType.HELLO, msgId = 1u, sender = 9u, ttl = 1u)))
        assertTrue(until { s.m.currentPeers().firstOrNull { it.link == l1 }?.nodeId == NodeId(9u) })
        // Node 9's message reaching us the long way round (4 hops).
        s.t.emit(TransportEvent.Frame(l2, frame(msgId = 600u, sender = 9u, ttl = 5u)))
        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(1, hops(9u, s.m))
    }

    @Test
    fun duplicateOverAShorterPathLowersHops() = runMeshTest {
        val s = scripted(relayDelay = 100)
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        s.t.emit(TransportEvent.Frame(l1, frame(msgId = 601u, sender = 7u, ttl = 5u))) // 4 hops, first
        s.t.emit(TransportEvent.Frame(l2, frame(msgId = 601u, sender = 7u, ttl = 7u))) // 2 hops, duplicate
        assertTrue(idle(s.m) { s.t.emittedFrames })
        assertEquals(2, hops(7u, s.m))
    }

    @Test
    fun unknownTypesAreRelayedButNotDelivered() = runMeshTest {
        val s = scripted()
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        assertTrue(up(listOf(l1, l2), s.t, s.m))
        val stamp = wallNowMillis()
        val frame = unknownFrame(msgId = 700u, sender = 9u, ttl = 6u, timestampMillis = stamp)
        s.t.emit(TransportEvent.Frame(l1, frame))
        s.t.emit(TransportEvent.Frame(l1, frame)) // duplicate: deduplicated like any message

        assertTrue(idle(s.m) { s.t.emittedFrames })
        val relayed = s.t.sent.filter { msgIdOf(it.second) == 700uL }
        assertEquals(listOf(l2), relayed.map { it.first })
        val raw = Envelope.decodeHeader(relayed.first().second)
        assertEquals(9, raw.rawType.toInt())
        assertEquals(5, raw.ttl.toInt())
        assertEquals(NodeId(9u), raw.senderId)
        assertEquals(stamp.toULong(), raw.timestampMillis)
        assertArrayEquals(byteArrayOf(0xCA.toByte(), 0xFE.toByte()), raw.payload)

        assertTrue(received(s.rec.events).isEmpty())
        assertEquals(0, s.m.droppedFrames)
        // Heard is heard: the sender shows in the roster (nameless until its presence).
        val entry = s.m.currentRoster().firstOrNull { it.nodeId == NodeId(9u) }
        assertNotNull(entry)
        assertNull(entry!!.name)
        assertEquals(3, entry.hops)
    }

    @Test
    fun linkPeerRoutesTheAckDirectlyWithoutHello() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")
        t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        t.emit(TransportEvent.LinkUp(LinkInfo(l2, caps, NodeId(5u))))
        assertTrue(until { m.currentPeers().size == 2 })
        // Node 9's own preset, on its own link, before any hello from it.
        t.emit(TransportEvent.Frame(l1, frame(msgId = 700u, sender = 9u, ttl = 8u)))

        assertTrue(idle(m) { t.emittedFrames })
        val acks = t.sent.filter { typeOf(it.second) == MessageType.ACK }
        assertEquals(listOf(l1), acks.map { it.first })
        assertEquals(listOf(1), acks.map { Envelope.decode(it.second).ttl.toInt() })
        // And the relay doesn't go back to the originator either.
        assertEquals(listOf(l2), t.sent(700u))
    }

    // Neighbour coverage

    @Test
    fun relaySkipsNodesTheUpstreamNeighbourCovered() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        // Node 2 says it is linked to us and to node 3, and node 3 agrees.
        t.emit(TransportEvent.Frame(l2, presence(2u, 800u, listOf(1u, 3u))))
        t.emit(TransportEvent.Frame(l3, presence(3u, 802u, listOf(1u, 2u))))
        assertTrue(idle(m) { t.emittedFrames })
        // Node 9's message reaches us first from node 2, which sent it to node 3 too.
        t.emit(TransportEvent.Frame(l2, frame(msgId = 801u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(l4), t.sent(801u))
    }

    /**
     * Node 2 lists node 3, but node 3's own presence doesn't list node 2: the
     * link may be half up, or already gone on node 3's side. Only a link both
     * ends report is trusted to have carried the message.
     */
    @Test
    fun aOneSidedListingIsNotCoverage() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        t.emit(TransportEvent.Frame(l2, presence(2u, 890u, listOf(1u, 3u))))
        t.emit(TransportEvent.Frame(l3, presence(3u, 891u, listOf(1u))))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l2, frame(msgId = 892u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(892u).toSet())
        // Nor when node 3 hasn't said anything at all.
        val (t2, m2) = coverageRig().let { it.t to it.m }
        t2.emit(TransportEvent.Frame(l2, presence(2u, 893u, listOf(1u, 3u))))
        assertTrue(idle(m2) { t2.emittedFrames })
        t2.emit(TransportEvent.Frame(l2, frame(msgId = 894u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m2) { t2.emittedFrames })
        assertEquals(setOf(l3, l4), t2.sent(894u).toSet())
    }

    /** Presences can arrive out of order (different paths, relay delays): an older one must not overwrite a newer list. */
    @Test
    fun anOlderPresenceDoesNotReplaceANewerList() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        val now = wallNowMillis()
        t.emit(TransportEvent.Frame(l3, presence(3u, 900u, listOf(1u, 2u))))
        // Newest: node 2 has lost node 3. Then a stale one that still lists it.
        t.emit(TransportEvent.Frame(l2, presence(2u, 901u, listOf(1u), timestampMillis = now)))
        t.emit(TransportEvent.Frame(l2, presence(2u, 902u, listOf(1u, 3u), timestampMillis = now - 5_000)))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l2, frame(msgId = 903u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(903u).toSet())
        // A newer one does replace it.
        t.emit(TransportEvent.Frame(l2, presence(2u, 904u, listOf(1u, 3u), timestampMillis = now + 1_000)))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l2, frame(msgId = 905u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(l4), t.sent(905u))
    }

    @Test
    fun replayedFirstCopyIsNotSuppressed() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        t.emit(TransportEvent.Frame(l2, presence(2u, 810u, listOf(1u, 3u))))
        assertTrue(idle(m) { t.emittedFrames })
        // A replay goes to one link only: node 2 did not send it to node 3.
        val replayed = Envelope(
            type = MessageType.PRESET, ttl = 7u, flags = Envelope.REPLAYED_FLAG, msgId = 811u, senderId = NodeId(9u),
            timestampMillis = wallNowMillis().toULong(), payload = Presets.left.payload,
        ).encoded()
        t.emit(TransportEvent.Frame(l2, replayed))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(811u).toSet())
    }

    @Test
    fun unknownNeighboursAreNeverSkipped() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        // No presence from node 2 at all...
        t.emit(TransportEvent.Frame(l2, frame(msgId = 820u, sender = 9u, ttl = 7u)))
        // ...or only the old name-only form (an M2.2 build).
        t.emit(TransportEvent.Frame(l3, frame(MessageType.PRESENCE, msgId = 821u, sender = 3u)))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l3, frame(msgId = 822u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(820u).toSet())
        assertEquals(setOf(l2, l4), t.sent(822u).toSet())
    }

    @Test
    fun onlyTheFirstCopysNeighbourCounts() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        // Node 3 covers node 4, but the first copy comes from node 2, which covers nobody.
        t.emit(TransportEvent.Frame(l3, presence(3u, 830u, listOf(1u, 4u))))
        t.emit(TransportEvent.Frame(l2, presence(2u, 831u, listOf(1u))))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l2, frame(msgId = 832u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(832u).toSet())
    }

    @Test
    fun neighbourInfoExpiresWithTheRoster() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = coverageRig(clock).let { it.t to it.m }
        t.emit(TransportEvent.Frame(l2, presence(2u, 840u, listOf(1u, 3u))))
        assertTrue(idle(m) { t.emittedFrames })
        clock.advance(Roster.MAX_AGE + 1)
        t.emit(TransportEvent.Frame(l2, frame(msgId = 841u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(841u).toSet())
    }

    @Test
    fun neighbourInfoIsForgottenWhenItsLinkDrops() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        t.emit(TransportEvent.Frame(l2, presence(2u, 850u, listOf(1u, 3u))))
        assertTrue(idle(m) { t.emittedFrames })
        // Node 2 drops and comes back: what it said before may no longer hold.
        t.emit(TransportEvent.LinkDown(l2))
        t.emit(TransportEvent.LinkUp(LinkInfo(l2, caps, NodeId(2u))))
        t.emit(TransportEvent.Frame(l2, frame(msgId = 851u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(851u).toSet())
    }

    @Test
    fun presenceFromANonNeighbourIsNotCoverage() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        // Node 7 (not a direct neighbour) claims node 3; its claim must not be
        // filed under the link it came in on.
        t.emit(TransportEvent.Frame(l2, presence(7u, 860u, listOf(3u))))
        assertTrue(idle(m) { t.emittedFrames })
        t.emit(TransportEvent.Frame(l2, frame(msgId = 861u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(setOf(l3, l4), t.sent(861u).toSet())
    }

    @Test
    fun presenceListsOurDirectNeighbours() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        m.tickPresence()
        val presence = t.sent.last { typeOf(it.second) == MessageType.PRESENCE }
        val decoded = Presence.decode(Envelope.decode(presence.second).payload)
        assertEquals("Alice", decoded.name)
        assertEquals(setOf(NodeId(2u), NodeId(3u), NodeId(4u)), decoded.neighbours.orEmpty().toSet())
    }

    // Sole paths

    /**
     * A radio asks, synchronously from its own thread, whether dropping a link
     * would cut a node off: true unless another direct neighbour's fresh
     * presence lists that node (and it is in the roster at all).
     */
    @Test
    fun solePathFollowsNeighbourPresence() = runMeshTest {
        val clock = ManualClock()
        val (t, m) = coverageRig(clock).let { it.t to it.m }
        // Nothing heard yet: every link is its node's only path, and an unknown node is unreachable.
        for (n in listOf(2uL, 3uL, 4uL, 9uL)) assertTrue("node $n", m.isSolePath(NodeId(n)))

        t.emit(TransportEvent.Frame(l2, presence(2u, 870u, listOf(1u, 3u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(!m.isSolePath(NodeId(3u))) // node 2 reaches it too
        assertTrue(m.isSolePath(NodeId(4u)))
        assertTrue(m.isSolePath(NodeId(2u))) // nobody else lists node 2

        t.emit(TransportEvent.Frame(l3, presence(3u, 871u, listOf(1u, 2u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(!m.isSolePath(NodeId(2u)))

        // Node 2's link drops: what it said no longer counts.
        t.emit(TransportEvent.LinkDown(l2))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.isSolePath(NodeId(3u)))

        // A stale list doesn't count either.
        clock.advance(Roster.MAX_AGE + 1)
        assertTrue(m.isSolePath(NodeId(2u)))
    }

    /** A node two hops out, listed by a neighbour and heard in the roster, isn't a sole path for a new direct link; one not in the roster is. */
    @Test
    fun solePathOfANodeBeyondOurNeighbours() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        t.emit(TransportEvent.Frame(l2, presence(2u, 880u, listOf(1u, 7u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.isSolePath(NodeId(7u))) // listed, but never heard: not in the roster
        t.emit(TransportEvent.Frame(l2, presence(7u, 881u, listOf(2u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(!m.isSolePath(NodeId(7u)))
    }

    /** A presence from a node that isn't a direct neighbour never makes another node look reachable around us. */
    @Test
    fun aNonNeighbourPresenceNeverReachesTheSolePathView() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        assertTrue(m.isSolePath(NodeId(3u)))
        // Node 7, heard via node 2 but not linked to us, lists node 3.
        t.emit(TransportEvent.Frame(l2, presence(7u, 885u, listOf(3u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.currentRoster().any { it.nodeId == NodeId(7u) })
        assertTrue(m.isSolePath(NodeId(3u)))
        assertTrue(m.isSolePath(NodeId(7u)))
    }

    /** Neighbours must learn quickly that we lost a link, or they would keep skipping that node on our behalf. */
    @Test
    fun linkDownSendsAPresenceWithoutThatNeighbour() = runMeshTest {
        val (t, m) = coverageRig().let { it.t to it.m }
        val before = t.sent.count { typeOf(it.second) == MessageType.PRESENCE }
        t.emit(TransportEvent.LinkDown(l4))
        assertTrue(idle(m) { t.emittedFrames })
        val presences = t.sent.filter { typeOf(it.second) == MessageType.PRESENCE }
        assertTrue(presences.size > before)
        val decoded = Presence.decode(Envelope.decode(presences.last().second).payload)
        assertEquals(setOf(NodeId(2u), NodeId(3u)), decoded.neighbours.orEmpty().toSet())
    }

    @Test
    fun linkUpsShareOneDelayedPresence() = runMeshTest {
        val s = scripted(linkUpPresenceDelay = 300)
        val links = (1..3).map { LinkId("L$it") }
        assertTrue(up(links, s.t, s.m))

        // Hello is immediate, one per link...
        assertTrue(until { s.t.sent.count { typeOf(it.second) == MessageType.HELLO } == 3 })
        assertTrue(s.t.sent.none { typeOf(it.second) == MessageType.PRESENCE })
        // ...presence comes once, later, for all three link-ups.
        assertTrue(idle(s.m) { s.t.emittedFrames })
        val presence = s.t.sent.filter { typeOf(it.second) == MessageType.PRESENCE }
        assertEquals(3, presence.size)
        assertEquals(links.toSet(), presence.map { it.first }.toSet())
        assertEquals(1, presence.mapNotNull { msgIdOf(it.second) }.toSet().size)
    }

    @Test
    fun presenceTimerRunsUntilTheTransportStops() = runMeshTest {
        val interval = 30L
        val t = ScriptedTransport()
        // Wall and monotonic clocks on virtual time: the timer's due check reads the wall clock.
        val base = wallNowMillis()
        val m = Messenger(
            NodeId(1u), "Alice", t, monotonicSeconds = { testScheduler.currentTime / 1000.0 },
            wallClockMillis = { base + testScheduler.currentTime }, presenceInterval = interval,
            linkUpPresenceDelay = 0, runsPresenceTimer = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val runner = mesh().launch { m.run() }
        onTeardown { t.stop() }
        assertTrue(up(listOf(LinkId("L1")), t, m))
        val presenceCount = { t.sent.filter { typeOf(it.second) == MessageType.PRESENCE }.mapNotNull { msgIdOf(it.second) }.toSet().size }
        // The link-up presence plus at least two timer ticks.
        testScheduler.advanceTimeBy(100)
        assertTrue(presenceCount() >= 3)

        t.stop()
        runner.join() // run() returns once the transport channel closes, cancelling the timer
        testScheduler.advanceUntilIdle() // let a tick that was mid-flight finish
        val afterStop = presenceCount()
        testScheduler.advanceTimeBy(interval * 5)
        assertEquals(afterStop, presenceCount())
    }
    @Test fun changedOperatorNameAnnouncesPresenceAndUpdatesFutureHelloWithoutNewIdentity() = runMeshTest {
        val s=coverageRig();val node=s.m.nodeId
        s.m.updateDisplayName("Mára North")
        val presence=s.t.sent.last{typeOf(it.second)==MessageType.PRESENCE}
        val envelope=Envelope.decode(presence.second)
        assertEquals(node,envelope.senderId)
        assertEquals("Mára North",Presence.decode(envelope.payload).name)
        val count=s.t.sent.size;s.m.updateDisplayName("Mára North");assertEquals(count,s.t.sent.size)
        val link=LinkId("L5");s.t.emit(TransportEvent.LinkUp(LinkInfo(link,caps,NodeId(5u))))
        assertTrue(idle(s.m){s.t.emittedFrames})
        val hello=s.t.sent.last{it.first==link&&typeOf(it.second)==MessageType.HELLO}
        assertEquals("Mára North",Hello.decode(Envelope.decode(hello.second).payload))
        assertEquals(node,s.m.nodeId)
    }

}
