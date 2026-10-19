@preconcurrency import AVFoundation
import Foundation

/// Real speaker: clips via `AVAudioPlayerNode`, presets via
/// `AVSpeechSynthesizer` (system voice).
@MainActor
public final class SystemAudioOutput: NSObject, AudioOutput {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let synthesizer = AVSpeechSynthesizer()
    private var clipStartFrame = 0
    private var speechDone: (@MainActor () -> Void)?

    public override init() {
        super.init()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: OpusCodec.pcmFormat)
        synthesizer.delegate = self
    }

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        let remaining = max(0, samples.count - frame)
        guard remaining > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(remaining))
        else { return onFinish() }
        buffer.frameLength = AVAudioFrameCount(remaining)
        samples.withUnsafeBufferPointer { src in
            buffer.floatChannelData![0].update(from: src.baseAddress! + frame, count: remaining)
        }
        if !engine.isRunning {
            do { try engine.start() } catch { return onFinish() }
        }
        clipStartFrame = frame
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor in onFinish() }
        }
        player.play()
    }

    public func pauseClip() -> Int {
        var played = 0
        if let nodeTime = player.lastRenderTime, let playerTime = player.playerTime(forNodeTime: nodeTime) {
            played = max(0, Int(playerTime.sampleTime))
        }
        player.stop()
        return clipStartFrame + played
    }

    public func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        speechDone = onFinish
        synthesizer.speak(AVSpeechUtterance(string: text))
    }
}

extension SystemAudioOutput: AVSpeechSynthesizerDelegate {
    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    private func finishSpeech() {
        let done = speechDone
        speechDone = nil
        done?()
    }
}

/// Platform audio setup and permissions.
public enum AudioSetup {
    /// iOS: record + play together, echo-cancelled voice mode, Bluetooth
    /// headphones allowed, speaker by default. macOS needs no session.
    public static func configureSession() throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothA2DP, .defaultToSpeaker])
        try session.setActive(true)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
