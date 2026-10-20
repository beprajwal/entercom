package com.beprajwal.entercom.core

import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopConfig
import com.beprajwal.entercom.loop.LoopConfigMessage
import com.beprajwal.entercom.loop.LoopConfigRejection
import com.beprajwal.entercom.loop.LoopConfigRejectionException
import com.beprajwal.entercom.loop.LoopEnd
import com.beprajwal.entercom.loop.LoopEndMessage
import com.beprajwal.entercom.loop.LoopEndRejection
import com.beprajwal.entercom.loop.LoopEndRejectionException
import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.LoopStarter
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.loop.applying
import com.beprajwal.entercom.loop.merge
import com.beprajwal.entercom.loop.verifyEnd
import com.google.crypto.tink.subtle.Ed25519Sign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Loops sharing the air stay apart, loop config edits converge, and only the starter ends a loop. */
class LoopMeshTest {
    private val otherLoop = HelloRetryTest.otherLoop

    private fun received(node: MeshSim.Node) = received(node.events.events)

    @Test
    fun twoLoopsInOneMeshNeverDeliverOrRelayEachOthersFrames() = runMeshTest {
        // Loop A = {1, 2, 3}, loop B = {4, 5, 6}, interleaved on the air:
        //   1 – 2 – 3        (A's own line)
        //   4 – 5 – 6        (B's own line)
        //   1 – 4, 2 – 5, 3 – 6, 2 – 4 (radios of different loops in range)
        val sim = MeshSim(this, 6, sealer = { if (it <= 3) MeshSim.loopSealer else otherLoop })
        sim.link(listOf(1 to 2, 2 to 3, 4 to 5, 5 to 6, 1 to 4, 2 to 5, 3 to 6, 2 to 4))
        // Only same-loop links verify (their hellos open): links into the other
        // loop stay up on the radio but never become peers.
        assertTrue(
            until {
                sim.nodes.all { node ->
                    val loop = if (node.number <= 3) setOf(1, 2, 3) else setOf(4, 5, 6)
                    val peers = node.messenger.currentPeers().mapNotNull { SimTransport.node(it.link) }.sorted()
                    peers == sim.radio.neighbours(node.number).filter { it in loop }
                }
            },
        )
        assertTrue(sim.idle())
        for (node in sim.nodes) node.messenger.tickPresence()
        assertTrue(sim.idle())

        val fromA = sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        val fromB = sim[4].messenger.broadcast(MessageType.PRESET, Presets.left.payload)
        val clipB = sim[6].messenger.broadcast(MessageType.VOICE_CLIP, VoiceClip(packets = listOf(byteArrayOf(9))).encoded())
        assertTrue(sim.idle())

        val loopA = setOf(1, 2, 3)
        val loopB = setOf(4, 5, 6)
        for (node in sim.nodes) {
            val mine = if (node.number in loopA) loopA else loopB
            assertTrue("node ${node.number} heard the other loop", received(node).all { it.senderId.raw.toInt() in mine })
            // Roster and peer names only ever show the node's own loop.
            assertEquals("node ${node.number}", mine - node.number, node.messenger.currentRoster().map { it.nodeId.raw.toInt() }.toSet())
            val named = node.messenger.currentPeers().filter { it.name != null }.mapNotNull { it.nodeId?.raw?.toInt() }
            assertTrue("node ${node.number}", mine.containsAll(named))
            // Each node has links into the other loop, so it saw (and dropped) its traffic.
            assertTrue("node ${node.number}", (node.messenger.sealFailures[PayloadSealError.FOREIGN_LOOP] ?: 0) > 0)
            assertTrue(node.messenger.sealFailures.keys.all { it == PayloadSealError.FOREIGN_LOOP })
        }
        assertEquals(listOf(fromA.msgId), received(sim[2]).map { it.msgId })
        assertEquals(listOf(fromA.msgId), received(sim[3]).map { it.msgId })
        assertEquals(setOf(fromB.msgId, clipB.msgId), received(sim[5]).map { it.msgId }.toSet())

        // Nobody relays a frame of the other loop: every copy of a message on
        // the air was sent by a member of its own loop.
        for ((msgId, members) in listOf(fromA.msgId to loopA, fromB.msgId to loopB, clipB.msgId to loopB)) {
            val senders = sim.transmissions(msgId).map { it.from }.toSet()
            assertTrue("$msgId sent by $senders", members.containsAll(senders))
        }
        // No ACK, presence or hello of one loop is ever forwarded by the other.
        for (tx in sim.radio.transmissions) {
            val raw = runCatching { Envelope.decodeHeader(tx.frame) }.getOrNull() ?: continue
            val origin = raw.senderId.raw.toInt()
            if (tx.from != origin) assertEquals("${tx.from} relayed $origin's frame", origin in loopA, tx.from in loopA)
        }
    }

