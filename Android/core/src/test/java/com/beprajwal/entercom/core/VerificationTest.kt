package com.beprajwal.entercom.core

import com.beprajwal.entercom.core.MessengerTest.Companion.named
import com.beprajwal.entercom.core.SealingTest.Companion.scripted
import com.beprajwal.entercom.core.SealingTest.Companion.sealedFrame
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Link identity in a sealed loop: the node a radio names for a link is a claim
 * anyone can make. A link counts as that node only once the node's sealed
 * hello, addressed to us, opens on it.
 */
class VerificationTest {
    companion object {
        val caps = SealingTest.caps
        val l1 = LinkId("L1")
        val l2 = LinkId("L2")

        /** A sealed hello as [sender] sends it to [recipient]: `recipient(8) · name`. */
        fun hello(sender: ULong, recipient: ULong, msgId: ULong, name: String? = null): ByteArray = sealedFrame(
            MessageType.HELLO, msgId = msgId, sender = sender, ttl = 1u,
            payload = Hello.payload(name ?: "N$sender", NodeId(recipient)),
        )

        /** Raises [link], named by the radio as [node], and lets [node]'s hello verify it. Waits until the messenger lists it. */
        suspend fun TestScope.verified(link: LinkId, node: ULong, t: ScriptedTransport, m: Messenger): Boolean {
            t.emit(TransportEvent.LinkUp(LinkInfo(link, caps, NodeId(node))))
            t.emit(TransportEvent.Frame(link, hello(node, 1u, Random.nextLong().toULong() or 1uL)))
            return until { m.currentPeers().any { it.link == link && it.nodeId == NodeId(node) } }
        }

        fun rawTypeOf(frame: ByteArray): Int? = runCatching { Envelope.decodeHeader(frame) }.getOrNull()?.rawType?.toInt()
    }

