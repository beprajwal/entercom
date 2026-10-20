package com.beprajwal.entercom.listen

import com.beprajwal.entercom.voice.InputRing
import com.beprajwal.entercom.voice.Pcm16
import com.beprajwal.entercom.voice.InputStatus
import com.beprajwal.entercom.voice.InputAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor

/** Adapter over A5's existing input owner. Neither this port nor a subscriber appends PCM twice. */
interface ListenCapture {
    val ring: InputRing
    val run: Long
    val level: Float
    val live: Boolean
    val runStartFrame: Long get() = ring.runStartFrame
    fun observeStatus(listener: (InputStatus) -> Unit): AutoCloseable = AutoCloseable { }
    fun acquire(): AutoCloseable
    fun subscribe(feed: (AudioFeed) -> Unit): AutoCloseable
}
class ClipUnavailable(message: String) : IllegalStateException(message)

/** Owner-dispatcher session; capture callbacks only offer owned blocks to a bounded channel. */
class ListenPipeline(private val scope: CoroutineScope, private val capture: ListenCapture,
    private val recognizer: RecognitionPort, private val sourceFactory: () -> AudioSource) {
    private var epoch = 0L
    private var source: AudioSource? = null
    private var lease: AutoCloseable? = null
    private var subscription: AutoCloseable? = null
    private var statusSubscription: AutoCloseable? = null
    private var writer: Job? = null
    private var queue: Channel<AudioFeed>? = null
    private var active = false
    private var labels: List<String> = emptyList()
    private val clock = SessionClock()
    private var assembler = ResultAssembler(clock)
    var ready = false; private set
    val actualMicLive: Boolean get() = active && ready && capture.live
    val run: Long get() = capture.run
    val audioNow: Double get() = capture.ring.audioNow
    val level: Float get() = capture.level
    fun start(language: String, labels: List<String>, onSegment: (AssembledResult) -> Unit,
        onFailure: (FailureKind) -> Unit, onReady: () -> Unit = {}, onEnded: () -> Unit = {}) {
        stop()
        val token = ++epoch
        this.labels = labels.toList()
        active = true
        fun current() = active && epoch == token
        fun fail(kind: FailureKind) {
            if (!current()) return
            stop(); onFailure(kind)
        }
        var readinessNotified = false
        fun notifyReady() {
            if (current() && !readinessNotified && actualMicLive) {
                readinessNotified = true
                onReady()
            }
        }
        try {
            val acquired = capture.acquire()
            if (!current()) { safely { acquired.close() }; return }
            lease = acquired
            var run = capture.run
            clock.beginSession(token, run); assembler = ResultAssembler(clock)
            val observing = capture.observeStatus { status ->
                if (!current()) return@observeStatus
                when (status.availability) {
                    InputAvailability.Active -> notifyReady()
                    InputAvailability.Silenced, InputAvailability.Stopped -> fail(FailureKind.Audio)
                    InputAvailability.Unavailable -> fail(if (status.reason?.contains("PERMISSION") == true) FailureKind.Permission else FailureKind.Audio)
                    InputAvailability.Starting -> Unit
                }
            }
            if (!current()) { safely { observing.close() }; return }
            statusSubscription = observing
            val pipe = sourceFactory()
            if (!current()) { safely { pipe.close() }; return }
            source = pipe
            val channel = Channel<AudioFeed>(10); queue = channel
            writer = scope.launch {
                try {
                    for (block in channel) {
                        if (!current()) break
                        if (clock.firstFrame == null) {
                            run = block.run
                            clock.beginSession(token, run)
                        }
                        if (capture.run != run || !clock.submitted(block)) { fail(FailureKind.Audio); break }
                        notifyReady()
                        if (!current()) break
                        pipe.write(Pcm16.encode(block.samples))
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { fail(FailureKind.Audio) }
            }
            val subscribed = capture.subscribe { feed ->
                // Keep the audio read thread nonblocking, even if the provider stops reading its pipe.
                var offset = 0
                while (offset < feed.samples.size) {
                    val end = minOf(offset + 320, feed.samples.size)
                    val owned = AudioFeed(feed.run, feed.firstFrame + offset, feed.samples.copyOfRange(offset, end))
                    if (channel.trySend(owned).isFailure) { scope.launch { fail(FailureKind.Audio) }; break }
                    offset = end
                }
            }
            if (!current()) { safely { subscribed.close() }; return }
            subscription = subscribed
            recognizer.start(token, language, this.labels, pipe) { event ->
                if (!current() || event.session != token) return@start
                if (clock.firstFrame != null && capture.run != run) { fail(FailureKind.Audio); return@start }
                when (event) {
                    is RecognitionEvent.Ready -> { ready = true; notifyReady() }
                    is RecognitionEvent.SpeechBegan -> assembler.speechBegan(token)
                    is RecognitionEvent.Text -> assembler.assemble(event)?.let(onSegment)
                    is RecognitionEvent.Failed -> fail(event.kind)
                    is RecognitionEvent.Ended -> { stop(); onEnded() }
                }
            }
        } catch (cancelled: CancellationException) { stop(); throw cancelled }
        catch (_: SecurityException) { fail(FailureKind.Permission) }
        catch (_: Exception) { fail(FailureKind.Audio) }
    }
    /** Current window matcher updates immediately; recognizer bias takes effect on its next session. */
    fun updateLabels(labels: List<String>) { this.labels = labels.toList() }
    fun clip(from: Double, to: Double): FloatArray = synchronized(capture.ring) {
        require(from.isFinite() && to.isFinite())
        if (!active || capture.run != clock.run) throw ClipUnavailable("COMMAND CAPTURE CHANGED")
        val start = floor(maxOf(0.0, from) * InputRing.SAMPLE_RATE).toLong()
        if (start < capture.runStartFrame) throw ClipUnavailable("COMMAND CAPTURE CHANGED")
        val end = minOf(capture.ring.written, ceil(maxOf(from, to) * InputRing.SAMPLE_RATE).toLong())
        if (end <= start) return@synchronized FloatArray(0)
        val samples = capture.ring.slice(start, end)
        if (samples.size.toLong() != end - start) throw ClipUnavailable("COMMAND AUDIO OVERWRITTEN")
        samples
    }
    private inline fun safely(action: () -> Unit) {
        try { action() } catch (_: Exception) { /* Retired resources cannot retain the other owners. */ }
    }
    fun stop() {
        epoch++ // Retire callbacks before closing descriptors or releasing a capture owner.
        val wasActive = active; active = false; ready = false
        val oldStatusSubscription = statusSubscription; statusSubscription = null
        safely { oldStatusSubscription?.close() }
        val oldSubscription = subscription; subscription = null
        safely { oldSubscription?.close() }
        queue?.close(); queue = null
        val oldSource = source; source = null
        safely { oldSource?.close() } // Unblocks descriptor writer before its cancellation.
        writer?.cancel(); writer = null
        if (wasActive) { safely { recognizer.cancel() }; safely { recognizer.close() } }
        val oldLease = lease; lease = null
        safely { oldLease?.close() }
    }
}
