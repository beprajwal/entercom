package com.beprajwal.entercom.voice.android

import android.media.AudioAttributes

/** Shared by received clips, offline speech and standalone cues; routing remains under OS control. */
object VoiceAudioAttributes {
    fun create(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
}
