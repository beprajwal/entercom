package com.beprajwal.entercom.voice

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.*

/** Owner-thread authenticated receive admission and a single cancellable decode worker. */
class VoiceSession(
    scope:CoroutineScope, private val codec:CodecPort, private val queue:PlaybackQueue,
    private val earcons:EarconPlayer,
    private val broadcastVoice:suspend(List<ByteArray>)->BroadcastResult,
    private val onSent:(Int,BroadcastResult)->Unit={_,_->}, private val onError:(String)->Unit={},
    private val cancelRecording:()->Unit={}, private val maxPayload:Int=Envelope.MAX_PAYLOAD-28,
    private val onPlaybackIdle:()->Unit={},
):AutoCloseable {
    private sealed interface Arrival {
        class Clip(val packets:List<ByteArray>,val bytes:Int):Arrival
        class Preset(val text:String):Arrival
    }
    private val job=SupervisorJob(scope.coroutineContext[Job])
    private val work=CoroutineScope(scope.coroutineContext+job)
    private val pending=ArrayDeque<Arrival>()
    private var pendingBytes=0L
    private var worker:Job?=null
    private var generation=0L
    private var loopEpoch:Long?=null
    private var ourNode:NodeId?=null
    private var closed=false
    private var members=emptySet<NodeId>()
    val pendingCount:Int get()=pending.size
    val isPlaybackIdle:Boolean get()=pending.isEmpty()&&queue.isIdle
    init {require(maxPayload in 4..Envelope.MAX_PAYLOAD)}
    fun startLoop(epoch:Long,node:NodeId) {
        if(closed)return
        val token=++generation;reset(token)
        if(closed||generation!=token)return
        loopEpoch=epoch;ourNode=node
    }
    fun receive(envelope:Envelope) {
        if(closed||loopEpoch==null||envelope.senderId==ourNode)return
        val token=generation
        try {
            when(envelope.type) {
                MessageType.VOICE_CLIP->{
                    require(envelope.payload.size<=maxPayload){"VOICE PAYLOAD TOO LARGE"}
                    val clip=VoiceClip.decode(envelope.payload)
                    require(clip.codec==VoiceClip.CODEC_OPUS_16K_MONO&&clip.frameMs==20.toUByte()){"UNSUPPORTED VOICE FORMAT"}
                    validatePackets(clip.packets)
                    pending+=Arrival.Clip(clip.packets.map{it.copyOf()},envelope.payload.size)
                    pendingBytes+=envelope.payload.size
                }
                MessageType.PRESET->{
                    val preset=TextPreset.decode(envelope.payload)
                    if(preset.urgent){queue.enqueueSpeech(preset.spokenText,true);return}
                    pending+=Arrival.Preset(preset.spokenText)
                }
                else->return
            }
        }catch(error:Exception){onError(error.message?:"INVALID VOICE MESSAGE");notifyIdle(token);return}
        var dropped=false
        while(pending.size>MAX_PENDING||pendingBytes>MAX_PENDING.toLong()*maxPayload) {
            remove(pending.first());dropped=true
        }
        if(dropped)onError("VOICE QUEUE FULL · OLDEST PENDING DROPPED")
        if(!closed&&generation==token)drive(token)
    }
    private fun drive(token:Long) {
        if(worker!=null)return
        val next=work.launch(start=CoroutineStart.LAZY) {
            try {
                while(!closed&&generation==token&&pending.isNotEmpty()) {
                    val arrival=pending.first()
                    when(arrival) {
                        is Arrival.Preset->{remove(arrival);queue.enqueueSpeech(arrival.text)}
                        is Arrival.Clip->{
                            val samples=try{codec.decode(arrival.packets)}
                            catch(cancelled:CancellationException){throw cancelled}
                            catch(error:Exception){
                                if(generation==token&&pending.contains(arrival)) {
                                    remove(arrival);onError(error.message?:"VOICE DECODE FAILED")
                                }
                                continue
                            }
                            ensureActive()
                            if(closed||generation!=token)return@launch
                            if(pending.contains(arrival)) {
                                remove(arrival)
                                if(samples.isEmpty()||samples.size>MAX_DECODED_SAMPLES||samples.any{!it.isFinite()})onError("INVALID DECODED VOICE")
                                else queue.enqueueClip(samples)
                            }
                        }
                    }
                }
            }finally{if(generation==token){worker=null;notifyIdle(token)}}
        }
        worker=next;next.start()
    }
    private fun notifyIdle(token:Long) {
        if(!closed&&generation==token&&loopEpoch!=null&&isPlaybackIdle)onPlaybackIdle()
    }
    private fun remove(item:Arrival){if(pending.remove(item)&&item is Arrival.Clip)pendingBytes-=item.bytes}
    suspend fun sendRecorded(epoch:Long,packets:List<ByteArray>) {
        if(closed||loopEpoch!=epoch)return
        val token=generation
        try {
            validatePackets(packets)
            val owned=packets.map{it.copyOf()}
            require(VoiceClip(packets=owned).encoded().size<=maxPayload){"VOICE PAYLOAD TOO LARGE"}
            val result=broadcastVoice(owned)
            currentCoroutineContext().ensureActive()
            if(!closed&&generation==token&&loopEpoch==epoch){onSent(owned.size,result);if(!closed&&generation==token&&loopEpoch==epoch&&result.delivered==0)earcons.play(Earcon.Error)}
        }catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){if(!closed&&generation==token){
            onError(error.message?:"VOICE SEND FAILED")
            if(!closed&&generation==token)earcons.play(Earcon.Error)
        }}
    }
    fun presetResult(result:BroadcastResult?) {
        if(!closed&&loopEpoch!=null)earcons.play(if(result!=null&&result.delivered>0)Earcon.Sent else Earcon.Error)
    }
    fun rosterChanged(nodes:Set<NodeId>) {
        if(closed||loopEpoch==null)return
        val next=nodes.filterTo(linkedSetOf()){it!=ourNode}
        val joined=next-members;val lost=members-next
        members=next
        val token=generation
        if(joined.isNotEmpty())earcons.play(Earcon.MemberJoin)
        if(!closed&&generation==token&&lost.isNotEmpty())earcons.play(Earcon.MemberLost)
    }
    fun focusChanged(change:FocusChange,onRecordingInterrupted:()->Unit={}) {
        if(closed||loopEpoch==null)return
        val token=generation
        fun valid()=!closed&&loopEpoch!=null&&generation==token
        when(change) {
            FocusChange.Gain->queue.resumeAfterFocus()
            FocusChange.LossTransient,FocusChange.LossCanDuck->{queue.suspendForFocus();if(valid())earcons.stop();if(valid())onRecordingInterrupted()}
            FocusChange.LossPermanent->{queue.permanentFocusLoss();if(valid())earcons.stop();if(valid())onRecordingInterrupted()}
        }
    }
    fun stop(){val token=++generation;reset(token)}
    private fun reset(token:Long){members=emptySet();loopEpoch=null;ourNode=null;worker?.cancel();worker=null;pending.clear();pendingBytes=0
        cancelRecording();if(generation!=token)return
        queue.permanentFocusLoss();if(generation!=token)return
        earcons.stop()
    }
    override fun close(){if(closed)return;closed=true;stop();job.cancel()}
    private fun validatePackets(packets:List<ByteArray>) {
        require(packets.isNotEmpty()&&packets.size<=502&&packets.all{it.isNotEmpty()&&it.size<=65535&&OpusToc.isTwentyMsSingleFrame(it[0])}){"INVALID OPUS PACKETS"}
    }
    suspend fun awaitClosed(){job.join()}
    companion object {const val MAX_PENDING=40;const val MAX_DECODED_SAMPLES=161280}
}
