package com.beprajwal.entercom.voice

/** Owner-thread cue channel. Terminal callbacks follow cleanup; stop immediately retires sounding. */
interface EarconOutput {
    fun play(samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit)
    fun play(earcon: Earcon, samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit) = play(samples, onComplete)
    fun stop()
    /** Asynchronous platforms override this; synchronous fakes/adapters retain the original contract. */
    fun stop(onStopped: () -> Unit) { stop(); onStopped() }
}

/** A single short cue channel, independent of the clip/speech queue. */
class EarconPlayer(private val output: EarconOutput, enabled: Boolean = true) {
    private class Run(val completion: (PlaybackOutcome) -> Unit) { var completed = false }
    private var current: Run? = null
    private var generation = 0L
    var isEnabled: Boolean = enabled
        set(value) {
            field = value
            if (!value) stop()
        }
    val isPlaying: Boolean get() = current != null

    fun play(earcon: Earcon, onComplete: (PlaybackOutcome) -> Unit = {}) {
        val token = ++generation
        retire()
        // A cancelled completion may synchronously start a newer cue.
        if (generation != token || !isEnabled) {
            onComplete(PlaybackOutcome.Cancelled)
            return
        }
        val run = Run(onComplete)
        current = run
        output.play(earcon, EarconSynth.samples(earcon)) { outcome ->
            if (current === run) finish(run, outcome)
        }
    }

    fun stop(onStopped: () -> Unit = {}) {
        generation++
        retire(onStopped)
    }

    private fun retire(onStopped: () -> Unit = {}) {
        val old = current
        current = null // A synchronous stop callback belongs to the retired generation.
        if (old == null) { onStopped(); return }
        var stopped = false
        output.stop {
            if (!stopped) {
                stopped = true
                finish(old, PlaybackOutcome.Cancelled)
                onStopped()
            }
        }
    }

    private fun finish(run: Run, outcome: PlaybackOutcome) {
        if (run.completed) return
        run.completed = true
        if (current === run) current = null
        run.completion(outcome)
    }
}
