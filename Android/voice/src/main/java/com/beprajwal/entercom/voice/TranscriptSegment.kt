package com.beprajwal.entercom.voice

/** Recognizer words on the input audio clock; independent of Android's speech APIs. */
data class TranscriptSegment(
    val text: String,
    val start: Double,
    val end: Double,
    val isFinal: Boolean,
    val words: List<Word> = emptyList(),
) {
    data class Word(val text: String, val start: Double, val end: Double)

    companion object {
        /** Swift's convenience for evenly timed, space-separated words. */
        fun timed(text: String, start: Double, end: Double, isFinal: Boolean): TranscriptSegment {
            val parts = text.split(' ').filter { it.isNotEmpty() }
            val step = if (parts.isEmpty()) 0.0 else (end - start) / parts.size
            val words = parts.mapIndexed { index, word -> Word(word, start + index * step, start + (index + 1) * step) }
            return TranscriptSegment(text, start, end, isFinal, words)
        }
    }
}
