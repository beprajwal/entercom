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
