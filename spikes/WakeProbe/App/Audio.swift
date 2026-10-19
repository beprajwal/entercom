@preconcurrency import AVFoundation
import Speech

// MARK: - Vocabulary (edit here)

enum Vocab {
    /// Wake word + tolerant variants, matched as whole words in the
    /// normalized (lowercase, letters/digits/spaces only) transcript.
    /// Single editable list — add mishearings you see in the CSV here.
    static let wakeVariants: [String] = [
        "entercom", "enter com", "enter calm", "inter com", "intercom", "enter come",
    ]

    /// The six RIDE preset keys and the spellings accepted for each.
    static let rideKeys: [(key: String, variants: [String])] = [
        ("stopping", ["stopping", "stop", "stopped"]),
        ("hazard", ["hazard", "hazards"]),
        ("regroup", ["regroup", "re group", "regroups"]),
        ("puncture", ["puncture", "punctured", "punctures"]),
        ("left", ["left"]),
        ("right", ["right"]),
    ]

    /// Fed to the recognizer as contextual strings (bias, not a hard grammar).
    static var contextualStrings: [String] { ["Entercom"] + rideKeys.map(\.key) }

    static func normalize(_ s: String) -> String {
        let mapped = s.lowercased().unicodeScalars.map {
            CharacterSet.alphanumerics.contains($0) ? Character($0) : " "
        }
        return String(mapped).split(separator: " ").joined(separator: " ")
    }

    /// Returns the variant and the normalized text after its LAST occurrence.
    static func findWake(in norm: String) -> (variant: String, after: String)? {
        let padded = " \(norm) "
        var best: (String, String.Index)?
        for v in wakeVariants {
            if let r = padded.range(of: " \(v) ", options: .backwards),
               best == nil || r.upperBound > best!.1 {
                best = (v, r.upperBound)
            }
        }
        guard let (v, end) = best else { return nil }
        return (v, String(padded[end...]).trimmingCharacters(in: .whitespaces))
    }

    static func findKey(in norm: String) -> String? {
        let padded = " \(norm) "
        // Earliest key spoken wins.
        var best: (String, String.Index)?
        for (key, variants) in rideKeys {
            for v in variants {
                if let r = padded.range(of: " \(v) "), best == nil || r.lowerBound < best!.1 {
                    best = (key, r.lowerBound)
                }
            }
        }
        return best?.0 ?? fuzzyKey(in: norm)
    }

    /// Sound-alike fallback for accents and mishearings seen on device
    /// ("hazard" heard as "hajjad" / "ajarred"). Each word (and each adjacent
    /// pair, for splits like "re group") is reduced to a rough sound skeleton and
    /// compared with every key's skeleton; the closest key wins only if it is
    /// close (≥ 0.7 similarity) and clearly ahead of the runner-up (≥ 0.15).
    static func fuzzyKey(in norm: String) -> String? {
        let words = norm.split(separator: " ").map(String.init)
        var candidates = words
        if words.count > 1 { candidates += zip(words, words.dropFirst()).map { $0 + $1 } }
        var scores: [(key: String, score: Double)] = []
        for (key, _) in rideKeys {
            let target = skeleton(key)
            let best = candidates.map { similarity(skeleton($0), target) }.max() ?? 0
            scores.append((key, best))
        }
        scores.sort { $0.score > $1.score }
        guard let top = scores.first, top.score >= 0.7 else { return nil }
        let runnerUp = scores.dropFirst().first?.score ?? 0
        return top.score - runnerUp >= 0.15 ? top.key : nil
    }

    /// h dropped; j/z/s/c(h)/g(e) → s; k/q/c → k; f/ph/v → f; vowels and y → a;
    /// doubled letters collapsed.
    static func skeleton(_ word: String) -> String {
        var s = word.lowercased().filter(\.isLetter)
        if s.hasPrefix("wr") { s.removeFirst() }          // write → rite
        for (from, to) in [("gh", ""), ("ph", "f"), ("ch", "s"), ("ck", "k"), ("ge", "se"), ("gi", "si")] {
            s = s.replacingOccurrences(of: from, with: to)
        }
        if s.count > 2, s.hasSuffix("e") { s.removeLast() } // silent final e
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

    /// 1 − normalized Levenshtein distance.
    static func similarity(_ a: String, _ b: String) -> Double {
        let x = Array(a), y = Array(b)
        guard !x.isEmpty || !y.isEmpty else { return 1 }
        var prev = Array(0...y.count)
        for i in 1...max(x.count, 1) where !x.isEmpty {
            var cur = [i] + Array(repeating: 0, count: y.count)
            for j in stride(from: 1, through: y.count, by: 1) {
                cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x[i - 1] == y[j - 1] ? 0 : 1))
            }
            prev = cur
        }
        return 1 - Double(prev[y.count]) / Double(max(x.count, y.count))
    }
}

