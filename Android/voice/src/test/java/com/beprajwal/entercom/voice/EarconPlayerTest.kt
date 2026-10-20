package com.beprajwal.entercom.voice

import org.junit.Assert.*
import org.junit.Test

internal class FakeEarconOutput : EarconOutput {
    val callbacks = mutableListOf<(PlaybackOutcome) -> Unit>()
    val samples = mutableListOf<FloatArray>()
    var stops = 0
    var live = false
    var immediate: PlaybackOutcome? = null
    var deferStopCleanup = false
    val pendingStops = mutableListOf<() -> Unit>()
    override fun play(samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit) {
        this.samples += samples.copyOf()
        callbacks += onComplete
        live = true
        immediate?.let { finish(it) }
    }
    override fun stop() { stops++; live = false }
    override fun stop(onStopped: () -> Unit) {
        stop()
        if (deferStopCleanup) pendingStops += onStopped else onStopped()
    }
    fun finish(outcome: PlaybackOutcome = PlaybackOutcome.NaturalEnd) {
        live = false
        callbacks.last()(outcome)
    }
}

class EarconPlayerTest {
    @Test fun cancelledResultWaitsForAsynchronousCleanupExactlyOnce() {
        val output = FakeEarconOutput().apply { deferStopCleanup = true }
        val player = EarconPlayer(output)
        val results = mutableListOf<PlaybackOutcome>()
        player.play(Earcon.Roger, results::add)
        player.stop()
        assertTrue(results.isEmpty())
        output.callbacks.single()(PlaybackOutcome.NaturalEnd)
        assertTrue(results.isEmpty())
        output.pendingStops.single()()
        output.pendingStops.single()()
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
    }

    @Test fun disabledNeverCreatesOutputAndCancelsImmediately() {
        val output = FakeEarconOutput()
        val player = EarconPlayer(output, false)
        val results = mutableListOf<PlaybackOutcome>()
        player.play(Earcon.Sent, results::add)
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        assertTrue(output.samples.isEmpty())
        assertFalse(player.isPlaying)
    }

    @Test fun replacementRetiresBeforeCancelAndOldCallbacksCannotFinishNewCue() {
        val output = FakeEarconOutput()
        val player = EarconPlayer(output)
        val results = mutableListOf<String>()
        player.play(Earcon.ListenOpen) { assertFalse(output.live); results += "old:$it" }
        player.play(Earcon.Sent) { results += "new:$it" }
        output.callbacks.first()(PlaybackOutcome.NaturalEnd)
        assertTrue(player.isPlaying)
        assertEquals(listOf("old:Cancelled"), results)
        output.finish()
        output.callbacks.last()(PlaybackOutcome.Failed("late"))
        assertEquals(listOf("old:Cancelled", "new:NaturalEnd"), results)
        assertFalse(player.isPlaying)
        assertArrayEquals(EarconSynth.samples(Earcon.Sent), output.samples.last(), 0f)
    }

    @Test fun stopAndDisableCancelExactlyOnceAfterCleanup() {
        val output = FakeEarconOutput()
        val player = EarconPlayer(output)
        val results = mutableListOf<PlaybackOutcome>()
        player.play(Earcon.Roger) { assertFalse(output.live); results += it }
        player.isEnabled = false
        player.stop()
        output.callbacks.single()(PlaybackOutcome.NaturalEnd)
        assertEquals(1, output.stops)
        assertEquals(listOf(PlaybackOutcome.Cancelled), results)
        player.isEnabled = true
        player.play(Earcon.Error, results::add)
        output.finish(PlaybackOutcome.FocusDenied)
        assertEquals(PlaybackOutcome.FocusDenied, results.last())
    }

    @Test fun synchronousCompletionAndReentrantReplacementKeepNewGeneration() {
        val output = FakeEarconOutput()
        val player = EarconPlayer(output)
        val results = mutableListOf<PlaybackOutcome>()
        player.play(Earcon.Sent) {
            results += it
            if (it == PlaybackOutcome.Cancelled) player.play(Earcon.Error, results::add)
        }
        player.play(Earcon.Roger, results::add)
        assertEquals(2, output.samples.size)
        assertArrayEquals(EarconSynth.samples(Earcon.Error), output.samples.last(), 0f)
        assertEquals(listOf(PlaybackOutcome.Cancelled, PlaybackOutcome.Cancelled), results)
        output.finish()
        output.immediate = PlaybackOutcome.NaturalEnd
        player.play(Earcon.MemberJoin, results::add)
        assertFalse(player.isPlaying)
        assertEquals(PlaybackOutcome.NaturalEnd, results.last())
    }
}
