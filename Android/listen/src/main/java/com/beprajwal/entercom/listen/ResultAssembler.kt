package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment

data class AssembledResult(val segment: TranscriptSegment, val quality: TimingQuality)

/** Starts-only RecognitionPart timestamps intentionally stay coarse: starts are not word ends. */
class ResultAssembler(private val clock: SessionClock) {
    private var observedSession = clock.session
    private var utteranceStart: Double? = null
    private var previousFinalEnd: Double? = null
    private var lastFinalText: String? = null
    private fun sync() {
        if (observedSession == clock.session) return
        observedSession = clock.session; utteranceStart = null; previousFinalEnd = null; lastFinalText = null
    }
    fun speechBegan(session: Long) {
        sync()
        if (session != clock.session) return
        utteranceStart = clock.submittedFrameEnd?.let(SessionClock::seconds)
        lastFinalText = null
    }
    fun assemble(event: RecognitionEvent.Text): AssembledResult? {
        sync()
        if (event.session != clock.session) return null
        val first = clock.firstSeconds ?: return null
        val end = clock.audioNow
        val normalized = KeyMatcher.normalize(event.text)
        if (event.final && lastFinalText == normalized) return null
        val coarseStart = utteranceStart ?: previousFinalEnd ?: first
        if (coarseStart > end) return null
        val words = reliableWords(event.parts, normalized)
        val start = words?.firstOrNull()?.start ?: coarseStart
        if (utteranceStart == null) utteranceStart = start
        // Keep ledger identity stable even as partial hypotheses/timing change.
        val stableStart = utteranceStart ?: start
        val segment = TranscriptSegment(event.text, stableStart, words?.lastOrNull()?.end ?: end, event.final, words.orEmpty())
        if (event.final) {
            lastFinalText = normalized; previousFinalEnd = segment.end; utteranceStart = null
        }
        return AssembledResult(segment, if (words == null) TimingQuality.Estimated else TimingQuality.Words)
    }
    private fun reliableWords(parts: List<Part>, normalized: String): List<TranscriptSegment.Word>? {
        if (parts.isEmpty() || KeyMatcher.normalize(parts.joinToString(" ") { it.text }) != normalized) return null
        var previousEnd = Double.NEGATIVE_INFINITY
        val words = mutableListOf<TranscriptSegment.Word>()
        for (part in parts) {
            val endMs = part.endMs ?: return null
            val start = clock.relativeSeconds(part.startMs) ?: return null
            val end = clock.relativeSeconds(endMs) ?: return null
            if (end <= start || start < previousEnd || KeyMatcher.normalize(part.text).isEmpty()) return null
            previousEnd = end
            words += TranscriptSegment.Word(part.text, start, end)
        }
        return words
    }
}
