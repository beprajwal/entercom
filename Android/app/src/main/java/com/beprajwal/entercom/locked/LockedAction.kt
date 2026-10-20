package com.beprajwal.entercom.locked

/** Random per-on-air token. Never a loop ID, signing seed, or durable restore key. */
@JvmInline value class SessionKey(val value: String)
data class SessionRef(val key: SessionKey, val generation: Long)
enum class ActionSource { Notification, Tile, Earbud, Activity }
/** Label plus urgency survives key edits safely; a numeric position does not. */
data class KeyRef(val label: String, val urgent: Boolean)
sealed interface LockedAction {
    data object ToggleTalk : LockedAction
    data object StopTalk : LockedAction
    data class Preset(val key: KeyRef) : LockedAction
    data object Urgent : LockedAction
}
data class ActionRequest(val session: SessionRef, val action: LockedAction, val source: ActionSource)
enum class ActionResult { Starting, Talking, Sending, Sent, NoLoop, NoMembers, NeedsForeground, MicUnavailable, NotReady, Stale, NoSuchKey, Busy }

/** Adapter to the single A5 recorder; this port never creates an input owner or a second cap timer. */
interface LockedVoicePort {
    val recording: Boolean
    val activeTalk: Boolean get() = recording
    val encoding: Boolean
    val micRunning: Boolean
    fun start(epoch: Long): Boolean
    fun stopAndSend(epoch: Long)
    fun cancel()
}
