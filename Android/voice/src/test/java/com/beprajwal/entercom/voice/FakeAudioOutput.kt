package com.beprajwal.entercom.voice

/** Owner-thread fake: resources retire before completion, including reentrant cancellation callbacks. */
class FakeAudioOutput(var reached: Int = 0, var synchronous: Boolean = false) : AudioOutput {
    private class Run(val complete: (PlaybackOutcome) -> Unit, var retired: Boolean = false)
    private val runs = mutableListOf<Run>()
    private var current: Run? = null
    val log = mutableListOf<String>()
    val playedSamples = mutableListOf<FloatArray>()
    val callbacks: List<(PlaybackOutcome) -> Unit> get() = runs.map { it.complete }
    var retiredRuns = 0
        private set
    var onPause: (() -> Unit)? = null
    override fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit) {
        log += "clip${samples.size}@$from"; playedSamples += samples
        begin(onComplete, synchronous || from >= samples.size)
    }
    override fun speak(text: String, onComplete: (PlaybackOutcome) -> Unit) {
        log += "say:$text"; begin(onComplete, synchronous)
    }
    private fun begin(done: (PlaybackOutcome) -> Unit, immediate: Boolean) {
        val run=Run(done); runs += run; current=run
        if(immediate) finishCurrent()
    }
    private fun retire(run: Run) {
        if(current===run) current=null
        if(!run.retired) { run.retired=true;retiredRuns++ }
    }
    override fun pauseClip(): Int {
        log += "pause"
        val old=current
        if(old!=null) { retire(old);old.complete(PlaybackOutcome.Cancelled) }
        onPause?.invoke()
        return reached
    }
    override fun stopSpeaking() {
        log += "stopSpeaking"
        current?.let { retire(it);it.complete(PlaybackOutcome.Cancelled) }
    }
    override fun playbackDidBecomeIdle() { log += "idle" }
    fun finishCurrent(outcome: PlaybackOutcome = PlaybackOutcome.NaturalEnd) {
        val run=current ?: return
        retire(run);run.complete(outcome)
    }
}
