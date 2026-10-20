package com.beprajwal.entercom

import com.beprajwal.entercom.core.*
import com.beprajwal.entercom.ui.LcdLine
import com.beprajwal.entercom.ui.MemberSignal
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class TalkReducerTest {
    private val us = NodeId(1uL)
    private val sender = NodeId(0xabcd000000000002uL)
    private val relay = Peer(LinkId("relay"), NodeId(3uL), "Impersonator")
    private val wall = 1_792_500_000_000L
    private val reducer = TalkReducer(formatClock = { "12:03" }, monotonicSeconds = { 100.0 })
    private fun reduce(state: TalkState, event: MessengerEvent) = reducer.reduce(state, event, wall, us)
    private fun received(type: MessageType = MessageType.PRESET, payload: ByteArray = TextPreset("WAIT", false).payload, flags: UByte = 0u) =
        MessengerEvent.Received(Envelope(type = type, msgId = 9uL, senderId = sender,
            timestampMillis = wall.toULong(), payload = payload, flags = flags), relay)
    private fun sent(state: TalkState = TalkState(), id: ULong = 10uL, attempted: Int = 2, delivered: Int = 2, label: String = "WAIT", urgent: Boolean = false) =
        reducer.sent(state, BroadcastResult(id, attempted, delivered), label, urgent, wall)

    @Test fun defaultsAreEmpty() {
        val state = TalkState()
        assertTrue(state.lines.isEmpty())
        assertTrue(state.members.isEmpty())
        assertTrue(state.sent.isEmpty())
    }

    @Test fun rosterUsesMonotonicTimeAndRetainsSenderIdentityAcrossCopies() {
        val original = TalkState()
        val roster = reduce(original, MessengerEvent.RosterChanged(listOf(
            RosterEntry(sender, "Alice", 3, 99.0), RosterEntry(NodeId(0xbeef000000000004uL), null, 1, 50.0))))
        assertEquals(listOf(MemberSignal("Alice", 4, 3), MemberSignal("beef", 2, 1)), roster.members)
        assertEquals("12:03 ALICE · WAIT", reduce(roster.copy(), received()).lines.single().text)
        assertTrue(original.members.isEmpty())
        assertTrue(roster.lines.isEmpty())
        val cleared = reduce(roster, MessengerEvent.RosterChanged(emptyList()))
        assertEquals("12:03 abcd · WAIT", reduce(cleared, received()).lines.single().text)
    }

    @Test fun relayCannotImpersonateOriginator() {
        assertEquals("12:03 abcd · WAIT", reduce(TalkState(), received()).lines.single().text)
    }

    @Test fun receivedUrgentReplayAddsCaughtUp() {
        val line = reduce(TalkState(), received(payload = TextPreset("HELP", true).payload, flags = Envelope.REPLAYED_FLAG)).lines.single()
        assertEquals(LcdLine("12:03 abcd · HELP · CAUGHT UP", true), line)
    }

    @Test fun voiceMetadataUsesStableDecimalUnderOtherLocales() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val payload = VoiceClip(packets = List(65) { byteArrayOf(1) }).encoded()
            assertEquals(LcdLine("12:03 abcd · 1.3 S CLIP"), reduce(TalkState(), received(MessageType.VOICE_CLIP, payload)).lines.single())
        } finally { Locale.setDefault(previous) }
    }

    @Test fun malformedAndNonTrafficEventsAreIgnored() {
        val state = sent()
        for (type in MessageType.entries) {
            assertEquals(state, reduce(state, received(type, byteArrayOf())))
        }
        assertEquals(state, reduce(state, MessengerEvent.PeersChanged(listOf(relay))))
    }

    @Test fun transportAcceptanceDoesNotCountAsAckAndDeliveryRewritesTail() {
        val original = sent(label = "A · B", urgent = true)
        assertEquals(LcdLine("12:03 YOU · A · B · ✓0/2", true,"12:03 YOU, A · B, 0 of 2 members acknowledged"), original.lines.single())
        val updated = reduce(original, MessengerEvent.Delivery(10uL, 1, 3))
        assertEquals(LcdLine("12:03 YOU · A · B · ✓1/3", true,"12:03 YOU, A, B, 1 of 3 members acknowledged"), updated.lines.single())
        assertEquals("12:03 YOU · A · B · ✓0/2", original.lines.single().text)
        assertEquals("12:03 YOU · A · B · NO MEMBERS", reduce(updated, MessengerEvent.Delivery(10uL, 0, 0)).lines.single().text)
        assertEquals("12:03 YOU · WAIT · NO MEMBERS", sent(attempted = 0, delivered = 0).lines.single().text)
        assertEquals("12:03 YOU · WAIT · ✓0/2", sent(delivered = 0).lines.single().text)
    }

    @Test fun finalAckBeforeSendReturnsIsConsumedAcrossStateCopies() {
        val early = reduce(TalkState(), MessengerEvent.Delivery(10uL, 0, 2))
        val final = reduce(early, MessengerEvent.Delivery(10uL, 2, 2))
        val state = sent(final.copy())
        assertEquals("12:03 YOU · WAIT · ✓2/2", state.lines.single().text)
        assertFalse(state.pendingDeliveries.containsKey(10uL))
        assertTrue(final.pendingDeliveries.containsKey(10uL))
    }

    @Test fun pendingDeliveryCacheIsBoundedAndKeepsNewestProgress() {
        var state = TalkState()
        repeat(1000) { state = reduce(state, MessengerEvent.Delivery(it.toULong(), 1, 1)) }
        assertTrue(state.pendingDeliveries.size <= 64)
        assertEquals("12:03 YOU · WAIT · ✓1/1", sent(state, id = 999uL).lines.single().text)
    }

    @Test fun trimmingBothReceivedAndSentLinesReindexesAndPrunes() {
        var state = sent(id = 1uL)
        repeat(39) { state = reduce(state, received()) }
        state = sent(state, id = 2uL)
        assertEquals(40, state.lines.size)
        assertFalse(state.sent.containsKey(1uL))
        assertEquals(39, state.sent[2uL])
        state = reduce(state, received())
        assertEquals(38, state.sent[2uL])
        val before = state.lines
        state = reduce(state, MessengerEvent.Delivery(1uL, 9, 9))
        assertEquals(before, state.lines)
        state = reduce(state, MessengerEvent.Delivery(2uL, 1, 2))
        assertEquals("12:03 YOU · WAIT · ✓1/2", state.lines[38].text)
        assertEquals("12:03 abcd · WAIT", state.lines[39].text)
    }

    @Test fun suppliedWallClockReachesFormatter() {
        val custom = TalkReducer(formatClock = { assertEquals(wall, it); "06:42" }, monotonicSeconds = { 100.0 })
        assertEquals("06:42 abcd · WAIT", custom.reduce(TalkState(), received(), wall, us).lines.single().text)
        assertEquals("06:42 YOU · WAIT · ✓0/1", custom.sent(TalkState(), BroadcastResult(10uL, 1, 1), "WAIT", false, wall).lines.single().text)
    }
    @Test fun voiceFailureAppearsAsDiagnosticWithoutSentDeliveryProgress() {
        val reducer=TalkReducer({"12:00"})
        val state=reducer.diagnostic(TalkState(),"VOICE DECODE FAILED",0)
        assertEquals("12:00 VOICE DECODE FAILED",state.lines.single().text)
        assertTrue(state.sent.isEmpty())
    }

}
