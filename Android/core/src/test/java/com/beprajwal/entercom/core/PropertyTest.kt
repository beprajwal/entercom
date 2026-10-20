package com.beprajwal.entercom.core

import com.google.gson.JsonObject
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Random-topology property: on any connected mesh, after presences are
 * exchanged, flooding with served-link pruning and neighbour coverage still
 * delivers every message to every member exactly once. The graphs are the
 * ones the Swift `PropertyTests` draws, exported as `mesh-graphs.json`, so
 * both suites run the same meshes.
 */
class PropertyTest {
    class Graph(val id: String, val n: Int, val edges: List<Pair<Int, Int>>, val seed: ULong, val messages: Int) {
        override fun toString() = "$id n=$n " + edges.joinToString(" ") { "${it.first}-${it.second}" }
        val averageDegree: Double get() = 2.0 * edges.size / n
    }

    private fun graphs(kind: String): List<Graph> = Fixtures.cases("mesh-graphs", kind).map { c: JsonObject ->
        Graph(
            c.id, c.int("n"),
            c.getAsJsonArray("edges").map { e -> e.asJsonArray.let { it[0].asInt to it[1].asInt } },
            c.get("seed").asLong.toULong(), c.int("messages"),
        )
    }

    class Outcome(var messages: Int = 0, var deliveries: Int = 0, var transmissions: Int = 0)

    /**
     * Builds the mesh for [graph], exchanges presences, then has every node
     * originate one preset and one voice clip at seeded virtual times with
     * seeded relay delays and link airtimes, and checks that every node got
     * every other node's two messages exactly once. Sealed (one loop, real
     * `LoopCipher`) unless [sealed] is false.
     */
    private suspend fun TestScope.check(graph: Graph, sealed: Boolean = true): Outcome {
        val seed = graph.seed
        val sim = MeshSim(
            this, graph.n,
            relayDelay = MeshSim.seededRelayDelays(seed),
            linkDelay = { a, b -> 1 + ((a * 31 + b * 17).toULong() + seed).rem(5uL).toLong() },
            ackWindow = 300,
            sealer = { if (sealed) MeshSim.loopSealer else null },
        )
        sim.link(graph.edges)
        assertTrue("$graph", sim.settle())
        assertTrue("$graph", sim.idle())
        for (node in sim.nodes) {
            node.messenger.tickPresence()
            assertTrue("$graph", sim.idle())
        }

        val rng = SplitMix64(seed xor 0xC11BuL)
        val clip = VoiceClip(packets = (0 until 10).map { i -> ByteArray(40) { i.toByte() } }).encoded()
        val start = sim.now
        val txBefore = sim.radio.transmissions.size
        // Nothing runs while the test body schedules: all originations are in before the first fires.
        for (node in sim.nodes) {
            for ((type, payload) in listOf(MessageType.PRESET to Presets.hazard.payload, MessageType.VOICE_CLIP to clip)) {
                val at = start + rng.nextInt(0..2000)
                sim.spawn(at) { node.messenger.broadcast(type, payload) }
            }
        }
        assertTrue("$graph", sim.idle())

        val outcome = Outcome(messages = 2 * graph.n)
        for (node in sim.nodes) {
            val got = received(node.events.events)
            outcome.deliveries += got.size
            // Every other node's preset and clip, each exactly once.
            val counts = got.groupingBy { "${it.senderId.raw}/${it.type}" }.eachCount()
            val expected = sim.nodes.filter { it.number != node.number }
                .flatMap { other -> listOf("${other.number}/${MessageType.PRESET}", "${other.number}/${MessageType.VOICE_CLIP}") }
            assertEquals("node ${node.number} missed some: $graph", expected.toSet(), counts.keys)
            assertTrue("node ${node.number} got duplicates: $graph", counts.values.all { it == 1 })
            // Every relayed and replayed copy still opened.
            assertTrue("node ${node.number}: $graph", node.messenger.sealFailures.isEmpty())
        }
        outcome.transmissions = sim.radio.transmissions.size - txBefore
        sim.shutdown()
        return outcome
    }

    @Test
    fun everyMemberGetsEveryMessageExactlyOnceOnRandomMeshes() = runMeshTest {
        val graphs = graphs("sealed")
        val total = Outcome()
        for (graph in graphs) {
            val outcome = check(graph)
            assertEquals(graph.messages, outcome.messages)
            total.messages += outcome.messages
            total.deliveries += outcome.deliveries
            total.transmissions += outcome.transmissions
        }
        val degrees = graphs.map { it.averageDegree }
        println(
            "property (sealed): %d graphs, avg degree %.1f–%.1f, %d messages, %d deliveries, %d transmissions".format(
                graphs.size, degrees.min(), degrees.max(), total.messages, total.deliveries, total.transmissions,
            ),
        )
        assertEquals(30, graphs.size)
        assertEquals(graphs.sumOf { it.messages }, total.messages)
    }

    /** The same property without sealing (null sealer: the plaintext wire). */
    @Test
    fun plaintextMeshesStillDeliverExactlyOnce() = runMeshTest {
        val graphs = graphs("plaintext")
        assertEquals(10, graphs.size)
        for (graph in graphs) check(graph, sealed = false)
    }

    /** Virtual time makes the whole run repeat exactly: same graph and seed, same number of frames on the air. */
    @Test
    fun aRandomMeshRunRepeatsExactly() = runMeshTest {
        val graph = graphs("repeat").single()
        val first = check(graph)
        val second = check(graph)
        assertEquals(first.transmissions, second.transmissions)
        assertEquals(first.deliveries, second.deliveries)
    }
}
