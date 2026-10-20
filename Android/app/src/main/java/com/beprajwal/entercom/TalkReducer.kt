package com.beprajwal.entercom

import com.beprajwal.entercom.core.BroadcastResult
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.MessengerEvent
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.PayloadException
import com.beprajwal.entercom.core.TextPreset
import com.beprajwal.entercom.core.VoiceClip
import com.beprajwal.entercom.ui.LcdLine
import com.beprajwal.entercom.ui.MemberSignal
import java.util.Locale

/** Snapshot owned by the service; reducer operations never mutate earlier snapshots. */
data class TalkState(
    val lines: List<LcdLine> = emptyList(),
    val members: List<MemberSignal> = emptyList(),
    val sent: Map<ULong, Int> = emptyMap(),
    val senderNames: Map<NodeId, String> = emptyMap(),
    val pendingDeliveries: Map<ULong, MessengerEvent.Delivery> = emptyMap(),
)

/** Pure traffic/roster transitions. No playback, Android calls, or timers. */
class TalkReducer(
    private val formatClock: (Long) -> String,
    /** Must share the roster's monotonic clock domain, never wall-clock milliseconds. */
    private val monotonicSeconds: () -> Double = { System.nanoTime() / 1e9 },
) {
    fun reduce(
        state: TalkState,
        event: MessengerEvent,
        nowMillis: Long,
        @Suppress("UNUSED_PARAMETER") ourNode: NodeId,
    ): TalkState = when (event) {
        is MessengerEvent.PeersChanged -> state
        is MessengerEvent.RosterChanged -> {
            val now = monotonicSeconds()
            state.copy(
                members = event.entries.map { MemberSignal(it.name ?: shortId(it.nodeId), it.segments(now), it.hops) },
                senderNames = event.entries.mapNotNull { entry -> entry.name?.let { entry.nodeId to it } }.toMap(),
            )
        }
        is MessengerEvent.Received -> {
            val envelope = event.envelope
            // `from` names the relaying neighbour; only the roster can name the originator.
            val who = state.senderNames[envelope.senderId]?.uppercase(Locale.ROOT) ?: shortId(envelope.senderId)
            val content = try {
                when (envelope.type) {
                    MessageType.PRESET -> {
                        val preset = TextPreset.decode(envelope.payload)
                        LcdLine("$who · ${preset.label}" + if (envelope.isReplayed) " · CAUGHT UP" else "", preset.urgent)
                    }
                    MessageType.VOICE_CLIP -> {
                        val clip = VoiceClip.decode(envelope.payload)
                        LcdLine("$who · ${String.format(Locale.ROOT, "%.1f", clip.durationSeconds)} S CLIP")
                    }
                    else -> null
                }
            } catch (_: PayloadException) {
                null
            }
            if (content == null) state else append(state, content.copy(text = "${formatClock(nowMillis)} ${content.text}"))
        }
        is MessengerEvent.Delivery -> {
            val index = state.sent[event.msgId]
            if (index != null && index in state.lines.indices) {
                val lines = state.lines.toMutableList()
                val previous = lines[index]
                val prefix=previous.text.substringBeforeLast(" · ")
                lines[index] = previous.copy(text = prefix + deliveryTail(event.acked, event.expected),
                    spokenText=prefix.replace(" · ",", ")+", "+deliverySpoken(event.acked,event.expected))
                state.copy(lines = lines.toList())
            } else {
                // Insertion order bounds unmatched progress, including ACKs for scrolled-off messages.
                val pending = state.pendingDeliveries - event.msgId + (event.msgId to event)
                state.copy(pendingDeliveries = pending.entries.toList().takeLast(PENDING_CAPACITY).associate { it.toPair() })
            }
        }
    }

    /** Transport acceptance is not an ACK; only Delivery supplies end-to-end progress. */
    fun sent(state: TalkState, result: BroadcastResult, label: String, urgent: Boolean, nowMillis: Long): TalkState {
        val progress = state.pendingDeliveries[result.msgId]
        val line = LcdLine(
            "${formatClock(nowMillis)} YOU · $label" + deliveryTail(progress?.acked ?: 0, progress?.expected ?: result.attempted),
            urgent,
            "${formatClock(nowMillis)} YOU, $label, "+deliverySpoken(progress?.acked?:0,progress?.expected?:result.attempted),
        )
        return append(
            state.copy(
                sent = state.sent + (result.msgId to state.lines.size),
                pendingDeliveries = state.pendingDeliveries - result.msgId,
            ),
            line,
        )
    }

    fun diagnostic(state:TalkState,reason:String,nowMillis:Long):TalkState =
        append(state,LcdLine("${formatClock(nowMillis)} $reason"))

    private fun append(state: TalkState, line: LcdLine): TalkState {
        val lines = state.lines + line
        val removed = (lines.size - LINE_CAPACITY).coerceAtLeast(0)
        return state.copy(
            lines = lines.takeLast(LINE_CAPACITY),
            sent = state.sent.mapNotNull { (id, index) ->
                (index - removed).takeIf { it in 0 until minOf(lines.size, LINE_CAPACITY) }?.let { id to it }
            }.toMap(),
        )
    }

    private fun deliverySpoken(acked:Int,expected:Int):String =
        if(expected==0)"NO MEMBERS" else "$acked of $expected members acknowledged"
    private fun shortId(node: NodeId): String = node.toString().take(4)
    private fun deliveryTail(acked: Int, expected: Int): String =
        if (expected == 0) " · NO MEMBERS" else " · ✓$acked/$expected"

    private companion object {
        const val LINE_CAPACITY = 40
        const val PENDING_CAPACITY = 64
    }
}
