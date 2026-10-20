package com.beprajwal.entercom

import android.os.Looper
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
class PresetSpeakerTest {
    @Test fun firstPresetsWaitForEngineAndKeepArrivalOrder() {
        val speaker = PresetSpeaker(RuntimeEnvironment.getApplication())
        val tts = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        speaker.speak("Stopping")
        speaker.speak("Hazard")
        assertNull(tts.lastSpokenText)
        tts.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Stopping", "Hazard"), tts.spokenTextList)
        assertEquals(TextToSpeech.QUEUE_ADD, tts.queueMode)
        speaker.shutdown()
    }

    @Test fun shutdownBeforeInitDiscardsQueuedAndLaterSpeech() {
        val speaker = PresetSpeaker(RuntimeEnvironment.getApplication())
        val tts = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        speaker.speak("Stopping")
        speaker.shutdown()
        tts.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        speaker.speak("Hazard")
        assertTrue(tts.isShutdown)
        assertTrue(tts.spokenTextList.isEmpty())
    }
}
