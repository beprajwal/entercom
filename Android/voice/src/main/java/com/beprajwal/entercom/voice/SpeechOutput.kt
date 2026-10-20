package com.beprajwal.entercom.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class SpeechVoice(val name:String,val languageTag:String,val requiresNetwork:Boolean,val installed:Boolean)
sealed interface SpeechStatus {
    data object Initializing:SpeechStatus
    data object Ready:SpeechStatus
    data object NeedsOfflineVoice:SpeechStatus
    data class Unavailable(val reason:String):SpeechStatus
}
interface SpeechEngine {
    interface Listener {
        fun onInitialized(success:Boolean)
        fun onStart(id:String) {}
        fun onDone(id:String)
        fun onError(id:String,reason:String)
        fun onStop(id:String)
    }
    fun setListener(listener:Listener)
    fun voices():List<SpeechVoice>
    fun setVoice(name:String):Boolean
    fun speak(text:String,id:String):Boolean
    fun stop()
    fun close()
}

/** Owner-thread offline speech with bounded initialization and exactly one terminal result per utterance. */
class SpeechOutput(private val engine:SpeechEngine?,private val languageTag:String,private val scope:CoroutineScope,
    private val initTimeoutMillis:Long=5000,private val speechTimeoutMillis:Long=30000,
    private val beforeSpeak:()->PlaybackOutcome?={null},private val onSounding:(Boolean)->Unit={},
    private val epoch:Long=epochs.incrementAndGet()):AutoCloseable {
    private class Run(val text:String,val id:String,val complete:(PlaybackOutcome)->Unit) {
        var started=false;var sounding=false;var timer:Job?=null
    }
    private val mutable=MutableStateFlow<SpeechStatus>(SpeechStatus.Initializing)
    val status:StateFlow<SpeechStatus> = mutable.asStateFlow()
    private var current:Run?=null
    private var generation=0L
    private var counter=0L
    private var initTimer:Job?=null
    private var closed=false
    private var engineClosed=false
    private var initialized=false
    val isSpeaking:Boolean get()=current?.sounding==true
    private val listener=object:SpeechEngine.Listener {
        override fun onInitialized(success:Boolean) {
            if(closed||initialized||mutable.value!=SpeechStatus.Initializing)return
            initialized=true;initTimer?.cancel()
            if(success)refreshVoices() else unavailable("SPEECH ENGINE INITIALIZATION FAILED")
        }
        override fun onStart(id:String) {current?.takeIf{it.id==id&&it.started&&!it.sounding}?.let{it.sounding=true;onSounding(true)}}
        override fun onDone(id:String) {current?.takeIf{it.id==id}?.let{finish(it,PlaybackOutcome.NaturalEnd)}}
        override fun onError(id:String,reason:String) {current?.takeIf{it.id==id}?.let{finish(it,PlaybackOutcome.Failed(reason),true)}}
        override fun onStop(id:String) {current?.takeIf{it.id==id}?.let{finish(it,PlaybackOutcome.Cancelled)}}
    }
    init {
        require(initTimeoutMillis>0&&speechTimeoutMillis>0)
        if(engine==null)unavailable("SPEECH ENGINE UNAVAILABLE")
        else try{engine.setListener(listener)}catch(_:Exception){unavailable("SPEECH ENGINE UNAVAILABLE")}
        if(mutable.value==SpeechStatus.Initializing)initTimer=scope.launch {
            delay(initTimeoutMillis)
            if(!closed&&mutable.value==SpeechStatus.Initializing)unavailable("SPEECH INITIALIZATION TIMED OUT")
        }
    }
    fun refreshVoices() {
        if(closed||!initialized||engineClosed)return
        val target=Locale.forLanguageTag(languageTag)
        val candidates=try{engine?.voices().orEmpty().filter {
            it.installed&&!it.requiresNetwork&&Locale.forLanguageTag(it.languageTag).language==target.language&&target.language.isNotEmpty()
        }.sortedWith(compareByDescending<SpeechVoice>{it.languageTag.equals(languageTag,true)}.thenBy{it.name})}
        catch(_:Exception){unavailable("SPEECH VOICES UNAVAILABLE");return}
        val selected=candidates.firstOrNull{try{engine?.setVoice(it.name)==true}catch(_:Exception){false}}
        mutable.value=if(selected!=null)SpeechStatus.Ready else SpeechStatus.NeedsOfflineVoice
        current?.let{begin(it)}
    }
    fun speak(text:String,onComplete:(PlaybackOutcome)->Unit) {
        val token=++generation
        retire()?.complete?.invoke(PlaybackOutcome.Cancelled)
        if(closed||generation!=token){onComplete(PlaybackOutcome.Cancelled);return}
        val run=Run(text,"voice-$epoch-${++counter}",onComplete);current=run
        begin(run)
    }
    private fun begin(run:Run) {
        if(current!==run||run.started)return
        when(val state=mutable.value) {
            SpeechStatus.Initializing->return
            SpeechStatus.NeedsOfflineVoice->{finish(run,PlaybackOutcome.Failed("DOWNLOAD OFFLINE VOICE"));return}
            is SpeechStatus.Unavailable->{finish(run,PlaybackOutcome.Failed(state.reason));return}
            SpeechStatus.Ready->Unit
        }
        if(run.text.isBlank()){finish(run,PlaybackOutcome.NaturalEnd);return}
        val denied=try{beforeSpeak()}catch(_:Exception){PlaybackOutcome.Failed("AUDIO FOCUS UNAVAILABLE")}
        if(current!==run||closed)return
        if(denied!=null){finish(run,denied);return}
        run.started=true
        run.timer=scope.launch {
            delay(speechTimeoutMillis)
            if(current===run)finish(run,PlaybackOutcome.Failed("SPEECH TIMED OUT"),true)
        }
        val accepted=try{engine?.speak(run.text,run.id)==true}catch(_:Exception){false}
        if(!accepted&&current===run)finish(run,PlaybackOutcome.Failed("SPEECH FAILED"),true)
    }
    fun stop(){generation++;retire()?.complete?.invoke(PlaybackOutcome.Cancelled)}
    private fun retire():Run? {
        val old=current?:return null;current=null;old.timer?.cancel()
        if(old.started)try{engine?.stop()}catch(_:Exception){}
        if(old.sounding){old.sounding=false;onSounding(false)}
        return old
    }
    private fun finish(run:Run,outcome:PlaybackOutcome,stopPlatform:Boolean=false) {
        if(current!==run)return
        current=null;run.timer?.cancel()
        if(stopPlatform&&run.started)try{engine?.stop()}catch(_:Exception){}
        if(run.sounding){run.sounding=false;onSounding(false)}
        run.complete(outcome)
    }
    private fun unavailable(reason:String) {
        mutable.value=SpeechStatus.Unavailable(reason);initTimer?.cancel()
        if(!engineClosed){engineClosed=true;try{engine?.close()}catch(_:Exception){}}
        current?.let{finish(it,PlaybackOutcome.Failed(reason))}
    }
    override fun close() {
        if(closed)return
        closed=true;generation++;initTimer?.cancel()
        val old=retire()
        if(!engineClosed){engineClosed=true;try{engine?.close()}catch(_:Exception){}}
        old?.complete?.invoke(PlaybackOutcome.Cancelled)
    }
    companion object {private val epochs=AtomicLong()}
}
