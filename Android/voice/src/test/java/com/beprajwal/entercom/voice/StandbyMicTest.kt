package com.beprajwal.entercom.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class FakeStandbyInput:StandbyInput {
    var starts=0;var stops=0;var refuse=false;var active=false
    var epoch=0L;var ring:InputRing?=null;var listener:((InputStatus)->Unit)?=null
    var refresh:()->Unit={}
    override fun start(ring:InputRing,captureEpoch:Long,onStatus:(InputStatus)->Unit){
        if(refuse)throw IllegalStateException("MIC ERROR")
        starts++;this.ring=ring;epoch=captureEpoch;listener=onStatus;active=true;emit(InputAvailability.Active)
    }
    fun emit(value:InputAvailability,frame:Long=ring?.written?:0,reason:String?=null){listener?.invoke(InputStatus(epoch,value,frame,reason))}
    override fun stop(){if(active)stops++;active=false}
    override fun refreshStatus()=refresh()
}
@OptIn(ExperimentalCoroutinesApi::class)
class StandbyMicTest {
    private fun TestScope.mic(input:FakeStandbyInput,ring:InputRing=InputRing())=StandbyMic(input,ring,scope=this,ownerDispatcher=StandardTestDispatcher(testScheduler))
    @Test fun offByDefaultAndRunsOnlyWhileWantedWithoutRepeatedStarts()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{assertEquals(MicState.Off,mic.state.value);assertFalse(mic.isLive);mic.setWanted(true);runCurrent();assertTrue(mic.isLive)
            mic.setWanted(true);assertEquals(1,input.starts);mic.setWanted(false);assertEquals(MicState.Off,mic.state.value);assertFalse(input.active)
        }finally{mic.close()}
    }
    @Test fun clipUsesPrerollCapAndTapSkipAndEndsOnce()=runTest {
        val input=FakeStandbyInput();val mic=mic(input,InputRing(3.0,.1,1.0))
        try{assertFalse(mic.beginClip());mic.setWanted(true);runCurrent();mic.ring.append(FloatArray(3200){1f});assertTrue(mic.beginClip())
            mic.ring.append(FloatArray(8000){2f});val clip=mic.endClip()!!;assertEquals(9600,clip.size);assertTrue(clip.take(1600).all{it==1f});assertNull(mic.endClip())
            assertTrue(mic.beginClip());mic.ring.append(FloatArray(32000){3f});assertEquals(16000,mic.endClip()!!.size)
            assertTrue(mic.beginClip());mic.ring.append(FloatArray(4000){4f});assertEquals(4600,mic.endClip(skipAfterTap=1000)!!.size)
        }finally{mic.close()}
    }
    @Test fun pauseReasonsAreSetsAndAllMustLiftBeforeWantedInputRestarts()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.pause(MicPause.Reconfigure);mic.setWanted(true);assertEquals(0,input.starts)
            mic.pause(MicPause.CommandWindow);mic.pause(MicPause.CommandWindow);mic.resume(MicPause.Reconfigure);assertEquals(0,input.starts)
            mic.resume(MicPause.CommandWindow);runCurrent();assertTrue(mic.isLive);assertEquals(1,input.starts)
            mic.pause(MicPause.MediaReset);assertEquals(MicState.Paused,mic.state.value);assertFalse(mic.beginClip())
            mic.resume(MicPause.MediaReset);runCurrent();mic.resume(MicPause.MediaReset);assertEquals(2,input.starts)
        }finally{mic.close()}
    }
    @Test fun interruptionWhileOffIsNotLatchedAndForegroundRetryRecoversOnce()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.interruptionBegan();mic.setWanted(true);runCurrent();assertTrue(mic.isLive)
            mic.ring.append(FloatArray(5000){1f});mic.beginClip();mic.interruptionBegan();assertEquals(MicState.Interrupted,mic.state.value)
            assertNotNull(mic.endClip());mic.setWanted(true);assertEquals(1,input.starts)
            mic.setWanted(true,retry=true);runCurrent();assertTrue(mic.isLive);assertEquals(2,input.starts)
            mic.interruptionEnded();assertEquals(2,input.starts);mic.setWanted(false);mic.interruptionBegan();mic.setWanted(true);runCurrent();assertTrue(mic.isLive)
        }finally{mic.close()}
    }
    @Test fun failedStartRetriesOnlyOnExplicitRecoveryAndRecoverIsReentrantSafe()=runTest {
        val input=FakeStandbyInput();input.refuse=true;lateinit var mic:StandbyMic
        mic=StandbyMic(input,scope=this,ownerDispatcher=StandardTestDispatcher(testScheduler),onState={if(it==MicState.Running)mic.recover()})
        try{mic.setWanted(true);assertTrue(mic.state.value is MicState.Failed);input.refuse=false;mic.setWanted(true);assertEquals(0,input.starts)
            mic.setWanted(true,retry=true);runCurrent();assertEquals(1,input.starts);mic.recover();assertEquals(1,input.starts)
        }finally{mic.close()}
    }
    @Test fun preRollCannotBridgeRestartAndTurningOffAbandonsCut()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.setWanted(true);runCurrent();mic.ring.append(FloatArray(8000){9f});mic.pause(MicPause.CommandWindow);mic.resume(MicPause.CommandWindow);runCurrent()
            mic.ring.append(FloatArray(400){1f});assertTrue(mic.beginClip());assertEquals(8000L,mic.clip!!.start)
            mic.ring.append(FloatArray(8000){2f});assertFalse(mic.endClip()!!.any{it==9f})
            mic.beginClip();mic.setWanted(false);assertNull(mic.endClip());mic.pause(MicPause.CommandWindow);mic.resume(MicPause.CommandWindow);assertEquals(2,input.starts)
        }finally{mic.close()}
    }
    @Test fun ownSpeakerTimelineUsesAudioFramesAndClampedRingPieceStarts()=runTest {
        val input=FakeStandbyInput();val mic=mic(input,InputRing(6.0,.1,10.0))
        try{mic.setWanted(true);runCurrent();mic.ring.append(FloatArray(16000));mic.beginClip();mic.ring.append(FloatArray(16000){1f})
            mic.noteOwnAudio(true);mic.ring.append(FloatArray(8000){5f});mic.noteOwnAudio(false);mic.ring.append(FloatArray(24000){1f})
            val clip=mic.endClip()!!;assertEquals(29600,clip.size);assertFalse(clip.any{it==5f})
        }finally{mic.close()}
    }
    @Test fun rapidSilenceAndActiveDeliverEveryTransitionBeforeConflatedFlowAndDoNotRestartPtt()=runTest {
        val input=FakeStandbyInput();val mic=mic(input);val events=mutableListOf<InputStatus>()
        val observing=mic.observeStatus(events::add)
        try{mic.setWanted(true);runCurrent();mic.ring.append(FloatArray(4800));mic.beginClip()
            input.emit(InputAvailability.Silenced);input.emit(InputAvailability.Active);runCurrent()
            assertEquals(listOf(InputAvailability.Silenced,InputAvailability.Active),events.takeLast(2).map{it.availability})
            assertTrue(mic.isLive);assertEquals(1,input.starts)
        }finally{observing.close();mic.close()}
    }
    @Test fun preflightSilenceIsReducedBeforeBeginClipAndStaleEpochCannotRecoverReplacement()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.setWanted(true);runCurrent();input.refresh={input.emit(InputAvailability.Silenced)};assertFalse(mic.beginClip());runCurrent()
            val old=input.listener!!;val epoch=input.epoch;mic.setWanted(false);input.refresh={};mic.setWanted(true);runCurrent()
            old(InputStatus(epoch,InputAvailability.Silenced,0));runCurrent();assertTrue(mic.isLive)
            mic.close();old(InputStatus(epoch,InputAvailability.Active,0));runCurrent();assertEquals(MicState.Off,mic.state.value)
        }finally{mic.close()}
    }
    @Test fun pollFallbackFindsOwnAudioAndCancelsAfterCut()=runTest {
        val input=FakeStandbyInput();val mic=mic(input);var playing=false;var polls=0
        mic.isOwnAudioPlaying={polls++;playing}
        try{mic.setWanted(true);runCurrent();mic.beginClip();mic.ring.append(FloatArray(16000));playing=true;advanceTimeBy(51);runCurrent()
            mic.ring.append(FloatArray(8000){5f});playing=false;advanceTimeBy(50);runCurrent();mic.ring.append(FloatArray(16000){1f})
            assertFalse(mic.endClip()!!.any{it==5f});val count=polls;advanceTimeBy(100);runCurrent();assertEquals(count,polls)
        }finally{mic.close()}
    }
    @Test fun stoppedEngineGetsOneBoundedRecoveryAndPermissionNeverLoops()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.setWanted(true);runCurrent();input.emit(InputAvailability.Unavailable,reason="CAPTURE DEAD_OBJECT");runCurrent();assertEquals(2,input.starts);assertTrue(mic.isLive)
            input.emit(InputAvailability.Unavailable,reason="CAPTURE DEAD_OBJECT");runCurrent();assertEquals(2,input.starts);assertTrue(mic.state.value is MicState.Failed)
            mic.recover();runCurrent();assertEquals(3,input.starts);input.emit(InputAvailability.Unavailable,reason="MIC PERMISSION DENIED");runCurrent();assertEquals(3,input.starts)
        }finally{mic.close()}
    }

    @Test fun synchronousOffOrCloseFromStateCallbackCannotContinueOldStart()=runTest {
        for(close in listOf(false,true)){
            val input=FakeStandbyInput();lateinit var mic:StandbyMic
            mic=StandbyMic(input,scope=this,ownerDispatcher=UnconfinedTestDispatcher(testScheduler),onState={
                if(it==MicState.Paused){if(close)mic.close() else mic.setWanted(false)}
            })
            try{mic.setWanted(true);runCurrent();assertEquals(0,input.starts);assertEquals(MicState.Off,mic.state.value)
                assertEquals(InputAvailability.Stopped,mic.inputStatus.value.availability)
            }finally{mic.close()}
        }
    }
    @Test fun synchronousPauseFromRunningCallbackCannotPublishStaleActiveStatus()=runTest {
        val input=FakeStandbyInput();lateinit var mic:StandbyMic
        mic=StandbyMic(input,scope=this,ownerDispatcher=UnconfinedTestDispatcher(testScheduler),onState={if(it==MicState.Running)mic.pause(MicPause.CommandWindow)})
        try{mic.setWanted(true);runCurrent();assertFalse(mic.isLive);assertFalse(input.active)
            assertEquals(InputAvailability.Stopped,mic.inputStatus.value.availability);assertEquals(MicState.Paused,mic.state.value)
        }finally{mic.close()}
    }

    @Test fun retainedRingPieceUsesItsClampedStartForSpeakerRemoval()=runTest {
        val input=FakeStandbyInput();val mic=mic(input,InputRing(1.0,.3,10.0))
        try{mic.setWanted(true);runCurrent();mic.ring.append(FloatArray(16000));mic.beginClip()
            mic.ring.append(FloatArray(32000));mic.noteOwnAudio(true);mic.ring.append(FloatArray(8000){9f})
            mic.noteOwnAudio(false);mic.ring.append(FloatArray(8000){1f})
            assertEquals(0,mic.endClip()!!.size)
        }finally{mic.close()}
    }

    @Test fun silencedRecorderStaysMonitoredDuringForegroundRetryUntilItsOwnUnsilence()=runTest {
        val input=FakeStandbyInput();val mic=mic(input)
        try{mic.setWanted(true);runCurrent();input.emit(InputAvailability.Silenced);runCurrent()
            mic.setWanted(true,retry=true);runCurrent();assertEquals(1,input.starts);assertTrue(input.active);assertFalse(mic.isLive)
            input.emit(InputAvailability.Active);runCurrent();assertTrue(mic.isLive);assertEquals(1,input.starts)
        }finally{mic.close()}
    }

}
