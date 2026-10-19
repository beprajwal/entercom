import Foundation

/// The short UI sounds ("Field Radio" sound design: square-wave beeps and a
/// radio squelch tail, each under 400 ms).
public enum Earcon: String, CaseIterable, Sendable {
    /// PTT / voice listening opened: two rising tones.
    case listenOpen
    /// A preset or text left this phone: one short high blip.
    case sent
    /// Own clip finalised, or a played clip ended: tone plus squelch tail.
    case roger
    /// No match / no riders: low double buzz.
    case error
    /// A rider joined the roster: subtle rising tick.
    case riderJoin
    /// A rider was lost: subtle falling tick.
    case riderLost
}

/// Pure, deterministic earcon renderer: mono Float32 samples.
public enum EarconSynth {
    public static let defaultSampleRate: Double = 16_000
    /// Hard ceiling on any rendered sample.
    public static let peakLimit: Float = 0.6
    /// Rendered peak (below `peakLimit`).
    static let targetPeak: Float = 0.5
    static let rampSeconds = 0.005

    private enum Segment {
        /// Band-limited square sweeping `from`...`to` Hz.
        case tone(from: Double, to: Double, ms: Double)
        case silence(ms: Double)
        /// Decaying low-passed noise.
        case noise(ms: Double)

        var ms: Double {
            switch self {
            case let .tone(_, _, ms), let .silence(ms), let .noise(ms): ms
            }
        }
    }

    /// Intended length, for callers that schedule around it.
    public static func targetDuration(of earcon: Earcon) -> TimeInterval {
        segments(for: earcon).reduce(0) { $0 + $1.ms } / 1000
    }

    public static func samples(for earcon: Earcon, sampleRate: Double = defaultSampleRate) -> [Float] {
        var out: [Float] = []
        var phase = 0.0
        var rng = SplitMix64(seed: 0xE17E_C0DE)
        for segment in segments(for: earcon) {
            let count = Int((segment.ms / 1000 * sampleRate).rounded())
            switch segment {
            case let .tone(from, to, _):
                out += tone(count, from: from, to: to, rate: sampleRate, phase: &phase)
            case .silence:
                out += [Float](repeating: 0, count: count)
            case .noise:
                out += noise(count, rate: sampleRate, rng: &rng)
            }
        }
        // Normalise, then apply the earcon's own loudness (ticks are quieter).
        let peak = out.reduce(0) { max($0, abs($1)) }
        guard peak > 0 else { return out }
        let scale = targetPeak * gain(for: earcon) / peak
        return out.map { $0 * scale }
    }

    private static func gain(for earcon: Earcon) -> Float {
        switch earcon {
        case .riderJoin, .riderLost: 0.6
        default: 1
        }
    }

    private static func segments(for earcon: Earcon) -> [Segment] {
        switch earcon {
        case .listenOpen: [.tone(from: 880, to: 880, ms: 70), .silence(ms: 20), .tone(from: 1320, to: 1320, ms: 90)]
        case .sent: [.tone(from: 1760, to: 1760, ms: 70)]
        case .roger: [.tone(from: 1000, to: 1000, ms: 120), .noise(ms: 140)]
        case .error: [.tone(from: 220, to: 220, ms: 80), .silence(ms: 40), .tone(from: 220, to: 220, ms: 80)]
        case .riderJoin: [.tone(from: 600, to: 900, ms: 60)]
        case .riderLost: [.tone(from: 900, to: 500, ms: 90)]
        }
    }

    /// Square wave from its odd harmonics (1/k amplitude) up to just below
    /// Nyquist, so no harsh aliasing; 5 ms attack/release ramps.
    private static func tone(_ count: Int, from: Double, to: Double, rate: Double, phase: inout Double) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        let ramp = max(1, Int(rampSeconds * rate))
        for i in 0..<count {
            let t = count > 1 ? Double(i) / Double(count - 1) : 0
            let freq = from + (to - from) * t
            phase += freq / rate
            phase -= phase.rounded(.down)
            var v = 0.0
            var k = 1.0
            while k * freq < rate * 0.4 && k <= 7 {
                v += sin(2 * .pi * phase * k) / k
                k += 2
            }
            out[i] = Float(v) * envelope(i, count, ramp)
        }
        return out
    }

    private static func noise(_ count: Int, rate: Double, rng: inout SplitMix64) -> [Float] {
        var out = [Float](repeating: 0, count: count)
        let ramp = max(1, Int(rampSeconds * rate))
        var lp = 0.0
        for i in 0..<count {
            let white = Double(rng.next() >> 11) / Double(1 << 53) * 2 - 1
            lp += 0.5 * (white - lp) // light one-pole low-pass
            let decay = exp(-4.0 * Double(i) / Double(max(1, count)))
            out[i] = Float(lp * decay) * 0.8 * envelope(i, count, ramp)
        }
        return out
    }

    private static func envelope(_ i: Int, _ count: Int, _ ramp: Int) -> Float {
        let up = min(1, Float(i) / Float(ramp))
        let down = min(1, Float(count - 1 - i) / Float(ramp))
        return min(up, down)
    }
}

/// Small seeded generator so noise is reproducible.
struct SplitMix64 {
    var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}
