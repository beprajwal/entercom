package com.beprajwal.entercom.voice

import kotlin.math.ceil
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed interface TalkState {
    data object Idle:TalkState
    data class Recording(val epoch:Long,val startFrame:Long):TalkState
    data class Encoding(val epoch:Long):TalkState
    data class Disabled(val reason:String):TalkState
}

/** Owner-dispatcher PTT token. All finalizers retire it before cutting or suspending in the codec. */
class VoiceRecorder(
    scope:CoroutineScope,
    private val mic:StandbyMic,
    private val codec:CodecPort,
    private val capability:()->VoiceCapability,
    private val onClip:suspend(Long,List<ByteArray>)->Unit,
    private val onState:(TalkState)->Unit={},
    private val canRecord:()->Boolean={true},
    private val onFeedback:(Earcon)->Unit={},
    ownerDispatcher:CoroutineDispatcher=Dispatchers.Main.immediate,
):AutoCloseable {
    private class Token(val epoch:Long,val id:Long,val temporary:Boolean) {
        var inputEpoch:Long?=null
        var armed=false
        var arming=false
    }
    private val job=SupervisorJob(scope.coroutineContext[Job])
    private val work=CoroutineScope(scope.coroutineContext+job+ownerDispatcher)
    private val mutableState=MutableStateFlow<TalkState>(TalkState.Idle)
    val state:StateFlow<TalkState> = mutableState.asStateFlow()
    private val mutableError=MutableStateFlow<String?>(null)
    val lastError:StateFlow<String?> = mutableError.asStateFlow()
    private var sequence=0L
    private var active:Token?=null
    /** Includes accepted capture startup; callers must be able to cancel before native input is active. */
    val hasActiveTalk:Boolean get()=active!=null
    private var cap:Job?=null
    private var encoding:Job?=null
    private var closed=false
    private val observing=mic.observeStatus(::inputChanged)
    private fun setState(next:TalkState){mutableState.value=next;onState(next)}
    fun start(epoch:Long) {
        if(closed||active!=null||encoding!=null)return
        mutableError.value=null
        if(!canRecord()){setState(TalkState.Disabled("MIC PERMISSION REQUIRED"));return}
        val support=capability()
        if(!support.canEncode){setState(TalkState.Disabled(support.reason?:"VOICE SEND UNSUPPORTED"));return}
        val temporary=!mic.isWanted
        val token=Token(epoch,++sequence,temporary);active=token
        if(mic.isLive)arm(token)
        else if(temporary) {
            setState(TalkState.Disabled("MIC STARTING"))
            if(active===token&&!closed)mic.requestTemporaryCapture()
        }else if(mic.state.value is MicState.Failed) {
            setState(TalkState.Disabled("MIC STARTING"));if(active===token&&!closed)mic.recover()
        }else {
            active=null;setState(TalkState.Disabled("MIC UNAVAILABLE"))
        }
    }
    private fun arm(token:Token) {
        if(active!==token||token.armed||token.arming)return
        token.arming=true
        val accepted=try{mic.beginClip()}finally{token.arming=false}
        if(active!==token)return
        if(!accepted) {
            active=null;if(token.temporary)mic.releaseTemporaryCapture()
            if(sequence==token.id&&!closed)setState(TalkState.Disabled("MIC UNAVAILABLE"));return
        }
        token.armed=true;token.inputEpoch=mic.captureEpoch
        val mark=requireNotNull(mic.clip)
        setState(TalkState.Recording(token.epoch,mark.start))
        if(active!==token)return
        onFeedback(Earcon.ListenOpen)
        if(active!==token)return
        val remaining=(minOf(mic.ring.capFrames,MAX_SAMPLES.toLong())-(mic.ring.written-mark.start)).coerceAtLeast(0)
        val deadline=work.launch(start=CoroutineStart.LAZY) {
            delay(ceil(remaining*1000.0/InputRing.SAMPLE_RATE).toLong())
            retire(token,mic.ring.written)
        }
        cap=deadline
        deadline.start()
    }
    private fun inputChanged(status:InputStatus) {
        val token=active?:return
        if(token.armed&&status.captureEpoch!=token.inputEpoch)return
        when(status.availability) {
            InputAvailability.Active->if(!token.armed)arm(token)
            InputAvailability.Silenced,InputAvailability.Unavailable,InputAvailability.Stopped->{
                if(token.armed)retire(token,status.observedFrame)
                else {
                    active=null
                    if(token.temporary)mic.releaseTemporaryCapture()
                    if(sequence==token.id&&!closed)setState(TalkState.Disabled(status.reason?:"MIC UNAVAILABLE"))
                }
            }
            InputAvailability.Starting->Unit
        }
    }
    fun stopAndSend(epoch:Long){active?.takeIf{it.epoch==epoch}?.let{retire(it,mic.ring.written)}}
    fun onInterruption(epoch:Long){active?.takeIf{it.epoch==epoch}?.let{retire(it,mic.ring.written)}}
    private fun retire(token:Token,endFrame:Long) {
        if(active!==token)return
        active=null;cap?.cancel();cap=null
        val cutoff=mic.clip?.start?.let{start->minOf(endFrame,start+MAX_SAMPLES)}?:endFrame
        val samples=if(token.armed)mic.endClip(endFrame=cutoff) else null
        if(token.temporary)mic.releaseTemporaryCapture()
        if(closed||sequence!=token.id)return
        if(samples==null||samples.size<MIN_SAMPLES){setState(TalkState.Idle);if(!closed&&sequence==token.id)onFeedback(Earcon.Error);return}
        setState(TalkState.Encoding(token.epoch))
        if(closed||sequence!=token.id)return
        onFeedback(Earcon.Roger)
        if(closed||sequence!=token.id)return
        val task=work.launch(start=CoroutineStart.LAZY) {
            try {
                val packets=codec.encode(samples)
                if(closed||sequence!=token.id)return@launch
                ensureActive()
                check(packets.isNotEmpty()){"NO VOICE PACKETS"}
                onClip(token.epoch,packets.map{it.copyOf()})
            }catch(_:CancellationException){/* User cancellation and stale loops are not microphone errors. */}
            catch(error:Exception){if(!closed&&sequence==token.id){
                mutableError.value=error.message?:"VOICE ENCODE FAILED"
                if(!closed&&sequence==token.id)onFeedback(Earcon.Error)
            }}
            finally{if(!closed&&sequence==token.id){encoding=null;setState(TalkState.Idle)}}
        }
        encoding=task
        task.start()
    }
    fun cancel(){
        val cancelled=++sequence;active=null;cap?.cancel();cap=null;encoding?.cancel();encoding=null
        mic.cancelClip();mic.releaseTemporaryCapture()
        if(sequence==cancelled){mutableError.value=null;setState(TalkState.Idle)}
    }
    override fun close(){if(closed)return;closed=true;observing.close();cancel();job.cancel()}
    suspend fun awaitClosed(){job.join()}
    companion object {
        const val MIN_SAMPLES=4800
        const val MAX_SAMPLES=160000
        fun earconSamples(earcon:Earcon,playedAt:Double,recordingStartedAt:Double,margin:Double=.15,rate:Double=16000.0):Long {
            require(playedAt.isFinite()&&recordingStartedAt.isFinite()&&margin.isFinite()&&rate.isFinite()&&rate>0)
            return ceil(maxOf(0.0,(playedAt+EarconSynth.targetDuration(earcon)+margin-recordingStartedAt)*rate)).toLong()
        }
    }
}
