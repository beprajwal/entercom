@preconcurrency import AVFoundation
import Foundation
import Observation

/// Hands-free input (spec §4, tiers 2 and 3): owns the mic + on-device
/// recognizer and switches between **wake mode** (continuously listening for
/// "entercom") and **command mode** (a short window for a preset or free
/// speech), opened by the wake word or by `openCommandWindow()` (earbud
/// button / on-screen).
///
/// Typical app wiring:
/// ```swift
/// let engine = HandsFreeEngine(labels: loop.template.keys.map(\.label))
/// engine.onWindowOpened = { _ in earcons.play(.listenOpen) }   // R2: "SAY A PRESET … or just talk"
/// engine.onResult = { result, _ in
///     switch result {
///     case .preset(let label): send(preset: label)
///     case .clip(let samples): send(clip: samples)   // 16 kHz mono, as VoiceRecorder
///     case .silence: earcons.play(.error)
///     case .cancelled: break
///     }
/// }
/// try await engine.prepare()                 // permissions + one-time model download
/// try await engine.setWakeListening(true)    // optional: tier 3
/// trigger.start { Task { await engine.toggleCommandWindow() } }  // EarbudTrigger
/// ```
///
/// **Cost of wake mode.** Wake listening runs a full transcriber on every
/// mic buffer (it is not a tiny keyword spotter), keeps the audio session and
/// mic live — the orange mic indicator / Dynamic Island stays on the whole
/// time — and needs the `audio` background mode to survive a locked screen.
/// Expect a real battery cost (SPIKE-03 budget: ≤ 6 %/h screen-off; not yet
/// measured in the field). With wake mode off, the mic runs only during a
/// command window.
///
/// **Audio session.** The app sets the category (`AudioSetup.configureSession()`)
/// at launch and only with every engine stopped; this engine only activates
/// the session and never changes the category — doing so stops running
/// engines. It doesn't know EntercomVoice's session holds: the app takes one
/// while `state` is anything but idle / failed, so playback going idle never
/// deactivates the session under the live mic.
@available(iOS 26.0, macOS 26.0, *)
@MainActor
@Observable
public final class HandsFreeEngine {
    public enum State: Sendable, Equatable {
        case idle
        /// Building the pipeline (model load, mic start).
        case starting
        /// Wake mode: listening for "entercom".
        case wakeListening
        /// A command window is open.
        case listening(ListenTrigger)
        case failed(String)
    }

    public private(set) var state: State = .idle
    public private(set) var modelStatus: SpeechModelStatus = .unknown
    public private(set) var speechAuthorized = false
    /// Live transcript of the open command window (listening screen).
    public private(set) var heard = ""
    public private(set) var isWakeListeningEnabled = false

    /// The loop's six preset labels; updates the matcher and the
    /// recognizer's vocabulary bias immediately.
    public var labels: [String] {
        didSet {
            matcher = KeyMatcher(labels: labels)
            Task { await pipeline?.setContextualStrings(contextualStrings) }
        }
    }

    /// Accepted wake-word spellings.
    public var wakeVariants: [String] {
        get { detector.variants }
        set { detector.variants = newValue }
    }

    public var timing = CommandWindow.Timing()

    /// A window opened — play listen-open now.
    @ObservationIgnored public var onWindowOpened: ((ListenTrigger) -> Void)?
    /// A window closed with this result.
    @ObservationIgnored public var onResult: ((CommandResult, ListenTrigger) -> Void)?
    /// Our own audio is sounding (a clip, a preset read out, an earcon).
    /// Sampled every `echoSampling` while the mic runs and stamped on the
    /// pipeline's audio clock (`OwnAudioTimeline`): words the recognizer
    /// times inside those stretches are dropped — they can't wake the
    /// engine nor match a command, however late their result arrives — and
    /// the stretches are cut out of a window's clip. The app leaves its own
    /// listen-open cue out (a beep, no words), so "entercom hazard" said in
    /// one breath still works.
    @ObservationIgnored public var isEcho: (() -> Bool)?
    /// When (`systemUptime`) our own audio was last heard sounding.
    public private(set) var lastOwnAudio: TimeInterval?
    /// How often `isEcho` is sampled while the mic runs.
    public static let echoSampling: Duration = .milliseconds(40)

    /// Input level of the latest mic buffer (0…1); poll for a meter.
    public var level: Float { pipeline?.level ?? 0 }

    /// When the open command window closes by itself if nothing more is
    /// heard (`ProcessInfo.systemUptime` seconds); nil with no window open.
    /// Moves as words arrive. Not observable — poll it for a countdown.
    public var windowDeadline: TimeInterval? { listener?.window.nextDeadline }

