@preconcurrency import AVFoundation
import CoreMedia
import EntercomVoice
import Foundation
import Speech

public enum ListenError: Error, Sendable, Equatable {
    case microphoneDenied
    case speechDenied
    case modelUnsupported
    case modelNotInstalled
    /// The app hasn't set a recording-capable audio session category
    /// (iOS: call `AudioSetup.configureSession()` once at launch).
    case sessionNotConfigured
    case noInputDevice
    case noCompatibleFormat
    case converterUnavailable
}

/// The one mic → analyzer pipeline: an `AVAudioEngine` input tap feeding
/// `SpeechAnalyzer` (on-device) and, at the same time, a rolling 16 kHz mono
/// buffer the command window cuts its voice clip from.
///
/// One pipeline serves wake listening *and* command windows: re-creating the
/// analyzer between "entercom" and the command would drop the words said in
/// the same breath, and add start-up latency.
///
/// **No voice processing (deliberately).** `inputNode.setVoiceProcessingEnabled`
/// needs no category change, but it would not cancel our echo: an
/// AVAudioEngine's echo canceller only subtracts what *that engine* plays,
/// and our sound comes from other engines (EntercomVoice's clip player and
/// earcons) and AVSpeechSynthesizer. It would also duck all "other audio" —
/// the rider's music — for as long as the mic is live (the whole ride in
/// wake mode), reconfigure the hardware I/O under those running engines,
/// and lower playback quality. Echo is handled by gating instead: while our
/// own audio sounded — stamped on this pipeline's audio clock — the engine
/// drops the words heard and cuts that audio from clips (`HandsFreeEngine.isEcho`,
/// `OwnAudioTimeline`). Revisit with a device test if speaker bleed still matches.
@available(iOS 26.0, macOS 26.0, *)
@MainActor
final class ListenPipeline {
    /// 16 kHz mono Float32 — EntercomVoice's `OpusCodec.pcmFormat`.
    static let clipSampleRate: Double = 16_000
    /// Rolling buffer length: the 10 s clip cap plus pre-roll and slack.
    static let ringSeconds: Double = 14

    private let engine = AVAudioEngine()
    private var tap: ListenTap?
    private var analyzer: SpeechAnalyzer?
    private var resultsTask: Task<Void, Never>?
    private var configObserver: (any NSObjectProtocol)?

    private let onSegment: (TranscriptSegment) -> Void
    /// The engine stopped under us (route / format change) or results failed.
    private let onFailure: (String) -> Void

    init(onSegment: @escaping (TranscriptSegment) -> Void, onFailure: @escaping (String) -> Void) {
        self.onSegment = onSegment
        self.onFailure = onFailure
    }

    var isRunning: Bool { tap != nil }

    /// Current audio time (seconds since start) on the analyzer's clock.
    var audioNow: Double { tap?.audioNow ?? 0 }

    /// Input level (RMS of the latest buffer), 0…1, for a UI meter.
    var level: Float { tap?.level ?? 0 }

    func start(locale: Locale, contextualStrings: [String]) async throws {
        guard tap == nil else { return }
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        // Never set the category here: changing it at runtime stops every
        // running engine (EntercomVoice's player included). The app sets it
        // once at launch; we only (re-)activate.
        guard session.category == .playAndRecord || session.category == .record else {
            throw ListenError.sessionNotConfigured
        }
        try session.setActive(true)
        #endif

        let module = SpeechModel.makeModule(locale: locale)
        guard let format = await SpeechAnalyzer.bestAvailableAudioFormat(compatibleWith: [module]) else {
            throw ListenError.noCompatibleFormat
        }
        let analyzer = SpeechAnalyzer(modules: [module],
                                      options: .init(priority: .userInitiated, modelRetention: .processLifetime))
        try await analyzer.setContext(Self.context(contextualStrings))
        try await analyzer.prepareToAnalyze(in: format)

        let input = engine.inputNode
        let inputFormat = input.outputFormat(forBus: 0)
        guard inputFormat.sampleRate > 0, inputFormat.channelCount > 0 else { throw ListenError.noInputDevice }
        let (stream, continuation) = AsyncStream<AnalyzerInput>.makeStream(bufferingPolicy: .unbounded)
        guard let tap = ListenTap(inputFormat: inputFormat, analyzerFormat: format,
                                  clipSampleRate: Self.clipSampleRate,
                                  ringFrames: Int(Self.ringSeconds * Self.clipSampleRate),
                                  continuation: continuation) else {
            throw ListenError.converterUnavailable
        }
        input.installTap(onBus: 0, bufferSize: 2_048, format: inputFormat, block: Self.makeTapBlock(tap))
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            continuation.finish()
            await analyzer.cancelAndFinishNow()
            throw error
        }
        self.tap = tap
        self.analyzer = analyzer
        resultsTask = makeResultsTask(module)
        configObserver = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.engineStopped() }
        }
        do {
            try await analyzer.start(inputSequence: stream)
        } catch {
            await stop()
            throw error
        }
    }

    func setContextualStrings(_ strings: [String]) async {
        try? await analyzer?.setContext(Self.context(strings))
    }

    func stop() async {
        guard let tap else { return }
        if let configObserver { NotificationCenter.default.removeObserver(configObserver) }
        configObserver = nil
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        tap.finish()
        self.tap = nil
        resultsTask?.cancel()
        resultsTask = nil
        if let analyzer { await analyzer.cancelAndFinishNow() }
        analyzer = nil
    }

    /// Samples between two audio times, 16 kHz mono.
    func clip(from: Double, to: Double) -> [Float] {
        tap?.clip(from: Int(from * Self.clipSampleRate), to: Int(to * Self.clipSampleRate)) ?? []
    }

    private func engineStopped() {
        // A route change (AirPods in/out) or another engine reconfiguring the
        // hardware stops this engine and may change the input format, so the
        // owner rebuilds the whole pipeline rather than restarting in place.
        guard tap != nil, !engine.isRunning else { return }
        onFailure("audio engine stopped (route or configuration change)")
    }

    private static func context(_ strings: [String]) -> AnalysisContext {
        let ctx = AnalysisContext()
        ctx.contextualStrings[.general] = strings
        return ctx
    }

    private func makeResultsTask(_ module: any SpeechModule) -> Task<Void, Never> {
        Task { [weak self] in
            do {
                if let m = module as? SpeechTranscriber {
                    for try await r in m.results {
                        self?.onSegment(Self.segment(r.text, range: r.range, isFinal: r.isFinal))
                    }
                } else if let m = module as? DictationTranscriber {
                    for try await r in m.results {
                        self?.onSegment(Self.segment(r.text, range: r.range, isFinal: r.isFinal))
                    }
                }
            } catch is CancellationError {
            } catch {
                guard !Task.isCancelled else { return }
                self?.onFailure("speech results: \(error.localizedDescription)")
            }
        }
    }

    nonisolated static func segment(_ text: AttributedString, range: CMTimeRange, isFinal: Bool) -> TranscriptSegment {
        var words: [TranscriptSegment.Word] = []
        for run in text.runs {
            guard let tr = run.audioTimeRange else { continue }
            let w = String(text[run.range].characters).trimmingCharacters(in: .whitespaces)
            if !w.isEmpty { words.append(.init(w, start: tr.start.seconds, end: tr.end.seconds)) }
        }
        return TranscriptSegment(text: String(text.characters), start: range.start.seconds,
                                 end: range.end.seconds, isFinal: isFinal, words: words)
    }

    /// Built outside main-actor isolation: a closure written in a
    /// `@MainActor` method inherits that isolation, Swift 6 checks it at
    /// runtime, and AVAudioEngine calls taps on its own thread — SIGTRAP.
    private nonisolated static func makeTapBlock(_ tap: ListenTap) -> AVAudioNodeTapBlock {
        { buffer, _ in tap.process(buffer) }
    }
}

