package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import kotlin.math.abs

data class WakeHit(val variant: String, val wordEnd: Double, val segmentStart: Double,
    val wordsThroughWake: Int, val after: String)
class WakeWordDetector(variants: List<String> = defaultVariants, private val now: () -> Double) {
    var variants: List<String> = variants.map(KeyMatcher::normalize).filter(String::isNotEmpty)
        set(value) { field = value.map(KeyMatcher::normalize).filter(String::isNotEmpty) }
    private var lastWakeAt = Double.NEGATIVE_INFINITY
    private var lastWakeAudioEnd = Double.NEGATIVE_INFINITY
    private var ignoreBefore = Double.NEGATIVE_INFINITY
    fun ingest(segment: TranscriptSegment): WakeHit? {
        val norm = KeyMatcher.normalize(segment.text)
        val padded = " $norm "
        var match: Pair<String, Int>? = null
        for (variant in variants) {
            val index = padded.lastIndexOf(" $variant ")
            val end = index + variant.length + 2
            if (index >= 0 && (match == null || end > match.second)) match = variant to end
        }
        val (variant, end) = match ?: return null
        val after = padded.substring(end).trim()
        val last = KeyMatcher.words(variant).last()
        val wordEnd = segment.words.lastOrNull {
            val w = KeyMatcher.normalize(it.text)
            " $w ".contains(" $last ") || w.endsWith(last)
        }?.end ?: segment.end
        if (wordEnd <= ignoreBefore || abs(wordEnd - lastWakeAudioEnd) < 1.0) return null
        val t = now()
        if (t - lastWakeAt < 2.0) return null
        lastWakeAt = t; lastWakeAudioEnd = wordEnd
        return WakeHit(variant, wordEnd, segment.start, KeyMatcher.words(norm).size - KeyMatcher.words(after).size, after)
    }
    fun suppress(through: Double) { ignoreBefore = maxOf(ignoreBefore, through) }
    fun resetAudioClock() { lastWakeAudioEnd = Double.NEGATIVE_INFINITY; ignoreBefore = Double.NEGATIVE_INFINITY }
    companion object { val defaultVariants = listOf("entercom", "enter com", "enter calm", "inter com", "intercom", "enter come") }
}
