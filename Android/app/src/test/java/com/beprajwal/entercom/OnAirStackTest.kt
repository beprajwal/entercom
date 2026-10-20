package com.beprajwal.entercom

import com.beprajwal.entercom.ble.*
import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.loop.*
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnAirStackTest {
    @Test fun sealedBleSessionQuarantinesThenVerifiesAndBroadcastsRealChunks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val radio = FakeBleRadio()
        val stack = OnAirStack(NodeId(20u), "REALME", goldenLoop(), radio, InlineBleExecutor(),
            { testScheduler.currentTime / 1000.0 }, this, dispatcher, dispatcher, { NOW })
        val events = mutableListOf<MessengerEvent>()
        val collector = launch(dispatcher) { for (event in stack.messenger.events) events += event }
        try {
            stack.start()
            stack.start()
            runCurrent()
            assertTrue(stack.runJob!!.isActive)
            peripheral(radio, stack.tags.advertised(NOW)!!)
            runCurrent()
            flushNotifications(radio)
            runCurrent()
            val hello = decoded(radio, stack.cipher).single { it.type == MessageType.HELLO }
            assertEquals(NodeId(10u), Hello.decodeBound(hello.payload).recipient)
            assertEquals("REALME", Hello.decodeBound(hello.payload).name)
            assertTrue(stack.messenger.currentPeers().isEmpty())
            assertFalse(stack.messenger.isVerified(NodeId(10u)))
            assertTrue(events.filterIsInstance<MessengerEvent.PeersChanged>().all { it.peers.isEmpty() })

            injectHello(radio, stack.cipher, NodeId(20u))
            runCurrent()
            assertEquals(NodeId(10u), stack.messenger.currentPeers().single().nodeId)
            assertTrue(stack.messenger.isVerified(NodeId(10u)))
            assertEquals("ANA", events.filterIsInstance<MessengerEvent.PeersChanged>().last().peers.single().name)
            val send = async { stack.messenger.broadcast(MessageType.PRESET, TextPreset("HAZARD", true).payload) }
            runCurrent()
            flushNotifications(radio)
            runCurrent()
            assertEquals(1, send.await().delivered)
            val preset = decoded(radio, stack.cipher).single { it.type == MessageType.PRESET }
            assertEquals(TextPreset("HAZARD", true), TextPreset.decode(preset.payload))
            assertTrue(radio.calls.any { it.startsWith("notifyChunk A ") })
            stack.stop()
            stack.stop()
            runCurrent()
            assertTrue(stack.runJob!!.isCompleted)
            assertTrue(collector.isCompleted)
            assertEquals(1, radio.calls.count { it == "close" })
        } finally {
            stack.stop()
            runCurrent()
            collector.cancel()
        }
    }
}

internal const val NOW = 1_792_396_800_123L
internal fun goldenLoop(): Loop {
    val json = JsonParser.parseString(File(System.getProperty("entercom.fixtures"), "invite.json").readText())
    val golden = json.asJsonObject.getAsJsonArray("cases").single { it.asJsonObject.get("id").asString == "v1-golden" }.asJsonObject
    return LoopInvite.decode(Hex.decode(golden.get("bytes").asString)!!)
}
internal fun peripheral(radio: FakeBleRadio, tag: UInt) {
    radio.listener.onServicePublished(true)
    radio.listener.onCentralConnected("A")
    radio.listener.onCtrlWriteRequest("A", 1, BleCtrl.encode(NodeId(10u), tag), true)
    radio.listener.onCccdWrite("A", 2, true, true)
}
internal fun injectHello(radio: FakeBleRadio, cipher: LoopCipher, recipient: NodeId) {
    inject(radio, cipher, MessageType.HELLO, Hello.payload("ANA", recipient), 123u)
}
internal fun inject(radio: FakeBleRadio, cipher: LoopCipher, type: MessageType, payload: ByteArray, id: ULong) {
    val plain = RawEnvelope(Envelope(type, msgId = id, senderId = NodeId(10u),
        timestampMillis = NOW.toULong(), payload = payload))
    val sealed = plain.copy(payload = cipher.seal(plain.payload, plain.header(plain.payload.size + cipher.overhead))).encoded()
    Chunker.split(sealed, 90u, 20).forEach { radio.listener.onTxWrite("A", 3, it, false) }
}
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.flushNotifications(radio: FakeBleRadio) {
    // Each accepted notification gets exactly one callback, including chunks queued by that callback.
    repeat(1000) {
        runCurrent()
        if (radio.acknowledgedChunks == radio.chunks["A"].orEmpty().size) return
        radio.acknowledgedChunks++
        radio.listener.onNotificationSent("A", BleRadio.STATUS_OK)
    }
    error("radio did not quiesce")
}
internal fun decoded(radio: FakeBleRadio, cipher: LoopCipher): List<Envelope> {
    val assembler = Reassembler()
    return radio.chunks["A"].orEmpty().mapNotNull { assembler.ingest(it, 0.0) }.map {
        val raw = Envelope.decodeHeader(it)
        Envelope.from(raw.copy(payload = cipher.open(raw.payload, raw.header(raw.payload.size), NOW)))!!
    }
}