    @ObservationIgnored private var matcher: KeyMatcher
    @ObservationIgnored private let detector: WakeWordDetector
    @ObservationIgnored private var pipeline: ListenPipeline?
    @ObservationIgnored private var listener: CommandListener?
    @ObservationIgnored private var locale: Locale?
    @ObservationIgnored private var startTask: Task<Void, any Error>?
    @ObservationIgnored private var observers: [any NSObjectProtocol] = []
    @ObservationIgnored private let now: () -> TimeInterval
    @ObservationIgnored private var ownAudio = OwnAudioTimeline()
    @ObservationIgnored private var echoSampler: Task<Void, Never>?

    public init(labels: [String], wakeVariants: [String] = WakeWordDetector.defaultVariants) {
        let clock = { ProcessInfo.processInfo.systemUptime }
        self.labels = labels
        self.matcher = KeyMatcher(labels: labels)
        self.detector = WakeWordDetector(variants: wakeVariants, now: clock)
        self.now = clock
        installObservers()
    }

    // MARK: Preparation

    /// Asks for mic + speech permission and makes sure the on-device model
    /// is installed (downloads it once; needs network that one time — do it
    /// on Wi-Fi before the ride). Safe to call repeatedly.
    public func prepare() async throws {
        guard await ListenPermissions.requestMicrophone() else { throw ListenError.microphoneDenied }
        // SpeechAnalyzer runs on-device, but the system still gates it on
        // speech authorization; a denial is surfaced, and starting fails
        // later if the framework enforces it.
        speechAuthorized = await ListenPermissions.requestSpeechAuthorization() == .authorized
        try await installModel()
    }

    /// Mic and speech already granted (no prompt); updates `speechAuthorized`.
    public func adoptGrantedPermissions() -> Bool {
        guard ListenPermissions.microphoneGranted, ListenPermissions.speechStatus == .authorized else { return false }
        speechAuthorized = true
        return true
    }

    /// Current model status without downloading anything.
    public func refreshModelStatus() async {
        modelStatus = await SpeechModel.status(locale: await resolvedLocale())
    }

    /// Downloads and installs the model if needed. `modelStatus` tracks progress.
    public func installModel() async throws {
        let locale = await resolvedLocale()
        let status = await SpeechModel.status(locale: locale)
        modelStatus = status
        switch status {
        case .installed: return
        case .unsupported: throw ListenError.modelUnsupported
        default: break
        }
        modelStatus = .downloading(0)
        do {
            try await SpeechModel.install(locale: locale) { [weak self] p in self?.modelStatus = .downloading(p) }
        } catch {
            modelStatus = .failed(error.localizedDescription)
            throw error
        }
        modelStatus = await SpeechModel.status(locale: locale)
        if modelStatus != .installed { throw ListenError.modelNotInstalled }
    }

    // MARK: Modes

    /// Turns continuous wake listening on or off. Off stops the mic unless a
    /// command window is open (it then stops when the window closes).
    public func setWakeListening(_ on: Bool) async throws {
        isWakeListeningEnabled = on
        if on {
            try await ensurePipeline()
            if listener == nil { state = .wakeListening }
        } else if listener == nil {
            await stopPipeline()
            state = .idle
        }
    }

    /// Opens a command window now (earbud button, on-screen control). Starts
    /// the mic if wake mode isn't running it. No-op if a window is open.
    public func openCommandWindow() async throws {
        guard listener == nil else { return }
        try await ensurePipeline()
        guard listener == nil, let pipeline else { return }
        openWindow(trigger: .button, boundary: .init(audioStart: pipeline.audioNow))
    }

    /// Closes the open window with `.cancelled`.
    public func cancelCommandWindow() {
        listener?.cancel()
    }

    /// Earbud semantics: press opens a window; press while listening cancels.
    public func toggleCommandWindow() async {
        if listener != nil {
            cancelCommandWindow()
        } else if state != .starting {
            do { try await openCommandWindow() } catch { state = .failed("\(error)") }
        }
    }

    /// Stops everything (window cancelled, mic off, wake mode off).
    public func stop() async {
        isWakeListeningEnabled = false
        listener?.cancel()
        await stopPipeline()
        state = .idle
    }

    // MARK: Pipeline

    private var contextualStrings: [String] {
        ["Entercom"] + labels.map(KeyMatcher.normalize).filter { !$0.isEmpty }
    }

    private func resolvedLocale() async -> Locale {
        if let locale { return locale }
        let l = await SpeechModel.resolveLocale()
        locale = l
        return l
    }

    /// Starts the pipeline once; concurrent callers await the same start.
    private func ensurePipeline() async throws {
        if pipeline != nil { return }
        if let startTask { return try await startTask.value }
        let task = Task { [weak self] in
            guard let self else { return }
            try await self.startPipeline()
        }
        startTask = task
        defer { startTask = nil }
        try await task.value
    }

