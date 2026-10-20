package com.beprajwal.entercom.locked

import com.beprajwal.entercom.background.MicEligibility
import kotlinx.coroutines.CancellationException

data class LockedActionContext(
    val session: SessionRef?, val ready: Boolean, val keys: List<LockedKey>,
    val directMembers: Int, val encoderAvailable: Boolean, val eligibility: MicEligibility,
)

/** Main-owned action lane. No mutex spans preparation/broadcast: STOP must stay immediate.
 * Session identity accompanies every asynchronous result and every event delivered to the store. */
class LockedActionRouter(
    private val current: () -> LockedActionContext,
    private val voice: LockedVoicePort,
    private val prepare: suspend (SessionRef) -> Boolean,
    private val send: suspend (SessionRef,LockedKey) -> ActionResult,
    private val onEvent: (SessionRef,LockedEvent) -> Unit,
    private val nowMillis: () -> Long,
) : AutoCloseable {
    private var closed = false
    private val pendingPresets = mutableSetOf<SessionRef>()
    private val pendingTalk = mutableMapOf<SessionRef,Any>()
    private fun matches(session: SessionRef) = !closed && current().session == session
    suspend fun perform(request: ActionRequest): ActionResult {
        if (closed) return ActionResult.Stale
        val initial = current()
        if (initial.session == null) return ActionResult.NoLoop
        val session = request.session
        if (initial.session != session) return ActionResult.Stale
        val talkingAction = request.action == LockedAction.ToggleTalk || request.action == LockedAction.StopTalk
        if (talkingAction && voice.activeTalk) return stop(session)
        if (request.action == LockedAction.StopTalk) {
            pendingTalk.remove(session)
            return if(voice.encoding) ActionResult.Busy else ActionResult.NotReady
        }
        if (talkingAction && voice.encoding) return ActionResult.Busy
        // A second toggle cancels a start that has not reached Recording yet.
        if (talkingAction && pendingTalk.remove(session) != null) return ActionResult.NotReady
        val talkLease = if(talkingAction) Any().also { pendingTalk[session] = it } else null
        fun stillCurrent() = matches(session) && (talkLease == null || pendingTalk[session] === talkLease)
        val preset = !talkingAction
        if (preset && !pendingPresets.add(session)) return ActionResult.Busy
        try {
            val prepared = prepare(session)
            if (!stillCurrent()) return ActionResult.Stale
            val context = current()
            if (!prepared || !context.ready) {
                onEvent(session,LockedEvent.Refused(LockedRefusal.LoopNotReady,nowMillis()))
                return ActionResult.NotReady
            }
            // A second request may have started recording while this request prepared.
            if (talkingAction && voice.activeTalk) return stop(session)
            if (talkingAction && voice.encoding) return ActionResult.Busy
            val key = when(val action=request.action) {
                is LockedAction.Preset -> context.keys.firstOrNull { it.label==action.key.label && it.urgent==action.key.urgent }
                    ?: return ActionResult.NoSuchKey
                LockedAction.Urgent -> context.keys.firstOrNull { it.urgent } ?: return ActionResult.NoSuchKey
                else -> null
            }
            if (context.directMembers <= 0) {
                onEvent(session,LockedEvent.Refused(LockedRefusal.NoMembers,nowMillis()))
                return ActionResult.NoMembers
            }
            if (key != null) {
                if (!stillCurrent()) return ActionResult.Stale
                val result = send(session,key)
                return if(stillCurrent()) result else ActionResult.Stale
            }
            if (!context.encoderAvailable) {
                onEvent(session,LockedEvent.Refused(LockedRefusal.CodecUnavailable,nowMillis()))
                return ActionResult.MicUnavailable
            }
            if (!context.eligibility.canStartVisible && !(context.eligibility.canCutLocked && voice.micRunning)) {
                onEvent(session,LockedEvent.NeedsUnlock(nowMillis()))
                return ActionResult.NeedsForeground
            }
            if (!stillCurrent()) return ActionResult.Stale
            val started = voice.start(session.generation)
            if (!stillCurrent()) return ActionResult.Stale
            if (!started) onEvent(session,LockedEvent.Refused(LockedRefusal.MicError,nowMillis()))
            return if(!started) ActionResult.MicUnavailable else if(voice.recording) ActionResult.Talking else ActionResult.Starting
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return if(stillCurrent()) ActionResult.NotReady else ActionResult.Stale
        } finally {
            if (preset) pendingPresets.remove(session)
            if (talkLease != null && pendingTalk[session] === talkLease) pendingTalk.remove(session)
        }
    }
    private fun stop(session: SessionRef): ActionResult {
        if (!matches(session)) return ActionResult.Stale
        pendingTalk.remove(session)
        voice.stopAndSend(session.generation)
        return if(!matches(session)) ActionResult.Stale else if(voice.encoding) ActionResult.Sending else ActionResult.NotReady
    }
    override fun close() { closed = true }
}
