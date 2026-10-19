import Foundation

/// Maps what the recognizer heard to one of a loop's six preset labels.
///
/// The recognizer is a general transcriber, not a grammar engine: it biases
/// toward the labels (contextual strings) but still returns whatever English
/// it thinks it heard. SPIKE-03 showed on device that riders' presets come
/// back as "hajjad" / "ajarred" (HAZARD), "write" / "rite" (RIGHT), "lift"
/// (LEFT), "regrew" (REGROUP). So matching is two-stage:
///
/// 1. **Exact**: the normalised label (or a known variant such as "stopped"
///    for STOPPING, or the label with its spaces removed, "waitup") appears
///    as whole words in the text. Earliest occurrence wins.
/// 2. **Sound-alike**: every word, and every run of up to three adjacent
///    words (for splits like "re group" or merges like "onmyway"), is reduced
///    to a rough phonetic skeleton and compared with each label's skeleton by
///    normalised edit distance. The best label wins only if it is close
///    (similarity ≥ 0.7) *and* clearly ahead of the runner-up (margin ≥ 0.15)
///    — the spike's thresholds — so a word halfway between two labels
///    returns nil rather than a guess. Sending the wrong preset to the group
///    is worse than falling back to a voice clip.
///
/// Labels are any strings (the built-in RIDE / TREK / HOME templates or a
/// CUSTOM loop's own); punctuation and case are ignored ("WHICH WAY?" ≡
/// "which way"). `match` returns the label exactly as given.
public struct KeyMatcher: Sendable {
    public static let minSimilarity = 0.7
    public static let minMargin = 0.15

    /// Extra spellings for the built-in labels, keyed by normalised label.
    /// Inflections the skeleton distance can't bridge ("stop" is too short
    /// against "stopping") and known splits. Custom labels get none; the
    /// fuzzy stage still covers small mishearings.
    public static let knownVariants: [String: [String]] = [
        "stopping": ["stop", "stopped", "stops"],
        "hazard": ["hazards"],
        "regroup": ["re group", "regroups", "regrouping"],
        "puncture": ["punctured", "punctures"],
        "wait up": ["wait"],
        "on my way": ["omw"],
        "come here": ["come over here"],
    ]

    private struct Entry: Sendable {
        let label: String
        /// Normalised phrases accepted verbatim (label first).
        let phrases: [String]
        let skeleton: String
        let wordCount: Int
    }

    public let labels: [String]
    private let entries: [Entry]

    /// - Parameters:
    ///   - labels: the loop's preset labels, in key order. Empty / duplicate
    ///     labels (after normalisation) are ignored.
    ///   - extraVariants: more accepted spellings, keyed by label as given.
    public init(labels: [String], extraVariants: [String: [String]] = [:]) {
        var seen = Set<String>()
        var entries: [Entry] = []
        for label in labels {
            let norm = Self.normalize(label)
            guard !norm.isEmpty, seen.insert(norm).inserted else { continue }
            var phrases = [norm]
            let joined = norm.replacingOccurrences(of: " ", with: "")
            if joined != norm { phrases.append(joined) }
            if !norm.contains(" ") { phrases.append(norm + "s") }
            phrases += (Self.knownVariants[norm] ?? []).map(Self.normalize)
            phrases += (extraVariants[label] ?? []).map(Self.normalize)
            entries.append(Entry(
                label: label,
                phrases: phrases.filter { !$0.isEmpty },
                skeleton: Self.skeleton(joined),
                wordCount: norm.split(separator: " ").count
            ))
        }
        self.labels = entries.map(\.label)
        self.entries = entries
    }

    // MARK: Matching

    /// The label `text` names, or nil. Finds a label anywhere in the text
    /// ("turn left here" → LEFT); use `matchCommand` to also reject free
    /// speech that merely contains a label.
    public func match(_ text: String) -> String? {
        let norm = Self.normalize(text)
        guard !norm.isEmpty else { return nil }
        return exactMatch(in: norm)?.label ?? fuzzyMatch(in: Self.words(norm))
    }

    /// Like `match`, but only when the utterance is essentially the preset:
    /// at most `maxExtraWords` words besides the label's own ("uh hazard",
    /// "hazard hazard" pass; "there's a hazard on the left" doesn't). This is
    /// what a command window uses — "or just talk" must stay a clip even when
    /// the talk happens to contain "left".
    public func matchCommand(_ text: String, maxExtraWords: Int = 2) -> String? {
        let norm = Self.normalize(text)
        let words = Self.words(norm)
        guard !words.isEmpty else { return nil }
        if let hit = exactMatch(in: norm) {
            return words.count - hit.phraseWords <= maxExtraWords ? hit.label : nil
        }
        guard let label = fuzzyMatch(in: words),
              let entry = entries.first(where: { $0.label == label }) else { return nil }
        return words.count - entry.wordCount <= maxExtraWords ? label : nil
    }

