package com.beprajwal.entercom.locked

import com.beprajwal.entercom.background.MicEligibility
import com.beprajwal.entercom.voice.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LockedNativeArmingTest {
    private class DelayedInput:StandbyInput {
        var emit:()->Unit={}
        override fun start(ring:InputRing,captureEpoch:Long,onStatus:(InputStatus)->Unit) {
            emit={onStatus(InputStatus(captureEpoch,InputAvailability.Active,ring.written))}
        }
        override fun stop()=Unit
    }
    private suspend fun TestScope.checkArming(cancel:LockedAction?) {
        val dispatcher=StandardTestDispatcher(testScheduler)
        val input=DelayedInput();val mic=StandbyMic(input,scope=this,ownerDispatcher=dispatcher)
        var encodes=0;var sends=0
        val codec=object:CodecPort {
            override suspend fun encode(samples:FloatArray):List<ByteArray>{encodes++;return listOf(byteArrayOf(1))}
            override suspend fun decode(packets:List<ByteArray>)=FloatArray(0)
        }
        val recorder=VoiceRecorder(this,mic,codec,{VoiceCapability(true,true,null)},{_,_->sends++},ownerDispatcher=dispatcher)
        val voice=object:LockedVoicePort {
            override val recording get()=recorder.state.value is TalkState.Recording
            override val activeTalk get()=recorder.hasActiveTalk
            override val encoding get()=recorder.state.value is TalkState.Encoding
            override val micRunning get()=mic.isLive
            override fun start(epoch:Long):Boolean {recorder.start(epoch);return recorder.hasActiveTalk}
            override fun stopAndSend(epoch:Long)=recorder.stopAndSend(epoch)
            override fun cancel()=recorder.cancel()
        }
        val ref=SessionRef(SessionKey("arming"),1)
        val context=LockedActionContext(ref,true,emptyList(),1,true,MicEligibility(visible=true,permission=true,sameGeneration=true))
        val events=mutableListOf<LockedEvent>()
        val router=LockedActionRouter({context},voice,{true},{_,_->error("not a preset")},{_,event->events+=event},{0})
        fun request(action:LockedAction)=ActionRequest(ref,action,ActionSource.Activity)
        try {
            val started=router.perform(request(LockedAction.ToggleTalk));runCurrent()
            if(cancel==null) {
                assertEquals(ActionResult.Starting,started)
                assertTrue(recorder.hasActiveTalk);assertFalse(voice.recording);assertTrue(events.isEmpty())
                input.emit();runCurrent();assertTrue(voice.recording)
            } else {
                assertEquals(ActionResult.NotReady,router.perform(request(cancel)))
                assertFalse("accepted startup must be retired",recorder.hasActiveTalk)
                input.emit();runCurrent();mic.ring.append(FloatArray(8000));runCurrent()
                assertFalse(voice.recording);assertEquals(0,encodes);assertEquals(0,sends);assertTrue(events.isEmpty())
            }
        } finally {router.close();recorder.close();mic.close();runCurrent()}
    }
    @Test fun acceptedNativeStartupIsStartingUntilActualInputActive()=runTest {checkArming(null)}
    @Test fun stopRetiresAcceptedStartupBeforeLateNativeActive()=runTest {checkArming(LockedAction.StopTalk)}
    @Test fun secondToggleRetiresAcceptedStartupBeforeLateNativeActive()=runTest {checkArming(LockedAction.ToggleTalk)}
}
