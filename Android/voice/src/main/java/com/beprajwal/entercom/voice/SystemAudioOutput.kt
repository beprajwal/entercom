package com.beprajwal.entercom.voice

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main/owner-thread output assembly. Queue holds focus across clips, hazards, rogers and quiet gaps. */
class SystemAudioOutput(
    focusBackend: FocusBackend,
    trackFactory: (Int) -> TrackDevice,
    speechEngine: SpeechEngine?,
    languageTag: String,
    ownerScope: CoroutineScope,
    writerDispatcher: CoroutineDispatcher,
    private val onFocusChange: (FocusChange) -> Unit = {},
    onDiagnostic: (PlaybackOutcome) -> Unit = {},
    private val onPlaybackIdle:()->Unit = {},
) : AudioOutput, AutoCloseable {
    private var closed = false
    private var stopping = false
    private var queueLease: AudioFocus.Lease? = null
    private var leaseGeneration = 0L
    private var lifecycleGeneration = 0L
    private var clipSounding = false
    private var speechSounding = false
    private var cueSounding = false
    private var cueMayEcho = true
    private val echoSounding = MutableStateFlow(false)
    /** Speech recognition excludes only the listen-open beep; PTT keeps every output interval. */
    val speechEchoActive: StateFlow<Boolean> = echoSounding.asStateFlow()
    private val sounding = MutableStateFlow(false)
    val isOwnAudioPlaying: StateFlow<Boolean> = sounding.asStateFlow()
    private val focus = AudioFocus(focusBackend, ::focusChanged)
    private val clips = AudioTrackOutput(trackFactory, ownerScope, writerDispatcher, ::queueGate) {
        clipSounding = it; updateSounding()
    }
    private val cueTrack = AudioTrackOutput(trackFactory, ownerScope, writerDispatcher, onSounding = {
        cueSounding = it; updateSounding()
    })
    private val speech = SpeechOutput(speechEngine, languageTag, ownerScope, beforeSpeak = ::queueGate, onSounding = {
        speechSounding = it; updateSounding()
    })
    val speechStatus: StateFlow<SpeechStatus> = speech.status
    private val cueOutput = CueOutput()
    val earcons = EarconPlayer(cueOutput)
    val queue = PlaybackQueue(RogerAfterClips(this, earcons, ownerScope), onDiagnostic)

    private fun queueGate(): PlaybackOutcome? {
        if (closed || stopping) return PlaybackOutcome.Cancelled
        val held = queueLease
        if (held?.isValid == true) return if (held.canPlay) null else PlaybackOutcome.FocusDenied
        val token = ++leaseGeneration
        queueLease = null
        held?.close()
        val acquired = focus.acquire()
        // A synchronous focus callback may have started a new request or stopped this loop.
        if (token != leaseGeneration || closed || stopping) {
            acquired?.close()
            return PlaybackOutcome.Cancelled
        }
        queueLease = acquired
        return if (acquired?.canPlay == true) null else PlaybackOutcome.FocusDenied
    }

    override fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit) {
        if (closed || stopping) onComplete(PlaybackOutcome.Cancelled)
        else clips.playClip(samples, from, onComplete)
    }
    override fun pauseClip(): Int = clips.pauseClip()
    override fun speak(text: String, onComplete: (PlaybackOutcome) -> Unit) {
        if (closed || stopping) onComplete(PlaybackOutcome.Cancelled) else speech.speak(text, onComplete)
    }
    override fun stopSpeaking() = speech.stop()
    override fun playbackDidBecomeIdle() {
        val lifecycle=lifecycleGeneration
        val token=++leaseGeneration
        val old = queueLease; queueLease = null
        clips.playbackDidBecomeIdle()
        old?.close() // A sounding observer may have acquired a newer lease during the pause.
        // Cleanup can synchronously start a replacement through a sounding/focus observer.
        if(!closed&&!stopping&&lifecycleGeneration==lifecycle&&leaseGeneration==token)onPlaybackIdle()
    }
    fun refreshVoices() = speech.refreshVoices()

    /** Off-air/switch: retire all old requests, including suspended work, while retaining reusable engines. */
    fun stop() {
        if (!closed) halt()
    }
    private fun halt() {
        lifecycleGeneration++
        leaseGeneration++
        stopping = true
        try {
            queue.permanentFocusLoss()
            earcons.stop()
            clips.pauseClip()
            speech.stop()
            val old = queueLease; queueLease = null
            old?.close()
        } finally { stopping = false }
    }

    private fun focusChanged(change: FocusChange) {
        if (closed) return
        val lifecycle = lifecycleGeneration
        when (change) {
            FocusChange.LossTransient, FocusChange.LossCanDuck -> {
                queue.suspendForFocus()
                if (closed || lifecycle != lifecycleGeneration) return
                earcons.stop()
            }
            FocusChange.Gain -> queue.resumeAfterFocus()
            FocusChange.LossPermanent -> {
                leaseGeneration++
                val old = queueLease; queueLease = null
                old?.close()
                queue.permanentFocusLoss()
                if (closed || lifecycle != lifecycleGeneration) return
                earcons.stop()
            }
        }
        // Capture/loop policy remains with VoiceSession; healthy mic status is never invented here.
        if (!closed && lifecycle == lifecycleGeneration) onFocusChange(change)
    }

    private fun updateSounding() {
        sounding.value = clipSounding || speechSounding || cueSounding
        echoSounding.value = clipSounding || speechSounding || (cueSounding && cueMayEcho)
    }

    override fun close() {
        if (closed) return
        closed = true
        halt()
        speech.close()
        clips.close()
        cueTrack.close()
        focus.close()
    }
    suspend fun awaitClosed() { clips.awaitClosed(); cueTrack.awaitClosed() }

    private inner class CueOutput : EarconOutput {
        private inner class Run(val completion: (PlaybackOutcome) -> Unit) {
            var lease: AudioFocus.Lease? = null
            var started = false
            var cancelled = false
            var done = false
            val stopped = mutableListOf<() -> Unit>()
        }
        private var current: Run? = null
        override fun play(samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit) = playCue(samples, true, onComplete)
        override fun play(earcon: Earcon, samples: FloatArray, onComplete: (PlaybackOutcome) -> Unit) =
            playCue(samples, earcon != Earcon.ListenOpen, onComplete)
        private fun playCue(samples: FloatArray, mayEcho: Boolean, onComplete: (PlaybackOutcome) -> Unit) {
            if (closed || stopping) { onComplete(PlaybackOutcome.Cancelled); return }
            val run = Run(onComplete)
            current = run
            run.lease = focus.acquire()
            if (run.cancelled || current !== run) { finish(run, PlaybackOutcome.Cancelled); return }
            if (run.lease?.canPlay != true) { finish(run, PlaybackOutcome.FocusDenied); return }
            run.started = true
            cueMayEcho = mayEcho
            cueTrack.playClip(samples, 0) { finish(run, if (run.cancelled) PlaybackOutcome.Cancelled else it) }
        }
        override fun stop() = stop {}
        override fun stop(onStopped: () -> Unit) {
            val run = current
            current = null
            if (run == null) { onStopped(); return }
            run.cancelled = true
            run.stopped += onStopped
            if (run.started) cueTrack.pauseClip() // Its callback releases the lease after physical cleanup.
        }
        private fun finish(run: Run, outcome: PlaybackOutcome) {
            if (run.done) return
            run.done = true
            if (current === run) current = null
            run.lease?.close()
            run.lease = null
            run.completion(outcome)
            run.stopped.toList().forEach { it() }
        }
    }
}