    /// The label when the whole utterance *is* an accepted phrase, else nil.
    /// Lets a command window close the instant a final result reads exactly
    /// "hazard", instead of waiting out the end-of-speech pause.
    public func exactUtterance(_ text: String) -> String? {
        let norm = Self.normalize(text)
        guard !norm.isEmpty else { return nil }
        return entries.first { $0.phrases.contains(norm) }?.label
    }

    private func exactMatch(in norm: String) -> (label: String, phraseWords: Int)? {
        let padded = " \(norm) "
        var best: (label: String, at: String.Index, words: Int)?
        for entry in entries {
            for phrase in entry.phrases {
                guard let r = padded.range(of: " \(phrase) ") else { continue }
                let words = phrase.split(separator: " ").count
                // Earliest wins; at the same spot the longer phrase wins.
                if best == nil || r.lowerBound < best!.at || (r.lowerBound == best!.at && words > best!.words) {
                    best = (entry.label, r.lowerBound, words)
                }
            }
        }
        return best.map { ($0.label, $0.words) }
    }

    private func fuzzyMatch(in words: [String]) -> String? {
        guard !words.isEmpty, !entries.isEmpty else { return nil }
        var scores: [(label: String, score: Double)] = []
        for entry in entries {
            var best = 0.0
            // n-grams near the label's own length: one word fewer (merges)
            // to one more (splits).
            let lo = max(1, entry.wordCount - 1), hi = min(words.count, entry.wordCount + 1)
            if lo <= hi {
                for n in lo...hi {
                    for start in 0...(words.count - n) {
                        let candidate = Self.skeleton(words[start..<start + n].joined())
                        best = max(best, Self.similarity(candidate, entry.skeleton))
                    }
                }
            }
            scores.append((entry.label, best))
        }
        scores.sort { $0.score > $1.score }
        guard let top = scores.first, top.score >= Self.minSimilarity else { return nil }
        let runnerUp = scores.dropFirst().first?.score ?? 0
        return top.score - runnerUp >= Self.minMargin ? top.label : nil
    }

    // MARK: Text helpers (shared with the wake detector)

    /// Lowercase; anything but letters and digits becomes a space; runs of
    /// spaces collapse. Apostrophes are dropped first so "it's" → "its".
    public static func normalize(_ text: String) -> String {
        let mapped = text.lowercased().replacingOccurrences(of: "'", with: "")
            .replacingOccurrences(of: "\u{2019}", with: "")
            .unicodeScalars.map { CharacterSet.alphanumerics.contains($0) ? Character($0) : " " }
        return String(mapped).split(separator: " ").joined(separator: " ")
    }

    static func words(_ norm: String) -> [String] {
        norm.split(separator: " ").map(String.init)
    }

    /// Rough sound skeleton (SPIKE-03): leading "wr" → "r", "gh" silent,
    /// ph → f, ch → s, ck → k, ge/gi → se/si, silent final e dropped; then
    /// h dropped; j/z/s/x → s; c/q/k → k; v/f → f; vowels and y → a;
    /// repeated sounds collapsed. "hazard" → "asard", "hajjad" → "asad".
    public static func skeleton(_ word: String) -> String {
        var s = word.lowercased().filter(\.isLetter)
        if s.hasPrefix("wr") { s.removeFirst() }
        for (from, to) in [("gh", ""), ("ph", "f"), ("ch", "s"), ("ck", "k"), ("ge", "se"), ("gi", "si")] {
            s = s.replacingOccurrences(of: from, with: to)
        }
        if s.count > 2, s.hasSuffix("e") { s.removeLast() }
        var out = ""
        for c in s {
            let m: Character
            switch c {
            case "h": continue
            case "j", "z", "s", "x": m = "s"
            case "c", "q", "k": m = "k"
            case "v", "f": m = "f"
            case "a", "e", "i", "o", "u", "y": m = "a"
            default: m = c
            }
            if out.last != m { out.append(m) }
        }
        return out
    }

    /// 1 − Levenshtein distance / longer length; 1 for two empty strings.
    public static func similarity(_ a: String, _ b: String) -> Double {
        let x = Array(a), y = Array(b)
        if x.isEmpty && y.isEmpty { return 1 }
        if x.isEmpty || y.isEmpty { return 0 }
        var prev = Array(0...y.count)
        for i in 1...x.count {
            var cur = [i] + Array(repeating: 0, count: y.count)
            for j in 1...y.count {
                cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x[i - 1] == y[j - 1] ? 0 : 1))
            }
            prev = cur
        }
        return 1 - Double(prev[y.count]) / Double(max(x.count, y.count))
    }
}
