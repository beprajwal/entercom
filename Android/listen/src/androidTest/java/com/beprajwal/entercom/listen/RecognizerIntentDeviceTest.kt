package com.beprajwal.entercom.listen
import android.media.AudioFormat
import android.os.Build
import android.speech.RecognizerIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.beprajwal.entercom.listen.android.AudioPipe
import com.beprajwal.entercom.listen.android.recognitionIntent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class RecognizerIntentDeviceTest {
    @Test fun sharedSourceShapeRequestsOfflineSegmentationWithoutClaimingHonor() {
        val pipe=AudioPipe()
        try {
            val intent=recognitionIntent("en-US",listOf("HAZARD"),pipe.read)
            assertEquals(RecognizerIntent.EXTRA_AUDIO_SOURCE,intent.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
            assertEquals(16000,intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE,-1))
            assertEquals(1,intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT,-1))
            assertEquals(AudioFormat.ENCODING_PCM_16BIT,intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,-1))
            assertEquals(listOf("Entercom","hazard"),intent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS))
            if(Build.VERSION.SDK_INT>=34)assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING,false))
        } finally {pipe.close()}
    }
}
