@preconcurrency import AVFoundation
import Speech

/// Microphone + speech-recognition permission helpers.
///
/// Info.plist needs `NSMicrophoneUsageDescription` and
/// `NSSpeechRecognitionUsageDescription`; recognition itself is on-device
/// only (SpeechAnalyzer has no server mode), but the system still asks.
public enum ListenPermissions {
    public enum State: Sendable, Equatable {
        case granted
        case microphoneDenied
        case speechDenied
        case speechRestricted
    }

    /// Asks for both (prompts only the first time) and reports the result.
    public static func request() async -> State {
        guard await requestMicrophone() else { return .microphoneDenied }
        switch await requestSpeechAuthorization() {
        case .authorized: return .granted
        case .restricted: return .speechRestricted
        default: return .speechDenied
        }
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }

    /// TCC calls the completion back on a background queue. A closure
    /// written inside a `@MainActor` context is main-actor isolated and Swift 6
    /// checks that at runtime — it trapped on device right after the
    /// permission prompt (SPIKE-03). Building it in a `nonisolated` function
    /// yields a plain closure, so call this from anywhere.
    public nonisolated static func requestSpeechAuthorization() async -> SFSpeechRecognizerAuthorizationStatus {
        await withCheckedContinuation { c in
            SFSpeechRecognizer.requestAuthorization { c.resume(returning: $0) }
        }
    }

    /// Microphone already granted (never prompts).
    public static var microphoneGranted: Bool {
        AVAudioApplication.shared.recordPermission == .granted
    }

    public static var speechStatus: SFSpeechRecognizerAuthorizationStatus {
        SFSpeechRecognizer.authorizationStatus()
    }
}
