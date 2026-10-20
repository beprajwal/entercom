package com.beprajwal.entercom.core

import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Multi-hop behaviour, proven on the mesh simulator. */
class RelayTest {
    companion object {
        fun received(node: MeshSim.Node): List<Envelope> = received(node.events.events)

        fun rosterSnapshots(events: List<MessengerEvent>): List<List<RosterEntry>> =
            events.filterIsInstance<MessengerEvent.RosterChanged>().map { it.entries }

        /** Waits until each listed node has received [count] messages. */
        suspend fun TestScope.waitForReceived(sim: MeshSim, nodes: Iterable<Int>, count: Int = 1): Boolean =
            nodes.all { i -> waitFor(sim[i].events) { events -> events.count { it is MessengerEvent.Received } >= count } }

        /**
         * Floods one preset from node 1 once the mesh is quiet, waits for every
         * node to get it and the mesh to go quiet again, and returns every
         * delivered copy of it. Checks the invariants that hold on any topology.
         */
        suspend fun TestScope.floodOnce(sim: MeshSim): List<SimRadio.Transmission> {
            assertTrue(sim.settle())
            assertTrue(sim.idle())
            sim[1].messenger.broadcast(MessageType.PRESET, Presets.regroup.payload)
            val others = 2..sim.nodes.size
            assertTrue(waitForReceived(sim, others))
            assertTrue(sim.idle())
            val msgId = received(sim[2]).first().msgId
            val tx = sim.transmissions(msgId)

            for (i in others) assertEquals("node $i gets it exactly once", 1, received(sim[i]).size)
            // The originator sends to each neighbour once and never gets an echo.
            assertEquals(sim.radio.neighbours(1).size, tx.count { it.from == 1 })
            assertFalse(tx.any { it.to == 1 })
            // No node sends it back over the link it first arrived on.
            for (i in others) {
                val parent = tx.first { it.to == i }.from
                assertFalse("node $i echoed to $parent", tx.any { it.from == i && it.to == parent })
            }
            return tx
        }

        /** Relay delays staggered by node (node i waits 20·i ms) fix the order of relays, and so the count. */
        val staggered: (Int) -> Long = { 20L * it }

        /** Every node floods a presence, one after another, and the mesh goes quiet. */
        suspend fun TestScope.exchangePresence(sim: MeshSim) {
            assertTrue(sim.settle())
            assertTrue(sim.idle())
            for (node in sim.nodes) {
                node.messenger.tickPresence()
                assertTrue(sim.idle())
            }
        }

        /**
         * Members 1–4 are fully linked; member 5 hears only member 4. Member 4
         * holds its relay longest, so it has copies from 1, 2 and 3 before it
         * fires. Count-based cancellation would silence it and strand member 5.
         */
        fun TestScope.tailMemberMesh(relayDelay: (Int) -> Long): MeshSim {
            val sim = MeshSim(this, 5, relayDelay = relayDelay, linkDelay = { _, _ -> 2 })
            sim.link(listOf(1 to 2, 1 to 3, 1 to 4, 2 to 3, 2 to 4, 3 to 4, 4 to 5))
            return sim
        }

        fun hopTestRelayDelay(seed: ULong): (Int) -> Long = MeshSim.seededRelayDelays(seed, 20..80)

        /**
         * Ticks every node's presence [ticks] times (10 s apart, all at once)
         * and checks after each that every roster shows the fewest hops, and
         * that no roster published in between showed anything else.
         */
        suspend fun TestScope.expectStableShortestHops(sim: MeshSim, ticks: Int = 4) {
            assertTrue(sim.settle())
            assertTrue(sim.idle())
            val expected = sim.nodes.associate { node -> node.number to sim.shortestHops(node.number).filterKeys { it != node.number } }
            fun hops(entries: List<RosterEntry>) = entries.associate { it.nodeId.raw.toInt() to it.hops }
            val published = mutableMapOf<Int, Int>()
            for (tick in 1..ticks) {
                sim.advance(10.0)
                for (node in sim.nodes) sim.spawn(sim.now) { node.messenger.tickPresence() }
                assertTrue(sim.idle())
                for (node in sim.nodes) {
                    assertEquals("tick $tick, node ${node.number}", expected[node.number], hops(node.messenger.currentRoster()))
                    val snapshots = rosterSnapshots(node.events.events)
                    if (tick == 1) {
                        published[node.number] = snapshots.size
                    } else {
                        // Every roster change since tick 1 still showed the fewest hops.
                        for (snapshot in snapshots.drop(published[node.number] ?: 0)) {
                            assertEquals("tick $tick, node ${node.number}", expected[node.number], hops(snapshot))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun lineOfFiveDeliversEverywhereOnce() = runMeshTest {
        val sim = MeshSim.line(this, 5)
        assertTrue(sim.settle())

        sim[1].messenger.broadcast(MessageType.PRESET, Presets.regroup.payload)

        assertTrue(waitForReceived(sim, 2..5))
        assertTrue(sim.idle())
        for (i in 2..5) {
            val got = received(sim[i])
            assertEquals("node $i", 1, got.size)
            assertEquals(NodeId(1u), got.first().senderId)
        }
        val atFive = received(sim[5]).first()
        assertEquals(4, Messenger.hops(atFive.ttl))
        assertEquals(4, sim[5].messenger.currentRoster().first { it.nodeId == NodeId(1u) }.hops)
        assertTrue(received(sim[1]).isEmpty())
    }

    @Test
    fun ringOfSixDeliversEachMessageOnce() = runMeshTest {
        val sim = MeshSim.ring(this, 6)
        assertTrue(sim.settle())

        sim[1].messenger.broadcast(MessageType.PRESET, Presets.left.payload)
        sim[4].messenger.broadcast(MessageType.PRESET, Presets.right.payload)

        assertTrue(waitForReceived(sim, listOf(2, 3, 5, 6), 2))
        assertTrue(waitForReceived(sim, listOf(1, 4), 1))
        assertTrue(sim.idle())
        for (i in 1..6) {
            val senders = received(sim[i]).map { it.senderId.raw.toInt() }.sorted()
            val expected = when (i) {
                1 -> listOf(4)
                4 -> listOf(1)
                else -> listOf(1, 4)
            }
            assertEquals("node $i", expected, senders)
        }
    }

    @Test
    fun ttlStopsAfterEightHops() = runMeshTest {
        val sim = MeshSim.line(this, 10)
        assertTrue(sim.settle())

        sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)

        assertTrue(waitForReceived(sim, 2..9))
        assertTrue(sim.idle())
        for (i in 2..9) {
            val got = received(sim[i])
            assertEquals("node $i", 1, got.size)
            assertEquals("node $i", i - 1, Messenger.hops(got.first().ttl))
        }
        assertTrue(received(sim[10]).isEmpty())
    }

    @Test
    fun helloIsNeverForwarded() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())
        // Node 1's presence crossing node 2 proves node 2 relays at all.
        assertTrue(until { sim[3].messenger.currentRoster().any { it.nodeId == NodeId(1u) } })
        assertTrue(sim.idle())

        val atThree = sim[3].transport.receivedFrames.mapNotNull { MeshSim.opened(it) }
        assertTrue(atThree.any { it.type == MessageType.PRESENCE && it.senderId == NodeId(1u) })
        assertFalse(atThree.any { it.type == MessageType.HELLO && it.senderId == NodeId(1u) })
        // Node 2's hello, resent by nothing (node 3 confirmed it at once).
        assertEquals(listOf(NodeId(2u)), atThree.filter { it.type == MessageType.HELLO }.map { it.senderId })
        assertTrue(atThree.all { it.type != MessageType.HELLO || it.ttl.toInt() == 1 })
    }

    @Test
    fun brokenLineStopsAtTheGap() = runMeshTest {
        val sim = MeshSim.line(this, 5)
        assertTrue(sim.settle())

        sim.disconnect(2, 3)
        sim.disconnect(3, 4)
        assertTrue(sim.settle())
        sim[1].messenger.broadcast(MessageType.PRESET, Presets.stopping.payload)

        assertTrue(waitForReceived(sim, listOf(2)))
        assertTrue(sim.idle())
        for (i in 3..5) assertTrue("node $i", received(sim[i]).isEmpty())
    }

    @Test
    fun presenceFillsEveryRosterWithHopsAndNames() = runMeshTest {
        val sim = MeshSim.line(this, 5)
        assertTrue(sim.settle())

        for (node in sim.nodes) node.messenger.tickPresence()

        for (i in 1..5) {
            val expected = (1..5).filter { it != i }
                .sortedWith(compareBy<Int> { abs(it - i) }.thenBy { it })
                .map { j -> "N$j·${abs(j - i)}" }
            val ok = until { sim[i].messenger.currentRoster().map { "${it.name ?: "?"}·${it.hops}" } == expected }
            assertTrue("node $i: ${sim[i].messenger.currentRoster()}", ok)
        }
        // Presence feeds the roster only; it is never surfaced as a message.
        for (node in sim.nodes) assertTrue(received(node).isEmpty())
    }

    @Test
    fun signalAgeFadesThenDropsWithEvents() = runMeshTest {
        val sim = MeshSim.line(this, 2)
        // Node 2 sends node 1 exactly a hello and a link-up presence, then stays
        // silent; wait until node 1 has handled both, so no late frame refreshes
        // `lastHeard` after the clock moves.
        assertTrue(until { sim[1].transport.receivedFrames.size == 2 && sim[1].messenger.framesHandled == 2 })
        val n2 = NodeId(2u)
        val events = sim[1].events
        assertTrue(waitFor(events) { rosterSnapshots(it).lastOrNull()?.map { e -> e.nodeId } == listOf(n2) })
        val initial = rosterSnapshots(events.events)
        assertEquals(listOf(n2), initial.last().map { it.nodeId })
        assertEquals(4, initial.last().first().segments(sim.clock.now))
        var seen = initial.size

        for ((advance, segments) in listOf(15.0 to 2, 46.0 to 1)) {
            sim.advance(advance)
            sim[1].messenger.tickPresence()
            val expected = seen + 1
            assertTrue("at ${sim.clock.now} s", waitFor(events) { rosterSnapshots(it).size >= expected })
            val snapshots = rosterSnapshots(events.events)
            assertEquals("at ${sim.clock.now} s", expected, snapshots.size)
            assertEquals(listOf(n2), snapshots.last().map { it.nodeId })
            assertEquals("at ${sim.clock.now} s", segments, snapshots.last().first().segments(sim.clock.now))
            seen = snapshots.size
        }

        // A tick with no change in bars emits nothing.
        sim.advance(100.0)
        sim[1].messenger.tickPresence()
        assertTrue(sim.idle())
        assertEquals(seen, rosterSnapshots(events.events).size)

        sim.advance(140.0) // 301 s since node 2 was last heard
        sim[1].messenger.tickPresence()
        val expected = seen + 1
        assertTrue(waitFor(events) { rosterSnapshots(it).size >= expected })
        val snapshots = rosterSnapshots(events.events)
        assertEquals(expected, snapshots.size)
        assertEquals(emptyList<RosterEntry>(), snapshots.last())
        assertTrue(sim[1].messenger.currentRoster().isEmpty())
    }

    @Test
    fun relayedClipIsByteIdentical() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(sim.settle())

        val clip = VoiceClip(packets = (0 until 50).map { i -> ByteArray(40) { ((i * 7 + it) and 0xFF).toByte() } })
        val payload = clip.encoded()
        sim[1].messenger.broadcast(MessageType.VOICE_CLIP, payload)

        assertTrue(waitForReceived(sim, listOf(3)))
        val sent = sim[2].transport.receivedFrames.mapNotNull { MeshSim.opened(it) }.first { it.type == MessageType.VOICE_CLIP }
        val relayed = received(sim[3]).first()
        assertArrayEquals(payload, relayed.payload)
        assertEquals(clip, VoiceClip.decode(relayed.payload))
        assertEquals(sent.msgId, relayed.msgId)
        assertEquals(NodeId(1u), relayed.senderId)
        assertEquals(sent.timestampMillis, relayed.timestampMillis)
        assertEquals(Messenger.DEFAULT_TTL, sent.ttl)
        assertEquals(Messenger.DEFAULT_TTL.toInt() - 1, relayed.ttl.toInt())
    }

    // Broadcast storm

    @Test
    fun fullMeshOfSixStaysBelowTheStorm() = runMeshTest {
        for (run in 1..5) {
            val sim = MeshSim(this, 6, relayDelay = staggered)
            sim.connectFullMesh()
            exchangePresence(sim)
            val tx = floodOnce(sim)
            sim.shutdown()
            // Plain flooding: (N−1)² = 25. Served-link pruning alone: 15.
            // Neighbour coverage: every node's first copy comes from node 1,
            // whose presence lists them all (and each lists node 1): exactly 5.
            assertEquals("run $run", 5, tx.size)
            if (run == 1) println("storm: full mesh of 6 = ${tx.size} transmissions")
        }
    }

    @Test
    fun ringOfSixSendsEachLinkAtMostOnce() = runMeshTest {
        val sim = MeshSim(this, 6, relayDelay = staggered)
        sim.connectRing()

        exchangePresence(sim)
        val tx = floodOnce(sim)
        // Node 1 sends to 2 and 6 at 0 ms. Node 2 relays to 3 at 40 ms; node 3
        // to 4 at 100 ms; node 6 to 5 at 120 ms; node 4 to 5 at 180 ms; node 5
        // (due at 220 ms) by then has copies from both sides: nothing left.
        // (1>2 and 1>6 go out at the same instant, in either order.)
        val directed = tx.map { "${it.from}>${it.to}" }
        assertEquals(setOf("1>2", "1>6"), directed.take(2).toSet())
        assertEquals(listOf("2>3", "3>4", "6>5", "4>5"), directed.drop(2))
        println("storm: ring of 6 = ${tx.size} transmissions")
    }

    @Test
    fun busyNodeStillRelaysToItsTailMember() = runMeshTest {
        val sim = tailMemberMesh { if (it == 4) 120 else 10 }

        val tx = floodOnce(sim)
        assertEquals(1, received(sim[5]).size)
        assertEquals(listOf(5), tx.filter { it.from == 4 }.map { it.to })
    }

    @Test
    fun tailMemberGetsEveryMessageWithRandomDelays() = runMeshTest {
        val sim = tailMemberMesh(MeshSim.seededRelayDelays(7u))
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        exchangePresence(sim)

        val messages = 20
        val msgIds = mutableListOf<ULong>()
        for (n in 1..messages) {
            val result = sim[1].messenger.broadcast(MessageType.PRESET, Presets.regroup.payload)
            msgIds += result.msgId
            assertTrue("message $n never reached member 5", waitForReceived(sim, listOf(5), n))
            assertTrue(sim.idle())
        }
        assertEquals(messages, received(sim[5]).size)
        val total = msgIds.sumOf { sim.transmissions(it).size }
        // Node 1 sends 3; node 4 must relay to 5. Coverage lets nodes 2 and 3
        // skip everyone: exactly 4 per message, whatever the delays.
        assertEquals(messages * 4, total)
        println("storm: tail mesh = ${total / messages} transmissions per message")
    }

    /**
     * Triangle 1–2–3: link 1–3 drops. Node 1's last periodic presence still
     * listed node 3; the presence node 1 sends on link-down corrects that
     * before the next message.
     */
    @Test
    fun droppedLinkIsNotCoveredAnyMore() = runMeshTest {
        val sim = MeshSim(this, 3, relayDelay = staggered)
        sim.connectFullMesh()
        exchangePresence(sim)
        sim.disconnect(1, 3)
        assertTrue(sim.settle())
        assertTrue(sim.idle())

        sim[1].messenger.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(waitForReceived(sim, listOf(2, 3)))
    }

    /** The point of virtual time: the same seeded run, twice, sends exactly the same frames over the same links in the same order. */
    @Test
    fun seededRunsRepeatExactly() = runMeshTest {
        suspend fun run(): List<String> {
            val sim = tailMemberMesh(MeshSim.seededRelayDelays(3u))
            exchangePresence(sim)
            val start = sim.radio.transmissions.size
            for (n in 1..5) {
                sim[1 + n % 3].messenger.broadcast(MessageType.PRESET, Presets.left.payload)
                assertTrue(waitForReceived(sim, listOf(5), n))
                assertTrue(sim.idle())
            }
            sim.shutdown()
            // msgIds are random: compare paths and message order instead.
            val index = mutableMapOf<ULong, Int>()
            return sim.radio.transmissions.drop(start).map { tx ->
                val id = msgIdOf(tx.frame) ?: 0uL
                val i = index.getOrPut(id) { index.size }
                "$i:${tx.from}>${tx.to}"
            }
        }
        val first = run()
        val second = run()
        assertTrue(first.isNotEmpty())
        assertEquals(first, second)
    }

    @Test
    fun lineOfFiveIsUnchangedByCoverage() = runMeshTest {
        val sim = MeshSim(this, 5, relayDelay = staggered)
        sim.connectLine()
        exchangePresence(sim)
        val tx = floodOnce(sim)
        // Each node passes it one step on: 4, as before.
        assertEquals(4, tx.size)
        println("storm: line of 5 = ${tx.size} transmissions")
    }

    // Hop stability

    /**
     * Ring of 5 with one slow link (2–3) and random relay delays: a relayed
     * copy the longer way round often beats the one over the slow link, and
     * must not displace the shorter path's hop count.
     */
    @Test
    fun hopsStayAtTheShortestPathOnARing() = runMeshTest {
        val sim = MeshSim(
            this, 5, relayDelay = hopTestRelayDelay(11u),
            linkDelay = { a, b -> if (setOf(a, b) == setOf(2, 3)) 30 else 2 },
        )
        sim.connectRing()
        expectStableShortestHops(sim)
    }

    /** Line 1–2–3–4–5 with a chord 1–3 and random relay delays. */
    @Test
    fun hopsStayAtTheShortestPathOnALineWithAChord() = runMeshTest {
        val sim = MeshSim(this, 5, relayDelay = hopTestRelayDelay(12u), linkDelay = { _, _ -> 2 })
        sim.connectLine()
        sim.connect(1, 3)
        expectStableShortestHops(sim)
    }
}
