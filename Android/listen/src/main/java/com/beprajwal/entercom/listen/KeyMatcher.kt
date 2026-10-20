package com.beprajwal.entercom.listen

import java.util.Locale
import java.text.Normalizer

/** Swift KeyMatcher parity: exact whole phrases first, then unambiguous sound skeletons. */
class KeyMatcher(labels: List<String>, extraVariants: Map<String, List<String>> = emptyMap()) {
    private data class Entry(val label: String, val phrases: List<String>, val skeleton: String, val wordCount: Int)
    private val entries: List<Entry>
    val labels: List<String>
    init {
        val seen = mutableSetOf<String>()
        entries = labels.mapNotNull { label ->
            val norm = canonical(normalize(label))
            if (norm.isEmpty() || !seen.add(norm)) null else {
                val joined = norm.replace(" ", "")
                val phrases = mutableListOf(norm)
                if (joined != norm) phrases += joined
                if (!norm.contains(' ')) phrases += norm + "s"
                phrases += knownVariants[norm].orEmpty().map { canonical(normalize(it)) }
                phrases += extraVariants[label].orEmpty().map { canonical(normalize(it)) }
                Entry(label, phrases.filter(String::isNotEmpty), skeleton(joined), words(norm).size)
            }
        }
        this.labels = entries.map { it.label }
    }
    private data class Hit(val label: String, val index: Int, val phraseWords: Int)
    private fun exactMatch(norm: String): Hit? {
        val padded = " $norm "
        var best: Hit? = null
        for (entry in entries) for (phrase in entry.phrases) {
            val index = padded.indexOf(" $phrase ")
            if (index < 0) continue
            val count = words(phrase).size
            val previous = best
            if (previous == null || index < previous.index || (index == previous.index && count > previous.phraseWords))
                best = Hit(entry.label, index, count)
        }
        return best
    }
    fun match(text: String): String? {
        val norm = canonical(normalize(text))
        return if (norm.isEmpty()) null else exactMatch(norm)?.label ?: fuzzyMatch(words(norm))
    }
    fun matchCommand(text: String, maxExtraWords: Int = 2): String? {
        val norm = canonical(normalize(text))
        val words = words(norm)
        if (words.isEmpty()) return null
        exactMatch(norm)?.let { return it.label.takeIf { _ -> words.size - it.phraseWords <= maxExtraWords } }
        val label = fuzzyMatch(words) ?: return null
        return label.takeIf { words.size - entries.first { it.label == label }.wordCount <= maxExtraWords }
    }
    fun exactUtterance(text: String): String? {
        val norm = canonical(normalize(text))
        return if (norm.isEmpty()) null else entries.firstOrNull { norm in it.phrases }?.label
    }
    private fun fuzzyMatch(words: List<String>): String? {
        if (words.isEmpty() || entries.isEmpty()) return null
        val scores = entries.map { entry ->
            var best = 0.0
            for (n in maxOf(1, entry.wordCount - 1)..minOf(words.size, entry.wordCount + 1)) {
                for (start in 0..words.size - n) {
                    val candidate = skeleton(words.subList(start, start + n).joinToString(""))
                    best = maxOf(best, similarity(candidate, entry.skeleton))
                }
            }
            entry.label to best
        }.sortedByDescending { it.second }
        val top = scores.first()
        val runner = scores.getOrNull(1)?.second ?: 0.0
        return top.first.takeIf { top.second >= minSimilarity && top.second - runner >= minMargin }
    }
    companion object {
        const val minSimilarity = 0.7
        const val minMargin = 0.15
        val knownVariants = mapOf("stopping" to listOf("stop", "stopped", "stops"), "hazard" to listOf("hazards"),
            "regroup" to listOf("re group", "regroups", "regrouping"), "puncture" to listOf("punctured", "punctures"),
            "wait up" to listOf("wait"), "on my way" to listOf("omw"), "come here" to listOf("come over here"))
        fun normalize(text: String): String {
            val out = StringBuilder()
            text.lowercase(Locale.ROOT).replace("'", "").replace("’", "").codePoints().forEach { cp ->
                if (Character.isLetterOrDigit(cp) || Character.getType(cp) in listOf(
                        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
                        Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt())) out.appendCodePoint(cp)
                else out.append(' ')
            }
            return out.toString().split(' ').filter(String::isNotEmpty).joinToString(" ")
        }
        fun words(norm: String): List<String> = norm.split(' ').filter(String::isNotEmpty)
        fun skeleton(word: String): String {
            var s = graphemes(word.lowercase(Locale.ROOT)).filter { g -> g.codePoints().anyMatch { Character.isLetter(it) } }.joinToString("")
            if (s.startsWith("wr")) s = s.drop(1)
            for ((from, to) in listOf("gh" to "", "ph" to "f", "ch" to "s", "ck" to "k", "ge" to "se", "gi" to "si")) s = s.replace(from, to)
            if (graphemes(s).size > 2 && s.endsWith("e")) s = s.dropLast(1)
            val out = mutableListOf<String>()
            for (g in graphemes(s)) {
                val mapped = when (g) {
                    "h" -> continue
                    "j", "z", "s", "x" -> "s"
                    "c", "q", "k" -> "k"
                    "v", "f" -> "f"
                    "a", "e", "i", "o", "u", "y" -> "a"
                    else -> g
                }
                if (out.lastOrNull() != mapped) out += mapped
            }
            return out.joinToString("")
        }
        private fun canonical(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)
        private fun graphemes(text: String) = Regex("\\X").findAll(text).map { it.value }.toList()
        fun similarity(a: String, b: String): Double {
            val x = graphemes(canonical(a)); val y = graphemes(canonical(b))
            if (x.isEmpty() && y.isEmpty()) return 1.0
            if (x.isEmpty() || y.isEmpty()) return 0.0
            var previous = IntArray(y.size + 1) { it }
            for (i in 1..x.size) {
                val current = IntArray(y.size + 1); current[0] = i
                for (j in 1..y.size) current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
                previous = current
            }
            return 1.0 - previous[y.size].toDouble() / maxOf(x.size, y.size)
        }
    }
}
