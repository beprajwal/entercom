package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.InputAvailability
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HandsFreeEngineTest {
    @Test fun explicitStopRetiresPendingButtonBeforeLateRecognizerReady()=runTest {
        for(wake in listOf(false,true)) {
            val capture=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>()
            val engine=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,capture,port,{FakeSource()}),
                listOf("HAZARD"),now={0.0},onResult={result,_->results+=result})
            engine.updateReadiness(SpeechModelState.Installed,true,true)
            if(wake)engine.setWakeListening(true)
            engine.openCommandWindow()
            val old=port.callback!!;val session=port.session
            engine.cancelCommandWindow();engine.cancelCommandWindow()
            old(RecognitionEvent.Ready(session));runCurrent()
            assertEquals(listOf(CommandResult.Cancelled),results)
            assertEquals(if(wake)HandsFreeState.WakeListening else HandsFreeState.Idle,engine.state.value)
            assertEquals(if(wake)1 else 0,capture.leases)
            engine.stop()
        }
    }
    @Test fun pendingCancellationCallbackCanOpenReplacementWithoutOldCleanupStoppingIt()=runTest {
        val capture=FakeCapture();val port=FakePort()
        lateinit var engine:HandsFreeEngine
        engine=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,capture,port,{FakeSource()}),
            listOf("HAZARD"),now={0.0},onResult={result,_->if(result==CommandResult.Cancelled)engine.openCommandWindow()})
        engine.updateReadiness(SpeechModelState.Installed,true,true);engine.openCommandWindow()
        val old=port.callback!!;val session=port.session
        engine.cancelCommandWindow()
        assertEquals(2,port.starts);assertEquals(1,capture.leases)
        old(RecognitionEvent.Ready(session));assertEquals(HandsFreeState.Starting,engine.state.value)
        port.event(RecognitionEvent.Ready(port.session))
        assertEquals(HandsFreeState.Listening(ListenTrigger.Button),engine.state.value)
        engine.stop()
    }
    @Test fun missingModelKeepsRequestedIntentButNeverStartsRecognizer()=runTest {
        val c=FakeCapture();val port=FakePort();val p=ListenPipeline(backgroundScope,c,port,{FakeSource()})
        val e=HandsFreeEngine(backgroundScope,p,listOf("HAZARD"),now={testScheduler.currentTime/1000.0})
        e.setWakeListening(true)
        assertTrue(e.requestedWake);assertEquals(0,port.starts);assertFalse(e.actualMicLive)
        assertTrue(e.state.value is HandsFreeState.Suspended)
    }
    @Test fun sameBreathWakePresetSendsOnceAndOldCallbacksCannotSendAfterStop()=runTest {
        val c=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
            now={testScheduler.currentTime/1000.0},onResult={result,_->results+=result})
        e.updateReadiness(SpeechModelState.Installed,true,true)
        e.setWakeListening(true)
        assertEquals(HandsFreeState.Starting,e.state.value)
        port.event(RecognitionEvent.Ready(port.session))
        assertEquals(HandsFreeState.WakeListening,e.state.value)
        repeat(50){c.append(FloatArray(320));runCurrent()}
        val callback=port.callback!!;val session=port.session
        callback(RecognitionEvent.Text(session,"intercom hazard",true,listOf(Part("intercom",0,400),Part("hazard",500,900))))
        assertEquals(listOf(CommandResult.Preset("HAZARD")),results)
        e.stop();callback(RecognitionEvent.Text(session,"intercom hazard",true))
        assertEquals(1,results.size);assertEquals(0,c.leases)
    }
    @Test fun ownDelayedAudioNeverWakesAndButtonSecondPressCancels()=runTest {
        val c=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
            now={testScheduler.currentTime/1000.0},onResult={result,_->results+=result})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.setWakeListening(true);port.event(RecognitionEvent.Ready(port.session))
        e.markOwnAudio(true)
        repeat(50){c.append(FloatArray(320));runCurrent()};e.markOwnAudio(false)
        port.event(RecognitionEvent.Text(port.session,"intercom hazard",true,listOf(Part("intercom",0,400),Part("hazard",500,900))))
        assertTrue(results.isEmpty());assertEquals(HandsFreeState.WakeListening,e.state.value)
        e.toggleCommandWindow();assertTrue(e.state.value is HandsFreeState.Listening)
        e.toggleCommandWindow();assertEquals(listOf(CommandResult.Cancelled),results)
    }
    @Test fun expectedEndRestartsOnceButStopCancelsPendingRetry()=runTest {
        val c=FakeCapture();val port=FakePort()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),now={testScheduler.currentTime/1000.0})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.setWakeListening(true)
        val old=port.callback!!;val session=port.session
        old(RecognitionEvent.Ended(session));old(RecognitionEvent.Ended(session));runCurrent()
        advanceTimeBy(500);runCurrent();assertEquals(2,port.starts)
        port.event(RecognitionEvent.Failed(port.session,FailureKind.Busy));e.stop()
        advanceTimeBy(10000);runCurrent();assertEquals(2,port.starts);assertEquals(HandsFreeState.Idle,e.state.value)
    }
    @Test fun overwrittenWindowReportsFailureAndNeverSendsTruncatedClip()=runTest {
        val c=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>();val errors=mutableListOf<String>()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
            now={testScheduler.currentTime/1000.0},onResult={r,_->results+=r},onClipFailure={errors+=it})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.openCommandWindow();port.event(RecognitionEvent.Ready(port.session))
        repeat(750){c.append(FloatArray(320));runCurrent()}
        port.event(RecognitionEvent.Text(port.session,"the bridge is out",true,listOf(Part("the",0,100),Part("bridge",200,400),Part("is",500,600),Part("out",700,900))))
        advanceTimeBy(1200);runCurrent()
        assertTrue(e.state.value is HandsFreeState.Failed)
        assertEquals(listOf("COMMAND AUDIO OVERWRITTEN"),errors)
        assertTrue(results.none{it is CommandResult.Clip})
        assertEquals(0,c.leases)
    }
    @Test fun providerReadyBeforeCaptureLiveCompletesPendingButtonOnFirstLiveFeed()=runTest {
        val c=FakeCapture().apply{live=false};val port=FakePort()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),now={0.0})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.openCommandWindow()
        port.event(RecognitionEvent.Ready(port.session))
        assertEquals(HandsFreeState.Starting,e.state.value)
        c.live=true;c.append(FloatArray(320));runCurrent()
        assertEquals(HandsFreeState.Listening(ListenTrigger.Button),e.state.value)
        assertTrue(e.actualMicLive)
    }
    @Test fun silencedWithoutAnyFurtherFeedCancelsWindowImmediately()=runTest {
        val c=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
            now={0.0},onResult={r,_->results+=r})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.openCommandWindow();port.event(RecognitionEvent.Ready(port.session))
        c.live=false;c.status(InputAvailability.Silenced)
        assertEquals(listOf(CommandResult.Cancelled),results)
        assertFalse(e.actualMicLive);assertEquals(0,c.leases)
        assertFalse(e.state.value is HandsFreeState.Listening)
    }
    @Test fun synchronousStopAfterStartingOrListeningCannotStartStaleCaptureOrCue()=runTest {
        for(phase in listOf("starting","listening")){
            val c=FakeCapture();val port=FakePort();var cues=0
            val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
                now={0.0},onWindowOpened={cues++})
            e.updateReadiness(SpeechModelState.Installed,true,true)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                e.state.collect { state->if((phase=="starting"&&state==HandsFreeState.Starting)||(phase=="listening"&&state is HandsFreeState.Listening))e.stop() }
            }
            e.openCommandWindow()
            if(phase=="listening")port.event(RecognitionEvent.Ready(port.session))
            assertEquals(phase,0,c.leases);assertEquals(phase,0,cues)
            if(phase=="starting")assertEquals(0,port.starts)
        }
    }
    @Test fun cancellationResultCannotOpenReplacementInsideRetiredSession()=runTest {
        val c=FakeCapture();val port=FakePort();lateinit var e:HandsFreeEngine
        e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),now={0.0},
            onResult={_,_->e.openCommandWindow()})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.openCommandWindow();port.event(RecognitionEvent.Ready(port.session))
        e.stop()
        assertEquals(1,port.starts);assertEquals(0,c.leases);assertEquals(HandsFreeState.Idle,e.state.value)
    }
    @Test fun activeCommandWindowUsesEditedTemplateImmediately()=runTest {
        val c=FakeCapture();val port=FakePort();val results=mutableListOf<CommandResult>()
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),
            now={0.0},onResult={r,_->results+=r})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.openCommandWindow();port.event(RecognitionEvent.Ready(port.session))
        repeat(50){c.append(FloatArray(320));runCurrent()}
        port.event(RecognitionEvent.Text(port.session,"hazard",false))
        e.updateLabels(listOf("COFFEE"))
        port.event(RecognitionEvent.Text(port.session,"coffee",true))
        assertEquals(listOf(CommandResult.Preset("COFFEE")),results)
    }
    @Test fun pttSuspendsOnlyListenLeaseAndResumesOnlyRequestedEligibleWake()=runTest {
        val c=FakeCapture();val port=FakePort();c.leases=1
        val e=HandsFreeEngine(backgroundScope,ListenPipeline(backgroundScope,c,port,{FakeSource()}),listOf("HAZARD"),now={0.0})
        e.updateReadiness(SpeechModelState.Installed,true,true);e.setWakeListening(true);assertEquals(2,c.leases)
        e.suspendForPtt();assertEquals(1,c.leases);assertTrue(e.requestedWake)
        e.resumeAfterPtt();assertEquals(2,c.leases)
        e.setWakeListening(false);e.suspendForPtt();e.resumeAfterPtt();assertEquals(1,c.leases)
    }
}
