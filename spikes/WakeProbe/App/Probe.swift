import AVFoundation
import CoreMedia
import Observation
import QuartzCore
import Speech
import UIKit

enum Condition: String, CaseIterable, Identifiable {
    case rest = "REST", walk = "WALK", cycle = "CYCLE", wind = "WIND"
    var id: String { rawValue }
}

enum EngineKind: String, CaseIterable, Identifiable {
    /// SpeechTranscriber: the new iOS 26 general model (needs supported hardware).
    case speech = "SPEECH"
    /// DictationTranscriber: the older dictation model behind the new API (wider device support).
    case dictation = "DICTATION"
    var id: String { rawValue }
}

struct ProbeEvent {
    let date: Date
    let condition: Condition
    let kind: String          // wake / false / missed / command / start / stop / condition / battery / interrupt / error
    let detail: String
    let latencyMs: Int?       // wake: detection → chirp start (audible estimate)
    let saidToChirpMs: Int?   // wake: end of spoken wake word (audio clock) → chirp start
    let battery: Float
}

@MainActor
@Observable
final class Probe {
    // UI state
    var running = false
    var status = "IDLE"
    var engineKind: EngineKind = SpeechTranscriber.isAvailable ? .speech : .dictation
    var condition: Condition = .rest { didSet { if running, oldValue != condition { log("condition", condition.rawValue) } } }
    var promptEnabled = true
    var transcript = ""
    var level: Float = 0
    var wakes = 0
    var falseWakes = 0
    var missed = 0
    var lastCommand = "—"
    var listeningForCommand = false
    var lastWakeMarkedFalse = true
    var startedAt: Date?
    var now = Date()
    var batteryStart: Float = -1
    var batteryNow: Float = -1
    var lastLatency: String = "—"
    var csvURL: URL?

    var promptIndex = 0
    var promptKey: String { Vocab.rideKeys[promptIndex % Vocab.rideKeys.count].key }

    // Engine
    private var engine: AVAudioEngine?
    private var player: AVAudioPlayerNode?
    private let chirpBuffer = Chirp.makeBuffer()
    private var tap: AudioTap?
    private var analyzer: SpeechAnalyzer?
    private var resultsTask: Task<Void, Never>?
    private var tickTask: Task<Void, Never>?
    private var events: [ProbeEvent] = []
    private var observers: [NSObjectProtocol] = []

    // Wake / command state
    private var lastWakeWall: CFTimeInterval = 0
    private var lastWakeAudioEnd: Double = -10
    private var windowWakeEnd: Double = 0
    private var windowDeadline: Task<Void, Never>?
    private var windowHeard = ""
    /// Audio start of the result segment that carried the wake word, and how many
    /// normalized words of it came up to and including the wake word — used when
    /// a refined result of that same segment arrives without per-word timing.
    private var wakeSegmentStart: Double = -1
    private var wakeWordCount = 0
    /// When the command window last saw new words — the window ends ~1.2 s after
    /// the speaker stops, instead of always waiting out the 4 s cap.
    private var windowLastWordAt: CFTimeInterval = 0

    // MARK: Derived

    var elapsed: TimeInterval { startedAt.map { now.timeIntervalSince($0) } ?? 0 }
    var drainPerHour: Double? {
        guard batteryStart >= 0, batteryNow >= 0, elapsed > 300 else { return nil }
        return Double(batteryStart - batteryNow) * 100 / (elapsed / 3600)
    }
    var falsePerHour: Double? { elapsed > 60 ? Double(falseWakes) / (elapsed / 3600) : nil }
    var missRate: Double? {
        let attempts = (wakes - falseWakes) + missed
        return attempts > 0 ? Double(missed) / Double(attempts) : nil
    }

    // MARK: Start / stop

    func toggle() { running ? stop() : start() }

    func start() {
        guard !running else { return }
        running = true
        status = "STARTING"
        Task { await startPipeline() }
    }

    /// TCC calls this back on a background queue. A closure written inside this
    /// @MainActor class would be main-actor isolated and trap at runtime under
    /// Swift 6 (crashed on device right after the permission prompt), so it is
    /// built in a nonisolated context.
    private nonisolated static func requestSpeechAuthorization() async -> SFSpeechRecognizerAuthorizationStatus {
        await withCheckedContinuation { c in
            SFSpeechRecognizer.requestAuthorization { c.resume(returning: $0) }
        }
    }

