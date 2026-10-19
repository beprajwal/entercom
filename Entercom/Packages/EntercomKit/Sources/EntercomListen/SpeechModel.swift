import Foundation
import Speech

/// State of the on-device speech model for the listening locale.
public enum SpeechModelStatus: Sendable, Equatable {
    /// Not checked yet.
    case unknown
    /// This device / OS can't run on-device recognition for the locale
    /// (SpeechTranscriber needs recent hardware; DictationTranscriber is the
    /// fallback, and if neither supports the locale, hands-free is off).
    case unsupported
    /// Supported but not downloaded: needs network once (Wi-Fi, before the ride).
    case notInstalled
    /// Downloading; fraction 0…1.
    case downloading(Double)
    case installed
    case failed(String)

    public var isReady: Bool { self == .installed }
}

/// Which recognizer module and locale hands-free listening uses, and the
/// one-time model asset install.
///
/// The model is a system asset managed by `AssetInventory`: the first use
/// downloads it (network needed once), after that recognition is fully
/// offline. Entercom never sends audio anywhere — SpeechAnalyzer has no
/// server mode, which is why it was chosen over SFSpeechRecognizer (where
/// forgetting `requiresOnDeviceRecognition` silently uses Apple's servers).
@available(iOS 26.0, macOS 26.0, *)
enum SpeechModel {
    /// English for now: preset labels and the wake word are English. Uses the
    /// device locale when it is an English one (accent model), else en_US.
    static func resolveLocale(preferred: Locale = .current) async -> Locale {
        let want = preferred.language.languageCode == .english ? preferred : Locale(identifier: "en_US")
        if SpeechTranscriber.isAvailable {
            return await SpeechTranscriber.supportedLocale(equivalentTo: want) ?? Locale(identifier: "en_US")
        }
        return await DictationTranscriber.supportedLocale(equivalentTo: want) ?? Locale(identifier: "en_US")
    }

    /// A fresh module (one per analyzer). `SpeechTranscriber` when the
    /// hardware supports it — the iOS 26 model SPIKE-03 measured — else the
    /// dictation model behind the same API, with short-form / far-field
    /// hints (phone on a mount or in a pocket).
    static func makeModule(locale: Locale) -> any SpeechModule {
        if SpeechTranscriber.isAvailable {
            return SpeechTranscriber(locale: locale, transcriptionOptions: [],
                                     reportingOptions: [.volatileResults, .fastResults],
                                     attributeOptions: [.audioTimeRange])
        }
        return DictationTranscriber(locale: locale, contentHints: [.shortForm, .farField],
                                    transcriptionOptions: [],
                                    reportingOptions: [.volatileResults, .frequentFinalization],
                                    attributeOptions: [.audioTimeRange])
    }

    static func status(locale: Locale) async -> SpeechModelStatus {
        switch await AssetInventory.status(forModules: [makeModule(locale: locale)]) {
        case .unsupported: return .unsupported
        case .supported: return .notInstalled
        case .downloading: return .downloading(0)
        case .installed: return .installed
        @unknown default: return .unknown
        }
    }

    /// Downloads and installs the model if needed, reporting progress.
    static func install(locale: Locale, progress: @escaping @MainActor (Double) -> Void) async throws {
        let module = makeModule(locale: locale)
        guard let request = try await AssetInventory.assetInstallationRequest(supporting: [module]) else {
            return // already installed
        }
        let watcher = Task { @MainActor in
            while !Task.isCancelled {
                progress(request.progress.fractionCompleted)
                try? await Task.sleep(for: .milliseconds(250))
            }
        }
        defer { watcher.cancel() }
        try await request.downloadAndInstall()
    }
}
