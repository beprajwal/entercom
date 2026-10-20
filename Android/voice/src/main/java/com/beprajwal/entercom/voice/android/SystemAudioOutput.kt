package com.beprajwal.entercom.voice.android

import android.content.Context
import com.beprajwal.entercom.voice.FocusChange
import com.beprajwal.entercom.voice.PlaybackOutcome
import com.beprajwal.entercom.voice.SystemAudioOutput
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

/** Construct on Main. The service owns the supplied writer and must awaitClosed before disposing it. */
object AndroidSystemAudioOutput {
    fun create(
        context: Context,
        ownerScope: CoroutineScope,
        writerDispatcher: CoroutineDispatcher,
        onFocusChange: (FocusChange) -> Unit = {},
        onDiagnostic: (PlaybackOutcome) -> Unit = {},
        languageTag: String = Locale.getDefault().toLanguageTag(),
        onPlaybackIdle:()->Unit = {},
    ): SystemAudioOutput {
        val application = context.applicationContext
        val attributes = VoiceAudioAttributes.create()
        val speech = try { AndroidSpeech(application, attributes) } catch (_: Exception) { null }
        return SystemAudioOutput(AndroidAudioFocus(application, attributes), { AndroidAudioTrack(it) }, speech,
            languageTag, ownerScope, writerDispatcher, onFocusChange, onDiagnostic, onPlaybackIdle)
    }
}
