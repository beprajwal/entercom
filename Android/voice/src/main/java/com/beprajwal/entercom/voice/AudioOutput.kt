package com.beprajwal.entercom.voice

/** One terminal result, delivered on the owner after the output generation releases its resources. */
sealed interface PlaybackOutcome {
    data object NaturalEnd : PlaybackOutcome
    data object Cancelled : PlaybackOutcome
    data object FocusDenied : PlaybackOutcome
    data class Failed(val reason: String) : PlaybackOutcome
}

/** Owner-thread speaker seam. NaturalEnd means rendered/onDone, never merely submitted samples. */
interface AudioOutput {
    fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit)
    /** Stops the clip and returns its absolute rendered frame; its retired completion may be reentrant. */
    fun pauseClip(): Int
    fun speak(text: String, onComplete: (PlaybackOutcome) -> Unit)
    fun stopSpeaking()
    /** Once per busy run; transient focus suspension alone does not abandon the output's hold. */
    fun playbackDidBecomeIdle()
}