    private func startPipeline() async throws {
        state = .starting
        let locale = await resolvedLocale()
        let p = ListenPipeline(
            onSegment: { [weak self] in self?.handle($0) },
            onFailure: { [weak self] in self?.pipelineFailed($0) }
        )
        do {
            try await p.start(locale: locale, contextualStrings: contextualStrings)
        } catch {
            state = .failed("\(error)")
            throw error
        }
        pipeline = p
        // The new pipeline's audio clock starts at 0.
        detector.resetAudioClock()
        ownAudio.reset(playingNow: isEcho?() ?? false)
        echoSampler?.cancel()
        echoSampler = Task { [weak self] in
            while !Task.isCancelled {
                self?.sampleOwnAudio()
                try? await Task.sleep(for: Self.echoSampling)
            }
        }
        state = listener.map { .listening($0.trigger) } ?? (isWakeListeningEnabled ? .wakeListening : .idle)
    }

    private func stopPipeline() async {
        guard let p = pipeline else { return }
        pipeline = nil
        echoSampler?.cancel()
        echoSampler = nil
        await p.stop()
    }

    private func pipelineFailed(_ reason: String) {
        listener?.cancel()
        Task {
            await stopPipeline()
            guard isWakeListeningEnabled else { state = .idle; return }
            // Rebuild once after a short pause (route changes settle quickly).
            try? await Task.sleep(for: .milliseconds(500))
            guard isWakeListeningEnabled, pipeline == nil else { return }
            do { try await ensurePipeline() } catch { state = .failed(reason) }
        }
    }

    // MARK: Results

    /// Stamps a start or stop of our own audio on the audio clock.
    private func sampleOwnAudio() {
        guard let pipeline else { return }
        let playing = isEcho?() ?? false
        if playing { lastOwnAudio = now() }
        ownAudio.mark(playing: playing, at: pipeline.audioNow)
    }

    private func handle(_ incoming: TranscriptSegment) {
        sampleOwnAudio()
        // Our speaker's words, not the rider's: no wake word, no command.
        guard let segment = ownAudio.filter(incoming) else {
            detector.suppress(through: incoming.end)
            return
        }
        if let listener {
            listener.ingest(segment)
            if listener.isOpen { heard = listener.heard }
            return
        }
        guard isWakeListeningEnabled, let hit = detector.ingest(segment) else { return }
        openWindow(trigger: .wake, boundary: .init(wake: hit))
        // Words said in the same breath ("entercom hazard") count.
        listener?.ingest(segment)
        if let listener, listener.isOpen { heard = listener.heard }
    }

    private func openWindow(trigger: ListenTrigger, boundary: CommandWindow.Boundary) {
        heard = ""
        let listener = CommandListener(
            matcher: matcher, boundary: boundary, trigger: trigger, timing: timing,
            now: now,
            audioNow: { [weak self] in self?.pipeline?.audioNow ?? 0 },
            // Our own audio played during the window is cut out: a received
            // clip or preset must not go back out in ours.
            cutClip: { [weak self] from, to in
                guard let self, let pipeline = self.pipeline else { return [] }
                return self.ownAudio.removingOwnAudio(
                    from: pipeline.clip(from: from, to: to), startingAt: from, sampleRate: ListenPipeline.clipSampleRate
                )
            },
            onFinish: { [weak self] result in self?.windowClosed(result, trigger: trigger) }
        )
        self.listener = listener
        state = .listening(trigger)
        onWindowOpened?(trigger)
        listener.startTimer()
    }

    private func windowClosed(_ result: CommandResult, trigger: ListenTrigger) {
        listener = nil
        heard = ""
        if let pipeline { detector.suppress(through: pipeline.audioNow) }
        if isWakeListeningEnabled {
            state = pipeline == nil ? .starting : .wakeListening
        } else {
            state = .idle
            // Mic off between windows — unless a new window opened (an
            // immediate second press) before this task ran.
            Task { if self.listener == nil, !self.isWakeListeningEnabled { await self.stopPipeline() } }
        }
        onResult?(result, trigger)
    }

    // MARK: Interruptions

    private func installObservers() {
        #if os(iOS)
        observers.append(NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { [weak self] note in
            let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let began = raw == AVAudioSession.InterruptionType.began.rawValue
            Task { @MainActor in self?.interrupted(began: began) }
        })
        #endif
    }

    /// A call or Siri takes the mic: drop the window and the pipeline; when
    /// it ends, wake mode comes back on its own.
    private func interrupted(began: Bool) {
        if began {
            listener?.cancel()
            Task {
                await stopPipeline()
                state = .idle
            }
        } else if isWakeListeningEnabled {
            Task { try? await ensurePipeline() }
        }
    }
}
