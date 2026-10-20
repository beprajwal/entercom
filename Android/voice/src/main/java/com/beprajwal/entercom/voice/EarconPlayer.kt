package com.beprajwal.entercom.voice

/** Owner-thread cue channel. Terminal callbacks follow cleanup; stop retires output synchronously. */
interface EarconOutput {
    fun play(samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit)
    fun stop()
}

/** A single short cue channel, independent of the clip/speech queue. */
class EarconPlayer(private val output: EarconOutput, enabled: Boolean = true) {
    private class Run(val completion: (PlaybackOutcome) -> Unit)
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
        output.play(EarconSynth.samples(earcon)) { outcome ->
            if (current === run) {
                current = null
                run.completion(outcome)
            }
        }
    }

    fun stop() {
        generation++
        retire()
    }

    private fun retire() {
        val old = current ?: return
        current = null // A synchronous stop callback belongs to the retired generation.
        output.stop()
        old.completion(PlaybackOutcome.Cancelled)
    }
}