    /**
     * What the app does with each node's events: apply loop config messages
     * with `LoopConfig.applying`, starting from the node's own config.
     */
    private fun applied(node: MeshSim.Node, start: LoopConfig): LoopConfig {
        var config = start
        for (envelope in received(node).filter { it.type == MessageType.LOOP_CONFIG }) {
            val incoming = runCatching { LoopConfigMessage.decode(envelope.payload) }.getOrNull() ?: continue
            val next = runCatching { config.applying(incoming, envelope.senderId) }.getOrNull() ?: continue
            config = next
        }
        return config
    }

    @Test
    fun concurrentConfigEditsConvergeOnEveryNode() = runMeshTest {
        val base = LoopConfig("SUNDAY RIDE", LoopTemplate.RIDE, 1u, NodeId(1u))
        val sim = MeshSim.line(this, 5)
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        // Split {1, 2} | {3, 4, 5}; nodes 1 and 5 both edit version 1 at the
        // same moment, unaware of each other.
        sim.disconnect(2, 3)
        assertTrue(sim.settle())
        val editOne = base.edited(NodeId(1u), name = "MORNING RIDE")
        val editFive = base.edited(NodeId(5u), template = LoopTemplate.TREK)
        sim[1].messenger.broadcast(MessageType.LOOP_CONFIG, LoopConfigMessage.payload(editOne))
        sim[5].messenger.broadcast(MessageType.LOOP_CONFIG, LoopConfigMessage.payload(editFive))
        assertTrue(sim.idle())
        assertEquals(editOne, applied(sim[2], base))
        assertEquals(editFive, applied(sim[3], base))

        // Heal: store-and-forward carries each edit across, and every node
        // settles on the same winner (same version, higher editor NodeId).
        sim.connect(2, 3)
        assertTrue(sim.idle())
        val expected = LoopConfig.merge(editOne, editFive)
        assertEquals(editFive, expected)
        for (node in sim.nodes) {
            val start = when (node.number) {
                1 -> editOne
                5 -> editFive
                else -> base
            }
            assertEquals("node ${node.number}", expected, applied(node, start))
        }
    }

    @Test
    fun aConfigForgedUnderAnotherEditorIsRejected() = runMeshTest {
        // A member publishing a config stamped with someone else's NodeId (to
        // win ties) is caught by the authenticated envelope sender.
        val base = LoopConfig("RIDE", LoopTemplate.RIDE, 1u, NodeId(1u))
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        val forged = base.edited(NodeId(99u), name = "MINE NOW")
        sim[3].messenger.broadcast(MessageType.LOOP_CONFIG, LoopConfigMessage.payload(forged))
        assertTrue(sim.idle())
        val got = received(sim[1]).first()
        assertEquals(NodeId(3u), got.senderId)
        val e = assertThrows(LoopConfigRejectionException::class.java) {
            base.applying(LoopConfigMessage.decode(got.payload), got.senderId)
        }
        assertEquals(LoopConfigRejection.EDITOR_MISMATCH, e.rejection)
        assertEquals(base, applied(sim[1], base))
    }

    // End for everyone

    /** The simulator's loop as its starter, node 1, holds it. */
    private fun starterLoop(): Loop {
        val pair = Ed25519Sign.KeyPair.newKeyPair()
        val starter = LoopStarter(pair.publicKey, NodeId(1u), "N1", System.currentTimeMillis().toULong())
        return Loop(
            LoopId.of(ByteArray(16) { 0x1D })!!, MeshSim.loopKey,
            LoopConfig("SUNDAY RIDE", LoopTemplate.RIDE, 1u, NodeId(1u)), starter, pair.privateKey,
        )
    }

