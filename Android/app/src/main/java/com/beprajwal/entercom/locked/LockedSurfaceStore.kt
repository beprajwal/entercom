package com.beprajwal.entercom.locked

import com.beprajwal.entercom.background.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LockedSurfaceState(
    val session: SessionRef? = null,
    val loopName: String? = null,
    val content: OnAirContent = LockedTalkState().content,
    val allKeys: List<LockedKey> = emptyList(),
    val eligibility: MicEligibility = MicEligibility(),
    val background: BackgroundStatus = BackgroundStatus(),
    val pressed: ControlState.Pressed? = null,
    /** Actual A5 capture start in elapsedRealtime milliseconds, separate from LCD wall-clock stamps. */
    val talkStartedAtElapsedMillis:Long? = null,
)

/** Process-scoped derived state. Only the service writes; surfaces observe [state]. Never serialize it. */
class LockedSurfaceStore {
    companion object { val process=LockedSurfaceStore() }
    private val mutable = MutableStateFlow(LockedSurfaceState())
    val state: StateFlow<LockedSurfaceState> = mutable.asStateFlow()
    private var reducer = LockedTalkState()
    private var highestGeneration = Long.MIN_VALUE
    private var captureEpoch: Long? = null
    private fun current(session: SessionRef) = mutable.value.session == session
    fun begin(session: SessionRef, loopName: String, radio: String, keys: List<LockedKey>, atMillis: Long): Boolean {
        if (session.generation <= highestGeneration) return false
        highestGeneration = session.generation
        captureEpoch = null
        reducer = LockedTalkState().also { it.apply(LockedEvent.OnAir(radio,keys,atMillis)) }
        mutable.value = LockedSurfaceState(session,loopName,reducer.content,keys.toList(),background=BackgroundStatus(phase=BackgroundPhase.OnAir))
        return true
    }
    fun publish(session: SessionRef, event: LockedEvent): Boolean {
        if (!current(session) || event is LockedEvent.OnAir) return false
        if (event is LockedEvent.Ended) return end(session,event.by,event.atMillis)
        reducer.apply(event)
        mutable.value = mutable.value.copy(content=reducer.content,
            allKeys=if(event is LockedEvent.Keys) event.keys.toList() else mutable.value.allKeys)
        return true
    }
    fun updateEligibility(session: SessionRef, value: MicEligibility): Boolean {
        if (!current(session)) return false
        reducer.apply(LockedEvent.Mic(value.lockedMic))
        mutable.value = mutable.value.copy(eligibility=value,content=reducer.content)
        return true
    }
    /** Observe the A5 owner's epoch, never invent another capture counter or input owner. */
    fun expectCapture(session: SessionRef, epoch: Long): Boolean {
        if (!current(session) || captureEpoch?.let { epoch <= it } == true) return false
        captureEpoch = epoch
        return updateEligibility(session,mutable.value.eligibility.copy(micRunning=false,inputActive=false,inputSilenced=false,sameCaptureEpoch=true))
    }
    fun updateInput(session: SessionRef, epoch: Long, value: MicEligibility): Boolean {
        if (!current(session) || captureEpoch != epoch) return false
        // Silencing only changes eligibility/tags here. A5 alone finalizes any retained recording.
        return updateEligibility(session,value)
    }
    fun updateConfiguration(session:SessionRef,name:String,keys:List<LockedKey>):Boolean {
        if(!current(session))return false
        reducer.apply(LockedEvent.Keys(keys))
        mutable.value=mutable.value.copy(loopName=name,allKeys=keys.toList(),content=reducer.content)
        return true
    }
    fun updateBackground(session:SessionRef?,value:BackgroundStatus):Boolean {
        if(mutable.value.session!=session)return false
        mutable.value=mutable.value.copy(background=value)
        return true
    }
    fun updateTalkClock(session:SessionRef,startedAtElapsedMillis:Long?):Boolean {
        if(!current(session))return false
        mutable.value=mutable.value.copy(talkStartedAtElapsedMillis=startedAtElapsedMillis)
        return true
    }
    fun notePressed(session: SessionRef, index: Int, value: String, atMillis: Long): Boolean {
        if (!current(session)) return false
        mutable.value = mutable.value.copy(pressed=ControlState.Pressed(index,value,atMillis+ControlState.PRESSED_FOR_MILLIS))
        return true
    }
    fun end(session: SessionRef, by: String?, atMillis: Long): Boolean {
        if (!current(session)) return false
        reducer.apply(LockedEvent.Mic(LockedMic.Off))
        reducer.apply(LockedEvent.Ended(by,atMillis))
        captureEpoch = null
        mutable.value = mutable.value.copy(session=null,content=reducer.content,allKeys=emptyList(),eligibility=MicEligibility(),
            background=mutable.value.background.copy(phase=BackgroundPhase.NoLoop),pressed=null,talkStartedAtElapsedMillis=null)
        return true
    }
}