    @Test
    fun aStrangerClaimingAMemberStaysOutOfEverythingWithoutItsHello() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(verified(l2, 5u, t, m))
        // L1's radio says "node 9", but no hello from 9 ever opens on it.
        t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(l2), m.currentPeers().map { it.link })
        assertFalse(m.isVerified(NodeId(9u)))
        assertTrue(m.isVerified(NodeId(5u)))

        // Node 9's preset, relayed to us by node 5: delivered, but 9 is not a
        // direct peer — its ACK floods, its hops come from the ttl, and nothing
        // is relayed or replayed to L1.
        t.emit(TransportEvent.Frame(l2, sealedFrame(msgId = 40u, sender = 9u, ttl = 7u)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(40uL) })
        assertTrue(idle(m) { t.emittedFrames })
        val acks = t.sent.filter { rawTypeOf(it.second) == MessageType.ACK.raw.toInt() }
        assertEquals(listOf(l2), acks.map { it.first })
        assertTrue(acks.all { Envelope.decodeHeader(it.second).ttl > 1u })
        assertEquals(2, m.currentRoster().first { it.nodeId == NodeId(9u) }.hops)
        // The only thing we ever sent on L1 is our own hello.
        assertTrue(t.sent.filter { it.first == l1 }.all { rawTypeOf(it.second) == MessageType.HELLO.raw.toInt() })

        // Frames on the unverified link are ignored — and don't burn their
        // msgId: the same preset arriving from node 5 is still delivered.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 41u, sender = 9u, ttl = 8u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(40uL), received(rec.events).map { it.msgId })
        assertEquals(1, m.unverifiedFrames)
        t.emit(TransportEvent.Frame(l2, sealedFrame(msgId = 41u, sender = 9u, ttl = 7u)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(40uL, 41uL) })
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(t.sent(41u).isEmpty())
    }

    @Test
    fun aHelloAddressedToAnotherNodeOrFromAnotherSenderIsRejected() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        // Captured from 9's link to node 2 and replayed to us.
        t.emit(TransportEvent.Frame(l1, hello(9u, 2u, 50u)))
        // Node 8's genuine hello to us, on a link whose radio claims 9.
        t.emit(TransportEvent.Frame(l1, hello(8u, 1u, 51u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(m.currentPeers().isEmpty())
        assertEquals(2, m.rejectedHellos)
        assertTrue(m.currentRoster().isEmpty())
        assertTrue(!m.isVerified(NodeId(9u)) && !m.isVerified(NodeId(8u)))

        // The real node 9 still links on the same link.
        t.emit(TransportEvent.Frame(l1, hello(9u, 1u, 52u, "Nine")))
        assertTrue(until { m.currentPeers().map { it.name } == listOf("Nine") })
        assertTrue(m.isVerified(NodeId(9u)))
    }

    @Test
    fun ourHelloIsAddressedToTheLinksNode() = runMeshTest {
        val (t, m) = scripted().let { it.t to it.m }
        t.emit(TransportEvent.LinkUp(LinkInfo(l1, caps, NodeId(9u))))
        assertTrue(idle(m) { t.emittedFrames })
        val frame = t.sent.first { it.first == l1 }.second
        val (raw, plaintext) = SealingTest.open(frame)
        assertEquals(MessageType.HELLO.raw, raw.rawType)
        val hello = Hello.decodeBound(plaintext)
        assertEquals(NodeId(9u), hello.recipient)
        assertEquals("Alice", hello.name)
    }

    @Test
    fun realMembersStillLinkAndTalkOverLoopback() = runMeshTest {
        val (endA, endB) = LoopbackTransport.pair(NodeId(1u), NodeId(2u))
        val clock = ManualClock()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val a = Messenger(
            NodeId(1u), "Alice", endA, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
            linkUpPresenceDelay = 20, ackWindow = 0, sealer = SealingTest.cipherA, dispatcher = dispatcher,
        )
        val b = Messenger(
            NodeId(2u), "Bob", endB, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
            linkUpPresenceDelay = 20, ackWindow = 0, sealer = SealingTest.cipherA, dispatcher = dispatcher,
        )
        val eventsB = EventRecorder(mesh(), b.events)
        mesh().launch { a.run() }
        mesh().launch { b.run() }
        onTeardown { endA.stop(); endB.stop() }
        endA.connect()
        assertTrue(waitFor(eventsB, named("Alice", 1u)))
        assertTrue(until { a.currentPeers().map { it.name } == listOf("Bob") })
        a.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(waitFor(eventsB) { received(it).size == 1 })
    }

    @Test
    fun aLoweredTtlFirstCopyCannotStopTheRelay() = runMeshTest {
        // ttl isn't authenticated: whoever holds a copy can hand it to us with
        // ttl 1 before the genuine one arrives.
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(verified(l1, 3u, t, m))
        assertTrue(verified(l2, 5u, t, m))
        t.emit(TransportEvent.Frame(l2, sealedFrame(msgId = 60u, sender = 9u, ttl = 1u)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(60uL) })
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(t.sent(60u).isEmpty())
        // The genuine copy: not delivered again, but relayed after all.
        t.emit(TransportEvent.Frame(l2, sealedFrame(msgId = 60u, sender = 9u, ttl = 6u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(60uL), received(rec.events).map { it.msgId })
        assertEquals(listOf(l1), t.sent(60u))
        val relayed = t.sent.first { msgIdOf(it.second) == 60uL }
        assertEquals(5, Envelope.decodeHeader(relayed.second).ttl.toInt())
        // Once only: a third copy changes nothing.
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 60u, sender = 9u, ttl = 7u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertEquals(listOf(l1), t.sent(60u))
    }

    @Test
    fun aTtlOneFrameFromTheLinksOwnNodeIsNotSecondGuessed() = runMeshTest {
        val (t, m, rec) = scripted().let { Triple(it.t, it.m, it.rec) }
        assertTrue(verified(l1, 3u, t, m))
        assertTrue(verified(l2, 5u, t, m))
        // Node 5's own frame with ttl 1 (as a direct ACK goes): meant for us only.
        t.emit(TransportEvent.Frame(l2, sealedFrame(msgId = 62u, sender = 5u, ttl = 1u)))
        assertTrue(waitFor(rec) { events -> received(events).map { it.msgId } == listOf(62uL) })
        t.emit(TransportEvent.Frame(l1, sealedFrame(msgId = 62u, sender = 5u, ttl = 6u)))
        assertTrue(idle(m) { t.emittedFrames })
        assertTrue(t.sent(62u).isEmpty())
    }
}
