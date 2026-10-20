package com.beprajwal.entercom.voice

import kotlin.math.ceil
import kotlin.math.floor

/** Speaker intervals stamped on the microphone's audio clock, confined to the controller's owner. */
class OwnAudioTimeline(var before: Double = .25, var after: Double = .5, var horizon: Double = 30.0) {
    data class Interval(val start: Double, val end: Double?)
    private val history = mutableListOf<Interval>()
    val intervals: List<Interval> get() = history.toList()
    val isPlaying: Boolean get() = history.lastOrNull()?.end == null && history.isNotEmpty()

    fun mark(playing: Boolean, at: Double) {
        if (playing == isPlaying) return
        if (playing) history += Interval(at, null)
        else history[history.lastIndex] = history.last().copy(end = at)
        history.removeAll { (it.end ?: Double.POSITIVE_INFINITY) < at - horizon }
    }

    fun reset(playingNow: Boolean = false) {
        history.clear()
        if (playingNow) history += Interval(0.0, null)
    }

    /** Word boundaries are inclusive, including the before/after slack. */
    fun overlaps(start: Double, end: Double): Boolean = history.any {
        start <= (it.end ?: Double.POSITIVE_INFINITY) + after && end >= it.start - before
    }

    fun filter(segment: TranscriptSegment): TranscriptSegment? {
        if (history.isEmpty()) return segment
        if (segment.words.isEmpty()) return segment.takeUnless { overlaps(it.start, it.end) }
        val kept = segment.words.filterNot { overlaps(it.start, it.end) }
        if (kept.isEmpty()) return null
        if (kept.size == segment.words.size) return segment
        return TranscriptSegment(kept.joinToString(" ") { it.text }, kept.first().start, kept.last().end, segment.isFinal, kept)
    }

    /** Outward-rounded cuts merge through a monotonic cursor; returned samples are always owned. */
    fun removingOwnAudio(samples: FloatArray, startingAt: Double, sampleRate: Double): FloatArray {
        require(sampleRate.isFinite() && sampleRate > 0)
        require(startingAt.isFinite())
        if (history.isEmpty() || samples.isEmpty()) return samples.copyOf()
        val to = startingAt + samples.size.toDouble() / sampleRate
        val result = FloatArray(samples.size)
        var size = 0
        var cursor = 0
        for (interval in history) {
            val cutStart = maxOf(startingAt, interval.start - before)
            // Clamp an open interval's infinity before converting to an array index.
            val cutEnd = minOf(to, (interval.end ?: Double.POSITIVE_INFINITY) + after)
            if (cutEnd <= cutStart) continue
            val a = floor((cutStart - startingAt) * sampleRate).coerceIn(cursor.toDouble(), samples.size.toDouble()).toInt()
            val b = ceil((cutEnd - startingAt) * sampleRate).coerceIn(0.0, samples.size.toDouble()).toInt()
            samples.copyInto(result, size, cursor, a)
            size += a - cursor
            cursor = maxOf(cursor, b)
        }
        samples.copyInto(result, size, cursor, samples.size)
        size += samples.size - cursor
        return result.copyOf(size)
    }
}
