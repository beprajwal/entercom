package com.beprajwal.entercom.voice.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.beprajwal.entercom.voice.FocusBackend
import com.beprajwal.entercom.voice.FocusChange

/** Uses the same shared speech/navigation attributes as tracks and TTS. Construct from the on-air service. */
class AndroidAudioFocus(context:Context,private val attributes:AudioAttributes,
    private val main:Handler=Handler(Looper.getMainLooper())):FocusBackend {
    private val manager=requireNotNull(context.applicationContext.getSystemService(AudioManager::class.java))
    private var active:AudioFocusRequest?=null
    override fun request(onChange:(FocusChange)->Unit):Boolean {
        check(active==null)
        lateinit var request:AudioFocusRequest
        val listener=AudioManager.OnAudioFocusChangeListener { value ->
            if(active===request) {
                val change=when(value) {
                    AudioManager.AUDIOFOCUS_GAIN->FocusChange.Gain
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT->FocusChange.LossTransient
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK->FocusChange.LossCanDuck
                    AudioManager.AUDIOFOCUS_LOSS->FocusChange.LossPermanent
                    else->null
                }
                if(change!=null)onChange(change)
            }
        }
        request=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(listener,main)
            .build()
        active=request
        return manager.requestAudioFocus(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    override fun abandon() {
        val old=active?:return
        active=null // A queued listener belongs to the old request, even if a new sound starts now.
        manager.abandonAudioFocusRequest(old)
    }
}
