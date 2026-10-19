import CoreBluetooth
import EntercomBLE
import EntercomCore
import EntercomMPC
import EntercomVoice
import Foundation
import Observation

/// One line on the traffic LCD.
struct TrafficLine: Identifiable, Equatable {
    let id = UUID()
    let text: String
    let urgent: Bool
}

/// App state and wiring: transport → Messenger → playback, and PTT/presets
/// → Messenger. Everything UI-facing lives on the main actor.
@MainActor
@Observable
final class AppModel {
    enum PTT: Equatable {
        case idle
        case recording(since: Date)
    }

    private(set) var peers: [Peer] = []
    private(set) var traffic: [TrafficLine] = []
    private(set) var ptt: PTT = .idle
    private(set) var transportKind = Settings.transportKind
    private(set) var displayName = Settings.displayName
    private(set) var microphoneDenied = false

    let nodeId = Settings.nodeId

    private var transport: Transport?
    private var messenger: Messenger?
    private var eventTask: Task<Void, Never>?
    private var capTask: Task<Void, Never>?
    private let recorder = VoiceRecorder()
    private let playback = PlaybackQueue(output: SystemAudioOutput())

    var bluetoothDenied: Bool {
        transportKind == .ble && [.denied, .restricted].contains(CBManager.authorization)
    }

    var canTalk: Bool { !peers.isEmpty }

    func launch() async {
        microphoneDenied = !(await AudioSetup.requestMicrophone())
        try? AudioSetup.configureSession()
        startTransport()
    }

    /// Applies the settings sheet; restarts the transport when anything changed.
    func apply(name: String, kind: TransportKind) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let newName = trimmed.isEmpty ? displayName : trimmed
        guard newName != displayName || kind != transportKind else { return }
        displayName = newName
        transportKind = kind
        Settings.displayName = newName
        Settings.transportKind = kind
        startTransport()
    }

    // MARK: - Transport lifecycle

    private func startTransport() {
        transport?.stop()
        eventTask?.cancel()
        peers = []

        let transport: Transport = switch transportKind {
        case .ble: BLETransport(nodeId: nodeId)
        case .mpc: MPCTransport(nodeId: nodeId)
        }
        let messenger = Messenger(nodeId: nodeId, displayName: displayName, transport: transport)
        self.transport = transport
        self.messenger = messenger

        Task { await messenger.run() }
        eventTask = Task { [weak self] in
            for await event in messenger.events {
                self?.handle(event)
            }
        }
        transport.start()
        log("\(transportKind.label) UP · \(displayName)")
    }

    private func handle(_ event: MessengerEvent) {
        switch event {
        case .peersChanged(let peers):
            self.peers = peers
        case .received(let envelope, let from):
            let who = (from.name ?? "RIDER").uppercased()
            switch envelope.type {
            case .preset:
                guard let preset = try? Preset.decode(envelope.payload) else { return }
                playback.enqueueSpeech(preset.spokenText, urgent: preset.isUrgent)
                log("\(who) · \(preset.label)", urgent: preset.isUrgent)
            case .voiceClip:
                guard let clip = try? VoiceClip.decode(envelope.payload),
                      clip.codec == VoiceClip.codecOpus16kMono else { return }
                let seconds = String(format: "%.1f", clip.durationSeconds)
                Task {
                    let samples = try? await Task.detached { try OpusCodec.decode(clip.packets) }.value
                    guard let samples else { return self.log("\(who) · CLIP UNREADABLE") }
                    self.playback.enqueueClip(samples)
                    self.log("\(who) · \(seconds) S CLIP")
                }
            case .hello:
                break
            }
        }
    }

    // MARK: - Talk

    func pttDown() {
        guard canTalk, ptt == .idle else { return }
        do {
            try recorder.start()
        } catch {
            return log("MIC ERROR")
        }
        ptt = .recording(since: Date())
        capTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(VoiceRecorder.maxSeconds))
            guard !Task.isCancelled else { return }
            self?.pttUp()
        }
    }

    func pttUp() {
        guard case .recording = ptt else { return }
        capTask?.cancel()
        ptt = .idle
        let samples = recorder.stop()
        let seconds = Double(samples.count) / OpusCodec.sampleRate
        guard seconds >= VoiceRecorder.minSeconds, let messenger else { return }

        Task {
            do {
                let packets = try await Task.detached { try OpusCodec.encode(samples) }.value
                let payload = try VoiceClip(packets: packets).encoded()
                let result = try await messenger.broadcast(.voiceClip, payload: payload)
                let label = String(format: "YOU · %.1f S CLIP", seconds)
                log(result.delivered > 0 ? label : "\(label) · NOT DELIVERED")
            } catch {
                log("YOU · CLIP NOT DELIVERED")
            }
        }
    }

    func send(_ preset: Preset) {
        guard canTalk, let messenger else { return }
        Task {
            let result = try? await messenger.broadcast(.preset, payload: preset.payload)
            let delivered = (result?.delivered ?? 0) > 0
            log("YOU · \(preset.label)\(delivered ? "" : " · NOT DELIVERED")", urgent: preset.isUrgent)
        }
    }

    // MARK: - LCD

    private func log(_ text: String, urgent: Bool = false) {
        let stamp = Date().formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
        traffic.append(TrafficLine(text: "\(stamp) \(text)", urgent: urgent))
        if traffic.count > 4 { traffic.removeFirst(traffic.count - 4) }
    }
}
