package com.beprajwal.entercom.locked

import com.beprajwal.entercom.core.Text
import java.util.Locale

/** Swift locked-card reducer. Main owner supplies events; no timers, microphone or system queries. */
class LockedTalkState {
    companion object {
        const val TALK_CAP_MILLIS = 10_000L
        const val PENDING_DELIVERIES = 16
        const val NAMES_LIMIT = 4
        const val NAME_LENGTH = 10
        const val NEEDS_UNLOCK_TEXT = "UNLOCK TO TALK · OPEN ENTERCOM"
        fun cardKeys(all: List<LockedKey>): List<LockedKey> {
            val urgent = all.firstOrNull { it.urgent } ?: return all.take(2)
            return listOfNotNull(urgent, all.firstOrNull { it.index != urgent.index })
        }
        private fun seconds(value: Double) = String.format(Locale.ROOT, "%.1f", value)
        private fun partial(delivered: Int, attempted: Int) = if (delivered < attempted) " · $delivered/$attempted" else ""
    }
    private sealed interface Talk {
        data object Idle : Talk
        data class Talking(val since: Long) : Talk
        data class Sending(val seconds: Double) : Talk
    }
    private data class Sent(val msgId: ULong, val label: String, val urgent: Boolean, val at: Long)
    private data class Speaker(val name: String, val urgent: Boolean, val key: String?)
    private data class End(val by: String?, val at: Long)
    private data class Delivery(val acked: Int, val expected: Int)
    private var radio = ""
    private var keys = emptyList<LockedKey>()
    private var peers = 0
    private var members = 0
    private var bars = 0
    private var mic = LockedMic.Off
    private var talk: Talk = Talk.Idle
    private var line: LockedLine? = null
    private var speaker: Speaker? = null
    private var names = emptyList<String>()
    private var announceAt: Long? = null
    private var needsUnlock = false
    private var ended: End? = null
    private var linePreset: Sent? = null
    // Updating an existing entry retains insertion order, matching Swift's separate pendingOrder.
    private val pending = LinkedHashMap<ULong, Delivery>()
    val isEnded: Boolean get() = ended != null

