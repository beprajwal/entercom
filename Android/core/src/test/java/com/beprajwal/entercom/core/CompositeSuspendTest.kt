package com.beprajwal.entercom.core

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** A [FakeRadio] that also counts `pause()` / `resume()` (a radio the app pauses in the background). */
class PausableRadio(val radio: FakeRadio) : SuspendableTransport, Transport by radio {
    private val pauseCount = AtomicInteger()
    private val resumeCount = AtomicInteger()
    val pauses: Int get() = pauseCount.get()
    val resumes: Int get() = resumeCount.get()

    override fun pause() {
        pauseCount.incrementAndGet()
    }

    override fun resume() {
        resumeCount.incrementAndGet()
    }
}

/** A member suspended when the app goes to the background: traffic moves to the other radio at once. */
class CompositeSuspendTest {
    class Rig(private val scope: TestScope) {
        val mpcRadio = FakeRadio(LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 2_000, reliable = true))
        val mpc = PausableRadio(mpcRadio)
        val ble = FakeRadio()
        val composite = CompositeTransport(
            listOf(CompositeTransport.Member(mpc, 2), CompositeTransport.Member(ble, 1)),
            pumpContext = StandardTestDispatcher(scope.testScheduler),
        )
        val events = EventRecorder(scope.mesh(), composite.events)

        init {
            composite.start()
            scope.onTeardown { composite.stop() }
        }

