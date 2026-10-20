package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ceil

data class Timing(val endOfSpeech: Double = 1.2, val noSpeechTimeout: Double = 4.0,
    val recognizerGrace: Double = 0.7, val hardCap: Double = 10.0, val boundarySlack: Double = 0.15,
    val maxExtraWords: Int = 2)
data class Boundary(val audioStart: Double, val wakeSegmentStart: Double? = null, val wordsThroughWake: Int = 0) {
    constructor(wake: WakeHit) : this(wake.wordEnd, wake.segmentStart, wake.wordsThroughWake)
}
sealed interface Outcome { data class Preset(val label: String) : Outcome; data object Speech : Outcome; data object Silence : Outcome }
class CommandWindow(matcher: KeyMatcher, val boundary: Boundary, val openedAt: Double, val timing: Timing = Timing()) {
    var matcher: KeyMatcher = matcher; private set
    fun updateMatcher(matcher: KeyMatcher) { if (isOpen) this.matcher = matcher }
    private val heardBySegment = sortedMapOf<Long, String>()
    var heard = ""; private set
    var lastNewWordsAt: Double? = null; private set
    var lastWordEnd: Double? = null; private set
    var outcome: Outcome? = null; private set
    val isOpen: Boolean get() = outcome == null
    val nextDeadline: Double? get() = if (!isOpen) null else lastNewWordsAt?.takeIf { heard.isNotEmpty() }
        ?.let { minOf(it + timing.endOfSpeech, openedAt + timing.hardCap) }
        ?: (openedAt + timing.noSpeechTimeout + timing.recognizerGrace)
    fun ingest(segment: TranscriptSegment, now: Double): Outcome? {
        if (!isOpen) return null
        val post = postBoundaryText(segment)
        val key = milliseconds(segment.start)
        if (segment.isFinal) {
            val end = milliseconds(segment.end)
            heardBySegment.keys.removeAll { it > key && it < end }
        }
        if (post.isEmpty()) heardBySegment.remove(key) else heardBySegment[key] = post
        val joined = heardBySegment.values.joinToString(" ")
        if (joined != heard) { if (joined.isNotEmpty()) lastNewWordsAt = now; heard = joined }
        if (post.isNotEmpty()) {
            val end = segment.words.filter { it.start >= boundary.audioStart - timing.boundarySlack }.maxOfOrNull { it.end } ?: segment.end
            lastWordEnd = maxOf(lastWordEnd ?: end, end)
        }
        if (segment.isFinal) matcher.exactUtterance(heard)?.let { return close(Outcome.Preset(it)) }
        return null
    }
    fun tick(now: Double): Outcome? {
        val deadline = nextDeadline ?: return null
        if (now < deadline - 1e-6) return null
        return close(if (heard.isEmpty()) Outcome.Silence else matcher.matchCommand(heard, timing.maxExtraWords)?.let(Outcome::Preset) ?: Outcome.Speech)
    }
    private fun close(value: Outcome): Outcome { outcome = value; return value }
    private fun postBoundaryText(segment: TranscriptSegment): String {
        val cutoff = boundary.audioStart - timing.boundarySlack
        var post = ""
        if (segment.words.isNotEmpty()) post = KeyMatcher.normalize(segment.words.filter { it.start >= cutoff }.joinToString(" ") { it.text })
        else boundary.wakeSegmentStart?.let { if (abs(segment.start - it) < .05) post = KeyMatcher.words(KeyMatcher.normalize(segment.text)).drop(boundary.wordsThroughWake).joinToString(" ") }
        if (post.isEmpty() && segment.start >= cutoff) post = KeyMatcher.normalize(segment.text)
        return post
    }
    private fun milliseconds(seconds: Double): Long {
        val x = seconds * 1000
        return (if (x >= 0) floor(x + .5) else ceil(x - .5)).toLong()
    }
}
