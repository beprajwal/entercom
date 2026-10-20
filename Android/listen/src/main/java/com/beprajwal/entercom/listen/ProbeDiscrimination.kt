package com.beprajwal.entercom.listen

/** Experiment classification only. Host inputs must never be reported as physical probe evidence. */
data class ProbeVerdict(val passed: Boolean, val reason: String)
enum class ProbeTermination { Ended, NoMatch, SpeechTimeout, Failed }
object ProbeDiscrimination {
    private val liveKeys = KeyMatcher(listOf("LEFT", "PUNCTURE", "STOPPING"))
    private val wakes = WakeWordDetector.defaultVariants.map { KeyMatcher.words(KeyMatcher.normalize(it)) }
        .sortedByDescending { it.size }
    fun recordedPipe(transcripts: List<String>, expected: String,
        termination: ProbeTermination = ProbeTermination.Ended): ProbeVerdict {
        if (termination == ProbeTermination.Failed) return ProbeVerdict(false, "RECOGNIZER FAILED BEFORE SOURCE DISCRIMINATION")
        val target = canonicalWake(expected).joinToString(" ")
        if (target.isEmpty()) return ProbeVerdict(false, "EMPTY EXPECTED PIPE PHRASE")
        val candidates = transcripts + transcripts.joinToString(" ")
        val matched = candidates.any { (" " + canonicalWake(it).joinToString(" ") + " ").contains(" $target ") }
        return ProbeVerdict(matched, if (matched) "PIPE PHRASE RECOGNIZED" else "EXPECTED PIPE PHRASE NOT HEARD")
    }
    fun silentPipe(transcripts: List<String>, termination: ProbeTermination = ProbeTermination.Ended): ProbeVerdict {
        if (termination == ProbeTermination.Failed) return ProbeVerdict(false, "RECOGNIZER FAILED BEFORE SOURCE DISCRIMINATION")
        val words = transcripts.flatMap { KeyMatcher.words(KeyMatcher.normalize(it)) }
        if (words.isEmpty()) return ProbeVerdict(true, "NO SPEECH FROM SILENT PIPE")
        val live = words.any { liveKeys.exactUtterance(it) != null }
        return ProbeVerdict(false, if (live) "LIVE MICROPHONE WORDS RECOGNIZED" else "UNEXPECTED SPEECH FROM SILENT PIPE")
    }
    private fun canonicalWake(text: String): List<String> {
        val words = KeyMatcher.words(KeyMatcher.normalize(text))
        val result = mutableListOf<String>()
        var index = 0
        while (index < words.size) {
            val wake = wakes.firstOrNull { index + it.size <= words.size && words.subList(index, index + it.size) == it }
            if (wake == null) { result += words[index]; index++ }
            else { result += "entercom"; index += wake.size }
        }
        return result
    }
}
