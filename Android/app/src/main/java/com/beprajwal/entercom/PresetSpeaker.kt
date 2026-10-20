package com.beprajwal.entercom

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech

interface PresetSpeech {
    fun speak(text: String)
    fun shutdown()
}

/** Session-owned speech. Calls and the asynchronous init callback serialize on Main. */
class PresetSpeaker(context: Context) : PresetSpeech {
    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<String>()
    private var ready = false
    private var closed = false
    private var unavailable = false
    private var engine: TextToSpeech? = null

    init {
        engine = TextToSpeech(context.applicationContext) { status ->
            // Posting also guarantees engine is assigned before even a synchronous test callback.
            main.post {
                if (!closed && status == TextToSpeech.SUCCESS) {
                    engine?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    ready = true
                    while (pending.isNotEmpty()) enqueue(pending.removeFirst())
                } else {
                    unavailable = true
                    pending.clear()
                }
            }
        }
    }

    override fun speak(text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { speak(text) }
            return
        }
        if (closed || unavailable) return
        if (ready) enqueue(text) else pending.addLast(text)
    }

    private fun enqueue(text: String) {
        engine?.speak(text, TextToSpeech.QUEUE_ADD, null, null)
    }

    override fun shutdown() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { shutdown() }
            return
        }
        closed = true
        ready = false
        pending.clear()
        engine?.shutdown()
        engine = null
    }
}
