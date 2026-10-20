package com.beprajwal.entercom.voice

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.beprajwal.entercom.voice.android.AndroidAudioTrack
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

/** Real-device smoke, built on host but never counted as passed without connected execution. */
@RunWith(AndroidJUnit4::class)
class AudioTrackDeviceTest {
    @Test fun finiteFloatClipUsesRenderedPauseCursorAndClosesEveryStream() = runBlocking {
        val writer = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "entercom.output.probe") }.asCoroutineDispatcher()
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val tracks = mutableListOf<AndroidAudioTrack>()
        val output = AudioTrackOutput({ rate -> AndroidAudioTrack(rate).also { tracks += it } }, owner, writer)
        val samples = FloatArray(8000) { (.08 * sin(2 * PI * 440 * it / 16000)).toFloat() }
        try {
            val cancelled = CompletableDeferred<PlaybackOutcome>()
            withContext(Dispatchers.Main) { output.playClip(samples, 0, cancelled::complete) }
            delay(100)
            val cursor = withContext(Dispatchers.Main) { output.pauseClip() }
            assertTrue(cursor in 0 until samples.size)
            assertEquals(PlaybackOutcome.Cancelled, withTimeout(5000) { cancelled.await() })
            val natural = CompletableDeferred<PlaybackOutcome>()
            withContext(Dispatchers.Main) { output.playClip(samples, cursor, natural::complete) }
            assertEquals(PlaybackOutcome.NaturalEnd, withTimeout(5000) { natural.await() })
            Log.i("Entercom.voice", "Float output probe rendered pause=$cursor/${samples.size}; resumed naturally")
        } finally {
            withContext(Dispatchers.Main) { output.close() }
            output.awaitClosed()
            owner.cancel()
            writer.close()
        }
        assertTrue(tracks.isNotEmpty())
        assertTrue(tracks.all { it.isClosed })
    }
}
