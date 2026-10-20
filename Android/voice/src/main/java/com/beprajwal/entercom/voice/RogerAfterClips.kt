package com.beprajwal.entercom.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Appends a received clip's roger while retaining the queue's output/focus run. Owner-thread only. */
class RogerAfterClips(
    private val inner: AudioOutput,
    private val earcons: EarconPlayer,
    private val scope: CoroutineScope,
) : AudioOutput {
    private enum class Stage { Clip, Speech, Roger }
    private class Run(
        var stage: Stage,
        val length: Int,
        val renderedRemaining: Boolean,
        val completion: (PlaybackOutcome) -> Unit,
    ) {
        var timer: Job? = null
        var cuePending = false
    }
    private var current: Run? = null
    private var generation = 0L

    override fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit) {
        val token = ++generation
        cancelCurrent()
        if (generation != token) {
            onComplete(PlaybackOutcome.Cancelled)
            return
        }
        val start = from.coerceIn(0, samples.size)
        val run = Run(Stage.Clip, samples.size, start < samples.size, onComplete)
        current = run
        inner.playClip(samples, start) { outcome ->
            if (current === run && run.stage == Stage.Clip) {
                if (outcome == PlaybackOutcome.NaturalEnd && run.renderedRemaining && earcons.isEnabled) {
                    startRoger(run)
                } else finish(run, outcome)
            }
        }
    }

    private fun startRoger(run: Run) {
        run.stage = Stage.Roger
        run.cuePending = true
        // Bound the hold even when the platform never calls back. A successful cue still leaves
        // the intentional 50ms gap; failures release the original natural clip result immediately.
        run.timer = scope.launch {
            delay(310)
            if (current === run) {
                current = null
                if (run.cuePending) {
                    run.cuePending = false
                    earcons.stop()
                }
                run.completion(PlaybackOutcome.NaturalEnd)
            }
        }
        earcons.play(Earcon.Roger) { outcome ->
            if (current === run) {
                run.cuePending = false
                if (outcome != PlaybackOutcome.NaturalEnd) finish(run, PlaybackOutcome.NaturalEnd)
            }
        }
    }

    override fun pauseClip(): Int {
        generation++
        val run = current ?: return inner.pauseClip()
        current = null
        run.timer?.cancel()
        val frame = if (run.stage == Stage.Roger) {
            if (run.cuePending) earcons.stop()
            run.length
        } else inner.pauseClip()
        run.completion(PlaybackOutcome.Cancelled)
        return frame
    }

    override fun speak(text: String, onComplete: (PlaybackOutcome) -> Unit) {
        val token = ++generation
        cancelCurrent()
        if (generation != token) {
            onComplete(PlaybackOutcome.Cancelled)
            return
        }
        val run = Run(Stage.Speech, 0, false, onComplete)
        current = run
        inner.speak(text) { outcome ->
            if (current === run) finish(run, outcome)
        }
    }

    override fun stopSpeaking() {
        generation++
        cancelCurrent()
    }

    override fun playbackDidBecomeIdle() {
        val token = ++generation
        cancelCurrent()
        // Cancellation can synchronously start a new run; its output hold must survive.
        if (generation == token) inner.playbackDidBecomeIdle()
    }

    private fun finish(run: Run, outcome: PlaybackOutcome) {
        if (current !== run) return
        current = null
        run.timer?.cancel()
        run.completion(outcome)
    }

    private fun cancelCurrent() {
        val old = current ?: return
        current = null
        old.timer?.cancel()
        when (old.stage) {
            Stage.Clip -> inner.pauseClip()
            Stage.Speech -> inner.stopSpeaking()
            Stage.Roger -> if (old.cuePending) earcons.stop()
        }
        old.completion(PlaybackOutcome.Cancelled)
    }
}
