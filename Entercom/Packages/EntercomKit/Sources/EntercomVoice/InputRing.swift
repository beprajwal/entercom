@preconcurrency import AVFoundation
import Foundation

/// The live mic's last few seconds, 16 kHz mono, on an audio clock (frames
/// since the ring was made). Shared by the two always-on inputs: the
/// wake-word pipeline (`EntercomListen.ListenPipeline`, which cuts its
/// command-window clips from it) and the standby mic (`StandbyMic`, M4
/// locked phone), which cuts a talk clip from it instead of starting a
/// recorder — iOS won't start a recording from the background, but a tap on
/// the Lock Screen can cut one from input that is already flowing.
///
/// A clip is cut by audio time: `mark()` when TALK is tapped, minus a
/// pre-roll (`preRollSeconds`, so the first syllable isn't lost to tap and
/// I/O latency), `cut(_:)` when it is tapped again, at most `capSeconds`
/// from the mark (the same 10 s cap as the plate's recorder).
///
/// Written on the engine's tap thread, read on the main actor: state is
/// lock-guarded, hence `@unchecked Sendable`.
public final class InputRing: @unchecked Sendable {
    public static let sampleRate: Double = 16_000
    /// The clip cap plus pre-roll and slack (the wake pipeline's ring length).
    public static let defaultSeconds: Double = 14
    /// Audio kept before the tap that started a clip.
    public static let preRollSeconds: Double = 0.3
    /// Longest clip, pre-roll included (`VoiceRecorder.maxSeconds`).
    public static let capSeconds: Double = 10

    /// Where a clip starts, in ring frames.
    public struct Mark: Sendable, Equatable {
        /// First frame of the clip (the tap minus the pre-roll, clamped to
        /// what the ring still held).
        public let start: Int
        /// The ring's write position when the tap came: what came after it
        /// is what the rider said after tapping.
        public let tappedAt: Int

        public init(start: Int, tappedAt: Int) {
            self.start = start
            self.tappedAt = tappedAt
        }
    }

    private let lock = NSLock()
    private var ring: SampleRing
    /// Where the current input run started writing: a pre-roll never
    /// reaches back past it into audio from before a stop (a call, a
    /// pause), which would be seconds stale.
    private var runStart = 0
    public let preRollFrames: Int
    public let capFrames: Int

    public init(
        seconds: Double = InputRing.defaultSeconds, preRollSeconds: Double = InputRing.preRollSeconds,
        capSeconds: Double = InputRing.capSeconds
    ) {
        ring = SampleRing(capacity: Int(seconds * Self.sampleRate))
        preRollFrames = Int(preRollSeconds * Self.sampleRate)
        capFrames = Int(capSeconds * Self.sampleRate)
    }

    /// Frames ever written (the audio clock in frames).
    public var written: Int { lock.withLock { ring.written } }

    /// Seconds of audio seen so far.
    public var audioNow: Double { Double(written) / Self.sampleRate }

    public func append(_ samples: UnsafeBufferPointer<Float>) {
        lock.withLock { ring.append(samples) }
    }

    public func append(_ samples: [Float]) {
        samples.withUnsafeBufferPointer { append($0) }
    }

    /// Frames `[from, to)`, clamped to what is still held.
    public func slice(from: Int, to: Int) -> [Float] {
        lock.withLock { ring.slice(from: from, to: to) }
    }

    /// A new input run starts now (the engine (re)started): pre-rolls stop here.
    public func noteRunStart() {
        lock.withLock { runStart = ring.written }
    }

    /// A clip starting now, minus the pre-roll.
    public func mark() -> Mark {
        lock.withLock {
            Self.mark(written: ring.written, oldest: max(ring.oldest, runStart), preRoll: preRollFrames)
        }
    }

    /// The clip from `mark` to now, at most `capFrames` long; `skipAfterTap`
    /// frames right after the tap are left out (the listen-open beep the
    /// tap played: `VoiceRecorder.earconSamples`).
    public func cut(_ mark: Mark, skipAfterTap: Int = 0) -> [Float] {
        cutPieces(mark, skipAfterTap: skipAfterTap).flatMap(\.samples)
    }

    /// `cut(_:skipAfterTap:)` as its contiguous pieces, each with its first
    /// frame (for cutting our own audio out by audio time).
    public func cutPieces(_ mark: Mark, skipAfterTap: Int = 0) -> [(start: Int, samples: [Float])] {
        lock.withLock {
            let r = Self.clipRanges(mark, written: ring.written, cap: capFrames, skipAfterTap: skipAfterTap)
            return r.map { (max($0.lowerBound, ring.oldest), ring.slice(from: $0.lowerBound, to: $0.upperBound)) }
        }
    }

    // MARK: Pure math (tested)

    /// Where a clip tapped at `written` starts: `preRoll` frames back, but
    /// never before `oldest` (the oldest frame the ring holds, or the start
    /// of the current input run if later).
    static func mark(written: Int, oldest: Int, preRoll: Int) -> Mark {
        Mark(start: max(oldest, written - max(0, preRoll)), tappedAt: written)
    }

    /// The frame ranges of a clip cut at `written`: `[start, end)` with
    /// `end ≤ start + cap`, minus `[tappedAt, tappedAt + skipAfterTap)`.
    static func clipRanges(_ mark: Mark, written: Int, cap: Int, skipAfterTap: Int) -> [Range<Int>] {
        let end = min(written, mark.start + cap)
        guard end > mark.start else { return [] }
        let skipFrom = min(max(mark.tappedAt, mark.start), end)
        let skipTo = min(end, skipFrom + max(0, skipAfterTap))
        guard skipTo > skipFrom else { return [mark.start..<end] }
        return [mark.start..<skipFrom, skipTo..<end].filter { !$0.isEmpty }
    }
}

/// Converts input-node buffers to 16 kHz mono and appends them to an
/// `InputRing`. Built and used on the engine's tap thread only (one buffer
/// at a time), so its converter needs no lock.
final class InputRingFeeder: @unchecked Sendable {
    private let ring: InputRing
    private var converter: AVAudioConverter?
    private var converterInput: AVAudioFormat?

    init(ring: InputRing) { self.ring = ring }

    func process(_ buffer: AVAudioPCMBuffer) {
        guard buffer.frameLength > 0 else { return }
        if converterInput != buffer.format {
            converter = AVAudioConverter(from: buffer.format, to: OpusCodec.pcmFormat)
            converterInput = buffer.format
        }
        guard let converter else { return }
        let ratio = OpusCodec.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: capacity) else { return }
        let feed = OneBufferFeed(buffer)
        var error: NSError?
        // `.noDataNow` (not end-of-stream) keeps the resampler's state across buffers.
        let status = converter.convert(to: out, error: &error) { _, s in feed.next(s) }
        guard status != .error, error == nil, out.frameLength > 0, let data = out.floatChannelData?[0] else { return }
        ring.append(UnsafeBufferPointer(start: data, count: Int(out.frameLength)))
    }
}

/// Supplies one buffer to a converter input block, then `.noDataNow`.
private final class OneBufferFeed: @unchecked Sendable {
    private var buffer: AVAudioPCMBuffer?
    init(_ buffer: AVAudioPCMBuffer) { self.buffer = buffer }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard let b = buffer else {
            status.pointee = .noDataNow
            return nil
        }
        buffer = nil
        status.pointee = .haveData
        return b
    }
}