    fun apply(event: LockedEvent) {
        if (isEnded) return // A replacement loop receives a fresh reducer, never a resurrected ended card.
        when (event) {
            is LockedEvent.OnAir -> {
                radio = event.radio; keys = cardKeys(event.keys)
                peers = 0; members = 0; bars = 0; mic = LockedMic.Off; talk = Talk.Idle
                line = null; speaker = null; names = emptyList(); announceAt = event.atMillis
                needsUnlock = false; linePreset = null; pending.clear()
            }
            LockedEvent.Announced -> announceAt = null
            is LockedEvent.MemberNames -> names = event.names.take(NAMES_LIMIT).map { Text.characters(it).take(NAME_LENGTH).joinToString("") }
            is LockedEvent.Keys -> keys = cardKeys(event.keys)
            is LockedEvent.Radio -> radio = event.value
            is LockedEvent.Link -> { peers = event.peers.coerceAtLeast(0); members = event.members.coerceAtLeast(0); bars = event.bars.coerceIn(0,4) }
            is LockedEvent.Mic -> { mic = event.value; if (mic != LockedMic.Off) needsUnlock = false }
            is LockedEvent.TalkBegan -> { needsUnlock = false; talk = Talk.Talking(event.atMillis) }
            is LockedEvent.TalkEnded -> (talk as? Talk.Talking)?.let {
                talk = Talk.Sending(((event.atMillis-it.since)/1000.0).coerceIn(0.0,TALK_CAP_MILLIS/1000.0))
            }
            LockedEvent.TalkDiscarded -> talk = Talk.Idle
            is LockedEvent.ClipSent -> {
                talk = Talk.Idle; linePreset = null
                line = if (event.delivered > 0) LockedLine("YOU · ${seconds(event.seconds)} S CLIP"+partial(event.delivered,event.attempted),atMillis=event.atMillis)
                    else LockedLine("YOU · CLIP NOT DELIVERED",LockedTone.Error,event.atMillis)
            }
            is LockedEvent.PresetSent -> {
                val early = pending.remove(event.msgId)
                if (event.delivered <= 0) {
                    linePreset = null; line = LockedLine("YOU · ${event.label} · NOT DELIVERED",LockedTone.Error,event.atMillis)
                } else {
                    val sent = Sent(event.msgId,event.label,event.urgent,event.atMillis)
                    linePreset = sent
                    line = early?.let { deliveryLine(sent,it) } ?: LockedLine("YOU · ${event.label}"+partial(event.delivered,event.attempted),
                        if(event.urgent) LockedTone.Urgent else LockedTone.Normal,event.atMillis)
                }
            }
            is LockedEvent.Delivery -> {
                val sent = linePreset
                val delivery = Delivery(event.acked,event.expected)
                if (sent != null && sent.msgId == event.msgId) line = deliveryLine(sent,delivery)
                else {
                    pending[event.msgId] = delivery
                    while (pending.size > PENDING_DELIVERIES) pending.remove(pending.keys.first())
                }
            }
            is LockedEvent.ReceivedClip -> {
                linePreset = null; speaker = Speaker(event.from,false,null)
                line = LockedLine("${event.from} · ${seconds(event.seconds)} S CLIP",atMillis=event.atMillis)
            }
            is LockedEvent.ReceivedPreset -> {
                linePreset = null; speaker = Speaker(event.from,event.urgent,event.label)
                line = LockedLine(event.from+(if(event.caughtUp) " · CAUGHT UP" else "")+" · ${event.label}",
                    if(event.urgent) LockedTone.Urgent else LockedTone.Normal,event.atMillis)
            }
            LockedEvent.PlaybackIdle -> speaker = null
            is LockedEvent.NeedsUnlock -> {
                needsUnlock = true; linePreset = null; line = LockedLine(NEEDS_UNLOCK_TEXT,atMillis=event.atMillis,stamped=false)
            }
            LockedEvent.Unlocked -> needsUnlock = false
            is LockedEvent.Refused -> {
                linePreset = null
                val text = when(event.reason) { LockedRefusal.NoMembers -> "NO MEMBERS"; LockedRefusal.MicError -> "MIC ERROR"; LockedRefusal.LoopNotReady -> "LOOP NOT READY · OPEN ENTERCOM"; LockedRefusal.CodecUnavailable -> "VOICE SEND UNSUPPORTED" }
                line = LockedLine(text,LockedTone.Error,event.atMillis)
            }
            is LockedEvent.Ended -> {
                ended = End(event.by,event.atMillis); talk = Talk.Idle; speaker = null; needsUnlock = false; linePreset = null
                line = LockedLine(event.by?.let { "ENDED BY $it" } ?: "YOU LEFT",atMillis=event.atMillis)
            }
        }
    }
    val content: OnAirContent get() {
        val talking = talk as? Talk.Talking
        val sending = talk as? Talk.Sending
        val mode = when {
            ended != null -> LockedMode.Ended
            talking != null -> LockedMode.Talking
            sending != null -> LockedMode.Sending
            needsUnlock -> LockedMode.NeedsUnlock
            peers == 0 -> LockedMode.NoMembers
            speaker != null -> LockedMode.Receiving
            else -> LockedMode.Idle
        }
        val controls = when(mode) {
            LockedMode.Idle,LockedMode.Receiving -> LockedControls.All
            LockedMode.Talking -> LockedControls.StopOnly
            LockedMode.Sending,LockedMode.NoMembers -> LockedControls.Dimmed
            LockedMode.NeedsUnlock -> LockedControls.TalkOpensApp
            LockedMode.Ended -> LockedControls.None
        }
        return OnAirContent(mode,controls,members,bars,radio,mic,line,if(isEnded) emptyList() else keys,
            talking?.since,talking?.since?.plus(TALK_CAP_MILLIS),sending?.seconds,
            if(isEnded) null else speaker?.name,if(isEnded) false else speaker?.urgent ?: false,
            if(isEnded) null else speaker?.key,if(isEnded) emptyList() else names,if(isEnded) null else announceAt,ended?.by,ended?.at)
    }
    private fun deliveryLine(sent: Sent, delivery: Delivery): LockedLine {
        val tail = if(delivery.expected==0) "NO MEMBERS" else "✓${delivery.acked}/${delivery.expected}"
        return LockedLine("YOU · ${sent.label} · $tail",if(sent.urgent) LockedTone.Urgent else LockedTone.Normal,sent.at)
    }
}