        /** Waits until every event [radio] emitted so far has been handled. */
        suspend fun flush(radio: FakeRadio, link: LinkId): Boolean {
            val marker = UUID.randomUUID().toString().encodeToByteArray()
            radio.deliver(marker, link)
            return scope.waitFor(events) { events -> frames(events).any { it.bytes.contentEquals(marker) } }
        }
    }

    private val nine = NodeId(9u)
    private val seven = NodeId(7u)
    private val mpc9 = LinkId("mpc-9")
    private val ble9 = LinkId("ble-9")
    private val mpc7 = LinkId("mpc-7")
    private val ble5 = LinkId("ble-5")

    /** Node 9 on both radios, node 7 on MPC only, node 5 on BLE only. */
    private suspend fun upAll(r: Rig): Boolean {
        r.ble.up(ble9, nine)
        r.ble.up(ble5, NodeId(5u))
        if (!r.flush(r.ble, ble5)) return false
        r.mpcRadio.up(mpc9, nine)
        r.mpcRadio.up(mpc7, seven)
        return r.flush(r.mpcRadio, mpc7)
    }

    @Test
    fun suspendingMPCFallsToBLEWithoutAFlap() = runMeshTest {
        val r = Rig(this)
        assertTrue(upAll(r))
        r.composite.send(byteArrayOf(1), CompositeTransport.link(nine))
        assertEquals(listOf(mpc9), r.mpcRadio.sent.map { it.first })

        r.composite.suspend(member = 0)
        assertTrue(r.composite.isSuspended(member = 0))
        assertEquals(1, r.mpc.pauses)
        // Node 9 stays up (BLE still reaches it) and its sends go over BLE now.
        r.composite.send(byteArrayOf(2), CompositeTransport.link(nine))
        assertEquals(listOf(ble9), r.ble.sent.map { it.first })
        assertEquals(1, r.composite.linkCount(nine))
        // Node 7 had MPC alone: down at once, without waiting for MPC.
        assertTrue(waitFor(r.events) { linkDowns(it) == listOf(CompositeTransport.link(seven)) })
        assertTrue(r.flush(r.ble, ble9))
        assertEquals(listOf(CompositeTransport.link(seven)), linkDowns(r.events.events))
    }

    @Test
    fun aSuspendedRadiosFramesAndLinksDoNotCount() = runMeshTest {
        val r = Rig(this)
        assertTrue(upAll(r))
        r.composite.suspend(member = 0)
        // MPC hasn't noticed yet: it still delivers, and raises a new link.
        r.mpcRadio.deliver(byteArrayOf(0xEE.toByte()), mpc9)
        r.mpcRadio.up(LinkId("mpc-3"), NodeId(3u))
        assertTrue(r.flush(r.ble, ble9))
        testScheduler.runCurrent()
        assertTrue(r.flush(r.ble, ble9))
        val events = r.events.events
        assertFalse(frames(events).any { it.bytes.contentEquals(byteArrayOf(0xEE.toByte())) })
        assertFalse(linkUps(events).any { it.peer == NodeId(3u) })
        assertEquals(0, r.composite.linkCount(NodeId(3u)))
    }

    /**
     * A pausable radio raises its links again itself after resume: the
     * composite re-raises nothing, so a `LinkDown` still queued from the pause
     * can't follow a re-raised link.
     */
    @Test
    fun aResumedPausableRadioRaisesItsOwnLinks() = runMeshTest {
        val r = Rig(this)
        assertTrue(upAll(r))
        r.composite.suspend(member = 0)
        assertTrue(r.composite.reportedLinks(member = 0).isEmpty())
        assertTrue(waitFor(r.events) { CompositeTransport.link(seven) in linkDowns(it) })
        // Stale events from before the pause landed: an up and a down.
        r.mpcRadio.up(LinkId("mpc-3"), NodeId(3u))
        r.mpcRadio.down(mpc7)
        r.mpcRadio.deliver(byteArrayOf(0xEF.toByte()), mpc9)
        assertTrue(r.flush(r.ble, ble9))
        testScheduler.runCurrent()
        assertTrue(r.composite.reportedLinks(member = 0).isEmpty())

        r.composite.resume(member = 0)
        assertEquals(1, r.mpc.resumes)
        assertTrue(r.flush(r.ble, ble9))
        var ups = linkUps(r.events.events)
        assertEquals(1, ups.count { it.peer == seven }) // not re-raised
        assertFalse(ups.any { it.peer == NodeId(3u) })
        // The radio re-invites after resume and raises node 7 again itself.
        r.mpcRadio.up(mpc7, seven)
        assertTrue(r.flush(r.mpcRadio, mpc7))
        ups = linkUps(r.events.events)
        assertEquals(2, ups.count { it.peer == seven })
        assertEquals(1, ups.count { it.peer == nine }) // never flapped
    }

    /** A plain member (no pause of its own) keeps its links through a suspension; resume re-raises the ones still up. */
    @Test
    fun resumeReRaisesAPlainMembersLinks() = runMeshTest {
        val r = Rig(this)
        assertTrue(upAll(r))
        r.composite.suspend(member = 1)
        assertTrue(waitFor(r.events) { CompositeTransport.link(NodeId(5u)) in linkDowns(it) })
        r.ble.up(LinkId("ble-4"), NodeId(4u))
        r.ble.down(ble9)
        assertTrue(until { r.composite.reportedLinks(member = 1) == setOf(ble5, LinkId("ble-4")) })
        r.composite.resume(member = 1)
        assertTrue(
            waitFor(r.events) { events ->
                linkUps(events).count { it.peer == NodeId(5u) } == 2 && linkUps(events).any { it.peer == NodeId(4u) }
            },
        )
        assertEquals(1, r.composite.linkCount(nine)) // MPC only now
        r.ble.deliver(byteArrayOf(0xAB.toByte()), ble5)
        assertTrue(waitFor(r.events) { events -> frames(events).any { it.bytes.contentEquals(byteArrayOf(0xAB.toByte())) } })
    }

    @Test
    fun suspendAndResumeAreIdempotent() = runMeshTest {
        val r = Rig(this)
        r.composite.resume(member = 0) // never suspended
        assertEquals(0, r.mpc.resumes)
        r.composite.suspend(member = 0)
        r.composite.suspend(member = 0)
        assertEquals(1, r.mpc.pauses)
        r.composite.resume(member = 0)
        r.composite.resume(member = 0)
        assertEquals(1, r.mpc.resumes)
        // Out of range, or after stop: nothing happens.
        r.composite.suspend(member = 5)
        r.composite.stop()
        r.composite.suspend(member = 0)
        assertEquals(1, r.mpc.pauses)
    }

    /** A plain transport member can be suspended too (its links just stop counting): BLE alone suspended leaves node 5 down. */
    @Test
    fun aPlainMemberCanBeSuspended() = runMeshTest {
        val r = Rig(this)
        assertTrue(upAll(r))
        r.composite.suspend(member = 1)
        assertTrue(waitFor(r.events) { linkDowns(it) == listOf(CompositeTransport.link(NodeId(5u))) })
        assertEquals(1, r.composite.linkCount(nine))
    }
}