/// Converts tap buffers to the analyzer's format (→ analyzer stream) and to
/// 16 kHz mono (→ the `InputRing` it shares its type with the standby mic).
/// Runs on the engine's tap thread while the main actor reads the ring and
/// level, so state is lock-guarded (the ring has its own lock).
@available(iOS 26.0, macOS 26.0, *)
final class ListenTap: @unchecked Sendable {
    private let lock = NSLock()
    private let analyzerFormat: AVAudioFormat
    private let clipFormat: AVAudioFormat
    private let toAnalyzer: AVAudioConverter
    private let toClip: AVAudioConverter
    private let continuation: AsyncStream<AnalyzerInput>.Continuation
    private let ring: InputRing
    private var _level: Float = 0

    init?(inputFormat: AVAudioFormat, analyzerFormat: AVAudioFormat, clipSampleRate: Double,
          ringFrames: Int, continuation: AsyncStream<AnalyzerInput>.Continuation) {
        guard let clipFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: clipSampleRate,
                                             channels: 1, interleaved: false),
              let toAnalyzer = AVAudioConverter(from: inputFormat, to: analyzerFormat),
              let toClip = AVAudioConverter(from: inputFormat, to: clipFormat) else { return nil }
        self.analyzerFormat = analyzerFormat
        self.clipFormat = clipFormat
        self.toAnalyzer = toAnalyzer
        self.toClip = toClip
        self.continuation = continuation
        ring = InputRing(seconds: Double(ringFrames) / clipSampleRate)
    }

    var level: Float { lock.withLock { _level } }

    /// Seconds of audio seen so far — the same timeline the analyzer's
    /// result times use (it numbers samples from 0 when no start time is given).
    var audioNow: Double { Double(ring.written) / clipFormat.sampleRate }

    func clip(from: Int, to: Int) -> [Float] { ring.slice(from: from, to: to) }

    func finish() { continuation.finish() }

    func process(_ buffer: AVAudioPCMBuffer) {
        guard buffer.frameLength > 0 else { return }
        if let out = Self.convert(buffer, with: toAnalyzer, to: analyzerFormat) {
            continuation.yield(AnalyzerInput(buffer: out))
        }
        let clip = Self.convert(buffer, with: toClip, to: clipFormat)
        var rms: Float = 0
        if let ch = buffer.floatChannelData?[0] {
            var sum: Float = 0
            for i in 0..<Int(buffer.frameLength) { sum += ch[i] * ch[i] }
            rms = (sum / Float(buffer.frameLength)).squareRoot()
        }
        lock.withLock { _level = rms }
        if let clip, let data = clip.floatChannelData?[0] {
            ring.append(UnsafeBufferPointer(start: data, count: Int(clip.frameLength)))
        }
    }

    /// Each converter is only used from the tap thread, one buffer at a time;
    /// `.noDataNow` (not end-of-stream) keeps its resampler state across buffers.
    private static func convert(_ buffer: AVAudioPCMBuffer, with converter: AVAudioConverter,
                                to format: AVAudioFormat) -> AVAudioPCMBuffer? {
        let ratio = format.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 64
        guard let out = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: capacity) else { return nil }
        let feed = SingleBufferFeed(buffer)
        var error: NSError?
        let status = converter.convert(to: out, error: &error) { _, s in feed.next(s) }
        guard status != .error, error == nil, out.frameLength > 0 else { return nil }
        return out
    }
}

/// Supplies one buffer to a converter input block, then `.noDataNow`.
private final class SingleBufferFeed: @unchecked Sendable {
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
