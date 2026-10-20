package com.beprajwal.entercom.locked

/** Public system-surface metadata. The activity key is random, never a saved loop identity. */
data class OnAirInfo(val activityKey: String, val loopName: String, val template: String)
data class LockedKey(val index: Int, val label: String, val urgent: Boolean)
enum class LockedMic { Off, Standby, Wake }
enum class LockedTone { Normal, Urgent, Error }
data class LockedLine(val text: String, val tone: LockedTone = LockedTone.Normal, val atMillis: Long, val stamped: Boolean = true)
enum class LockedMode { Idle, Talking, Sending, Receiving, NoMembers, NeedsUnlock, Ended }
enum class LockedControls { All, StopOnly, Dimmed, TalkOpensApp, None }
data class OnAirContent(
    val mode: LockedMode,
    val controls: LockedControls,
    val members: Int,
    val bars: Int,
    val radio: String,
    val mic: LockedMic,
    val line: LockedLine?,
    val keys: List<LockedKey>,
    val talkSinceMillis: Long?,
    val talkUntilMillis: Long?,
    val sendingSeconds: Double?,
    val speaker: String?,
    val speakerUrgent: Boolean,
    val speakerKey: String?,
    val names: List<String>,
    val announceAtMillis: Long?,
    val endedBy: String?,
    val endedAtMillis: Long?,
) {
    val announce: Boolean get() = announceAtMillis != null
}
enum class LockedRefusal { NoMembers, MicError, LoopNotReady, CodecUnavailable }
sealed interface LockedEvent {
    data class OnAir(val radio: String, val keys: List<LockedKey>, val atMillis: Long) : LockedEvent
    data object Announced : LockedEvent
    data class MemberNames(val names: List<String>) : LockedEvent
    data class Keys(val keys: List<LockedKey>) : LockedEvent
    data class Radio(val value: String) : LockedEvent
    data class Link(val peers: Int, val members: Int, val bars: Int) : LockedEvent
    data class Mic(val value: LockedMic) : LockedEvent
    data class TalkBegan(val atMillis: Long) : LockedEvent
    data class TalkEnded(val atMillis: Long) : LockedEvent
    data object TalkDiscarded : LockedEvent
    data class ClipSent(val seconds: Double, val delivered: Int, val attempted: Int, val atMillis: Long) : LockedEvent
    data class PresetSent(val msgId: ULong, val label: String, val urgent: Boolean, val delivered: Int, val attempted: Int, val atMillis: Long) : LockedEvent
    data class Delivery(val msgId: ULong, val acked: Int, val expected: Int) : LockedEvent
    data class ReceivedClip(val from: String, val seconds: Double, val atMillis: Long) : LockedEvent
    data class ReceivedPreset(val from: String, val label: String, val urgent: Boolean, val caughtUp: Boolean, val atMillis: Long) : LockedEvent
    data object PlaybackIdle : LockedEvent
    data class NeedsUnlock(val atMillis: Long) : LockedEvent
    data object Unlocked : LockedEvent
    data class Refused(val reason: LockedRefusal, val atMillis: Long) : LockedEvent
    data class Ended(val by: String?, val atMillis: Long) : LockedEvent
}
