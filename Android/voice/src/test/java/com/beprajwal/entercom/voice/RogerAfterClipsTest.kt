package com.beprajwal.entercom.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RogerAfterClipsTest {
    private class Inner : AudioOutput {
        val clips = mutableListOf<(PlaybackOutcome) -> Unit>()
        val speeches = mutableListOf<(PlaybackOutcome) -> Unit>()
        var cursor = 0
        var paused = 0
        var idle = 0
        var speakingStops = 0
        var deferPauseTerminal = false
        val pendingStops = mutableListOf<() -> Unit>()
        override fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit) {
            clips += onComplete
            if (from >= samples.size) onComplete(PlaybackOutcome.NaturalEnd)
        }
        override fun pauseClip(): Int {
            paused++
            val callback = clips.lastOrNull()
            if (deferPauseTerminal) pendingStops += { callback?.invoke(PlaybackOutcome.Cancelled) }
            else callback?.invoke(PlaybackOutcome.Cancelled)
            return cursor
        }
        override fun speak(text: String, onComplete: (PlaybackOutcome) -> Unit) { speeches += onComplete }
        override fun stopSpeaking() { speakingStops++; speeches.lastOrNull()?.invoke(PlaybackOutcome.Cancelled) }
        override fun playbackDidBecomeIdle() { idle++ }
    }

    @Test fun cancelledClipWaitsForUnderlyingPhysicalRelease() = runTest {
        val inner = Inner().apply { cursor = 41; deferPauseTerminal = true }
        val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        assertEquals(41, wrapper.pauseClip())
        assertTrue(results.isEmpty())
        inner.pendingStops.single()()
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        assertTrue(output.samples.isEmpty())
    }

    @Test fun pausedRogerWaitsForCuePhysicalRelease() = runTest {
        val inner = Inner(); val output = FakeEarconOutput().apply { deferStopCleanup = true }
        val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(320, wrapper.pauseClip())
        assertTrue(results.isEmpty())
        output.pendingStops.single()()
        advanceUntilIdle()
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
    }

    @Test fun pauseDuringWatchdogCleanupChangesPendingNaturalToCancelled() = runTest {
        val inner = Inner(); val output = FakeEarconOutput().apply { deferStopCleanup = true }
        val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        advanceTimeBy(310); runCurrent()
        assertTrue(results.isEmpty())
        assertEquals(320, wrapper.pauseClip())
        assertTrue(results.isEmpty())
        output.pendingStops.single()()
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
    }

    @Test fun onlyNaturalRenderedClipGetsRogerAndQueueWaits310ms() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val player = EarconPlayer(output)
        val wrapper = RogerAfterClips(inner, player, this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        assertTrue(output.samples.isEmpty())
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        runCurrent()
        assertArrayEquals(EarconSynth.samples(Earcon.Roger), output.samples.single(), 0f)
        advanceTimeBy(260); output.finish()
        advanceTimeBy(49); runCurrent(); assertTrue(results.isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(PlaybackOutcome.NaturalEnd), results)
        assertFalse(output.live)
    }

    @Test fun disabledOrAlreadyAtEndSkipsCueAndDelay() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val player = EarconPlayer(output, false)
        val wrapper = RogerAfterClips(inner, player, this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.last()(PlaybackOutcome.NaturalEnd)
        assertEquals(1, results.size)
        player.isEnabled = true
        wrapper.playClip(FloatArray(320), 320, results::add)
        wrapper.playClip(floatArrayOf(), 0, results::add)
        assertEquals(3, results.size)
        assertTrue(output.samples.isEmpty())
        assertEquals(0, testScheduler.currentTime)
    }

    @Test fun failuresAndSpeechAdvanceWithoutRoger() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        for (outcome in listOf(PlaybackOutcome.Failed("write"), PlaybackOutcome.Failed("dead object"), PlaybackOutcome.FocusDenied, PlaybackOutcome.Cancelled)) {
            wrapper.playClip(FloatArray(320), 0, results::add)
            inner.clips.last()(outcome)
            assertEquals(outcome, results.last())
        }
        wrapper.speak("hazard", results::add)
        inner.speeches.single()(PlaybackOutcome.Failed("speech"))
        assertEquals(PlaybackOutcome.Failed("speech"), results.last())
        assertTrue(output.samples.isEmpty())
    }

    @Test fun urgentDuringRogerReturnsFullLengthAndResumeDoesNotBeepAgain() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        runCurrent()
        assertEquals(320, wrapper.pauseClip())
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        assertFalse(output.live)
        wrapper.speak("hazard", results::add)
        inner.speeches.single()(PlaybackOutcome.NaturalEnd)
        wrapper.playClip(FloatArray(320), 320, results::add)
        advanceUntilIdle()
        assertEquals(1, output.samples.size)
        assertEquals(3, results.size)
        assertEquals(0, inner.paused)
    }

    @Test fun pauseDuringClipDelegatesAndRetiredClipCannotStartCue() = runTest {
        val inner = Inner(); inner.cursor = 81
        val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        assertEquals(81, wrapper.pauseClip())
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        assertTrue(output.samples.isEmpty())
    }

    @Test fun flushStopsActualCueAndTimerAndCannotAdvanceLaterQueue() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val queue = PlaybackQueue(wrapper)
        queue.enqueueClip(FloatArray(320))
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        runCurrent()
        queue.flush()
        assertFalse(output.live)
        queue.enqueueSpeech("new loop")
        output.callbacks.single()(PlaybackOutcome.NaturalEnd)
        advanceUntilIdle()
        assertEquals(1, inner.speeches.size)
        assertEquals(1, inner.idle)
        inner.speeches.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(2, inner.idle)
    }

    @Test fun cueFailureKeepsOriginalNaturalResultAndWatchdogRetiresHungCue() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<PlaybackOutcome>()
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.last()(PlaybackOutcome.NaturalEnd)
        output.finish(PlaybackOutcome.Failed("cue write"))
        assertEquals(listOf(PlaybackOutcome.NaturalEnd), results)
        advanceUntilIdle(); assertEquals(1, results.size)
        wrapper.playClip(FloatArray(320), 0, results::add)
        inner.clips.last()(PlaybackOutcome.NaturalEnd)
        advanceTimeBy(310); runCurrent()
        assertFalse(output.live)
        assertEquals(2, results.size)
        output.callbacks.last()(PlaybackOutcome.NaturalEnd)
        assertEquals(2, results.size)
    }

    @Test fun queueUrgentSpeechDuringRogerResumesAtEndWithoutDuplicateCue() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val queue = PlaybackQueue(wrapper)
        queue.enqueueClip(FloatArray(320))
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        runCurrent()
        queue.enqueueSpeech("urgent", urgent = true)
        assertFalse(output.live)
        assertEquals(1, inner.speeches.size)
        inner.speeches.single()(PlaybackOutcome.NaturalEnd)
        advanceUntilIdle()
        assertEquals(2, inner.clips.size)
        assertEquals(1, output.samples.size)
        assertEquals(1, inner.idle)
        assertTrue(queue.isIdle)
    }

    @Test fun stoppedSpeechAndReentrantCancellationCannotFinishReplacement() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<String>()
        wrapper.speak("old") {
            results += "old:$it"
            if (it == PlaybackOutcome.Cancelled) wrapper.speak("new") { next -> results += "new:$next" }
        }
        wrapper.playClip(FloatArray(320), 0) { results += "superseded:$it" }
        assertTrue(inner.clips.isEmpty())
        inner.speeches.first()(PlaybackOutcome.NaturalEnd)
        assertEquals(listOf("old:Cancelled", "superseded:Cancelled"), results)
        wrapper.stopSpeaking()
        inner.speeches.last()(PlaybackOutcome.NaturalEnd)
        assertEquals("new:Cancelled", results.last())
        assertEquals(3, results.size)
        assertEquals(2, inner.speakingStops)
        assertTrue(output.samples.isEmpty())
    }

    @Test fun idleCancellationCannotAbandonAReentrantNewOutputRun() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val results = mutableListOf<String>()
        wrapper.playClip(FloatArray(320), 0) { outcome ->
            results += "old:$outcome"
            if (outcome == PlaybackOutcome.Cancelled) {
                wrapper.playClip(FloatArray(640), 0) { results += "new:$it" }
            }
        }
        wrapper.playbackDidBecomeIdle()
        assertEquals(2, inner.clips.size)
        assertEquals("An old idle hook must not abandon the new run's output hold", 0, inner.idle)
        inner.clips.first()(PlaybackOutcome.NaturalEnd)
        assertTrue(output.samples.isEmpty())
        inner.clips.last()(PlaybackOutcome.NaturalEnd)
        advanceUntilIdle()
        assertEquals(listOf("old:Cancelled", "new:NaturalEnd"), results)
    }

    @Test fun queueDoesNotStartNextUntilRogerThenIdleStopsCueChannel() = runTest {
        val inner = Inner(); val output = FakeEarconOutput(); val wrapper = RogerAfterClips(inner, EarconPlayer(output), this)
        val queue = PlaybackQueue(wrapper)
        queue.enqueueClip(FloatArray(320)); queue.enqueueSpeech("next")
        inner.clips.single()(PlaybackOutcome.NaturalEnd)
        advanceTimeBy(309); runCurrent(); assertTrue(inner.speeches.isEmpty())
        advanceTimeBy(1); runCurrent(); assertEquals(1, inner.speeches.size)
        inner.speeches.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(1, inner.idle)
        assertFalse(output.live)
    }
}
