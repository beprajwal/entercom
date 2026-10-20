package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil

/** Owner-dispatcher command window. Cancellation retires its timer before calling the result sink. */
class CommandListener(matcher: KeyMatcher, boundary: Boundary, val trigger: ListenTrigger,
    timing: Timing = Timing(), private val scope: CoroutineScope, private val now: () -> Double,
    private val audioNow: () -> Double, private val cutClip: (Double, Double) -> FloatArray,
    private val onFinish: (CommandResult) -> Unit) {
    val window = CommandWindow(matcher, boundary, now(), timing)
    var result: CommandResult? = null; private set
    val isOpen: Boolean get() = result == null
    val heard: String get() = window.heard
    private var timer: Job? = null
    private var timerArmed = false
    fun ingest(segment: TranscriptSegment) {
        if (!isOpen) return
        window.ingest(segment, now())?.let(::finish) ?: rearm()
    }
    fun tick() { if (isOpen) window.tick(now())?.let(::finish) }
    fun updateMatcher(matcher: KeyMatcher) { if (isOpen) window.updateMatcher(matcher) }
    fun cancel() { if (isOpen) complete(CommandResult.Cancelled) }
    fun startTimer() { rearm(force = true) }
    private fun rearm(force: Boolean = false) {
        if ((!force && !timerArmed) || !isOpen) return
        val deadline = window.nextDeadline ?: return
        timerArmed = true; timer?.cancel()
        timer = scope.launch {
            delay(ceil(maxOf(.02, deadline - now()) * 1000).toLong())
            tick()
            if (isOpen) rearm()
        }
    }
    private fun finish(outcome: Outcome) {
        when (outcome) {
            is Outcome.Preset -> complete(CommandResult.Preset(outcome.label))
            Outcome.Silence -> complete(CommandResult.Silence)
            Outcome.Speech -> {
                val (from, to) = clipRange(window.boundary.audioStart, window.lastWordEnd, audioNow())
                val samples = cutClip(from, to)
                complete(if (samples.isEmpty()) CommandResult.Silence else CommandResult.Clip(samples))
            }
        }
    }
    private fun complete(value: CommandResult) {
        if (!isOpen) return
        result = value; timer?.cancel(); timer = null
        onFinish(value)
    }
    companion object {
        fun clipRange(boundary: Double, lastWordEnd: Double?, audioNow: Double, tail: Double = .4, maxSeconds: Double = 10.0): Pair<Double, Double> {
            val from = maxOf(0.0, boundary)
            val end = lastWordEnd?.let { minOf(audioNow, it + tail) } ?: audioNow
            return from to minOf(maxOf(end, from), from + maxSeconds)
        }
    }
}
