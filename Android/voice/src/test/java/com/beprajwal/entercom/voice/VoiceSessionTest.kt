package com.beprajwal.entercom.voice

import com.beprajwal.entercom.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionTest {
    private class Rig(val scope:TestScope) {
        val output=FakeAudioOutput()
        val errors=mutableListOf<String>()
        val pending=ArrayDeque<CompletableDeferred<FloatArray>>()
        var decodes=0
        var idles=0
        val codec=object:CodecPort {
            override suspend fun encode(samples:FloatArray)=listOf(byteArrayOf(0x48))
            override suspend fun decode(packets:List<ByteArray>):FloatArray {
                decodes++;return if(pending.isEmpty())FloatArray(packets[0][1].toInt()) else pending.removeFirst().await()
            }
        }
        val queue=PlaybackQueue(output)
        val playedCues=mutableListOf<Earcon>()
        var cuePlays=0
        var onSentHook:()->Unit={}
        var onCancelHook:()->Unit={}
        val cues=EarconPlayer(object:EarconOutput {
            override fun play(samples:FloatArray,onComplete:(PlaybackOutcome)->Unit){cuePlays++;playedCues+=Earcon.entries.first{EarconSynth.samples(it).contentEquals(samples)};onComplete(PlaybackOutcome.NaturalEnd)}
            override fun stop(){}
        })
        var broadcasts=0;var failSend=false;val sent=mutableListOf<BroadcastResult>();var cancelled=0
        val session=VoiceSession(scope,codec,queue,cues,{broadcasts++;if(failSend)error("transport");BroadcastResult(7u,0,0)},
            {_,result->sent+=result;onSentHook()},errors::add,{cancelled++;onCancelHook()},onPlaybackIdle={idles++})
        fun start(epoch:Long=1){session.startLoop(epoch,NodeId(1u))}
        fun clip(n:Int=10,sender:ULong=2u,codec:UByte=1u,frame:UByte=20u)=receive(MessageType.VOICE_CLIP,VoiceClip(codec,frame,listOf(byteArrayOf(0x48,n.toByte()))).encoded(),sender)
        fun preset(text:String,urgent:Boolean=false)=receive(MessageType.PRESET,TextPreset(text,urgent).payload)
        fun receive(type:MessageType,payload:ByteArray,sender:ULong=2u){session.receive(Envelope(type,msgId=9u,senderId=NodeId(sender),timestampMillis=0u,payload=payload))}
    }
    @Test fun receivedClipDecodesAndOwnReplayedEnvelopeNeverPlays()=runTest {
        val r=Rig(this);r.start();r.clip(sender=1u);runCurrent();assertEquals(0,r.decodes)
        r.clip();runCurrent();assertEquals(listOf("clip10@0"),r.output.log);r.session.close()
    }
    @Test fun normalPresetWaitsForDecodeButUrgentBypassesBarrier()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();runCurrent()
        r.preset("REGROUP");r.preset("HAZARD",true)
        assertEquals(listOf("say:Hazard"),r.output.log)
        wait.complete(FloatArray(10));runCurrent();r.output.finishCurrent()
        assertEquals("clip10@0",r.output.log.last());r.output.finishCurrent()
        assertEquals("say:Regroup",r.output.log.last());r.session.close()
    }
    @Test fun singleDecodeWorkerKeepsClipOrder()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip(10);r.clip(20);runCurrent()
        assertEquals(1,r.decodes);wait.complete(FloatArray(10));runCurrent();assertEquals(2,r.decodes)
        r.output.finishCurrent();assertEquals("clip20@0",r.output.log.last());r.session.close()
    }
    @Test fun decodeFailureReleasesNormalPresetBarrier()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();r.preset("REGROUP");runCurrent()
        wait.completeExceptionally(IllegalStateException("bad clip"));runCurrent()
        assertEquals(listOf("say:Regroup"),r.output.log);assertEquals(1,r.errors.size);r.session.close()
    }
    @Test fun oldLoopDecodeCannotPlayIntoReplacement()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();runCurrent()
        r.start(2);wait.complete(FloatArray(10));runCurrent();assertTrue(r.output.log.isEmpty());r.session.close()
    }
    @Test fun invalidFormatNeverReachesDecoder()=runTest {
        val r=Rig(this);r.start();r.clip(codec=2u);r.clip(frame=40u);runCurrent()
        assertEquals(0,r.decodes);assertEquals(2,r.errors.size);r.session.close()
    }
    @Test fun sendUsesActualBroadcastResultAndNeverLocalPlayback()=runTest {
        val r=Rig(this);r.start();r.session.sendRecorded(1,listOf(byteArrayOf(0x48)));runCurrent()
        assertEquals(listOf(BroadcastResult(7u,0,0)),r.sent);assertTrue(r.output.log.isEmpty());r.session.close()
    }
    @Test fun failedBroadcastHasNoSentSuccessAndOldEpochDoesNotSend()=runTest {
        val r=Rig(this);r.start();r.failSend=true;r.session.sendRecorded(1,listOf(byteArrayOf(0x48)))
        r.session.sendRecorded(0,listOf(byteArrayOf(0x48)));assertTrue(r.sent.isEmpty());assertEquals(1,r.broadcasts)
        assertEquals(1,r.errors.size);r.session.close()
    }
    @Test fun pendingBoundDropsOldestAndUrgentStillAdmittedOnce()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();runCurrent()
        repeat(45){r.preset("REGROUP")};assertTrue(r.session.pendingCount<=40)
        r.preset("HAZARD",true);assertEquals(1,r.output.log.count{it=="say:Hazard"})
        wait.complete(FloatArray(10));runCurrent();assertTrue(r.session.pendingCount<=40);assertTrue(r.errors.isNotEmpty());r.session.close()
    }
    @Test fun stopCancelsRecorderFlushesAndIgnoresArrivals()=runTest {
        val r=Rig(this);r.start();r.clip();runCurrent();r.session.stop();r.clip();runCurrent()
        assertTrue(r.queue.isIdle);assertTrue(r.cancelled>0);assertEquals(1,r.decodes);r.session.close()
    }
    @Test fun sentCallbackSwitchCannotPlayOldSentCue()=runTest {
        val r=Rig(this);r.start();r.onSentHook={r.start(2)}
        r.session.sendRecorded(1,listOf(byteArrayOf(0x48)))
        assertEquals(0,r.cuePlays);r.session.close()
    }
    @Test fun cancellationCallbackReplacementCannotHaveItsQueueFlushedByOldReset()=runTest {
        val r=Rig(this);r.start();var once=true
        r.onCancelHook={if(once){once=false;r.start(2);r.queue.enqueueClip(FloatArray(20))}}
        r.session.stop();assertFalse(r.queue.isIdle);assertEquals("clip20@0",r.output.log.last());r.session.close()
    }
    @Test fun focusPauseCallbackReplacementCannotInterruptNewRecorder()=runTest {
        val r=Rig(this);r.start();r.clip();runCurrent();var interrupted=0
        r.output.onPause={r.output.onPause=null;r.start(2)}
        r.session.focusChanged(FocusChange.LossTransient){interrupted++}
        assertEquals(0,interrupted);r.session.close()
    }

    @Test fun shutdownWaitsForCancelledDecodeFinallyBeforeDispatcherCanClose()=runTest {
        val queue=PlaybackQueue(FakeAudioOutput());val cleaning=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val codec=object:CodecPort {
            override suspend fun encode(samples:FloatArray)=emptyList<ByteArray>()
            override suspend fun decode(packets:List<ByteArray>):FloatArray {
                try{awaitCancellation()}finally{withContext(NonCancellable){cleaning.complete(Unit);release.await()}}
            }
        }
        val cues=EarconPlayer(object:EarconOutput {override fun play(samples:FloatArray,onComplete:(PlaybackOutcome)->Unit){};override fun stop(){}})
        val session=VoiceSession(this,codec,queue,cues,{BroadcastResult(1u,0,0)})
        session.startLoop(1,NodeId(1u));session.receive(Envelope(MessageType.VOICE_CLIP,msgId=2u,senderId=NodeId(2u),timestampMillis=0u,
            payload=VoiceClip(packets=listOf(byteArrayOf(0x48))).encoded()));runCurrent()
        session.close();runCurrent();assertTrue(cleaning.isCompleted)
        val waiting=async{session.awaitClosed()};runCurrent();assertFalse(waiting.isCompleted)
        release.complete(Unit);runCurrent();waiting.await()
    }

    @Test fun presetCueMatchesActualTransportAcceptanceAndNeverInventsSuccess()=runTest {
        val r=Rig(this);r.start()
        r.session.presetResult(BroadcastResult(1u,2,1));r.session.presetResult(BroadcastResult(2u,0,0));r.session.presetResult(null)
        assertEquals(listOf(Earcon.Sent,Earcon.Error,Earcon.Error),r.playedCues)
        r.session.stop();r.session.presetResult(BroadcastResult(3u,1,1));assertEquals(3,r.playedCues.size);r.session.close()
    }
    @Test fun membershipCuesFollowSetChangesRatherThanRepeatedPresence()=runTest {
        val r=Rig(this);r.start();r.session.rosterChanged(setOf(NodeId(1u),NodeId(2u)))
        r.session.rosterChanged(setOf(NodeId(2u)));r.session.rosterChanged(setOf(NodeId(2u),NodeId(3u)))
        r.session.rosterChanged(setOf(NodeId(3u)))
        assertEquals(listOf(Earcon.MemberJoin,Earcon.MemberJoin,Earcon.MemberLost),r.playedCues);r.session.close()
    }
    @Test fun ownClipDoesNotPlayPresetSentAndZeroDeliveryOrFailurePlaysError()=runTest {
        val r=Rig(this);r.start();r.session.sendRecorded(1,listOf(byteArrayOf(0x48)))
        r.failSend=true;r.session.sendRecorded(1,listOf(byteArrayOf(0x48)))
        assertEquals(listOf(Earcon.Error,Earcon.Error),r.playedCues);r.session.close()
    }

    @Test fun failedDecodePublishesActualIdleAfterPendingDrain()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();runCurrent()
        assertEquals(0,r.idles);wait.completeExceptionally(IllegalStateException("bad clip"));runCurrent()
        assertEquals(1,r.idles);assertEquals(0,r.session.pendingCount);assertTrue(r.queue.isIdle);r.session.close()
    }
    @Test fun queueIdleDuringLaterDecodeDoesNotAnnounceWholeReceiveLaneIdle()=runTest {
        val r=Rig(this);r.start();r.clip();runCurrent()
        val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.clip();runCurrent()
        r.output.finishCurrent();assertTrue(r.queue.isIdle);assertEquals(1,r.session.pendingCount);assertEquals(0,r.idles)
        wait.completeExceptionally(IllegalStateException("later clip failed"));runCurrent()
        assertEquals(1,r.idles);r.session.close()
    }
    @Test fun retiredDecodeCannotAnnounceReplacementIdle()=runTest {
        val r=Rig(this);val wait=CompletableDeferred<FloatArray>();r.pending+=wait;r.start();r.clip();runCurrent()
        r.start(2);wait.completeExceptionally(IllegalStateException("old clip"));runCurrent()
        assertEquals(0,r.idles);r.session.close()
    }

}