// MARK: - Mic tap → analyzer input stream

/// Lives on the audio render thread; deliberately not MainActor.
final class AudioTap: @unchecked Sendable {
    private let lock = NSLock()
    private let outFormat: AVAudioFormat
    private let continuation: AsyncStream<AnalyzerInput>.Continuation
    private var converter: AVAudioConverter?
    private var inFormat: AVAudioFormat?
    private var _level: Float = 0
    private var _firstHostTime: UInt64 = 0

    init(outFormat: AVAudioFormat, continuation: AsyncStream<AnalyzerInput>.Continuation) {
        self.outFormat = outFormat
        self.continuation = continuation
    }

    /// RMS of the latest buffer, 0…1.
    var level: Float { lock.withLock { _level } }

    /// Host-clock seconds (same base as CACurrentMediaTime) of the first sample
    /// fed to the analyzer — analyzer audio time 0.
    var streamStartHostSeconds: Double? {
        let t = lock.withLock { _firstHostTime }
        return t == 0 ? nil : AVAudioTime.seconds(forHostTime: t)
    }

    func install(on input: AVAudioInputNode) {
        let fmt = input.outputFormat(forBus: 0)
        inFormat = fmt
        converter = AVAudioConverter(from: fmt, to: outFormat)
        input.installTap(onBus: 0, bufferSize: 2048, format: fmt) { [self] buffer, when in
            self.process(buffer, when: when)
        }
    }

    func finish() { continuation.finish() }

    private func process(_ buffer: AVAudioPCMBuffer, when: AVAudioTime) {
        // Level
        if let ch = buffer.floatChannelData?[0], buffer.frameLength > 0 {
            var sum: Float = 0
            for i in 0..<Int(buffer.frameLength) { sum += ch[i] * ch[i] }
            let rms = (sum / Float(buffer.frameLength)).squareRoot()
            lock.withLock {
                _level = rms
                if _firstHostTime == 0, when.isHostTimeValid { _firstHostTime = when.hostTime }
            }
        }
        guard let converter, let inFormat else { return }
        let ratio = outFormat.sampleRate / inFormat.sampleRate
        let cap = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 64
        guard let out = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: cap) else { return }
        let fed = FedFlag()
        var err: NSError?
        let status = converter.convert(to: out, error: &err) { _, outStatus in
            if fed.value { outStatus.pointee = .noDataNow; return nil }
            fed.value = true
            outStatus.pointee = .haveData
            return buffer
        }
        if status != .error, out.frameLength > 0 {
            continuation.yield(AnalyzerInput(buffer: out))
        }
    }
}

private final class FedFlag: @unchecked Sendable { var value = false }

// MARK: - Listen-open earcon

enum Chirp {
    static let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 1)!

    /// Two rising square-wave tones (field-radio "listen-open").
    static func makeBuffer() -> AVAudioPCMBuffer {
        let sr = format.sampleRate
        let tones: [(hz: Double, dur: Double)] = [(880, 0.075), (0, 0.020), (1320, 0.100)]
        let total = AVAudioFrameCount(tones.reduce(0) { $0 + $1.dur } * sr)
        let buf = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: total)!
        buf.frameLength = total
        let out = buf.floatChannelData![0]
        var i = 0
        let amp: Float = 0.22
        let fade = Int(0.003 * sr)
        for t in tones {
            let n = Int(t.dur * sr)
            for k in 0..<n {
                var s: Float = 0
                if t.hz > 0 {
                    let phase = (Double(k) * t.hz / sr).truncatingRemainder(dividingBy: 1)
                    s = phase < 0.5 ? amp : -amp
                    let env = Float(min(1, Double(min(k, n - 1 - k)) / Double(max(fade, 1))))
                    s *= env
                }
                if i < Int(total) { out[i] = s }
                i += 1
            }
        }
        return buf
    }
}
