package com.beprajwal.entercom.voice.android

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.beprajwal.entercom.voice.SpeechEngine
import com.beprajwal.entercom.voice.SpeechVoice

/** Main-owned TextToSpeech; metadata checks never select/download an uninstalled or network voice. */
class AndroidSpeech(context:Context,private val attributes:AudioAttributes,
    private val main:Handler=Handler(Looper.getMainLooper())):SpeechEngine {
    private var engine:TextToSpeech?=null
    private var listener:SpeechEngine.Listener?=null
    private var initialized:Boolean?=null
    private var selected:String?=null
    private var closed=false
    init {
        engine=TextToSpeech(context.applicationContext) { status ->
            main.post {
                if(!closed) {
                    val current=engine
                    val ready=status==TextToSpeech.SUCCESS&&current!=null&&current.setAudioAttributes(attributes)==TextToSpeech.SUCCESS
                    initialized=ready
                    listener?.onInitialized(ready)
                }
            }
        }
        engine?.setOnUtteranceProgressListener(object:UtteranceProgressListener() {
            private fun post(action:SpeechEngine.Listener.()->Unit) {main.post{if(!closed)listener?.action()}}
            override fun onStart(utteranceId:String)=post{onStart(utteranceId)}
            override fun onDone(utteranceId:String)=post{onDone(utteranceId)}
            @Suppress("DEPRECATION")
            override fun onError(utteranceId:String)=post{onError(utteranceId,"SPEECH ENGINE ERROR")}
            override fun onError(utteranceId:String,errorCode:Int)=post{onError(utteranceId,"SPEECH ENGINE ERROR $errorCode")}
            override fun onStop(utteranceId:String,interrupted:Boolean)=post{onStop(utteranceId)}
        })
    }
    override fun setListener(listener:SpeechEngine.Listener) {
        check(!closed);this.listener=listener
        initialized?.let(listener::onInitialized)
    }
    private fun installed(voice:Voice,current:TextToSpeech):Boolean =
        voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)!=true&&
            current.isLanguageAvailable(voice.locale)>=TextToSpeech.LANG_AVAILABLE
    override fun voices():List<SpeechVoice> {
        val current=engine?:return emptyList()
        if(closed||initialized!=true)return emptyList()
        return current.voices.orEmpty().map {
            SpeechVoice(it.name,it.locale.toLanguageTag(),it.isNetworkConnectionRequired,installed(it,current))
        }
    }
    override fun setVoice(name:String):Boolean {
        val current=engine?:return false
        if(closed||initialized!=true)return false
        val voice=current.voices.orEmpty().firstOrNull{it.name==name&&!it.isNetworkConnectionRequired&&installed(it,current)}?:return false
        val success=current.setVoice(voice)==TextToSpeech.SUCCESS&&current.voice?.name==voice.name
        selected=if(success)voice.name else null
        return success
    }
    override fun speak(text:String,id:String):Boolean {
        val current=engine?:return false
        if(closed||initialized!=true)return false
        val voice=current.voice?:return false
        if(voice.name!=selected||voice.isNetworkConnectionRequired||!installed(voice,current))return false
        return current.speak(text,TextToSpeech.QUEUE_ADD,null,id)==TextToSpeech.SUCCESS
    }
    override fun stop(){if(!closed)engine?.stop()}
    override fun close() {
        if(closed)return
        closed=true;listener=null;selected=null
        val old=engine;engine=null
        try{old?.stop()}finally{old?.shutdown()}
    }
    companion object {
        /** The caller launches this only after an explicit settings tap, never during initialization. */
        fun offlineVoiceSettingsIntent(context:Context):Intent? = listOf(
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
            Intent("com.android.settings.TTS_SETTINGS"),Intent(Settings.ACTION_SETTINGS),
        ).firstOrNull{it.resolveActivity(context.packageManager)!=null}
    }
}
