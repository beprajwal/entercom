package com.beprajwal.entercom.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One radio under a [CompositeTransport], driven by the test: links come and
 * go on command, sends are recorded, and sends to links in `failing` throw.
 */
class FakeRadio(val caps: LinkCapabilities = LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 100, reliable = false)) : Transport {
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = channel
    private val lock = ReentrantLock()
    private val sentFrames = mutableListOf<Pair<LinkId, ByteArray>>()
    private val failing = mutableSetOf<LinkId>()
    private val callLog = mutableListOf<String>()

    val sent: List<Pair<LinkId, ByteArray>> get() = lock.withLock { sentFrames.toList() }

    /** Every start and stop, in order. */
    val calls: List<String> get() = lock.withLock { callLog.toList() }

    /** Runs inside `start()`, before it returns. */
    @Volatile var onStart: (() -> Unit)? = null
    val started: Int get() = calls.count { it == "start" }
    val stopped: Int get() = calls.count { it == "stop" }

    fun fail(link: LinkId) = lock.withLock { failing += link }

    fun up(link: LinkId, peer: NodeId?) = channel.trySend(TransportEvent.LinkUp(LinkInfo(link, caps, peer)))

    fun down(link: LinkId) = channel.trySend(TransportEvent.LinkDown(link))

    fun deliver(data: ByteArray, link: LinkId) = channel.trySend(TransportEvent.Frame(link, data))

    override fun start() {
        lock.withLock { callLog += "start" }
        onStart?.invoke()
    }

    override fun stop() {
        lock.withLock { callLog += "stop" }
        channel.close()
    }

    override suspend fun send(frame: ByteArray, to: LinkId) {
        lock.withLock {
            if (to in failing) throw TransportException(TransportError.LINK_LOST)
            sentFrames += to to frame
        }
    }
}

