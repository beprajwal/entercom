package com.beprajwal.entercom.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRecorderTest {
    private class Codec:CodecPort {
        var encoded=mutableListOf<FloatArray>();var fail=false;var before:suspend()->Unit={}
        override suspend fun encode(samples:FloatArray):List<ByteArray>{encoded+=samples.copyOf();before();if(fail)throw IllegalStateException("encoder failed");return listOf(byteArrayOf(1))}
        override suspend fun decode(packets:List<ByteArray>)=FloatArray(0)
    }
    private class Rig(val input:FakeStandbyInput,val mic:StandbyMic,val recorder:VoiceRecorder,val codec:Codec,val clips:MutableList<Pair<Long,List<ByteArray>>>) {
        fun close(){recorder.close();mic.close()}
    }
    private fun TestScope.rig(standby:Boolean=true,capable:Boolean=true,permission:Boolean=true,immediate:Boolean=false,ring:InputRing=InputRing(),feedback:(Earcon)->Unit={}):Rig {
        val input=FakeStandbyInput();val dispatcher=if(immediate)UnconfinedTestDispatcher(testScheduler) else StandardTestDispatcher(testScheduler)
        val mic=StandbyMic(input,ring,scope=this,ownerDispatcher=dispatcher);val codec=Codec();val clips=mutableListOf<Pair<Long,List<ByteArray>>>()
        val recorder=VoiceRecorder(this,mic,codec,{VoiceCapability(true,capable,if(capable)null else "VOICE SEND UNSUPPORTED")},{epoch,packets->clips+=epoch to packets},canRecord={permission},onFeedback=feedback,ownerDispatcher=dispatcher)
        if(standby){mic.setWanted(true);runCurrent()}
        return Rig(input,mic,recorder,codec,clips)
    }
    @Test fun retainedMinimumIsExactly4800IncludingPrerollAndShorterDrops()=runTest {
        for(count in listOf(4799,4800)){
            val r=rig();try{r.mic.ring.append(FloatArray(1000){1f});r.recorder.start(3);r.mic.ring.append(FloatArray(count-1000){2f});r.recorder.stopAndSend(3);runCurrent()
                assertEquals(if(count==4800)1 else 0,r.clips.size);if(count==4800)assertEquals(4800,r.codec.encoded.single().size)
                assertEquals(TalkState.Idle,r.recorder.state.value)
            }finally{r.close()}
        }
    }
    @Test fun duplicatePressReleaseCapAndInterruptionCanRetireOnlyOneToken()=runTest {
        val r=rig();try{r.recorder.start(4);r.recorder.start(4);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(4)
            r.recorder.onInterruption(4);r.recorder.stopAndSend(4);advanceTimeBy(10001);runCurrent();assertEquals(1,r.clips.size);assertEquals(1,r.codec.encoded.size)
        }finally{r.close()}
    }
    @Test fun frameCapIncludesPrerollAndWallTimerExitsIfInputStalls()=runTest {
        val r=rig();try{r.mic.ring.append(FloatArray(4800));r.recorder.start(1);r.mic.ring.append(FloatArray(200000));advanceTimeBy(9701);runCurrent()
            assertEquals(160000,r.codec.encoded.single().size);assertEquals(1,r.clips.size)
            r.recorder.start(1);advanceTimeBy(9701);runCurrent();assertEquals(TalkState.Idle,r.recorder.state.value)
        }finally{r.close()}
    }
    @Test fun noSamplesNeverBecomeWallTimeAudioAndCancelledCutNeverSends()=runTest {
        val r=rig();try{r.recorder.start(1);advanceTimeBy(10001);runCurrent();assertTrue(r.clips.isEmpty())
            r.recorder.start(1);r.mic.ring.append(FloatArray(8000));r.recorder.cancel();r.recorder.stopAndSend(1);runCurrent();assertTrue(r.clips.isEmpty())
        }finally{r.close()}
    }
    @Test fun permissionAndCodecDisableWithoutStartingTemporaryCapture()=runTest {
        for(permission in listOf(false,true)){
            val r=rig(standby=false,capable=!permission,permission=permission)
            try{r.recorder.start(1);runCurrent();assertTrue(r.recorder.state.value is TalkState.Disabled);assertEquals(0,r.input.starts);assertTrue(r.clips.isEmpty())}finally{r.close()}
        }
    }
    @Test fun temporaryInputWaitsForActiveThenStopsAfterCutWithoutChangingStandbyPreference()=runTest {
        val r=rig(standby=false)
        try{r.recorder.start(1);runCurrent();assertTrue(r.recorder.state.value is TalkState.Recording);assertEquals(1,r.input.starts)
            r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent();assertEquals(1,r.clips.size);assertFalse(r.input.active);assertFalse(r.mic.isWanted)
        }finally{r.close()}
    }
    @Test fun releaseBeforeTemporaryInputBecomesActiveCannotStartLateRecording()=runTest {
        val r=rig(standby=false)
        try{r.recorder.start(1);r.recorder.stopAndSend(1);runCurrent();assertEquals(TalkState.Idle,r.recorder.state.value);assertTrue(r.clips.isEmpty());assertFalse(r.input.active)}finally{r.close()}
    }
    @Test fun encoderFailureReturnsIdleWithReasonAndCancellationShowsNoFailure()=runTest {
        val r=rig();try{r.codec.fail=true;r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent()
            assertEquals(TalkState.Idle,r.recorder.state.value);assertEquals("encoder failed",r.recorder.lastError.value);assertTrue(r.clips.isEmpty())
            r.codec.fail=false;r.codec.before={throw CancellationException()};r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent()
            assertEquals(TalkState.Idle,r.recorder.state.value);assertNull(r.recorder.lastError.value)
        }finally{r.close()}
    }
    @Test fun oldLoopNonCooperativeEncoderCannotDeliverIntoNewEpochOrOverwriteNewState()=runTest {
        val r=rig();val release=CompletableDeferred<Unit>()
        try{r.codec.before={withContext(NonCancellable){release.await()}};r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent()
            assertEquals(TalkState.Encoding(1),r.recorder.state.value);r.recorder.cancel();r.codec.before={};r.recorder.start(2)
            release.complete(Unit);runCurrent();assertTrue(r.recorder.state.value is TalkState.Recording);assertTrue(r.clips.isEmpty())
            r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(2);runCurrent();assertEquals(listOf(2L),r.clips.map{it.first})
        }finally{release.complete(Unit);r.close()}
    }
    @Test fun silenceFinalizesFromFrozenObservedFrameDespiteLaterAppendAndRapidRecovery()=runTest {
        val r=rig();try{r.recorder.start(1);r.mic.ring.append(FloatArray(4800){1f});r.input.emit(InputAvailability.Silenced,4800)
            r.mic.ring.append(FloatArray(1000){9f});r.input.emit(InputAvailability.Active);runCurrent()
            assertEquals(4800,r.codec.encoded.single().size);assertFalse(r.codec.encoded.single().any{it==9f});assertEquals(1,r.clips.size)
            assertEquals(TalkState.Idle,r.recorder.state.value);assertTrue(r.mic.isLive)
            r.input.emit(InputAvailability.Silenced);r.recorder.stopAndSend(1);runCurrent();assertEquals(1,r.clips.size)
        }finally{r.close()}
    }
    @Test fun silencedShortCutDropsAndStaleStatusAfterCancelCannotSend()=runTest {
        val r=rig();try{r.recorder.start(1);r.mic.ring.append(FloatArray(4799));r.input.emit(InputAvailability.Silenced);runCurrent();assertTrue(r.clips.isEmpty())
            r.input.emit(InputAvailability.Active);runCurrent();r.recorder.start(2);r.mic.ring.append(FloatArray(4800));r.recorder.cancel();r.input.emit(InputAvailability.Unavailable);runCurrent();assertTrue(r.clips.isEmpty())
        }finally{r.close()}
    }
    @Test fun ownSpeakerAudioIsRemovedBeforeMinimumAndObservedCutUsesClampedPieces()=runTest {
        val r=rig();try{r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.mic.noteOwnAudio(true);r.mic.ring.append(FloatArray(8000){9f});r.mic.noteOwnAudio(false)
            r.recorder.stopAndSend(1);runCurrent();assertTrue(r.clips.isEmpty())
        }finally{r.close()}
    }
    @Test fun explicitCallAndSilenceAndReleaseRaceShareRetirementAndKeepMinimum()=runTest {
        val r=rig();try{r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.onInterruption(1);r.input.emit(InputAvailability.Silenced);r.recorder.stopAndSend(1);runCurrent();assertEquals(1,r.clips.size)}finally{r.close()}
    }
    @Test fun earconPrefixUsesCeilAndNeverInventsNegativeFrames() {
        assertEquals(0,VoiceRecorder.earconSamples(Earcon.ListenOpen,0.0,10.0))
        val duration=EarconSynth.targetDuration(Earcon.ListenOpen)
        assertEquals(kotlin.math.ceil((duration+.15)*16000).toLong(),VoiceRecorder.earconSamples(Earcon.ListenOpen,1.0,1.0))
    }
    @Test fun synchronousEncodeAndDeliveryPermitASecondClipOnImmediateOwner()=runTest {
        val r=rig(immediate=true)
        try{repeat(2){r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1)}
            assertEquals(2,r.clips.size);assertEquals(TalkState.Idle,r.recorder.state.value)
        }finally{r.close()}
    }
    @Test fun recorderTenSecondLimitAppliesEvenIfInjectedRingCanRetainLonger()=runTest {
        val r=rig(ring=InputRing(30.0,.3,20.0))
        try{r.recorder.start(1);r.mic.ring.append(FloatArray(200000));r.recorder.stopAndSend(1);runCurrent()
            assertEquals(160000,r.codec.encoded.single().size)
        }finally{r.close()}
    }

    @Test fun cancellingSynchronouslyFromStartingStateCannotStartTemporaryCapture()=runTest {
        val input=FakeStandbyInput();val d=UnconfinedTestDispatcher(testScheduler)
        val mic=StandbyMic(input,scope=this,ownerDispatcher=d);lateinit var recorder:VoiceRecorder
        recorder=VoiceRecorder(this,mic,Codec(),{VoiceCapability(true,true,null)},{_,_->},onState={
            if(it==TalkState.Disabled("MIC STARTING"))recorder.cancel()
        },ownerDispatcher=d)
        try{recorder.start(1);assertEquals(0,input.starts);assertEquals(TalkState.Idle,recorder.state.value)}finally{recorder.close();mic.close()}
    }

    @Test fun shutdownWaitsForCancelledCodecFinallyBeforeDispatcherCanClose()=runTest {
        val r=rig();val cleaning=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        r.codec.before={try{awaitCancellation()}finally{withContext(NonCancellable){cleaning.complete(Unit);release.await()}}}
        r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent()
        r.recorder.close();runCurrent();assertTrue(cleaning.isCompleted)
        val waiting=async{r.recorder.awaitClosed()};runCurrent();assertFalse(waiting.isCompleted)
        release.complete(Unit);runCurrent();waiting.await();r.mic.close()
    }

    @Test fun feedbackOpensOnArmingRogersBeforeEncodingAndErrorsOnlyForDiscardedRelease()=runTest {
        val cues=mutableListOf<Earcon>();val r=rig(ring=InputRing(preRollSeconds=0.0),feedback=cues::add)
        val wait=CompletableDeferred<Unit>();r.codec.before={wait.await()}
        r.recorder.start(1);assertEquals(listOf(Earcon.ListenOpen),cues)
        r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1)
        assertEquals(listOf(Earcon.ListenOpen,Earcon.Roger),cues);runCurrent();assertTrue(r.clips.isEmpty())
        wait.complete(Unit);runCurrent();r.recorder.start(1);r.recorder.cancel()
        assertEquals(listOf(Earcon.ListenOpen,Earcon.Roger,Earcon.ListenOpen),cues)
        r.recorder.start(1);r.recorder.stopAndSend(1)
        assertEquals(listOf(Earcon.ListenOpen,Earcon.Roger,Earcon.ListenOpen,Earcon.ListenOpen,Earcon.Error),cues);r.close()
    }

    @Test fun encodingFailureGetsOneErrorCueAndCancellationGetsNone()=runTest {
        val cues=mutableListOf<Earcon>();val r=rig(ring=InputRing(preRollSeconds=0.0),feedback=cues::add)
        r.codec.fail=true;r.recorder.start(1);r.mic.ring.append(FloatArray(4800));r.recorder.stopAndSend(1);runCurrent()
        assertEquals(listOf(Earcon.ListenOpen,Earcon.Roger,Earcon.Error),cues)
        r.recorder.start(1);r.recorder.cancel();runCurrent()
        assertEquals(1,cues.count{it==Earcon.Error});r.close()
    }

}
