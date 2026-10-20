package com.beprajwal.entercom.voice

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.beprajwal.entercom.voice.android.AndroidSpeech
import com.beprajwal.entercom.voice.android.VoiceAudioAttributes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Ready speech and missing-voice guidance are separate outcomes; compiling is not device evidence. */
@RunWith(AndroidJUnit4::class)
class SpeechDeviceTest {
    @Test fun installedOfflineVoiceCompletesOrMissingVoiceReturnsGuidanceWithoutSpeaking()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().context
        val owner=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val output=withContext(Dispatchers.Main){SpeechOutput(AndroidSpeech(context,VoiceAudioAttributes.create()),Locale.getDefault().toLanguageTag(),owner)}
        try {
            val status=withTimeout(7000){output.status.first{it!=SpeechStatus.Initializing}}
            val completion=CompletableDeferred<PlaybackOutcome>()
            withContext(Dispatchers.Main){output.speak("Entercom offline voice test",completion::complete)}
            val result=withTimeout(10000){completion.await()}
            if(status==SpeechStatus.Ready) {
                assertEquals(PlaybackOutcome.NaturalEnd,result)
                Log.i("Entercom.voice","Offline TTS natural completion observed; acoustic quality not measured")
            } else {
                assertTrue(result is PlaybackOutcome.Failed)
                Log.i("Entercom.voice","Missing/unavailable voice guidance validated: $status; speech not claimed passed")
            }
        } finally {withContext(Dispatchers.Main){output.close();output.close()};owner.cancel()}
    }
    @Test fun offlineVoiceSettingsActionIsOnlyResolvedNotAutomaticallyLaunched() {
        val context=InstrumentationRegistry.getInstrumentation().context
        val intent=AndroidSpeech.offlineVoiceSettingsIntent(context)
        Log.i("Entercom.voice","Explicit offline settings action=${intent?.action ?: "unavailable"}; no activity launched")
        if(intent!=null)assertNotNull(intent.resolveActivity(context.packageManager))
    }
}
