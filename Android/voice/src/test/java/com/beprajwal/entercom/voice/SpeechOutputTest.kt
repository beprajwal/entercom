package com.beprajwal.entercom.voice
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class SpeechOutputTest {
    private class Engine(private val initReady:Boolean?=null):SpeechEngine {
        lateinit var callbacks:SpeechEngine.Listener
        var available=listOf(SpeechVoice("offline-us","en-US",false,true));val spoken=mutableListOf<Pair<String,String>>()
        val selected=mutableListOf<String>();var stopped=0;var closed=0;var accepted=true
        override fun setListener(listener:SpeechEngine.Listener){this.callbacks=listener;initReady?.let(listener::onInitialized)}
        override fun voices()=available
        override fun setVoice(name:String):Boolean {selected+=name;return true}
        override fun speak(text:String,id:String):Boolean {spoken+=text to id;return accepted}
        override fun stop(){stopped++;spoken.lastOrNull()?.second?.let{callbacks.onStop(it)}}
        override fun close(){closed++}
    }
    @Test fun pendingSpeechWaitsForInitializationThenCompletesOnlyForItsId()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this);val results=mutableListOf<PlaybackOutcome>()
        out.speak("HAZARD",results::add);assertTrue(e.spoken.isEmpty());e.callbacks.onInitialized(true)
        assertEquals("offline-us",e.selected.single());assertEquals("HAZARD",e.spoken.single().first)
        e.callbacks.onDone("old");assertTrue(results.isEmpty());val id=e.spoken.single().second
        e.callbacks.onDone(id);e.callbacks.onDone(id);e.callbacks.onError(id,"late")
        assertEquals(listOf(PlaybackOutcome.NaturalEnd),results);out.close()
    }
    @Test fun onlyInstalledOfflineMatchingLanguageCanSpeak()=runTest {
        val e=Engine();e.available=listOf(SpeechVoice("network","en-US",true,true),SpeechVoice("missing","en-US",false,false),SpeechVoice("other","fr-FR",false,true))
        val out=SpeechOutput(e,"en-US",this);e.callbacks.onInitialized(true);val result=mutableListOf<PlaybackOutcome>()
        out.speak("HELP",result::add);assertEquals(SpeechStatus.NeedsOfflineVoice,out.status.value)
        assertTrue(e.spoken.isEmpty());assertTrue(result.single() is PlaybackOutcome.Failed);out.close()
    }
    @Test fun exactLocaleOfflineVoiceIsPreferredOverLanguageFallback()=runTest {
        val e=Engine();e.available=listOf(SpeechVoice("uk","en-GB",false,true),SpeechVoice("us","en-US",false,true))
        val out=SpeechOutput(e,"en-US",this);e.callbacks.onInitialized(true);assertEquals(listOf("us"),e.selected);out.close()
    }
    @Test fun stopRetiresBeforeSynchronousAndLatePlatformCallbacks()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this);e.callbacks.onInitialized(true);val result=mutableListOf<PlaybackOutcome>()
        out.speak("OLD",result::add);val old=e.spoken.single().second;out.stop();out.stop()
        out.speak("NEW",result::add);val fresh=e.spoken.last().second;e.callbacks.onDone(old);assertEquals(listOf(PlaybackOutcome.Cancelled),result)
        e.callbacks.onDone(fresh);assertEquals(listOf(PlaybackOutcome.Cancelled,PlaybackOutcome.NaturalEnd),result);assertEquals(1,e.stopped);out.close()
    }
    @Test fun immediateErrorAndAsyncErrorFinishOnceAndDoNotBecomeNatural()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this);e.callbacks.onInitialized(true);e.accepted=false
        val result=mutableListOf<PlaybackOutcome>();out.speak("HELP",result::add);val old=e.spoken.single().second
        e.callbacks.onDone(old);assertTrue(result.single() is PlaybackOutcome.Failed)
        e.accepted=true;out.speak("NEXT",result::add);e.callbacks.onError(e.spoken.last().second,"engine")
        assertEquals(2,result.size);assertTrue(result.all{it is PlaybackOutcome.Failed});out.close()
    }
    @Test fun initTimeoutAndFailureReleaseQueuedSpeechAndMissingEngineIsExplicit()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this,initTimeoutMillis=100);val results=mutableListOf<PlaybackOutcome>()
        out.speak("WAIT",results::add);advanceTimeBy(100);runCurrent();assertTrue(results.single() is PlaybackOutcome.Failed)
        e.callbacks.onInitialized(true);assertTrue(e.spoken.isEmpty());out.close()
        val missing=SpeechOutput(null,"en-US",this);missing.speak("NO",results::add)
        assertTrue(missing.status.value is SpeechStatus.Unavailable);missing.close()
    }
    @Test fun closeDuringInitCancelsOnceAndLateInitCannotSpeak()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this);val result=mutableListOf<PlaybackOutcome>()
        out.speak("OLD",result::add);out.close();out.close();e.callbacks.onInitialized(true)
        assertEquals(listOf(PlaybackOutcome.Cancelled),result);assertTrue(e.spoken.isEmpty());assertEquals(1,e.closed)
    }
    @Test fun utteranceTimeoutStopsEngineAndLateDoneCannotDoubleComplete()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this,speechTimeoutMillis=100);e.callbacks.onInitialized(true)
        val result=mutableListOf<PlaybackOutcome>();out.speak("WAIT",result::add);val id=e.spoken.single().second
        advanceTimeBy(100);runCurrent();assertEquals(1,e.stopped);assertTrue(result.single() is PlaybackOutcome.Failed)
        e.callbacks.onDone(id);assertEquals(1,result.size);out.close()
    }
    @Test fun focusDenialNeverInvokesPlatformSpeech()=runTest {
        val e=Engine();val out=SpeechOutput(e,"en-US",this,beforeSpeak={PlaybackOutcome.FocusDenied});e.callbacks.onInitialized(true)
        val result=mutableListOf<PlaybackOutcome>();out.speak("HELP",result::add)
        assertEquals(listOf(PlaybackOutcome.FocusDenied),result);assertTrue(e.spoken.isEmpty());out.close()
    }
    @Test fun initializationBeforeListenerAttachmentIsReplayedAndFailureShutsDownOnce()=runTest {
        val ready=Engine(true);val out=SpeechOutput(ready,"en-US",this)
        assertEquals(SpeechStatus.Ready,out.status.value);out.close()
        val failed=Engine(false);val unavailable=SpeechOutput(failed,"en-US",this)
        assertTrue(unavailable.status.value is SpeechStatus.Unavailable);unavailable.close();assertEquals(1,failed.closed)
    }
    @Test fun soundingTracksPlatformStartAndStopsBeforeTerminalCallback()=runTest {
        val e=Engine(true);val sounding=mutableListOf<Boolean>();val out=SpeechOutput(e,"en-US",this,onSounding=sounding::add)
        out.speak("HELP"){assertFalse(out.isSpeaking)};val id=e.spoken.single().second
        assertFalse(out.isSpeaking);e.callbacks.onStart(id);e.callbacks.onStart(id);assertTrue(out.isSpeaking)
        e.callbacks.onDone(id);e.callbacks.onStart(id);assertEquals(listOf(true,false),sounding);out.close()
    }
    @Test fun cancelledCompletionCannotLetOldSpeakOverwriteReentrantReplacement()=runTest {
        val e=Engine(true);val out=SpeechOutput(e,"en-US",this);val results=mutableListOf<String>()
        out.speak("OLD"){if(it==PlaybackOutcome.Cancelled)out.speak("REPLACEMENT"){results+="replacement"}}
        out.speak("OBSOLETE"){results+="obsolete:$it"}
        assertEquals(listOf("OLD","REPLACEMENT"),e.spoken.map{it.first})
        e.callbacks.onDone(e.spoken.last().second)
        assertEquals(listOf("obsolete:Cancelled","replacement"),results);out.close()
    }
    @Test fun explicitVoiceRefreshCanRecoverAfterOfflineDataInstallation()=runTest {
        val e=Engine(true);e.available=emptyList();val out=SpeechOutput(e,"en-US",this)
        assertEquals(SpeechStatus.NeedsOfflineVoice,out.status.value)
        e.available=listOf(SpeechVoice("new-offline","en-US",false,true));out.refreshVoices()
        assertEquals(SpeechStatus.Ready,out.status.value);out.speak("READY"){}
        assertEquals("READY",e.spoken.single().first);out.close()
    }

    @Test fun focusCallbackReplacementCannotStartRetiredSpeech()=runTest {
        val e=Engine(true);lateinit var out:SpeechOutput;var replace=true
        val results=mutableListOf<PlaybackOutcome>()
        out=SpeechOutput(e,"en-US",this,beforeSpeak={
            if(replace){replace=false;out.speak("REPLACEMENT"){} };null
        })
        out.speak("OBSOLETE",results::add)
        assertEquals(listOf("REPLACEMENT"),e.spoken.map{it.first})
        assertEquals(listOf(PlaybackOutcome.Cancelled),results);out.close()
    }

    @Test fun soundingObserverReplacementSurvivesOldStopCleanup()=runTest {
        val e=Engine(true);lateinit var out:SpeechOutput;var replace=true
        val results=mutableListOf<PlaybackOutcome>()
        out=SpeechOutput(e,"en-US",this,onSounding={sounding->
            if(!sounding&&replace){replace=false;out.speak("NEW",results::add)}
        })
        out.speak("OLD"){};e.callbacks.onStart(e.spoken.single().second)
        out.stop();val id=e.spoken.last().second
        assertTrue(results.isEmpty());e.callbacks.onDone(id)
        assertEquals(listOf(PlaybackOutcome.NaturalEnd),results);out.close()
    }
    @Test fun soundingObserverReplacementSurvivesOldErrorCleanup()=runTest {
        val e=Engine(true);lateinit var out:SpeechOutput;var replace=true
        val results=mutableListOf<PlaybackOutcome>()
        out=SpeechOutput(e,"en-US",this,onSounding={sounding->
            if(!sounding&&replace){replace=false;out.speak("NEW",results::add)}
        })
        out.speak("OLD"){};val old=e.spoken.single().second;e.callbacks.onStart(old)
        e.callbacks.onError(old,"failed");assertTrue(results.isEmpty())
        e.callbacks.onDone(e.spoken.last().second)
        assertEquals(listOf(PlaybackOutcome.NaturalEnd),results);out.close()
    }

}
