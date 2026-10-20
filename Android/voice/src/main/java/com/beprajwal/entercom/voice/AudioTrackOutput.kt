package com.beprajwal.entercom.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/** A fresh mono stream per run. Write must be nonblocking; cursor counts rendered, not queued frames. */
interface TrackDevice {
    fun write(samples: FloatArray, offset: Int, count: Int): Int
    fun play()
    fun pause()
    fun flush()
    fun renderedFrames(): Long
    fun close()
    /** Optional wakeup only: the output still verifies the rendered cursor after a marker callback. */
    fun setCompletionMarker(frames: Int, onReached: () -> Unit) = Unit
}

/** Extends an unsigned platform head counter. Each new track gets a fresh counter; never feed flush resets. */
class RenderedFrameCounter {
    private var previous = 0L
    private var wraps = 0L
    @Synchronized fun update(raw: Int): Long {
        val unsigned = raw.toLong() and 0xffff_ffffL
        if (unsigned < previous) wraps += 0x1_0000_0000L
        previous = unsigned
        return wraps + unsigned
    }
}

/** Owner-thread facade with one writer and at most one pending replacement. Closing never joins Main. */
class AudioTrackOutput(
    private val factory: (Int) -> TrackDevice,
    private val ownerScope: CoroutineScope,
    writerDispatcher: CoroutineDispatcher,
    private val beforePlay: () -> PlaybackOutcome? = { null },
    private val onSounding: (Boolean) -> Unit = {},
) {
    private class Run(var samples: FloatArray, val from: Int, val completion: (PlaybackOutcome) -> Unit) {
        val control = Any()
        val wakeup = Channel<Unit>(Channel.CONFLATED)
        @Volatile var active = true
        var device: TrackDevice? = null // Guarded by control, except the writer's own local reference.
        var releasing = false
        var reached = from
        var completed = false // Owner only.
        var sounding = false // Owner only.
    }
    private val ownerContext: CoroutineContext = ownerScope.coroutineContext.minusKey(Job)
    private val deliveries = ConcurrentLinkedQueue<Job>()
    private var current: Run? = null
    private var closed = false
    private var generation = 0L
    private val requests = Channel<Run>(Channel.CONFLATED, onUndeliveredElement = { run ->
        run.active = false
        run.samples = floatArrayOf() // A replaced pending run never acquired a physical device.
        deliverLater(run, PlaybackOutcome.Cancelled)
    })
    private val worker = ownerScope.launch(writerDispatcher) {
        try {
            for (run in requests) render(run)
        } finally {
            requests.cancel() // Retire the last pending request even if the owner scope was cancelled.
        }
    }.also { job ->
        // A scope cancelled before first dispatch never enters the actor's finally block.
        job.invokeOnCompletion { requests.cancel() }
    }

    fun playClip(samples: FloatArray, from: Int, onComplete: (PlaybackOutcome) -> Unit) {
        if (closed) { onComplete(PlaybackOutcome.Failed("OUTPUT CLOSED")); return }
        val token = ++generation
        retireCurrent()
        if (generation != token) { onComplete(PlaybackOutcome.Cancelled); return }
        val start = from.coerceIn(0, samples.size)
        if (start == samples.size) { onComplete(PlaybackOutcome.NaturalEnd); return }
        if (samples.any { !it.isFinite() }) { onComplete(PlaybackOutcome.Failed("INVALID PCM")); return }
        val denied = try { beforePlay() } catch (_: Exception) { PlaybackOutcome.Failed("FOCUS REQUEST FAILED") }
        if (generation != token) { onComplete(PlaybackOutcome.Cancelled); return }
        if (denied != null) { onComplete(denied); return }
        val run = Run(samples.copyOf(), start, onComplete)
        current = run
        if (requests.trySend(run).isFailure) {
            run.active = false
            complete(run, PlaybackOutcome.Failed("OUTPUT CLOSED"))
        }
    }

    /** Snapshot the head before flush resets it; cleanup/terminal delivery follows on the writer. */
    fun pauseClip(): Int {
        generation++
        return retireCurrent()
    }

    private fun retireCurrent(): Int {
        val run = current ?: return 0
        current = null
        run.active = false
        synchronized(run.control) {
            if (!run.releasing) run.device?.let { device ->
                try { updateCursor(run, device) } catch (_: Exception) { /* Keep the last measured cursor. */ }
                try { device.pause() } catch (_: Exception) { /* Writer still owns final release. */ }
                try { device.flush() } catch (_: Exception) { /* Writer still owns final release. */ }
            }
        }
        setSounding(run, false)
        run.wakeup.trySend(Unit)
        return run.reached
    }

    fun playbackDidBecomeIdle() { pauseClip() }

    fun close() {
        if (closed) return
        closed = true
        pauseClip()
        requests.cancel()
        worker.cancel()
    }

    /** For disposal on a coroutine, before closing the externally owned writer dispatcher. */
    suspend fun awaitClosed() {
        worker.join()
        while (true) {
            val delivery = deliveries.poll() ?: break
            delivery.join()
        }
    }

    private suspend fun render(run: Run) {
        var device: TrackDevice? = null
        var outcome: PlaybackOutcome = PlaybackOutcome.Cancelled
        try {
            currentCoroutineContext().ensureActive()
            if (!run.active) return
            val samples = run.samples
            device = factory(SAMPLE_RATE)
            synchronized(run.control) { run.device = device }
            if (!run.active) return
            val remaining = samples.size - run.from
            device.setCompletionMarker(remaining) { run.wakeup.trySend(Unit) }
            var written = 0
            var started = false
            while (run.active) {
                currentCoroutineContext().ensureActive()
                var madeProgress = false
                if (written < remaining) {
                    val count = minOf(WRITE_FRAMES, remaining - written)
                    val result = device.write(samples, run.from + written, count)
                    check(result in 0..count) { "AUDIO WRITE FAILED ($result)" }
                    written += result
                    madeProgress = result > 0
                    if (!started && result > 0) {
                        synchronized(run.control) {
                            if (run.active) { device.play(); started = true }
                        }
                        if (started) withContext(ownerContext) {
                            if (run.active && current === run) setSounding(run, true)
                        }
                    }
                }
                synchronized(run.control) {
                    if (run.active) updateCursor(run, device)
                }
                if (run.active && written == remaining && run.reached == samples.size) {
                    outcome = PlaybackOutcome.NaturalEnd
                    return
                }
                if (!madeProgress && run.active) withTimeoutOrNull(POLL_MILLIS) { run.wakeup.receive() }
            }
        } catch (_: CancellationException) {
            outcome = PlaybackOutcome.Cancelled
        } catch (_: Exception) {
            outcome = PlaybackOutcome.Failed("AUDIO OUTPUT FAILED")
        } finally {
            synchronized(run.control) { run.releasing = true }
            // Never hold control while releasing: pause/close on the owner must not wait for teardown.
            device?.let {
                try { it.pause() } catch (_: Exception) { }
                try { it.flush() } catch (_: Exception) { }
                try { it.close() } catch (_: Exception) { outcome = PlaybackOutcome.Failed("AUDIO RELEASE FAILED") }
            }
            run.wakeup.close()
            run.samples = floatArrayOf()
            withContext(NonCancellable + ownerContext) {
                // A pause/close that wins before terminal delivery must never start a roger.
                complete(run, if (run.active) outcome else PlaybackOutcome.Cancelled)
            }
        }
    }

    private fun updateCursor(run: Run, device: TrackDevice) {
        val available = (run.samples.size - run.from).toLong()
        val rendered = device.renderedFrames().coerceIn(0, available)
        run.reached = maxOf(run.reached, run.from + rendered.toInt())
    }

    private fun deliverLater(run: Run, outcome: PlaybackOutcome) {
        deliveries.removeIf { it.isCompleted }
        val delivery = ownerScope.launch(NonCancellable, start = CoroutineStart.LAZY) {
            // Never run a user's reentrant completion inside Channel's undelivered-element hook.
            yield()
            complete(run, outcome)
        }
        deliveries.add(delivery)
        delivery.start()
    }

    private fun complete(run: Run, outcome: PlaybackOutcome) {
        if (run.completed) return
        run.completed = true
        if (current === run) current = null
        setSounding(run, false)
        run.completion(outcome)
    }

    private fun setSounding(run: Run, sounding: Boolean) {
        if (run.sounding == sounding) return
        run.sounding = sounding
        onSounding(sounding)
    }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val WRITE_FRAMES = 320
        private const val POLL_MILLIS = 5L
    }
}
