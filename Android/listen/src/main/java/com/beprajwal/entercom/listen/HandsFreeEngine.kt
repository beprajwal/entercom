package com.beprajwal.entercom.listen

import com.beprajwal.entercom.voice.OwnAudioTimeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface HandsFreeState {
    data object Idle : HandsFreeState
    data object Starting : HandsFreeState
    data object WakeListening : HandsFreeState
    data class Listening(val trigger: ListenTrigger) : HandsFreeState
    data class Suspended(val reason: String) : HandsFreeState
    data class Failed(val reason: String) : HandsFreeState
}

/** Main/owner-dispatcher orchestration. Preparation never requests permission or downloads a model. */
class HandsFreeEngine(private val scope: CoroutineScope, private val pipeline: ListenPipeline,
    labels: List<String>, private val now: () -> Double, private val language: String = "en-US",
    private val onWindowOpened: (ListenTrigger) -> Unit = {},
    private val onResult: (CommandResult, ListenTrigger) -> Unit = { _, _ -> },
    private val isEcho: () -> Boolean = { false },
    private val onClipFailure: (String) -> Unit = {}) {
    private val mutableState = MutableStateFlow<HandsFreeState>(HandsFreeState.Idle)
    val state: StateFlow<HandsFreeState> = mutableState.asStateFlow()
    var requestedWake = false; private set
    var modelStatus: SpeechModelState = SpeechModelState.Unknown; private set
    var heard = ""; private set
    val deadline: Double? get() = listener?.window?.nextDeadline
    val actualMicLive: Boolean get() = pipeline.actualMicLive
    val level: Float get() = pipeline.level
    var timing = Timing()
    private var labels = labels.toList()
    private var matcher = KeyMatcher(labels)
    private val detector = WakeWordDetector(now = now)
    private val ownAudio = OwnAudioTimeline()
    private var listener: CommandListener? = null
    private var microphoneGranted = false
    private var foregroundEligible = false
    private var suspendedForPtt = false
    private var running = false
    private var pendingButton = false
    private var retiring = false
    private var epoch = 0L
    private var captureRun: Long? = null
    private var retry: Job? = null
    private var echoSampler: Job? = null
    private var failures = 0

    fun updateReadiness(model: SpeechModelState, microphoneGranted: Boolean, foregroundEligible: Boolean) {
        modelStatus = model; this.microphoneGranted = microphoneGranted; this.foregroundEligible = foregroundEligible
        if (running && blockedReason() != null) {
            retireSession(cancelWindow = true)
            mutableState.value = HandsFreeState.Suspended(blockedReason()!!)
        } else if (requestedWake && !suspendedForPtt) ensureRunning()
    }
    private fun blockedReason(): String? = when {
        modelStatus != SpeechModelState.Installed -> "VOICE MODEL NOT READY"
        !microphoneGranted -> "MICROPHONE ACCESS REQUIRED"
        !foregroundEligible -> "OPEN ENTERCOM TO ENABLE MIC"
        suspendedForPtt -> "DIRECT TALK ACTIVE"
        else -> null
    }
    fun setWakeListening(on: Boolean) {
        if (retiring) return
        val changed = requestedWake != on
        requestedWake = on
        if (changed) { failures = 0; retry?.cancel(); retry = null }
        if (on) ensureRunning()
        else if (listener == null && !pendingButton) { retireSession(false); mutableState.value = HandsFreeState.Idle }
    }
    fun openCommandWindow() {
        if (retiring) return
        if (listener != null || pendingButton) return
        pendingButton = true
        ensureRunning()
        if (pipeline.actualMicLive) { pendingButton = false; openWindow(ListenTrigger.Button, Boundary(pipeline.audioNow)) }
    }
    fun toggleCommandWindow() {
        if (listener != null || pendingButton) cancelCommandWindow()
        else openCommandWindow()
    }
    fun cancelCommandWindow() {
        if (retiring) return
        if (!pendingButton) { listener?.cancel(); return }
        pendingButton = false
        // Retire the old button resources before callbacks can open a replacement.
        if (!requestedWake) { retireSession(false); mutableState.value = HandsFreeState.Idle }
        onResult(CommandResult.Cancelled, ListenTrigger.Button)
    }
    fun updateLabels(labels: List<String>) {
        this.labels = labels.toList(); matcher = KeyMatcher(labels); listener?.updateMatcher(matcher); pipeline.updateLabels(labels)
    }
    fun suspendForPtt() {
        suspendedForPtt = true; pendingButton = false; retireSession(true)
        mutableState.value = HandsFreeState.Suspended("DIRECT TALK ACTIVE")
    }
    fun resumeAfterPtt() {
        suspendedForPtt = false
        if (requestedWake) ensureRunning() else mutableState.value = HandsFreeState.Idle
    }
    fun stop() {
        requestedWake = false; pendingButton = false; suspendedForPtt = false; failures = 0
        retireSession(true); mutableState.value = HandsFreeState.Idle
    }
    private fun ensureRunning() {
        if (retiring) return
        if (running || retry != null) return
        blockedReason()?.let { mutableState.value = HandsFreeState.Suspended(it); return }
        val token = ++epoch
        running = true; mutableState.value = HandsFreeState.Starting
        if (!running || token != epoch || retiring) return
        pipeline.start(language, labels,
            onSegment = { if (running && token == epoch) handle(it) },
            onFailure = { if (token == epoch) sessionFailed(it) },
            onReady = {
                if (running && token == epoch && pipeline.actualMicLive) {
                    if (captureRun != pipeline.run) {
                        captureRun = pipeline.run; detector.resetAudioClock(); ownAudio.reset()
                        ownAudio.mark(isEcho(), pipeline.audioNow)
                    }
                    echoSampler?.cancel()
                    echoSampler = scope.launch {
                        while (isActive && running && token == epoch) { delay(40); markOwnAudio(isEcho()) }
                    }
                    if (pendingButton) { pendingButton = false; openWindow(ListenTrigger.Button, Boundary(pipeline.audioNow)) }
                    else mutableState.value = if (requestedWake) HandsFreeState.WakeListening else HandsFreeState.Idle
                }
            },
            onEnded = { if (token == epoch) sessionFailed(FailureKind.NoMatch) })
    }
    /** Call from actual playback events; the app excludes the listen-open beep from this signal. */
    fun markOwnAudio(playing: Boolean) { if (running) ownAudio.mark(playing, pipeline.audioNow) }
    private fun handle(result: AssembledResult) {
        if (!pipeline.actualMicLive) return
        if (KeyMatcher.normalize(result.segment.text).isNotEmpty()) failures = 0
        markOwnAudio(isEcho())
        val segment = ownAudio.filter(result.segment)
        if (segment == null) { detector.suppress(result.segment.end); return }
        val current = listener
        if (current != null) {
            current.ingest(segment)
            if (listener === current && current.isOpen) heard = current.heard
            return
        }
        if (!requestedWake) return
        val hit = detector.ingest(segment) ?: return
        openWindow(ListenTrigger.Wake, Boundary(hit))
        listener?.let { l -> l.ingest(segment); if (listener === l && l.isOpen) heard = l.heard }
    }
    private fun openWindow(trigger: ListenTrigger, boundary: Boundary) {
        if (listener != null) return
        heard = ""
        val window = CommandListener(matcher, boundary, trigger, timing, scope, now,
            audioNow = { pipeline.audioNow },
            cutClip = { from, to ->
                try { ownAudio.removingOwnAudio(pipeline.clip(from, to), from, 16000.0) }
                catch (error: ClipUnavailable) {
                    retireSession(true)
                    val reason = error.message ?: "COMMAND AUDIO UNAVAILABLE"
                    mutableState.value = HandsFreeState.Failed(reason)
                    onClipFailure(reason)
                    FloatArray(0)
                }
            },
            onFinish = { closed(it, trigger) })
        listener = window; mutableState.value = HandsFreeState.Listening(trigger)
        if (listener !== window || !window.isOpen || retiring) return
        onWindowOpened(trigger)
        if (listener === window) window.startTimer()
    }
    private fun closed(result: CommandResult, trigger: ListenTrigger) {
        listener = null; heard = ""; detector.suppress(pipeline.audioNow)
        if (!retiring) {
            if (requestedWake && running) mutableState.value = HandsFreeState.WakeListening
            else { retireSession(false); mutableState.value = HandsFreeState.Idle }
        }
        onResult(result, trigger)
    }
    private fun retireSession(cancelWindow: Boolean) {
        epoch++; running = false; retry?.cancel(); retry = null; echoSampler?.cancel(); echoSampler = null
        retiring = true
        if (cancelWindow) listener?.cancel()
        retiring = false
        pipeline.stop()
    }
    private fun sessionFailed(kind: FailureKind) {
        retireSession(true); pendingButton = false
        if (!requestedWake || suspendedForPtt) { mutableState.value = HandsFreeState.Idle; return }
        val expected = kind == FailureKind.NoMatch || kind == FailureKind.SpeechTimeout
        val transient = kind in setOf(FailureKind.Busy, FailureKind.Audio, FailureKind.Client, FailureKind.Other)
        if (!expected && !transient) { mutableState.value = HandsFreeState.Failed(kind.name); return }
        if (transient) failures++
        if (failures > 3) { mutableState.value = HandsFreeState.Failed("RECOGNIZER RETRY LIMIT"); return }
        val millis = if (expected) 500L else listOf(500L, 1000L, 2000L)[failures - 1]
        mutableState.value = HandsFreeState.Suspended("RECOGNIZER RESTART")
        val token = epoch
        retry = scope.launch {
            delay(millis); retry = null
            if (requestedWake && !suspendedForPtt && token == epoch) ensureRunning()
        }
    }
}
