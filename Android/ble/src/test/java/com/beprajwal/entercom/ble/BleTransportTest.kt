package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.LinkId
import com.beprajwal.entercom.core.LinkInfo
import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.TransportError
import com.beprajwal.entercom.core.TransportEvent
import com.beprajwal.entercom.core.TransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BleTransport] driven on the host JVM through [FakeBleRadio]: the test
 * plays the phone (every radio call is recorded, every callback is the
 * test's) and an inline executor stands in for the `entercom.ble` thread.
 * Part 1: the central handshake (Swift `BLETransport`'s central-role
 * delegate methods).
 */
class BleTransportTest {
    private val radio = FakeBleRadio()
    private val executor = InlineBleExecutor()
    private var now = 1_000.0
    private var wallMillis = WALL_NOON
    private val us = NodeId(50u)
    private var selector = LinkSelector<String>()
    private var tags: LoopTags? = ours

    private val transport: BleTransport by lazy {
        BleTransport(us, tags, selector, radio, executor, { now }, { wallMillis })
    }

    private val listener: BleRadioListener get() = radio.listener

    private fun started(): BleTransport = transport.also {
        it.start()
        radio.take()
    }

    private fun events(): List<TransportEvent> = generateSequence { transport.events.tryReceive().getOrNull() }.toList()

    private fun linkUp(id: String, peer: ULong) = TransportEvent.LinkUp(LinkInfo(LinkId(id), BleTransport.CAPABILITIES, NodeId(peer)))

    private fun linkDown(id: String) = TransportEvent.LinkDown(LinkId(id))

    /** Plays a peripheral at [address] as node [peer] through the whole handshake up to the CTRL read. */
    private fun handshakeToCtrl(address: String, peer: ULong, tag: UInt? = TODAY, mtu: Int = 517): List<String> {
        listener.onScanResult(address, -60)
        listener.onConnected(address)
        listener.onMtuChanged(address, mtu)
        listener.onServicesDiscovered(address, true)
        listener.onCtrlRead(address, BleCtrl.encode(NodeId(peer), tag), 0)
        return radio.take()
    }

    /** A central link to [address] as node [peer], through the full handshake. */
    private fun linkedCentral(address: String = "A", peer: ULong = 70u, mtu: Int = 517) {
        handshakeToCtrl(address, peer, mtu = mtu)
        listener.onCtrlWritten(address, 0)
        listener.onSubscribed(address, true)
        radio.take()
    }

    private fun handshakeCalls(address: String) = listOf("connect $address", "requestMtu $address 517", "discoverServices $address", "readCtrl $address")

    // Part 1: the central handshake

    @Test
    fun aHigherIdPeripheralOfOurLoopIsLinked() {
        transport.start()
        assertEquals(listOf("attach", "publishService", "startScan balanced"), radio.take())
        listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
        listener.onConnected("A")
        assertEquals(listOf("requestMtu A 517"), radio.take())
        listener.onMtuChanged("A", 517)
        assertEquals(listOf("discoverServices A"), radio.take())
        listener.onServicesDiscovered("A", true)
        assertEquals(listOf("readCtrl A"), radio.take())
        listener.onCtrlRead("A", BleCtrl.encode(NodeId(70u), TODAY), 0)
        assertEquals(listOf("writeCtrl A ${Fixtures.hex(BleCtrl.encode(us, TODAY))}"), radio.take())
        listener.onCtrlWritten("A", 0)
        assertEquals(listOf("subscribe A"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
        listener.onSubscribed("A", true)
        assertEquals(emptyList<String>(), radio.take())
        assertEquals(listOf(linkUp("ble-c-A", 70u)), events())
    }

    @Test
    fun aLowerIdPeripheralIsBackedOffAndIgnored() {
        started()
        assertEquals(handshakeCalls("A") + "disconnect A", handshakeToCtrl("A", 10u))
        assertEquals(emptyList<TransportEvent>(), events())
        // Only an evaluation reconnects it, once lonely.
        listener.onScanResult("A", -60)
        assertEquals(emptyList<String>(), radio.take())
        assertFalse(selector.isLonely("A", now + 24))
        assertTrue(selector.isLonely("A", now + 25))
    }

    @Test
    fun aForeignPeripheralIsMarkedAndNotRetriedForThirtySeconds() {
        started()
        assertEquals(handshakeCalls("A") + "disconnect A", handshakeToCtrl("A", 70u, tag = THEIRS))
        for (dt in listOf(1.0, 29.0)) {
            now += dt
            listener.onScanResult("A", -60)
            assertEquals("at +$dt", emptyList<String>(), radio.take())
            now -= dt
        }
        now += 31
        // Found foreign again: the next ban is two minutes.
        assertEquals(listOf("connect A", "requestMtu A 517", "discoverServices A", "readCtrl A", "disconnect A"), handshakeToCtrl("A", 70u, tag = THEIRS))
        now += 119
        listener.onScanResult("A", -60)
        assertEquals(emptyList<String>(), radio.take())
        now += 2
        listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aRefusedCtrlWriteIsForeign() {
        started()
        handshakeToCtrl("A", 70u)
        listener.onCtrlWritten("A", BleRadio.ATT_INSUFFICIENT_AUTHORIZATION)
        assertEquals(listOf("disconnect A"), radio.take())
        now += 1
        listener.onScanResult("A", -60)
        assertEquals(emptyList<String>(), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aFailedCtrlWriteAbandonsWithoutBanning() {
        started()
        handshakeToCtrl("A", 70u)
        listener.onCtrlWritten("A", BleRadio.ATT_UNLIKELY_ERROR)
        assertEquals(listOf("disconnect A"), radio.take())
        listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
    }

    @Test
    fun aMalformedCtrlAbandonsWithoutBanning() {
        started()
        listener.onScanResult("A", -60)
        listener.onConnected("A")
        listener.onMtuChanged("A", 517)
        listener.onServicesDiscovered("A", true)
        radio.take()
        listener.onCtrlRead("A", ByteArray(5), 0)
        assertEquals(listOf("disconnect A"), radio.take())
        listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
    }

    @Test
    fun junkServicesAbandon() {
        started()
        listener.onScanResult("A", -60)
        listener.onConnected("A")
        listener.onMtuChanged("A", 517)
        radio.take()
        listener.onServicesDiscovered("A", false)
        assertEquals(listOf("disconnect A"), radio.take())
        // A failed CTRL read too.
        listener.onScanResult("A", -60)
        listener.onConnected("A")
        listener.onMtuChanged("A", 517)
        listener.onServicesDiscovered("A", true)
        radio.take()
        listener.onCtrlRead("A", null, 0x85)
        assertEquals(listOf("disconnect A"), radio.take())
    }

    @Test
    fun aDisconnectDuringTheHandshakeFreesTheSlot() {
        selector = LinkSelector(maxLinks = 1)
        started()
        listener.onScanResult("A", -60)
        listener.onConnected("A")
        listener.onScanResult("B", -60)
        assertEquals(listOf("connect A", "requestMtu A 517"), radio.take()) // at the cap: B waits
        listener.onDisconnected("A")
        listener.onScanResult("B", -60)
        assertEquals(listOf("connect B"), radio.take())
        listener.onConnectFailed("B")
        listener.onScanResult("C", -60)
        assertEquals(listOf("connect C"), radio.take())
        // A late callback for the dropped handshake does nothing.
        listener.onMtuChanged("A", 517)
        listener.onSubscribed("A", true)
        assertEquals(emptyList<String>(), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aSecondLinkToTheSameNodeKeepsTheLowerCentralOne() {
        started()
        // Node 70 came to us as a lonely-fallback central first…
        linkedPeripheral("P", 70u)
        assertEquals(listOf(linkUp("ble-p-P", 70u)), events())
        // …then our own central link to it: ours stays (50 < 70), up before the other goes down.
        linkedCentral("A", 70u)
        assertEquals(listOf(linkUp("ble-c-A", 70u), linkDown("ble-p-P")), events())
    }

    @Test
    fun aFallbackLinkToALowerNodeIsRetiredWhenItsNormalLinkExists() {
        started()
        transport.setVerifiedCheck { false } // so the lonely fallback proceeds although a link to 10 exists
        linkedPeripheral("P", 10u)
        assertEquals(listOf(linkUp("ble-p-P", 10u)), events())
        // We backed off from 10 long ago: lonely, so our central proceeds…
        selector.deferToPeer("A", now - 30)
        assertEquals(handshakeCalls("A") + "writeCtrl A ${Fixtures.hex(BleCtrl.encode(us, TODAY))}", handshakeToCtrl("A", 10u))
        listener.onCtrlWritten("A", 0)
        listener.onSubscribed("A", true)
        // …and its link is retired at once: 10 is the central of the pair.
        assertEquals(listOf("subscribe A", "disconnect A"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun scanResultsAreIgnoredWhileStopped() {
        started()
        transport.stop()
        radio.take()
        listener.onScanResult("A", -60)
        assertEquals(emptyList<String>(), radio.take())
    }

    @Test
    fun startIsIdempotentAndPostsRatherThanBlocks() {
        var sendError: TransportError? = null
        // A platform that calls straight back into the transport from inside startScan.
        radio.onStartScan = {
            transport.rescan()
            transport.setSolePathCheck { false }
            CoroutineScope(Dispatchers.Unconfined).launch {
                try {
                    transport.send(ByteArray(10), LinkId("ble-c-X"))
                } catch (e: TransportException) {
                    sendError = e.error
                }
            }
        }
        transport.start()
        transport.start()
        assertEquals(listOf("attach", "publishService", "startScan balanced"), radio.take())
        assertEquals(TransportError.NO_SUCH_LINK, sendError)
    }

    @Test
    fun notificationsAreReassembledOnlyWhileLinked() {
        started()
        val frame = ByteArray(80) { it.toByte() }
        val chunks = Chunker.split(frame, 7u, 20)
        listener.onNotification("A", chunks.first())
        assertEquals(emptyList<TransportEvent>(), events())
        linkedCentral()
        for (chunk in chunks.reversed()) listener.onNotification("A", chunk)
        assertEquals(listOf(linkUp("ble-c-A", 70u), TransportEvent.Frame(LinkId("ble-c-A"), frame)), events())
        listener.onDisconnected("A")
        for (chunk in chunks) listener.onNotification("A", chunk)
        assertEquals(listOf(linkDown("ble-c-A")), events())
    }

    @Test
    fun failedSubscriptionFreesTheSlotAndDoesNotBan() {
        selector = LinkSelector(maxLinks = 1)
        started()
        handshakeToCtrl("A", 70u)
        listener.onCtrlWritten("A", 0)
        radio.take()
        listener.onSubscribed("A", false)
        assertEquals(listOf("disconnect A"), radio.take())
        listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun outOfOrderAndRepeatedHandshakeCallbacksDoNothing() {
        started()
        listener.onScanResult("A", -60)
        radio.take()
        listener.onSubscribed("A", true)
        listener.onServicesDiscovered("A", true)
        assertEquals(emptyList<String>(), radio.take())
        listener.onConnected("A")
        listener.onConnected("A")
        assertEquals(listOf("requestMtu A 517"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun stopCannotBeRestartedAndSuppressesAllLateHandshakeCallbacks() {
        started()
        handshakeToCtrl("A", 70u)
        transport.stop()
        radio.take()
        transport.start()
        listener.onCtrlWritten("A", 0)
        listener.onSubscribed("A", true)
        listener.onServicePublished(true)
        listener.onPowerChanged(true)
        assertEquals(emptyList<String>(), radio.take())
        assertTrue(transport.events.isClosedForReceive)
    }

    // Part 2: peripheral role (Swift CBPeripheralManagerDelegate).

    @Test
    fun aCtrlReadAnswersOurNodeAndTodaysTag() {
        tags = LoopTags { at -> listOf(if (at == WALL_NOON) TODAY else THEIRS) }
        started()
        for (tag in listOf(TODAY, THEIRS)) {
            val value = BleCtrl.encode(us, tag)
            for (offset in listOf(0, 5, value.size, value.size + 1, -1)) {
                listener.onCtrlReadRequest("P", 8, offset)
                val valid = offset in 0..value.size
                assertEquals(listOf("respond P 8 ${if (valid) 0 else 7} ${if (valid) Fixtures.hex(value.copyOfRange(offset, value.size)) else "-"}"), radio.take())
            }
            wallMillis++
        }
    }

    @Test
    fun aLowerIdCentralOfOurLoopIsAcceptedAndLinksOnSubscribe() {
        started()
        listener.onCtrlWriteRequest("P", 1, BleCtrl.encode(NodeId(10u), TODAY), true)
        assertEquals(listOf("respond P 1 0 -"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
        listener.onCccdWrite("P", 2, true, true)
        assertEquals(listOf("respond P 2 0 -"), radio.take())
        assertEquals(listOf(linkUp("ble-p-P", 10u)), events())
    }

    @Test
    fun aSubscribeWithoutACtrlWriteRaisesNoLink() {
        started()
        listener.onCccdWrite("P", 2, true, true)
        assertEquals(listOf("respond P 2 0 -"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aForeignCentralIsRefusedWithInsufficientAuthorization() {
        started()
        listener.onCtrlWriteRequest("P", 1, BleCtrl.encode(NodeId(10u), THEIRS), true)
        assertEquals(listOf("respond P 1 8 -"), radio.take())
        listener.onCccdWrite("P", 2, true, false)
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aDuplicateFallbackIsRefusedWithUnlikelyError() {
        started()
        linkedCentral()
        events()
        listener.onCtrlWriteRequest("P", 1, BleCtrl.encode(NodeId(70u), TODAY), true)
        assertEquals(listOf("respond P 1 14 -"), radio.take())
        listener.onCccdWrite("P", 2, true, false)
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun aMalformedCtrlWriteIsAnInvalidLength() {
        started()
        listener.onCtrlWriteRequest("P", 1, ByteArray(5), true)
        assertEquals(listOf("respond P 1 13 -"), radio.take())
        listener.onCtrlWriteRequest("P", 2, ByteArray(5), false)
        assertEquals(emptyList<String>(), radio.take())
    }

    @Test
    fun ctrlWriteDecisionsAreLogged() {
        val previous = com.beprajwal.entercom.core.EntercomLog.sink
        val lines = mutableListOf<String>()
        com.beprajwal.entercom.core.EntercomLog.sink = com.beprajwal.entercom.core.LogSink { category, message ->
            if (category == "ble") lines += message
        }
        try {
            started()
            listener.onCtrlWriteRequest("P", 1, ByteArray(5), false)
            assertEquals(listOf("ctrl write P: Malformed"), lines)
        } finally {
            com.beprajwal.entercom.core.EntercomLog.sink = previous
        }
    }

    @Test
    fun aCentralWithOurTagClearsItsForeignMarks() {
        started()
        handshakeToCtrl("old", 70u, THEIRS)
        handshakeToCtrl("other", 80u, THEIRS)
        handshakeToCtrl("backoff", 10u)
        listener.onCtrlWriteRequest("new", 1, BleCtrl.encode(NodeId(70u), TODAY), false)
        listener.onCtrlWriteRequest("backoff", 2, BleCtrl.encode(NodeId(10u), TODAY), false)
        listener.onScanResult("old", -60)
        listener.onScanResult("other", -60)
        listener.onScanResult("backoff", -60)
        assertEquals(listOf("connect old"), radio.take())
    }

    @Test
    fun txWritesAreReassembledIntoFrames() {
        started()
        val frame = ByteArray(80) { it.toByte() }
        val chunks = Chunker.split(frame, 9u, 20)
        listener.onTxWrite("P", 0, chunks.first(), true)
        assertEquals(listOf("respond P 0 0 -"), radio.take())
        assertEquals(emptyList<TransportEvent>(), events())
        linkedPeripheral("P", 10u)
        events()
        for ((i, chunk) in chunks.reversed().withIndex()) listener.onTxWrite("P", i, chunk, i == 0)
        assertEquals(listOf("respond P 0 0 -"), radio.take())
        val received = events().single() as TransportEvent.Frame
        assertEquals(LinkId("ble-p-P"), received.link)
        assertTrue(frame.contentEquals(received.bytes))
    }

    @Test
    fun anUnsubscribeOrDisconnectDownsThePeripheralLink() {
        started()
        for (unsubscribe in listOf(true, false)) {
            linkedPeripheral("P", 10u, 517)
            events()
            if (unsubscribe) listener.onCccdWrite("P", 3, false, true) else listener.onCentralDisconnected("P")
            assertEquals(listOf(linkDown("ble-p-P")), events())
            radio.take()
            listener.onCccdWrite("P", 4, true, false)
            assertEquals(emptyList<TransportEvent>(), events())
            // Node and negotiated MTU both belong to the retired session.
            linkedPeripheral("P", 10u)
            events()
            val sending = CoroutineScope(Dispatchers.Unconfined).launch { transport.send(ByteArray(30), LinkId("ble-p-P")) }
            assertEquals(20, radio.chunks.getValue("P").last().size)
            repeat(3) { listener.onNotificationSent("P", 0) }
            assertTrue(sending.isCompleted)
            listener.onCentralDisconnected("P")
            events()
            radio.take()
        }
    }

    @Test
    fun aCentralDisconnectForAnAddressWeAreCentralToIsNotAPeripheralEvent() {
        started()
        linkedCentral("A")
        events()
        listener.onServicePublished(true)
        radio.take()
        listener.onCentralConnected("A")
        listener.onCentralDisconnected("A")
        assertEquals(emptyList<TransportEvent>(), events())
        assertEquals(emptyList<String>(), radio.take())
    }

    @Test
    fun publishedServiceAndCentralConnectionsRestartLowLatencyAdvertising() {
        started()
        listener.onCentralConnected("P")
        assertEquals(emptyList<String>(), radio.take()) // publication is still pending
        listener.onServicePublished(false)
        assertEquals(emptyList<String>(), radio.take())
        listener.onServicePublished(true)
        assertEquals(listOf("startAdvertising lowLatency"), radio.take())
        listener.onCentralConnected("P")
        listener.onCentralDisconnected("P")
        assertEquals(listOf("startAdvertising lowLatency", "startAdvertising lowLatency"), radio.take())
    }

    @Test
    fun powerOffDropsEveryLinkAndPowerOnRepublishes() {
        started()
        listener.onServicePublished(true)
        linkedCentral("A")
        linkedPeripheral("P", 10u, 517)
        events()
        listener.onPowerChanged(false)
        assertEquals(listOf(linkDown("ble-c-A"), linkDown("ble-p-P")), events())
        assertEquals(listOf("stopScan", "stopAdvertising", "removeService"), radio.take())
        listener.onServicePublished(true)
        listener.onCentralConnected("late")
        assertEquals(emptyList<String>(), radio.take())
        listener.onPowerChanged(true)
        assertEquals(listOf("publishService", "startScan balanced"), radio.take())
        listener.onCentralConnected("P")
        assertEquals(emptyList<String>(), radio.take())
        listener.onServicePublished(true)
        assertEquals(listOf("startAdvertising lowLatency"), radio.take())
        listener.onCccdWrite("P", 2, true, false)
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun latePeripheralCallbacksWhilePoweredOffCannotReviveALink() {
        started()
        listener.onPowerChanged(false)
        radio.take()
        listener.onCentralConnected("P")
        listener.onCentralMtu("P", 517)
        listener.onCtrlWriteRequest("P", 1, BleCtrl.encode(NodeId(10u), TODAY), true)
        listener.onCccdWrite("P", 2, true, true)
        listener.onCtrlReadRequest("P", 3, 0)
        listener.onTxWrite("P", 4, Chunker.split(byteArrayOf(1), 0u, 20).single(), true)
        assertEquals(emptyList<TransportEvent>(), events())
        assertEquals(emptyList<String>(), radio.take())
        listener.onPowerChanged(true)
        radio.take()
        listener.onCccdWrite("P", 5, true, false)
        assertEquals(emptyList<TransportEvent>(), events())
    }

    @Test
    fun peripheralChunksUseTheNegotiatedMtuCappedAt512() {
        started()
        for ((mtu, chunkSize) in listOf(null to 20, 100 to 97, 517 to 512)) {
            linkedPeripheral("P", 10u, mtu)
            events()
            val job = CoroutineScope(Dispatchers.Unconfined).launch {
                transport.send(ByteArray(600), LinkId("ble-p-P"))
            }
            assertEquals(chunkSize, radio.chunks.getValue("P").last().size)
            repeat(43) { listener.onNotificationSent("P", 0) }
            assertTrue(job.isCompleted)
            listener.onCentralDisconnected("P")
            radio.take()
            events()
        }
    }

    @Test
    fun peripheralCallbacksRunOnlyOnTheExecutor() {
        val queue = ArrayDeque<Runnable>()
        val queued = object : BleExecutor {
            override val isCurrentThread = false
            override fun execute(command: Runnable) { queue += command }
            override fun executeAfter(delayMillis: Long, task: Runnable) = Unit
            override fun cancel(task: Runnable) = Unit
        }
        val t = BleTransport(us, ours, radio = radio, executor = queued, now = { now })
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
        t.start()
        assertEquals(emptyList<String>(), radio.take())
        drain()
        radio.take()
        listener.onServicePublished(true)
        listener.onCentralConnected("P")
        listener.onCentralMtu("P", 517)
        listener.onCtrlReadRequest("P", 1, 0)
        listener.onCtrlWriteRequest("P", 2, BleCtrl.encode(NodeId(10u), TODAY), true)
        listener.onCccdWrite("P", 3, true, true)
        val frame = byteArrayOf(1, 2, 3)
        listener.onTxWrite("P", 4, Chunker.split(frame, 0u, 20).single(), true)
        listener.onNotificationSent("P", 0)
        assertEquals(emptyList<String>(), radio.take())
        assertTrue(t.events.tryReceive().isFailure)
        drain()
        assertEquals(linkUp("ble-p-P", 10u), t.events.tryReceive().getOrNull())
        assertEquals(TransportEvent.Frame(LinkId("ble-p-P"), frame), t.events.tryReceive().getOrNull())
        radio.take()
        listener.onCentralDisconnected("P")
        listener.onPowerChanged(false)
        assertEquals(emptyList<String>(), radio.take())
        assertTrue(t.events.tryReceive().isFailure)
        drain()
        assertEquals(linkDown("ble-p-P"), t.events.tryReceive().getOrNull())
    }

    private fun sending(frame: ByteArray, id: String = "ble-c-A", failure: (TransportError) -> Unit = {}) =
        CoroutineScope(Dispatchers.Unconfined).launch {
            try { transport.send(frame, LinkId(id)) } catch (e: TransportException) { failure(e.error) }
        }

    @Test fun centralSendPacesElevenChunksAndCompletesOnLastAcceptance() {
        started(); linkedCentral(mtu = 103)
        val job = sending(ByteArray(1000))
        assertEquals(1, radio.chunks.getValue("A").size)
        repeat(9) { listener.onChunkWritten("A", 0); assertFalse(job.isCompleted) }
        listener.onChunkWritten("A", 0)
        assertEquals(11, radio.chunks.getValue("A").size); assertTrue(job.isCompleted)
        val next = sending(byteArrayOf(9)); assertFalse(next.isCompleted)
        listener.onChunkWritten("A", 0); assertTrue(next.isCompleted)
        assertEquals("1/0/1", FakeBleRadio.chunkLabel(radio.chunks.getValue("A").last()))
    }

    @Test fun busyWaitsForCallbackAndRetriesSameChunkBeforeNextFrame() {
        started(); linkedCentral(mtu = 103); radio.results += BleRadio.STATUS_BUSY
        val first = sending(ByteArray(100)); val second = sending(byteArrayOf(1))
        assertEquals(1, radio.calls("writeChunk").size)
        listener.onChunkWritten("other", 0); assertEquals(1, radio.calls("writeChunk").size)
        listener.onChunkWritten("A", 0)
        assertEquals("0/0/2", FakeBleRadio.chunkLabel(radio.chunks.getValue("A").single()))
        listener.onChunkWritten("A", 0); assertTrue(first.isCompleted); assertFalse(second.isCompleted)
        listener.onChunkWritten("A", 0); assertTrue(second.isCompleted)
        assertEquals(listOf("0/0/2", "0/1/2", "1/0/1"), radio.chunks.getValue("A").map(FakeBleRadio::chunkLabel))
    }

    @Test fun cancellationCompletesImmediatelyButAcceptedFrameStaysWhole() {
        started(); linkedCentral(mtu = 103)
        val job = sending(ByteArray(470)); listener.onChunkWritten("A", 0)
        job.cancel(); assertTrue(job.isCompleted)
        val next = sending(byteArrayOf(1))
        repeat(3) { listener.onChunkWritten("A", 0) }; assertFalse(next.isCompleted)
        listener.onChunkWritten("A", 0); assertTrue(next.isCompleted)
        assertEquals(listOf("0/0/5", "0/1/5", "0/2/5", "0/3/5", "0/4/5", "1/0/1"), radio.chunks.getValue("A").map(FakeBleRadio::chunkLabel))
    }

    @Test fun repeatPeripheralSubscribePreservesOutboxAndFrameKeys() {
        started(); linkedPeripheral("P", 10u, 103); events()
        val first = sending(ByteArray(188), "ble-p-P")
        listener.onCccdWrite("P", 3, true, true)
        assertTrue(events().isEmpty()); assertFalse(first.isCompleted)
        listener.onNotificationSent("P", 0); assertTrue(first.isCompleted)
        val next = sending(byteArrayOf(1), "ble-p-P"); assertFalse(next.isCompleted)
        listener.onNotificationSent("P", 0); assertTrue(next.isCompleted)
        assertEquals(listOf("0/0/2", "0/1/2", "1/0/1"), radio.chunks.getValue("P").map(FakeBleRadio::chunkLabel))
    }

    @Test fun validationAndLinkLossFailOnlyPendingSends() {
        started(); linkedCentral(mtu = 103)
        val errors = mutableListOf<TransportError>()
        sending(ByteArray(BleTransport.CAPABILITIES.maxFrameBytes + 1)) { errors += it }
        sending(byteArrayOf(1), "missing") { errors += it }
        assertTrue(radio.calls("writeChunk").isEmpty())
        sending(ByteArray(188)) { errors += it }; sending(byteArrayOf(2)) { errors += it }
        listener.onDisconnected("A"); listener.onChunkWritten("A", 0)
        assertEquals(listOf(TransportError.FRAME_TOO_LARGE, TransportError.NO_SUCH_LINK, TransportError.LINK_LOST, TransportError.LINK_LOST), errors)
    }

    @Test fun stopFailsQueuedSendsReleasesRadioAndIgnoresLateCallbacks() {
        started(); linkedCentral(mtu = 103); events()
        listener.onScanResult("pending", -50); radio.take()
        val errors = mutableListOf<TransportError>()
        sending(ByteArray(188)) { errors += it }; sending(byteArrayOf(1)) { errors += it }
        radio.take(); transport.stop()
        assertEquals(listOf("stopScan", "stopAdvertising", "removeService", "disconnect pending", "disconnect A", "close"), radio.take())
        assertEquals(listOf(TransportError.STOPPED, TransportError.STOPPED), errors)
        assertTrue(transport.events.isClosedForReceive)
        listener.onChunkWritten("A", 0); transport.start(); sending(byteArrayOf(1)) { errors += it }
        assertEquals(TransportError.STOPPED, errors.last()); assertTrue(radio.take().isEmpty())
    }

    @Test fun invalidatedServicesDropCentralAndQueuedSendsWithoutDroppingIncomingRole() {
        started()
        linkedCentral(mtu = 103)
        linkedPeripheral("A", 10u, 103)
        events()
        val errors = mutableListOf<TransportError>()
        val first = sending(ByteArray(188)) { errors += it }
        val second = sending(byteArrayOf(1)) { errors += it }
        radio.take()

        listener.onServicesInvalidated("A")
        listener.onServicesInvalidated("A")
        assertEquals(listOf("disconnect A"), radio.take())
        assertEquals(listOf(linkDown("ble-c-A")), events())
        assertEquals(listOf(TransportError.LINK_LOST, TransportError.LINK_LOST), errors)
        assertTrue(first.isCompleted)
        assertTrue(second.isCompleted)
        listener.onChunkWritten("A", 0)
        assertTrue(radio.take().isEmpty())
        assertTrue(events().isEmpty())

        // The same address may also have an incoming connection, which remains usable.
        assertTrue(sending(byteArrayOf(2), "ble-p-A").isCompleted)
        assertEquals(1, radio.calls("notifyChunk A").size)
        assertTrue(radio.calls("disconnectCentral").isEmpty())
    }

    @Test fun invalidatedServicesDuringHandshakeFreeSlotAndIgnoreLateCompletions() {
        selector = LinkSelector(maxLinks = 1)
        started()
        handshakeToCtrl("A", 70u)
        listener.onServicesInvalidated("A")
        assertEquals(listOf("disconnect A"), radio.take())
        listener.onConnected("A")
        listener.onMtuChanged("A", 517)
        listener.onServicesDiscovered("A", true)
        listener.onCtrlRead("A", BleCtrl.encode(NodeId(70u), TODAY), 0)
        listener.onCtrlWritten("A", 0)
        listener.onSubscribed("A", true)
        assertTrue(radio.take().isEmpty())
        assertTrue(events().isEmpty())
        listener.onScanResult("B", -60)
        assertEquals(listOf("connect B"), radio.take())
    }

    @Test fun invalidatedServicesReconnectThroughFreshCtrlHandshake() {
        started()
        linkedCentral()
        events()
        listener.onServicesInvalidated("A")
        assertEquals(listOf("disconnect A"), radio.take())
        assertEquals(listOf(linkDown("ble-c-A")), events())
        assertEquals(handshakeCalls("A") + "writeCtrl A ${Fixtures.hex(BleCtrl.encode(us, TODAY))}",
            handshakeToCtrl("A", 80u))
        assertTrue(events().isEmpty())
        listener.onCtrlWritten("A", 0)
        assertEquals(listOf("subscribe A"), radio.take())
        listener.onSubscribed("A", true)
        assertEquals(listOf(linkUp("ble-c-A", 80u)), events())
    }

    @Test fun invalidatedServicesIgnoreUnknownIncomingOnlyAndStoppedConnections() {
        started()
        linkedPeripheral("P", 10u, 103)
        events()
        listener.onServicesInvalidated("unknown")
        listener.onServicesInvalidated("P")
        assertTrue(radio.take().isEmpty())
        assertTrue(events().isEmpty())
        assertTrue(sending(byteArrayOf(1), "ble-p-P").isCompleted)
        linkedCentral()
        events()
        transport.stop()
        radio.take()
        listener.onServicesInvalidated("A")
        assertTrue(radio.take().isEmpty())
        assertTrue(events().isEmpty())
        assertTrue(transport.events.isClosedForReceive)
    }

    @Test fun powerCyclesKeepRadioAliveAndFinalStopClosesItOnce() {
        started()
        radio.take()
        repeat(2) {
            listener.onPowerChanged(false)
            assertEquals(listOf("stopScan", "stopAdvertising", "removeService"), radio.take())
            listener.onPowerChanged(true)
            assertEquals(listOf("publishService", "startScan balanced"), radio.take())
        }
        transport.stop()
        assertEquals(listOf("stopScan", "stopAdvertising", "removeService", "close"), radio.take())
        assertTrue(executor.delayed.isEmpty())
        transport.stop()
        transport.start()
        listener.onPowerChanged(true)
        assertTrue(radio.take().isEmpty())
    }

    @Test fun oversizedSendIsRejectedBeforeStoppedState() {
        started(); transport.stop()
        val errors = mutableListOf<TransportError>()
        val job = sending(ByteArray(BleTransport.CAPABILITIES.maxFrameBytes + 1)) { errors += it }
        assertTrue(job.isCompleted)
        assertEquals(listOf(TransportError.FRAME_TOO_LARGE), errors)
    }

    @Test fun stopOffExecutorReturnsBeforeExecutorDrains() {
        val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val queued = object : BleExecutor {
            override val isCurrentThread = false
            override fun execute(command: Runnable) { queue.add(command) }
            override fun executeAfter(delayMillis: Long, task: Runnable) = Unit
            override fun cancel(task: Runnable) = Unit
        }
        val t = BleTransport(us, ours, radio = radio, executor = queued, now = { now })
        t.start(); queue.remove().run(); radio.take()
        val returned = java.util.concurrent.CountDownLatch(1)
        val worker = Thread { t.stop(); returned.countDown() }.also { it.start() }
        try {
            assertTrue("stop must only post", returned.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(radio.take().isEmpty())
        } finally {
            while (queue.isNotEmpty()) queue.remove().run()
            worker.join(1000)
        }
        assertTrue(t.events.isClosedForReceive)
        assertEquals(listOf("stopScan", "stopAdvertising", "removeService", "close"), radio.take())
    }

    @Test fun sendOwnsInputAndImmediateCallbacksDoNotReenterPump() {
        started(); linkedCentral(mtu = 103)
        val frame = ByteArray(188) { it.toByte() }; val original = frame.copyOf()
        val first = sending(frame); frame.fill(0); listener.onChunkWritten("A", 0)
        val rebuilt = Reassembler(); var received: ByteArray? = null
        radio.chunks.getValue("A").forEach { rebuilt.ingest(it, now)?.let { bytes -> received = bytes } }
        assertTrue(original.contentEquals(received)); assertTrue(first.isCompleted)
        listener.onChunkWritten("A", 0)
        radio.onChunk = { address -> listener.onChunkWritten(address, 0) }
        val immediate = sending(ByteArray(1000)); assertTrue(immediate.isCompleted)
        listener.onChunkWritten("A", 0); listener.onChunkWritten("A", 0)
        assertEquals(13, radio.chunks.getValue("A").size)
    }

    @Test fun fatalAcceptanceOrCompletionDropsQueueAndDisconnects() {
        started(); linkedCentral(mtu = 103); events()
        val errors = mutableListOf<TransportError>()
        sending(ByteArray(188)) { errors += it }; sending(byteArrayOf(1)) { errors += it }
        listener.onChunkWritten("A", BleRadio.STATUS_FAILED)
        assertEquals(listOf(TransportError.LINK_LOST, TransportError.LINK_LOST), errors)
        assertEquals(listOf(linkDown("ble-c-A")), events()); assertTrue(radio.take().contains("disconnect A"))
        linkedCentral(); radio.results += BleRadio.STATUS_FAILED
        sending(byteArrayOf(1)) { errors += it }
        assertEquals(3, errors.size); assertTrue(radio.take().contains("disconnect A"))
    }

    @Test fun stuckHandshakeTimesOutButPlainPendingStays() {
        started(); listener.onScanResult("A", -60); listener.onConnected("A")
        listener.onScanResult("pending", -60); radio.take()
        now += 10.1; transport.tick()
        assertTrue(radio.take().contains("disconnect A"))
        listener.onConnected("pending"); assertEquals(listOf("requestMtu pending 517"), radio.take())
    }
    @Test fun lonelyDeferredPeerReconnectsWhenSolePath() {
        started(); handshakeToCtrl("A", 10u); transport.setSolePathCheck { true }
        now += 30; transport.tick(); assertTrue(radio.take().contains("connect A"))
        listener.onConnected("A"); listener.onMtuChanged("A", 517); listener.onServicesDiscovered("A", true)
        listener.onCtrlRead("A", BleCtrl.encode(NodeId(10u), TODAY), 0)
        assertTrue(radio.take().any { it.startsWith("writeCtrl A") })
    }
    @Test fun reachableDeferredPeerDoesNotReconnect() {
        started(); handshakeToCtrl("A", 10u); transport.setSolePathCheck { false }
        now += 30; transport.tick(); assertFalse(radio.take().contains("connect A"))
    }
    @Test fun rssiSerializesWithChunksAndCallbackPumpsSend() {
        started(); linkedCentral(); linkedPeripheral("P", 10u)
        transport.tick(); assertEquals(listOf("readRssi A"), radio.take())
        val job = sending(ByteArray(600)); assertFalse(job.isCompleted); assertTrue(radio.take().isEmpty())
        listener.onRssi("A", -55, true); assertEquals(1, radio.calls("writeChunk").size)
        transport.tick(); assertTrue(radio.calls("readRssi").isEmpty())
    }
    @Test fun missingChunkCallbackReleasesFrozenOutbox() {
        started(); linkedCentral(mtu = 103); events()
        val errors = mutableListOf<TransportError>(); sending(ByteArray(188)) { errors += it }; radio.take()
        now += 5.1; transport.tick()
        assertEquals(listOf(TransportError.LINK_LOST), errors)
        assertTrue(radio.take().contains("disconnect A")); assertEquals(listOf(linkDown("ble-c-A")), events())
    }
    @Test fun missingCtrlAndRssiCallbacksExpireAfterFiveSeconds() {
        started(); listener.onScanResult("A", -60); listener.onConnected("A")
        listener.onMtuChanged("A", 517); listener.onServicesDiscovered("A", true); radio.take()
        now += 5.1; transport.tick(); assertTrue(radio.take().contains("disconnect A"))
        linkedCentral("B", 80u); transport.tick(); radio.take()
        now += 5.1; transport.tick(); assertTrue(radio.take().contains("disconnect B"))
    }
    @Test fun settlesRadioOnceAndFlapsDoNotRestartScan() {
        started(); listener.onServicePublished(true); radio.take()
        now += 30; transport.tick()
        assertEquals(listOf("stopScan", "startScan lowPower", "stopAdvertising", "startAdvertising balanced"), radio.take())
        listener.onScanResult("A", -60); listener.onDisconnected("A"); radio.take()
        now += 10; transport.tick(); assertTrue(radio.calls("startScan").isEmpty())
    }
    @Test fun failedLowPowerRestartRecoversOnNextTickWithoutRestartingHealthyScan() {
        started()
        listener.onServicePublished(true)
        radio.take()
        now += 30
        transport.tick()
        assertEquals(listOf("stopScan", "startScan lowPower", "stopAdvertising", "startAdvertising balanced"), radio.take())
        listener.onScanFailed(radio.scanAttemptId)
        assertTrue(radio.take().isEmpty()) // failure does not retry recursively
        transport.tick()
        assertEquals(listOf("startScan lowPower"), radio.take())
        now += 5
        transport.tick()
        assertTrue(radio.take().isEmpty())
        listener.onScanResult("recovered", -60)
        assertEquals(listOf("connect recovered"), radio.take())
    }

    @Test fun synchronousScanInitiationFailuresStayWithinRollingStartLimitAndRecover() {
        // Unavailable scanner and thrown platform initiation both report this same failure seam.
        radio.onStartScan = { listener.onScanFailed(radio.scanAttemptId) }
        transport.start()
        assertEquals(listOf("attach", "publishService", "startScan balanced"), radio.take())
        repeat(10) { transport.tick() }
        assertEquals(List(3) { "startScan balanced" }, radio.take()) // initial start + three retries
        now += 29.9
        transport.tick()
        assertTrue(radio.take().isEmpty())
        radio.onStartScan = null
        now += 0.1
        transport.tick()
        assertEquals(listOf("startScan lowPower", "stopAdvertising"), radio.take())
        transport.tick()
        assertTrue(radio.take().isEmpty())
        listener.onScanResult("recovered", -60)
        assertEquals(listOf("connect recovered"), radio.take())
    }

    @Test fun replacedScanFailuresCannotClearCurrentAttempt() {
        started()
        val initial = radio.scanAttemptId
        now += 30
        transport.tick()
        radio.take()
        val lowPower = radio.scanAttemptId
        assertTrue(lowPower != initial)
        listener.onScanFailed(initial)
        transport.tick()
        assertTrue(radio.take().isEmpty())
        listener.onScanFailed(lowPower)
        transport.tick()
        assertEquals(listOf("startScan lowPower"), radio.take())
        listener.onScanFailed(lowPower)
        transport.tick()
        assertTrue(radio.take().isEmpty())
    }

    @Test fun scanFailuresWhilePoweredOffOrStoppedCannotRestartRadio() {
        started()
        val initial = radio.scanAttemptId
        listener.onPowerChanged(false)
        radio.take()
        listener.onScanFailed(initial)
        transport.tick()
        assertTrue(radio.take().isEmpty())
        listener.onPowerChanged(true)
        assertEquals(listOf("publishService", "startScan balanced"), radio.take())
        listener.onScanFailed(initial)
        transport.tick()
        assertTrue(radio.take().isEmpty())
        val current = radio.scanAttemptId
        transport.stop()
        radio.take()
        listener.onScanFailed(current)
        transport.tick()
        assertTrue(radio.take().isEmpty())
        assertTrue(executor.delayed.isEmpty())
    }

    @Test fun delayedEvaluationRepeatsAndStopCancelsIt() {
        started(); assertEquals(5000L, executor.delayed.single().first)
        val task = executor.delayed.removeAt(0).second; now += 5; task.run()
        assertEquals(1, executor.delayed.size); transport.stop(); assertTrue(executor.delayed.isEmpty())
        task.run(); assertTrue(executor.delayed.isEmpty())
    }
    @Test fun scanSamplesThrottleAndIgnoreUnavailable() {
        started(); listener.onScanResult("A", -80); listener.onScanResult("A", -20)
        assertEquals(-80.0, selector.rssi("A")!!, 0.001)
        now += 1; listener.onScanResult("A", -40); assertEquals(-60.0, selector.rssi("A")!!, 0.001)
        now += 1; listener.onScanResult("A", 127); assertEquals(-60.0, selector.rssi("A")!!, 0.001)
    }

    @Test fun unseenDiscoveryIsForgottenAfterThreeIntervals() {
        started(); linkedCentral("A", 70u); linkedCentral("B", 80u); linkedCentral("C", 90u)
        listener.onScanResult("D", -35); radio.take(); now += 30.1; transport.tick()
        assertEquals(null, selector.rssi("D")); assertFalse(radio.take().contains("connect D"))
    }
    @Test fun strongerCandidateSwapsOldWeakestAfterTwoWinsTenSecondsApart() {
        started(); linkedCentral("A", 70u); linkedCentral("B", 80u); linkedCentral("C", 90u)
        now += 45; listener.onScanResult("D", -30); radio.take(); transport.tick()
        assertFalse(radio.take().contains("connect D"))
        for (a in listOf("A", "B", "C")) listener.onRssi(a, -60, true)
        now += 10; listener.onScanResult("D", -30); transport.tick()
        val calls = radio.take()
        assertTrue(calls.contains("disconnect A")); assertTrue(calls.contains("connect D"))
    }
    @Test fun solePathIsRecheckedImmediatelyBeforeSwap() {
        started(); linkedCentral("A", 70u); linkedCentral("B", 80u); linkedCentral("C", 90u)
        now += 45; listener.onScanResult("D", -30); transport.tick(); radio.take()
        for (a in listOf("A", "B", "C")) listener.onRssi(a, -60, true)
        var checks = 0
        transport.setSolePathCheck { node -> if (node == NodeId(70u)) ++checks > 1 else false }
        now += 10; listener.onScanResult("D", -30); transport.tick()
        val calls = radio.take(); assertFalse(calls.contains("disconnect A")); assertFalse(calls.contains("connect D"))
        assertEquals(2, checks)
    }
    @Test fun peripheralLinkToKnownNodeExcludesItsOtherDiscovery() {
        started(); handshakeToCtrl("A", 10u); linkedPeripheral("P", 10u)
        transport.setSolePathCheck { true }; now += 30; transport.tick()
        assertFalse(radio.take().contains("connect A"))
    }
    @Test fun midnightTagChangeClearsForeignBan() {
        tags = LoopTags { at -> listOf(if (at == WALL_NOON) TODAY else THEIRS) }
        started(); handshakeToCtrl("A", 70u, THEIRS)
        listener.onScanResult("A", -60); assertTrue(radio.take().isEmpty())
        wallMillis++; transport.tick(); radio.take(); listener.onScanResult("A", -60)
        assertEquals(listOf("connect A"), radio.take())
    }
    @Test fun scanThrottleSurvivesRepeatedPowerCyclesAndEventuallyResumes() {
        started()
        repeat(6) { listener.onPowerChanged(false); listener.onPowerChanged(true) }
        assertTrue(radio.calls("startScan").size <= 4)
        radio.take(); now += 31; transport.tick()
        assertEquals(1, radio.calls("startScan").size)
    }
    @Test fun centralRssiReadRefreshesDiscoveryAndUnavailableCallbackReleasesSlot() {
        started(); linkedCentral(); transport.tick(); radio.take()
        listener.onRssi("A", 127, true); assertEquals(-60.0, selector.rssi("A")!!, 0.001)
        transport.tick(); assertEquals(listOf("readRssi A"), radio.take())
        listener.onRssi("A", -40, true); assertEquals(-50.0, selector.rssi("A")!!, 0.001)
        val job = sending(byteArrayOf(1)); assertTrue(job.isCompleted)
    }
    @Test fun aBusyPeripheralWithoutAcceptedCallbackIsEventuallyRetired() {
        started(); linkedPeripheral("P", 10u); events(); radio.results += BleRadio.STATUS_BUSY
        val errors = mutableListOf<TransportError>(); sending(ByteArray(40), "ble-p-P") { errors += it }
        now += 5.1; transport.tick()
        assertEquals(listOf(TransportError.LINK_LOST), errors); assertEquals(listOf(linkDown("ble-p-P")), events())
        assertTrue(radio.take().contains("disconnectCentral P"))
        listener.onNotificationSent("P", 0)
        listener.onCccdWrite("P", 3, true, false)
        listener.onCentralDisconnected("P")
        assertTrue(events().isEmpty())
        assertTrue(radio.take().isEmpty())
        linkedPeripheral("P", 10u)
        assertEquals(listOf(linkUp("ble-p-P", 10u)), events())
    }
    @Test fun linkedCentralReadsRssiOnEveryIdleTick() {
        started(); linkedCentral(); linkedPeripheral("P", 10u)
        repeat(3) { transport.tick(); assertEquals(listOf("readRssi A"), radio.take()); listener.onRssi("A", -60, true) }
    }

    @Test fun timerCannotRearmWhenStoppedDuringEvaluation() {
        started(); linkedCentral(); transport.setSolePathCheck { transport.stop(); false }
        val task = executor.delayed.removeAt(0).second; task.run()
        assertTrue(executor.delayed.isEmpty())
    }
    @Test fun everyCtrlOperationHasItsOwnFiveSecondDeadline() {
        for (stage in listOf("read", "write", "subscribe")) {
            val address = stage
            if (stage == "read") started()
            listener.onScanResult(address, -60); listener.onConnected(address)
            listener.onMtuChanged(address, 517); listener.onServicesDiscovered(address, true)
            if (stage != "read") listener.onCtrlRead(address, BleCtrl.encode(NodeId(70u), TODAY), 0)
            if (stage == "subscribe") listener.onCtrlWritten(address, 0)
            radio.take(); now += 5.1; transport.tick()
            assertTrue("missing callback in $stage", radio.take().contains("disconnect $address"))
            // Avoid reconnecting this still-advertising test peer on the next iteration.
            listener.onConnectFailed(address)
        }
    }

    // Helpers shared with the later parts

    /** A peripheral-role link: central [address] writes CTRL as node [peer], then subscribes. */
    private fun linkedPeripheral(address: String, peer: ULong, mtu: Int? = null) {
        listener.onCentralConnected(address)
        if (mtu != null) listener.onCentralMtu(address, mtu)
        listener.onCtrlWriteRequest(address, 1, BleCtrl.encode(NodeId(peer), TODAY), true)
        listener.onCccdWrite(address, 2, enabled = true, responseNeeded = true)
        radio.take()
    }

    companion object {
        const val TODAY = 0xAAAA0001u
        const val THEIRS = 0xBBBB0001u
        val ours = LoopTags { listOf(TODAY, 0xAAAA0000u, 0xAAAA0002u) }

        /** 2026-10-20T12:00:00Z. */
        const val WALL_NOON = 1_792_497_600_000L
    }
}
