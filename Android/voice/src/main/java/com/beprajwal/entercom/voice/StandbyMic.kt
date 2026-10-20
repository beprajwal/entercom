package com.beprajwal.entercom.voice

import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed interface MicState {
    data object Off:MicState
    data object Running:MicState
    data object Paused:MicState
    data object Interrupted:MicState
    data class Failed(val reason:String):MicState
}
enum class MicPause { CommandWindow, Reconfigure, MediaReset }

/**
 * Owner-dispatcher controller over one capture input. Android needs neither iOS session holds nor
 * separate PTT/duck pauses: PTT cuts this ring and output ducking never stops the microphone.
 */
class StandbyMic(
    private val input:StandbyInput,
    val ring:InputRing=InputRing(),
    private val onState:(MicState)->Unit={},
    scope:CoroutineScope,
    private val ownerDispatcher:CoroutineDispatcher=Dispatchers.Main.immediate,
):AutoCloseable {
    private val job=SupervisorJob(scope.coroutineContext[Job])
    private val work=CoroutineScope(scope.coroutineContext+job+ownerDispatcher)
    private val mutableState=MutableStateFlow<MicState>(MicState.Off)
    val state:StateFlow<MicState> = mutableState.asStateFlow()
    private var status=InputStatus(0,InputAvailability.Stopped,ring.written)
    private val mutableInput=MutableStateFlow(status)
    val inputStatus:StateFlow<InputStatus> = mutableInput.asStateFlow()
    private val pending=ConcurrentLinkedQueue<InputStatus>()
    private val observers=linkedSetOf<(InputStatus)->Unit>()
    private var wanted=false
    private var temporary=false
    private var listenLeases=0
    private val pauses=mutableSetOf<MicPause>()
    private var interrupted=false
    private var restarting=false
    private var recoveryBudget=1
    private var epoch=0L
    private var transition=0L
    private var closed=false
    private var polling:Job?=null
    private val ownAudio=OwnAudioTimeline()
    var isOwnAudioPlaying:(()->Boolean)?=null
    var ownAudioPollMillis=50L
    var clip:InputRing.Mark?=null
        private set
    val isWanted:Boolean get()=wanted
    val hasCaptureRequest:Boolean get()=requested
    val isLive:Boolean get()=!closed&&status.availability==InputAvailability.Active&&mutableState.value==MicState.Running
    val captureEpoch:Long get()=status.captureEpoch
    private val requested:Boolean get()=wanted||temporary||listenLeases>0
    fun observeStatus(listener:(InputStatus)->Unit):AutoCloseable {
        observers+=listener
        return AutoCloseable{observers-=listener}
    }
    private fun setState(next:MicState){if(mutableState.value!=next){mutableState.value=next;onState(next)}}
    private fun publish(next:InputStatus) {
        val version=++transition
        status=next
        // Retirement listeners see every event before a StateFlow collector can conflate them.
        observers.toList().forEach{it(next)}
        if(transition==version)mutableInput.value=next
    }
    private fun drain() {
        while(true){val next=pending.poll()?:break
            if(closed||next.captureEpoch!=epoch)continue
            when(next.availability){
                InputAvailability.Active->{interrupted=false;setState(MicState.Running)}
                InputAvailability.Silenced->setState(MicState.Interrupted)
                InputAvailability.Starting->setState(MicState.Paused)
                InputAvailability.Unavailable->setState(MicState.Failed(next.reason?:"MIC UNAVAILABLE"))
                InputAvailability.Stopped->setState(if(requested)MicState.Paused else MicState.Off)
            }
            if(closed||epoch!=next.captureEpoch)continue // onState may synchronously stop or close.
            publish(next)
            if(next.availability==InputAvailability.Unavailable&&recoveryBudget>0&&requested&&pauses.isEmpty()&&
                (next.reason=="CAPTURE DEAD_OBJECT"||next.reason=="CAPTURE STOPPED")) {
                recoveryBudget--
                work.launch{if(!closed&&epoch==next.captureEpoch&&requested&&pauses.isEmpty()&&!interrupted)startIfAllowed()}
            }
        }
    }
    private fun startIfAllowed() {
        if(closed||!requested||restarting||isLive)return
        if(pauses.isNotEmpty()){setState(MicState.Paused);return}
        if(interrupted){setState(MicState.Interrupted);return}
        restarting=true
        val starting=++epoch
        fun valid()=!closed&&requested&&pauses.isEmpty()&&!interrupted&&epoch==starting
        try {
            input.stop()
            if(!valid())return
            ring.noteRunStart();setState(MicState.Paused)
            if(!valid())return
            publish(InputStatus(starting,InputAvailability.Starting,ring.written))
            if(!valid())return
            input.start(ring,starting){next->pending.add(next);work.launch{drain()}}
        }catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){if(valid()){
            setState(MicState.Failed(error.message?:"MIC ERROR"))
            if(valid())publish(InputStatus(starting,InputAvailability.Unavailable,ring.written,error.message?:"MIC ERROR"))
        }}
        finally{restarting=false}
    }
    private fun stopInput(availability:InputAvailability,reason:String,next:MicState) {
        val previous=epoch
        val stopping=++epoch // Old callbacks cannot undo this stop or a replacement started by onState.
        input.stop()
        setState(next)
        if(epoch==stopping)publish(InputStatus(previous,availability,ring.written,reason))
    }
    fun setWanted(on:Boolean,retry:Boolean=false) {
        drain();if(closed)return
        if(on==wanted){if(on&&retry)recover();return}
        wanted=on
        if(on){recoveryBudget=1;startIfAllowed()}
        else if(!requested){cancelClip();interrupted=false;stopInput(InputAvailability.Stopped,"MIC OFF",MicState.Off)}
    }
    fun isPaused(reason:MicPause)=reason in pauses
    fun pause(reason:MicPause){drain();if(closed||!pauses.add(reason)||pauses.size!=1||!requested)return
        stopInput(InputAvailability.Stopped,"MIC PAUSED",MicState.Paused)
    }
    fun resume(reason:MicPause){drain();if(closed||!pauses.remove(reason)||pauses.isNotEmpty()||!requested)return;startIfAllowed()}
    fun recover(){drain()
        if(!closed&&requested&&status.availability==InputAvailability.Silenced){
            // Keep the monitored recorder alive. Only its own snapshot/callback can report unsilencing.
            input.refreshStatus();drain();return
        }
        if(closed||restarting||!requested||pauses.isNotEmpty()||
        !(state.value is MicState.Failed||state.value==MicState.Interrupted))return
        interrupted=false;recoveryBudget=1;startIfAllowed()
    }
    fun interruptionBegan(){drain();if(closed||!requested||interrupted)return;interrupted=true
        stopInput(InputAvailability.Unavailable,"MIC INTERRUPTED",MicState.Interrupted)
    }
    fun interruptionEnded(){drain();if(closed||!interrupted)return;interrupted=false;if(requested&&pauses.isEmpty())startIfAllowed()}
    internal fun requestTemporaryCapture(){drain();if(closed||temporary)return;temporary=true;if(!wanted)startIfAllowed()}
    internal fun releaseTemporaryCapture(){if(!temporary)return;temporary=false;if(!requested){cancelClip();stopInput(InputAvailability.Stopped,"TEMPORARY CAPTURE ENDED",MicState.Off)}}
    /** Listen is a logical owner alongside standby and PTT, never another native recorder. */
    fun acquireListenCapture():AutoCloseable {
        drain();check(!closed){"MIC CLOSED"}
        listenLeases++
        recoveryBudget=1;startIfAllowed()
        var released=false
        return AutoCloseable {
            if(!released){released=true
                if(!closed){listenLeases--;if(!requested){cancelClip();stopInput(InputAvailability.Stopped,"LISTEN CAPTURE ENDED",MicState.Off)}}
            }
        }
    }
    fun beginClip():Boolean {
        drain();if(closed||clip!=null)return false
        input.refreshStatus();drain()
        if(!isLive)return false
        clip=ring.mark();ownAudio.reset()
        isOwnAudioPlaying?.let{check->noteOwnAudio(check());polling=work.launch{
            while(isActive&&clip!=null){delay(ownAudioPollMillis.coerceAtLeast(1));if(clip!=null)noteOwnAudio(check())}
        }}
        return true
    }
    fun noteOwnAudio(playing:Boolean){if(clip!=null)ownAudio.mark(playing,ring.audioNow)}
    fun endClip(skipAfterTap:Long=0,endFrame:Long=ring.written):FloatArray? {
        val mark=clip?:return null
        clip=null;polling?.cancel();polling=null
        val pieces=ring.cutPieces(mark,skipAfterTap,endFrame)
            .map{ownAudio.removingOwnAudio(it.samples,it.start.toDouble()/InputRing.SAMPLE_RATE,InputRing.SAMPLE_RATE.toDouble())}
        val result=FloatArray(pieces.sumOf{it.size});var at=0
        pieces.forEach{it.copyInto(result,at);at+=it.size};ownAudio.reset();return result
    }
    fun cancelClip(){clip=null;polling?.cancel();polling=null;ownAudio.reset()}
    override fun close(){if(closed)return;closed=true;wanted=false;temporary=false;listenLeases=0;cancelClip();stopInput(InputAvailability.Stopped,"MIC CLOSED",MicState.Off)
        pending.clear();observers.clear();job.cancel();(input as? AutoCloseable)?.close()
    }
}