    /**
     * What the app does with a node's loop end messages: verify each against
     * the starter's key from the invite. The first valid one ends the loop;
     * the rest are counted.
     */
    private fun ends(node: MeshSim.Node, loop: Loop): Pair<LoopEnd?, List<LoopEndRejection>> {
        var ended: LoopEnd? = null
        val rejected = mutableListOf<LoopEndRejection>()
        for (envelope in received(node).filter { it.type == MessageType.LOOP_END }) {
            try {
                val end = loop.verifyEnd(envelope.payload)
                if (ended == null) ended = end
            } catch (e: LoopEndRejectionException) {
                rejected += e.rejection
            }
        }
        return ended to rejected
    }

    @Test
    fun theStartersEndReachesEveryMemberIncludingOneThatRejoinsLater() = runMeshTest {
        val starterLoop = starterLoop()
        val memberLoop = starterLoop.withoutSigningKey
        // 1 – 2 – 3 on air; 4 is out of range when the loop ends.
        val sim = MeshSim(this, 4)
        sim.link(listOf(1 to 2, 2 to 3))
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        val endedAt = sim.clock.wallMillis
        val payload = LoopEndMessage.payload(starterLoop, endedAt)
        val sent = sim[1].messenger.broadcast(MessageType.LOOP_END, payload)
        assertTrue(sim.idle())
        for (i in 2..3) {
            val (ended, rejected) = ends(sim[i], memberLoop)
            assertEquals("node $i", "N1", ended?.endedBy)
            assertEquals(starterLoop.loopId, ended?.loopId)
            assertTrue(rejected.isEmpty())
        }
        assertNull(ends(sim[4], memberLoop).first)
        // Reliable: every member on air acked it.
        assertTrue(waitFor(sim[1].events) { ReliableTest.deliveries(it, sent.msgId).lastOrNull()?.acked == 2 })

        // The starter and 2 finish their grace and go off the air; 3 is still in
        // its grace when 4 comes into range, and replays the end.
        sim[1].transport.stop()
        sim[2].transport.stop()
        sim.connect(3, 4)
        assertTrue(sim.idle())
        val late = ends(sim[4], memberLoop).first
        assertNotNull(late)
        assertEquals("N1", late!!.endedBy)
        assertEquals(endedAt.toULong(), late.endedAtMillis)
        val got = received(sim[4]).first { it.type == MessageType.LOOP_END }
        assertTrue(got.isReplayed)
        assertEquals(NodeId(1u), got.senderId)

        // Everyone has ended: every radio is off and nothing is linked.
        sim[3].transport.stop()
        sim[4].transport.stop()
        assertTrue(sim.idle())
        for (node in sim.nodes) assertTrue("node ${node.number}", sim.radio.neighbours(node.number).isEmpty())
        // An end on a loop with no one left on air carries nowhere.
        assertTrue(sim.transmissions(sent.msgId).all { it.from != 4 })
    }

    @Test
    fun aMemberCannotEndTheLoopForEveryone() = runMeshTest {
        // Node 2 has the loop key (its frames seal and open fine) but not the
        // starter's signing key.
        val memberLoop = starterLoop().withoutSigningKey
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        val forger = Ed25519Sign.KeyPair.newKeyPair()
        val millis = sim.clock.wallMillis.toULong()
        val head = ByteWriter().apply {
            bytes(memberLoop.loopId.bytes)
            u64(millis)
        }.toByteArray()
        val forged = head + Ed25519Sign(forger.privateKey).sign(LoopEndMessage.signedBytes(memberLoop.loopId, millis))
        sim[2].messenger.broadcast(MessageType.LOOP_END, forged)
        // And one with no signature at all.
        sim[2].messenger.broadcast(MessageType.LOOP_END, forged.copyOf(24) + ByteArray(64))
        assertTrue(sim.idle())

        for (i in listOf(1, 3)) {
            val (ended, rejected) = ends(sim[i], memberLoop)
            assertNull("node $i ended on a member's word", ended)
            assertEquals("node $i", listOf(LoopEndRejection.BAD_SIGNATURE, LoopEndRejection.BAD_SIGNATURE), rejected)
        }
    }
}
