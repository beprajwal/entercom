package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Proves the simulator itself before relay tests lean on it. */
class MeshSimTest {
    private fun linkUps(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.LinkUp>().map { it.info.id }
    private fun linkDowns(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.LinkDown>().map { it.id }
    private fun frames(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.Frame>()
    private fun linkPeers(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.LinkUp>().map { it.info.peer }

    @Test
    fun connectAndDisconnectRaiseLinkEventsOnBothNodes() = runMeshTest {
        val radio = SimRadio(mesh(), { testScheduler.currentTime })
        val t1 = radio.makeTransport(1)
        val t2 = radio.makeTransport(2)
        val e1 = EventRecorder(mesh(), t1.events)
        val e2 = EventRecorder(mesh(), t2.events)

        radio.connect(1, 2)
        assertTrue(waitFor(e1) { linkUps(it) == listOf(SimTransport.link(2)) })
        assertTrue(waitFor(e2) { linkUps(it) == listOf(SimTransport.link(1)) })

        radio.connect(1, 2) // already connected: no duplicate linkUp
        radio.disconnect(1, 2)
        assertTrue(waitFor(e1) { linkDowns(it) == listOf(SimTransport.link(2)) })
        assertTrue(waitFor(e2) { linkDowns(it) == listOf(SimTransport.link(1)) })
        assertEquals(1, linkUps(e1.events).size)
    }

    @Test
    fun linkUpNamesThePeerNode() = runMeshTest {
        val radio = SimRadio(mesh(), { testScheduler.currentTime })
        val e1 = EventRecorder(mesh(), radio.makeTransport(1).events)
        val e2 = EventRecorder(mesh(), radio.makeTransport(2).events)
        radio.connect(1, 2)
        assertTrue(waitFor(e1) { linkPeers(it) == listOf(NodeId(2u)) })
        assertTrue(waitFor(e2) { linkPeers(it) == listOf(NodeId(1u)) })
    }

    private suspend fun assertThrows(error: TransportError, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $error")
        } catch (e: TransportException) {
            assertEquals(error, e.error)
        }
    }

    @Test
    fun framesCrossOnlyConnectedPairs() = runMeshTest {
        val radio = SimRadio(mesh(), { testScheduler.currentTime })
        val t1 = radio.makeTransport(1)
        val t2 = radio.makeTransport(2)
        radio.makeTransport(3)
        val e2 = EventRecorder(mesh(), t2.events)
        radio.connect(1, 2)

        t1.send(byteArrayOf(0xAB.toByte()), SimTransport.link(2))
        assertTrue(waitFor(e2) { events -> frames(events) == listOf(TransportEvent.Frame(SimTransport.link(1), byteArrayOf(0xAB.toByte()))) })
        assertEquals(listOf(listOf(0xAB.toByte())), t2.receivedFrames.map { it.toList() })

        assertThrows(TransportError.NO_SUCH_LINK) { t1.send(byteArrayOf(1), SimTransport.link(3)) }
        radio.disconnect(1, 2)
        assertThrows(TransportError.NO_SUCH_LINK) { t1.send(byteArrayOf(2), SimTransport.link(2)) }
        assertEquals(1, t2.receivedFrames.size)
    }

    @Test
    fun stoppedTransportDropsItsLinks() = runMeshTest {
        val radio = SimRadio(mesh(), { testScheduler.currentTime })
        val t1 = radio.makeTransport(1)
        val t2 = radio.makeTransport(2)
        val e2 = EventRecorder(mesh(), t2.events)
        radio.connect(1, 2)
        t1.stop()
        assertTrue(waitFor(e2) { linkDowns(it) == listOf(SimTransport.link(1)) })
        assertTrue(radio.neighbours(2).isEmpty())
        assertThrows(TransportError.STOPPED) { t1.send(byteArrayOf(1), SimTransport.link(2)) }
    }

    @Test
    fun framesOnADelayedLinkLandInOrderAndAreLostIfItDrops() = runMeshTest {
        val radio = SimRadio(mesh(), { testScheduler.currentTime }) { from, _ -> if (from == 1) 50L else 10L }
        val t1 = radio.makeTransport(1)
        val t2 = radio.makeTransport(2)
        val e2 = EventRecorder(mesh(), t2.events)
        radio.connect(1, 2)
        t1.send(byteArrayOf(1), SimTransport.link(2))
        testScheduler.advanceTimeBy(20)
        t1.send(byteArrayOf(2), SimTransport.link(2)) // lands at 70, after the first at 50
        assertEquals(2, radio.inFlight)
        testScheduler.advanceTimeBy(31)
        assertEquals(listOf(listOf<Byte>(1)), frames(e2.events).map { it.bytes.toList() })
        radio.disconnect(1, 2) // the second is still on the air: lost
        testScheduler.advanceUntilIdle()
        assertEquals(0, radio.inFlight)
        assertEquals(1, t2.receivedFrames.size)
    }

    @Test
    fun topologies() = runMeshTest {
        val line = MeshSim.line(this, 4)
        assertEquals(listOf(listOf(2), listOf(1, 3), listOf(2, 4), listOf(3)), (1..4).map { line.radio.neighbours(it) })
        val ring = MeshSim.ring(this, 4)
        assertEquals(listOf(listOf(2, 4), listOf(1, 3), listOf(2, 4), listOf(1, 3)), (1..4).map { ring.radio.neighbours(it) })
        val star = MeshSim.star(this, 4)
        assertEquals(listOf(listOf(2, 3, 4), listOf(1), listOf(1), listOf(1)), (1..4).map { star.radio.neighbours(it) })
    }

    @Test
    fun messengersSeeTheirNeighboursOverTheSimulatedRadio() = runMeshTest {
        val sim = MeshSim.line(this, 3)
        assertTrue(until { sim[2].messenger.currentPeers().mapNotNull { it.name }.sorted() == listOf("N1", "N3") })
        assertTrue(until { sim[1].messenger.currentPeers().mapNotNull { it.name } == listOf("N2") })
    }

    @Test
    fun manualClockOnlyMovesWhenAdvanced() = runMeshTest {
        val sim = MeshSim(this, 1)
        assertEquals(0.0, sim.clock.now, 0.0)
        sim.advance(10.0)
        sim.advance(0.5)
        assertEquals(10.5, sim.clock.now, 0.0)
    }
}
