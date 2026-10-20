package com.beprajwal.entercom.voice

/** Arrival-order playback, confined to the service's owner dispatcher. Urgent speech pauses clips. */
class PlaybackQueue(
    private val output: AudioOutput,
    private val onDiagnostic: (PlaybackOutcome) -> Unit = {},
    private val maxPending: Int = 40,
) {
    init { require(maxPending>0) }
    private sealed interface Item {
        class Clip(val samples: FloatArray, var from: Int = 0, val protected: Boolean = false) : Item
        class Speech(val text: String) : Item
    }
    private val pending = mutableListOf<Item>()
    private var current: Item? = null
    private var generation = 0L
    private var urgentAhead = 0
    private var suspended = false
    private var busyRun = false
    private var mutations = 0
    private var driving = false
    val isIdle: Boolean get() = current == null && pending.isEmpty()

    fun enqueueClip(samples: FloatArray) = mutate {
        pending += Item.Clip(samples.copyOf())
        busyRun = true
    }

    fun enqueueSpeech(text: String, urgent: Boolean = false) = mutate {
        busyRun = true
        if (!urgent) pending += Item.Speech(text)
        else {
            val clip = current as? Item.Clip
            if (clip != null) {
                current = null
                generation++ // Retire before pause can report cancellation, now or on a later owner turn.
                val parked = Item.Clip(clip.samples, clip.from, true)
                // Reserve arrival order before a reentrant pause callback can enqueue another hazard.
                pending.add(urgentAhead, Item.Speech(text))
                pending.add(urgentAhead + 1, parked)
                urgentAhead++
                parked.from = output.pauseClip().coerceIn(clip.from, clip.samples.size)
            } else {
                pending.add(urgentAhead, Item.Speech(text))
                urgentAhead++
            }
        }
    }

    fun flush() = mutate {
        val wasBusy = busyRun || !isIdle
        pending.clear()
        urgentAhead = 0
        generation++
        val old = current
        current = null
        busyRun = false
        when (old) {
            is Item.Clip -> output.pauseClip()
            is Item.Speech -> output.stopSpeaking()
            null -> Unit
        }
        if (wasBusy) output.playbackDidBecomeIdle()
    }

    fun suspendForFocus() = mutate {
        if (suspended) return@mutate
        suspended = true
        val old = current ?: return@mutate
        current = null
        generation++
        when (old) {
            is Item.Clip -> {
                val parked = Item.Clip(old.samples, old.from, true)
                pending.add(urgentAhead, parked)
                parked.from = output.pauseClip().coerceIn(old.from, old.samples.size)
            }
            is Item.Speech -> {
                // TTS has no stable cursor: restart the complete utterance after waiting hazards.
                pending.add(urgentAhead, old)
                output.stopSpeaking()
            }
        }
    }

    fun resumeAfterFocus() = mutate { suspended = false }

    /** Permanent loss drops old work; a future item may make a new focus request. */
    fun permanentFocusLoss() = mutate { flush(); suspended = false }

    private inline fun mutate(action: () -> Unit) {
        mutations++
        try { action(); boundPending() } finally { mutations--; drive() }
    }

    /** Keep decoded PCM bounded while preserving current/resumable audio and queued hazards. */
    private fun boundPending() {
        var dropped=false
        while(pending.size>maxPending || pending.sumOf { (it as? Item.Clip)?.samples?.size?.toLong() ?: 0L }>maxPending.toLong()*161280) {
            var index=pending.indices.firstOrNull { it>=urgentAhead && (pending[it] as? Item.Clip)?.protected!=true }
            if(index==null)index=pending.indices.lastOrNull { (pending[it] as? Item.Clip)?.protected!=true }
            if(index==null)break
            pending.removeAt(index)
            if(index<urgentAhead)urgentAhead--
            dropped=true
        }
        if(dropped)onDiagnostic(PlaybackOutcome.Failed("VOICE QUEUE FULL · PENDING AUDIO DROPPED"))
    }

    /** Iteration handles outputs that complete synchronously, without nested starts or idle callbacks. */
    private fun drive() {
        if (driving || mutations != 0 || suspended) return
        driving = true
        try {
            while (!suspended && current == null) {
                if (pending.isEmpty()) {
                    if (!busyRun) return
                    busyRun = false
                    output.playbackDidBecomeIdle()
                    // The idle hook may itself enqueue a new run.
                    continue
                }
                val item = pending.removeAt(0)
                if (urgentAhead > 0) urgentAhead--
                current = item
                val token = ++generation
                val complete: (PlaybackOutcome) -> Unit = { finished(token, it) }
                when (item) {
                    // The platform receives its own copy; a later resume keeps the queue's snapshot.
                    is Item.Clip -> output.playClip(item.samples.copyOf(), item.from, complete)
                    is Item.Speech -> output.speak(item.text, complete)
                }
            }
        } finally { driving = false }
    }

    private fun finished(token: Long, outcome: PlaybackOutcome) = mutate {
        if (token != generation || current == null) return@mutate
        current = null
        if (outcome is PlaybackOutcome.Failed || outcome == PlaybackOutcome.FocusDenied) onDiagnostic(outcome)
    }
}