    private func startPipeline() async {
        do {
            guard await AVAudioApplication.requestRecordPermission() else { throw ProbeError("mic permission denied") }
            let auth = await Self.requestSpeechAuthorization()
            if auth != .authorized { status = "SPEECH AUTH \(auth.rawValue) — continuing" }

            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, mode: .default,
                                    options: [.mixWithOthers, .allowBluetoothA2DP, .defaultToSpeaker])
            try session.setActive(true)

            // Module
            let want = Locale.current.language.languageCode == .english ? Locale.current : Locale(identifier: "en_US")
            let module: any SpeechModule
            let localeID: String
            switch engineKind {
            case .speech:
                guard SpeechTranscriber.isAvailable else { throw ProbeError("SpeechTranscriber unavailable on this device — pick DICTATION") }
                let loc = await SpeechTranscriber.supportedLocale(equivalentTo: want) ?? Locale(identifier: "en_US")
                localeID = loc.identifier
                module = SpeechTranscriber(locale: loc, transcriptionOptions: [],
                                           reportingOptions: [.volatileResults, .fastResults],
                                           attributeOptions: [.audioTimeRange])
            case .dictation:
                let loc = await DictationTranscriber.supportedLocale(equivalentTo: want) ?? Locale(identifier: "en_US")
                localeID = loc.identifier
                module = DictationTranscriber(locale: loc, contentHints: [.shortForm, .farField],
                                              transcriptionOptions: [],
                                              reportingOptions: [.volatileResults, .frequentFinalization],
                                              attributeOptions: [.audioTimeRange])
            }

            // On-device model assets (one-time download needs network).
            let st = await AssetInventory.status(forModules: [module])
            if st == .unsupported { throw ProbeError("locale \(localeID) unsupported for \(engineKind.rawValue)") }
            if st != .installed {
                status = "DOWNLOADING MODEL (needs network once)"
                if let req = try await AssetInventory.assetInstallationRequest(supporting: [module]) {
                    try await req.downloadAndInstall()
                }
            }

            guard let fmt = await SpeechAnalyzer.bestAvailableAudioFormat(compatibleWith: [module]) else {
                throw ProbeError("no compatible audio format")
            }

            let analyzer = SpeechAnalyzer(modules: [module],
                                          options: .init(priority: .userInitiated, modelRetention: .processLifetime))
            let ctx = AnalysisContext()
            ctx.contextualStrings[.general] = Vocab.contextualStrings
            try await analyzer.setContext(ctx)
            try await analyzer.prepareToAnalyze(in: fmt)

            let (stream, cont) = AsyncStream<AnalyzerInput>.makeStream(bufferingPolicy: .unbounded)
            let tap = AudioTap(outFormat: fmt, continuation: cont)

            let engine = AVAudioEngine()
            let player = AVAudioPlayerNode()
            engine.attach(player)
            engine.connect(player, to: engine.mainMixerNode, format: Chirp.format)
            tap.install(on: engine.inputNode)
            engine.prepare()
            try engine.start()
            player.play()

            self.engine = engine
            self.player = player
            self.tap = tap
            self.analyzer = analyzer

            resultsTask = makeResultsTask(module)
            try await analyzer.start(inputSequence: stream)

            UIDevice.current.isBatteryMonitoringEnabled = true
            if startedAt == nil {
                startedAt = Date()
                batteryStart = UIDevice.current.batteryLevel
            }
            batteryNow = UIDevice.current.batteryLevel
            installObservers()
            startTicking()
            status = "LISTENING · \(engineKind.rawValue) · \(localeID) · \(Int(fmt.sampleRate)) Hz"
            log("start", "engine=\(engineKind.rawValue) locale=\(localeID) fmt=\(Int(fmt.sampleRate))Hz")
        } catch {
            status = "ERROR: \(error.localizedDescription)"
            log("error", "\(error)")
            await teardown()
            running = false
        }
    }

    private func makeResultsTask(_ module: any SpeechModule) -> Task<Void, Never> {
        Task { [weak self] in
            do {
                if let m = module as? SpeechTranscriber {
                    for try await r in m.results { self?.handle(r.text, range: r.range, isFinal: r.isFinal) }
                } else if let m = module as? DictationTranscriber {
                    for try await r in m.results { self?.handle(r.text, range: r.range, isFinal: r.isFinal) }
                }
            } catch {
                self?.status = "RESULTS ERROR: \(error.localizedDescription)"
                self?.log("error", "results: \(error)")
            }
        }
    }

    func stop() {
        guard running else { return }
        log("stop", "")
        running = false
        status = "STOPPED"
        Task { await teardown() }
    }

    private func teardown() async {
        tickTask?.cancel(); tickTask = nil
        windowDeadline?.cancel(); windowDeadline = nil
        listeningForCommand = false
        engine?.inputNode.removeTap(onBus: 0)
        engine?.stop()
        tap?.finish()
        if let analyzer { try? await analyzer.finalizeAndFinishThroughEndOfInput() }
        resultsTask?.cancel(); resultsTask = nil
        analyzer = nil; engine = nil; player = nil; tap = nil
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    func reset() {
        guard !running else { return }
        events = []; wakes = 0; falseWakes = 0; missed = 0
        startedAt = nil; batteryStart = -1; batteryNow = -1
        lastCommand = "—"; lastLatency = "—"; transcript = ""; lastWakeMarkedFalse = true
        promptIndex = 0
        writeCSV()
    }

    // MARK: Recognition handling

    private func handle(_ text: AttributedString, range: CMTimeRange, isFinal: Bool) {
        let plain = String(text.characters)
        let norm = Vocab.normalize(plain)
        if !norm.isEmpty { transcript = plain.trimmingCharacters(in: .whitespaces) }

        if listeningForCommand {
            // Words spoken after the wake word, chosen by each word's own audio time.
            // The recognizer keeps refining the utterance ("intercom" → "inter" / "in"
            // / other spellings), so matching on the wake word's text dropped results
            // and every command window timed out on device. Timing survives refinement.
            var words: [String] = []
            var timed = false
            for run in text.runs {
                guard let tr = run.audioTimeRange else { continue }
                timed = true
                if tr.start.seconds >= windowWakeEnd - 0.15 { words.append(String(text[run.range].characters)) }
            }
            var post = Vocab.normalize(words.joined(separator: " "))
            let sameSegment = abs(range.start.seconds - wakeSegmentStart) < 0.05
            if post.isEmpty, !timed, sameSegment {
                // Volatile results may carry no per-word timing: drop the words up
                // to the wake word by position instead.
                post = norm.split(separator: " ").dropFirst(wakeWordCount).joined(separator: " ")
            }
            if post.isEmpty, range.start.seconds >= windowWakeEnd - 0.15 { post = norm }
            log("partial", "text=\"\(norm)\" start=\(String(format: "%.2f", range.start.seconds)) timed=\(timed) same=\(sameSegment) final=\(isFinal) post=\"\(post)\"")
            if post.isEmpty { return }
            if post != windowHeard { windowLastWordAt = CACurrentMediaTime() }
            windowHeard = post
            if let key = Vocab.findKey(in: post) { closeWindow(match: key) }
            return
        }

        guard let wake = Vocab.findWake(in: norm) else { return }
        let detectedAt = CACurrentMediaTime()
        let wordEnd = wakeWordEnd(text, variant: wake.variant) ?? range.end.seconds
        // Same utterance re-reported (volatile → refined → final)?
        if abs(wordEnd - lastWakeAudioEnd) < 1.0 { return }
        // 2 s debounce.
        if detectedAt - lastWakeWall < 2.0 { return }
        lastWakeWall = detectedAt
        lastWakeAudioEnd = wordEnd
        wakeSegmentStart = range.start.seconds
        wakeWordCount = norm.split(separator: " ").count - wake.after.split(separator: " ").count
        fireWake(variant: wake.variant, detectedAt: detectedAt, wordEnd: wordEnd, isFinal: isFinal, after: wake.after)
    }

    private func wakeWordEnd(_ text: AttributedString, variant: String) -> Double? {
        let last = variant.split(separator: " ").last.map(String.init) ?? variant
        var end: Double?
        for run in text.runs {
            let s = Vocab.normalize(String(text[run.range].characters))
            if " \(s) ".contains(" \(last) ") || s.hasSuffix(last), let tr = run.audioTimeRange {
                end = tr.end.seconds
            }
        }
        return end
    }

    private func fireWake(variant: String, detectedAt: CFTimeInterval, wordEnd: Double, isFinal: Bool, after: String) {
        // Earcon
        player?.scheduleBuffer(chirpBuffer, at: nil, options: .interrupts)
        if player?.isPlaying == false { player?.play() }
        let session = AVAudioSession.sharedInstance()
        let audibleAt = CACurrentMediaTime() + session.outputLatency + session.ioBufferDuration
        let latency = Int(((audibleAt - detectedAt) * 1000).rounded())
        var said: Int?
        if let t0 = tap?.streamStartHostSeconds {
            said = Int(((audibleAt - (t0 + wordEnd)) * 1000).rounded())
        }

        wakes += 1
        lastWakeMarkedFalse = false
        lastLatency = "\(latency) ms" + (said.map { " · said→chirp \($0) ms" } ?? "")
        log("wake", "heard=\"\(variant)\" \(isFinal ? "final" : "volatile")", latency: latency, said: said)

        // 4 s command window from the chirp, +0.7 s grace for recognizer lag.
        listeningForCommand = true
        windowWakeEnd = wordEnd
        windowHeard = ""
        lastCommand = "LISTENING…"
        if let key = Vocab.findKey(in: after) { closeWindow(match: key); return }
        windowDeadline?.cancel()
        let openedAt = CACurrentMediaTime()
        windowLastWordAt = 0
        windowDeadline = Task { [weak self] in
            // Close on end of speech (1.2 s without new words after some speech),
            // or at the 4 s cap (+0.7 s recognizer grace) if nothing was said.
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(100))
                guard let self, !Task.isCancelled, self.listeningForCommand else { return }
                let now = CACurrentMediaTime()
                let spokeAndStopped = self.windowLastWordAt > 0 && now - self.windowLastWordAt > 1.2
                if spokeAndStopped || now - openedAt > 4.7 {
                    self.closeWindow(match: nil)
                    return
                }
            }
        }
    }

    private func closeWindow(match: String?) {
        guard listeningForCommand else { return }
        listeningForCommand = false
        windowDeadline?.cancel(); windowDeadline = nil
        let got = match ?? "CLIP"
        lastCommand = match?.uppercased() ?? (windowHeard.isEmpty ? "CLIP (silence)" : "CLIP")
        var detail = "got=\(got)"
        if promptEnabled {
            detail += " expected=\(promptKey) \(got == promptKey ? "ok" : "MISS")"
            promptIndex += 1
        }
        if !windowHeard.isEmpty { detail += " heard=\"\(windowHeard)\"" }
        log("command", detail)
    }

    // MARK: Marking

    func markFalse() {
        guard wakes > 0, !lastWakeMarkedFalse else { return }
        falseWakes += 1
        lastWakeMarkedFalse = true
        log("false", "marks wake #\(wakes)")
    }

    func markMissed() {
        missed += 1
        log("missed", "transcript=\"\(transcript.suffix(60))\"")
    }

    // MARK: Ticking, battery, interruptions

    private func startTicking() {
        tickTask?.cancel()
        tickTask = Task { [weak self] in
            var lastBatteryLog = Date()
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                guard let self else { return }
                self.now = Date()
                self.level = self.tap?.level ?? 0
                self.batteryNow = UIDevice.current.batteryLevel
                if self.now.timeIntervalSince(lastBatteryLog) >= 300 {
                    lastBatteryLog = self.now
                    self.log("battery", String(format: "drain=%.1f%%/h", self.drainPerHour ?? .nan))
                }
            }
        }
    }

    private func installObservers() {
        let nc = NotificationCenter.default
        observers.append(nc.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] n in
            let raw = n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            MainActor.assumeIsolated {
                guard let self else { return }
                let began = raw == AVAudioSession.InterruptionType.began.rawValue
                self.log("interrupt", began ? "began" : "ended")
                if !began, let engine = self.engine, !engine.isRunning {
                    try? AVAudioSession.sharedInstance().setActive(true)
                    do { try engine.start(); self.player?.play(); self.log("interrupt", "engine restarted") }
                    catch { self.log("error", "restart failed: \(error)") }
                }
            }
        })
        observers.append(nc.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] n in
            let reason = (n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt) ?? 0
            MainActor.assumeIsolated { self?.log("route", "reason=\(reason)") }
        })
    }

    // MARK: CSV

    private func log(_ kind: String, _ detail: String, latency: Int? = nil, said: Int? = nil) {
        UIDevice.current.isBatteryMonitoringEnabled = true
        events.append(ProbeEvent(date: Date(), condition: condition, kind: kind, detail: detail,
                                 latencyMs: latency, saidToChirpMs: said, battery: UIDevice.current.batteryLevel))
        writeCSV()
    }

    private func writeCSV() {
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        var csv = "time,condition,event,detail,latency_ms,battery,said_to_chirp_ms\n"
        for e in events {
            let detail = "\"" + e.detail.replacingOccurrences(of: "\"", with: "\"\"") + "\""
            let batt = e.battery >= 0 ? String(format: "%.0f", e.battery * 100) : ""
            csv += [iso.string(from: e.date), e.condition.rawValue, e.kind, detail,
                    e.latencyMs.map(String.init) ?? "", batt, e.saidToChirpMs.map(String.init) ?? ""]
                .joined(separator: ",") + "\n"
        }
        let stamp = startedAt.map { Int($0.timeIntervalSince1970) } ?? 0
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("wakeprobe-\(stamp).csv")
        try? csv.write(to: url, atomically: true, encoding: .utf8)
        csvURL = url
    }
}

struct ProbeError: LocalizedError {
    let message: String
    init(_ m: String) { message = m }
    var errorDescription: String? { message }
}
