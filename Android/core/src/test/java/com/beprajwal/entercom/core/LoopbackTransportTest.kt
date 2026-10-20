package com.beprajwal.entercom.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LoopbackTransportTest {
    private fun peers(events: List<TransportEvent>): List<NodeId?> =
        events.filterIsInstance<TransportEvent.LinkUp>().map { it.info.peer }

    private suspend fun assertThrows(error: TransportError, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $error")
        } catch (e: TransportException) {
            assertEquals(error, e.error)
        }
    }

    @Test
    fun linkUpNamesThePeerNodeWhenGiven() = runTest {
        val (a, b) = LoopbackTransport.pair(NodeId(1u), NodeId(2u))
        val ea = EventRecorder(backgroundScope, a.events)
        val eb = EventRecorder(backgroundScope, b.events)
        a.connect()
        assertTrue(until { peers(ea.events) == listOf(NodeId(2u)) })
        assertTrue(until { peers(eb.events) == listOf(NodeId(1u)) })

        val (c, _) = LoopbackTransport.pair()
        val ec = EventRecorder(backgroundScope, c.events)
        c.connect()
        assertTrue(until { peers(ec.events) == listOf(null) })
    }

    @Test
    fun linkUpPrecedesFramesAndNothingFollowsLinkDown() = runTest {
        val (a, b) = LoopbackTransport.pair()
        val eb = EventRecorder(backgroundScope, b.events)
        a.connect()
        a.send(byteArrayOf(1), LinkId("loop-b"))
        a.disconnect()
        assertThrows(TransportError.NO_SUCH_LINK) { a.send(byteArrayOf(2), LinkId("loop-b")) }
        testScheduler.runCurrent()
        assertEquals(
            listOf(
                TransportEvent.LinkUp(LinkInfo(LinkId("loop-a"), LoopbackTransport.CAPABILITIES)),
                TransportEvent.Frame(LinkId("loop-a"), byteArrayOf(1)),
                TransportEvent.LinkDown(LinkId("loop-a")),
            ),
            eb.events,
        )
        // A send to a link this end doesn't have fails too.
        a.connect()
        assertThrows(TransportError.NO_SUCH_LINK) { a.send(byteArrayOf(3), LinkId("loop-a")) }
    }

    @Test
    fun stopClosesThatEndAndDropsThePeersLink() = runTest {
        val (a, b) = LoopbackTransport.pair()
        val ea = EventRecorder(backgroundScope, a.events)
        val eb = EventRecorder(backgroundScope, b.events)
        a.connect()
        a.stop()
        testScheduler.runCurrent()
        // Drained and closed: its LinkUp was the last event, no LinkDown on the stopping end.
        assertTrue(a.events.isClosedForReceive)
        assertEquals(listOf(TransportEvent.LinkUp(LinkInfo(LinkId("loop-b"), LoopbackTransport.CAPABILITIES))), ea.events)
        assertEquals(TransportEvent.LinkDown(LinkId("loop-a")), eb.events.last())
        assertThrows(TransportError.STOPPED) { a.send(byteArrayOf(1), LinkId("loop-b")) }
        // A stopped end can't be reconnected.
        b.connect()
        assertEquals(1, eb.events.count { it is TransportEvent.LinkUp })
    }

    @Test
    fun sentFramesAndInjectedFrames() = runTest {
        val (a, b) = LoopbackTransport.pair()
        val ea = EventRecorder(backgroundScope, a.events)
        a.connect()
        a.send(byteArrayOf(7), LinkId("loop-b"))
        a.send(byteArrayOf(8), LinkId("loop-b"))
        assertEquals(listOf(listOf<Byte>(7), listOf<Byte>(8)), a.sentFrames.map { it.toList() })
        assertEquals(emptyList<ByteArray>(), b.sentFrames)
        a.inject(byteArrayOf(9))
        testScheduler.runCurrent()
        assertEquals(TransportEvent.Frame(LinkId("loop-b"), byteArrayOf(9)), ea.events.last())
    }
}