fun linkUps(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.LinkUp>().map { it.info }
fun linkDowns(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.LinkDown>().map { it.id }
fun frames(events: List<TransportEvent>) = events.filterIsInstance<TransportEvent.Frame>()

suspend fun assertTransportError(error: TransportError, block: suspend () -> Unit) {
    try {
        block()
        fail("expected $error")
    } catch (e: TransportException) {
        assertEquals(error, e.error)
    }
}

/** Several radios between two nodes are one link to the messenger. */
class CompositeTransportTest {
    class Rig(scope: TestScope) {
        val mpc = FakeRadio(LinkCapabilities(maxFrameBytes = 1 shl 20, approxKbps = 2_000, reliable = true))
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
    }

    companion object {
        val nine = NodeId(9u)
        val logical = CompositeTransport.link(nine)
        val mpcLink = LinkId("mpc-9")
        val bleLink = LinkId("ble-9")

        /** Delivers a marker frame on [radio] and waits until it comes out, so every event the radio emitted before it has been handled too. */
        suspend fun TestScope.flush(r: Rig, radio: FakeRadio, link: LinkId): Boolean {
            val marker = UUID.randomUUID().toString().encodeToByteArray()
            radio.deliver(marker, link)
            return waitFor(r.events) { events -> frames(events).any { it.bytes.contentEquals(marker) } }
        }

        /** Raises node 9 on BLE, then on MPC, each fully handled before the next. */
        suspend fun TestScope.upBoth(r: Rig): Boolean {
            r.ble.up(bleLink, nine)
            if (!flush(r, r.ble, bleLink)) return false
            r.mpc.up(mpcLink, nine)
            return flush(r, r.mpc, mpcLink)
        }
    }

    @Test
    fun logicalLinkIsNamedAfterTheNode() {
        assertEquals(LinkId("node-00000000000000ab"), CompositeTransport.link(NodeId(0xABu)))
    }

    @Test
    fun twoRadiosToOneNodeAreOneLink() = runMeshTest {
        val r = Rig(this)
        r.ble.up(bleLink, nine)
        r.mpc.up(mpcLink, nine)
        assertTrue(flush(r, r.ble, bleLink))
        assertTrue(flush(r, r.mpc, mpcLink))
        val ups = linkUps(r.events.events)
        assertEquals(listOf(logical), ups.map { it.id })
        assertEquals(nine, ups.first().peer)
        assertEquals(2, r.composite.linkCount(nine))
    }

    /** What BLE's connection manager asks: would this node still be reached if BLE dropped its link? */
    @Test
    fun linkCountExcludingOneRadio() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r))
        assertEquals(1, r.composite.linkCount(nine, excludingMember = 1)) // MPC still there
        r.mpc.down(mpcLink)
        assertTrue(flush(r, r.ble, bleLink))
        assertEquals(0, r.composite.linkCount(nine, excludingMember = 1))
        assertEquals(1, r.composite.linkCount(nine, excludingMember = 0))
    }

    @Test
    fun framesFromEitherRadioArriveOnTheLogicalLink() = runMeshTest {
        val r = Rig(this)
        r.ble.up(bleLink, nine)
        r.mpc.up(mpcLink, nine)
        r.ble.deliver(byteArrayOf(1), bleLink)
        r.mpc.deliver(byteArrayOf(2), mpcLink)
        assertTrue(waitFor(r.events) { frames(it).size == 2 })
        val frames = frames(r.events.events)
        assertTrue(frames.all { it.link == logical })
        assertEquals(setOf(listOf<Byte>(1), listOf<Byte>(2)), frames.map { it.bytes.toList() }.toSet())
    }

    @Test
    fun droppingOneRadioKeepsTheLinkAndTraffic() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r))
        r.mpc.down(mpcLink)
        assertTrue(flush(r, r.ble, bleLink))
        r.ble.deliver(byteArrayOf(7), bleLink)
        assertTrue(waitFor(r.events) { events -> frames(events).any { it.bytes.contentEquals(byteArrayOf(7)) } })
        assertTrue(linkDowns(r.events.events).isEmpty())

        r.composite.send(byteArrayOf(8), logical)
        assertEquals(listOf(bleLink), r.ble.sent.map { it.first })
        assertTrue(r.mpc.sent.isEmpty())

        // The radio coming back is invisible too: no second linkUp.
        r.mpc.up(mpcLink, nine)
        assertTrue(flush(r, r.mpc, mpcLink))
        assertEquals(1, linkUps(r.events.events).size)
        assertTrue(linkDowns(r.events.events).isEmpty())
    }

    @Test
    fun droppingBothRadiosDownsTheLinkOnce() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r))
        r.mpc.down(mpcLink)
        assertTrue(flush(r, r.ble, bleLink))
        r.ble.down(bleLink)
        assertTrue(waitFor(r.events) { linkDowns(it) == listOf(logical) })
        // Nothing follows linkDown on that link (frames on dead links are dropped).
        r.ble.deliver(byteArrayOf(3), bleLink)
        r.ble.up(LinkId("ble-5"), NodeId(5u))
        assertTrue(flush(r, r.ble, LinkId("ble-5")))
        val events = r.events.events
        val afterDown = events.dropWhile { it !is TransportEvent.LinkDown }
        assertFalse(frames(afterDown).any { it.link == logical })
        assertEquals(listOf(logical), linkDowns(events))
        assertEquals(0, r.composite.linkCount(nine))
        assertTransportError(TransportError.NO_SUCH_LINK) { r.composite.send(byteArrayOf(1), logical) }
    }

    @Test
    fun sendPrefersTheHigherPriorityRadio() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r)) // lower priority comes up first
        r.composite.send(byteArrayOf(1), logical)
        r.composite.send(byteArrayOf(2), logical)
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), r.mpc.sent.map { it.second.toList() })
        assertTrue(r.ble.sent.isEmpty())
    }

    /** Equal priorities: the link up longest wins, and a radio that re-raises its link goes to the back. */
    @Test
    fun equalPrioritiesPreferTheLinkUpLongest() = runMeshTest {
        val a = FakeRadio()
        val b = FakeRadio()
        val composite = CompositeTransport(
            listOf(CompositeTransport.Member(a, 1), CompositeTransport.Member(b, 1)),
            pumpContext = StandardTestDispatcher(testScheduler),
        )
        val events = EventRecorder(mesh(), composite.events)
        composite.start()
        onTeardown { composite.stop() }
        val aLink = LinkId("a-9")
        val bLink = LinkId("b-9")
        b.up(bLink, nine)
        testScheduler.runCurrent()
        a.up(aLink, nine)
        testScheduler.runCurrent()
        composite.send(byteArrayOf(1), logical)
        assertEquals(listOf(bLink), b.sent.map { it.first })
        assertTrue(a.sent.isEmpty())

        // b drops and comes back: a has been up longest now.
        b.down(bLink)
        testScheduler.runCurrent()
        b.up(bLink, nine)
        testScheduler.runCurrent()
        composite.send(byteArrayOf(2), logical)
        assertEquals(listOf(aLink), a.sent.map { it.first })
        assertEquals(1, b.sent.size)
        assertEquals(1, linkUps(events.events).size) // never a logical flap
    }

    @Test
    fun failedSendFailsOverToTheOtherRadioOnce() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r))
        r.mpc.fail(mpcLink)
        r.composite.send(byteArrayOf(1), logical)
        assertEquals(listOf(listOf<Byte>(1)), r.ble.sent.map { it.second.toList() })

        r.ble.fail(bleLink)
        assertTransportError(TransportError.LINK_LOST) { r.composite.send(byteArrayOf(2), logical) }
        assertEquals(1, r.ble.sent.size)
    }

    @Test
    fun singleRadioSendErrorIsRethrown() = runMeshTest {
        val r = Rig(this)
        r.ble.up(bleLink, nine)
        assertTrue(flush(r, r.ble, bleLink))
        r.ble.fail(bleLink)
        assertTransportError(TransportError.LINK_LOST) { r.composite.send(byteArrayOf(1), logical) }
    }

    @Test
    fun unidentifiedLinksAreHeldBack() = runMeshTest {
        val r = Rig(this)
        val anon = LinkId("mpc-anon")
        r.mpc.up(anon, null)
        r.mpc.deliver(byteArrayOf(1), anon)
        r.mpc.down(anon)
        r.ble.up(bleLink, nine)
        assertTrue(flush(r, r.ble, bleLink))
        testScheduler.runCurrent()
        val events = r.events.events
        assertEquals(listOf(logical), linkUps(events).map { it.id })
        assertTrue(frames(events).all { it.link == logical })
        assertTrue(linkDowns(events).isEmpty())
    }

    @Test
    fun distinctNodesAreDistinctLinks() = runMeshTest {
        val r = Rig(this)
        r.ble.up(LinkId("ble-a"), NodeId(1u))
        r.ble.up(LinkId("ble-b"), NodeId(2u))
        assertTrue(waitFor(r.events) { linkUps(it).size == 2 })
        assertEquals(
            setOf(CompositeTransport.link(NodeId(1u)), CompositeTransport.link(NodeId(2u))),
            linkUps(r.events.events).map { it.id }.toSet(),
        )
    }

    @Test
    fun startAndStopReachEveryRadioAndFinishEvents() = runMeshTest {
        val r = Rig(this)
        assertTrue(r.mpc.started == 1 && r.ble.started == 1)
        r.composite.stop()
        assertTrue(r.mpc.stopped == 1 && r.ble.stopped == 1)
        assertTransportError(TransportError.STOPPED) { r.composite.send(byteArrayOf(1), logical) }
    }

    /**
     * `stop()` racing `start()`: once stop has run, no radio may be started
     * (it would keep running with nobody to stop it). Here stop is issued from
     * another thread while the first radio is being started.
     */
    @Test
    fun stopDuringStartLeavesNoRadioRunning() {
        val mpc = FakeRadio()
        val ble = FakeRadio()
        val composite = CompositeTransport(listOf(CompositeTransport.Member(mpc, 2), CompositeTransport.Member(ble, 1)))
        val stopped = CountDownLatch(1)
        mpc.onStart = {
            Thread {
                composite.stop()
                stopped.countDown()
            }.start()
            Thread.sleep(50) // let the stop run, if it can
        }
        composite.start()
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        for (radio in listOf(mpc, ble)) {
            // Whatever was started was stopped afterwards.
            assertNotEquals("${radio.calls}", "start", radio.calls.lastOrNull())
        }
        assertTrue(ble.calls.count { it == "start" } <= ble.calls.count { it == "stop" })
    }

    /**
     * MPC flaps (down, up) while BLE holds node 9: frames on the BLE leg keep
     * arriving on the logical link throughout, sends keep going out, and the
     * messenger sees no linkDown.
     */
    @Test
    fun bleFramesFlowThroughAnMPCFlap() = runMeshTest {
        val r = Rig(this)
        assertTrue(upBoth(r))
        r.ble.deliver(byteArrayOf(1), bleLink)
        r.mpc.down(mpcLink)
        r.ble.deliver(byteArrayOf(2), bleLink)
        assertTrue(flush(r, r.ble, bleLink))
        r.composite.send(byteArrayOf(10), logical) // MPC down: BLE
        r.mpc.up(mpcLink, nine)
        assertTrue(flush(r, r.mpc, mpcLink))
        r.ble.deliver(byteArrayOf(3), bleLink)
        assertTrue(waitFor(r.events) { events -> frames(events).any { it.bytes.contentEquals(byteArrayOf(3)) } })
        r.composite.send(byteArrayOf(11), logical) // MPC back: MPC
        val wanted = listOf(listOf<Byte>(1), listOf<Byte>(2), listOf<Byte>(3))
        val frames = frames(r.events.events).filter { it.bytes.toList() in wanted }
        assertEquals(wanted, frames.map { it.bytes.toList() })
        assertTrue(frames.all { it.link == logical })
        assertTrue(linkDowns(r.events.events).isEmpty())
        assertEquals(1, linkUps(r.events.events).size)
        assertEquals(listOf(listOf<Byte>(10)), r.ble.sent.map { it.second.toList() })
        assertEquals(listOf(listOf<Byte>(11)), r.mpc.sent.map { it.second.toList() })
    }

    @Test
    fun stopFinishesTheEventStream() = runMeshTest {
        val composite = CompositeTransport(
            listOf(CompositeTransport.Member(FakeRadio(), 2), CompositeTransport.Member(FakeRadio(), 1)),
            pumpContext = StandardTestDispatcher(testScheduler),
        )
        composite.start()
        var drained = false
        mesh().launch {
            for (e in composite.events) Unit
            drained = true
        }
        composite.stop()
        assertTrue(until { drained })
    }

    /** End to end: the messenger on top sees one peer and no flap while a radio drops. */
    @Test
    fun messengerSeesOneSteadyPeerAcrossARadioDrop() = runMeshTest {
        val mpcAir = SimRadio(mesh(), { testScheduler.currentTime })
        val bleAir = SimRadio(mesh(), { testScheduler.currentTime })
        val clock = ManualClock()
        fun node(i: Int): Triple<CompositeTransport, Messenger, EventRecorder<MessengerEvent>> {
            val c = CompositeTransport(
                listOf(CompositeTransport.Member(mpcAir.makeTransport(i), 2), CompositeTransport.Member(bleAir.makeTransport(i), 1)),
                pumpContext = StandardTestDispatcher(testScheduler),
            )
            val m = Messenger(
                NodeId(i.toULong()), "N$i", c, monotonicSeconds = { clock.now }, wallClockMillis = { clock.wallMillis },
                linkUpPresenceDelay = 20, runsPresenceTimer = false, dispatcher = StandardTestDispatcher(testScheduler),
            )
            val rec = EventRecorder(mesh(), m.events)
            c.start()
            mesh().launch { m.run() }
            onTeardown { c.stop() }
            return Triple(c, m, rec)
        }
        val (_, m1, rec1) = node(1)
        val (_, _, rec2) = node(2)
        mpcAir.connect(1, 2)
        bleAir.connect(1, 2)
        assertTrue(until { m1.currentPeers().map { it.name } == listOf("N2") })

        mpcAir.disconnect(1, 2)
        m1.broadcast(MessageType.PRESET, Presets.hazard.payload)
        assertTrue(waitFor(rec2) { events -> events.any { it is MessengerEvent.Received } })
        // Node 1 never lost node 2: every peer list it published after the first named one had it.
        val lists = rec1.events.filterIsInstance<MessengerEvent.PeersChanged>().map { it.peers }
        assertTrue(lists.dropWhile { it.isEmpty() }.all { it.size == 1 })

        bleAir.disconnect(1, 2)
        assertTrue(until { m1.currentPeers().isEmpty() })
    }
}
