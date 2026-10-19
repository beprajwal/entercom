import EntercomListen
import EntercomVoice

extension HandsFree {
    /// The app's coordinator: the real earbud trigger, EntercomVoice's
    /// session holds, and `HandsFreeEngine` where the OS has SpeechAnalyzer
    /// (iOS / macOS 26); before that there is no engine and Settings hides
    /// the hands-free rows.
    static func live() -> HandsFree {
        HandsFree(
            trigger: EarbudTrigger(),
            acquireSession: { AudioSetup.acquire() },
            releaseSession: { AudioSetup.release() },
            makeBackend: { labels in
                if #available(iOS 26.0, macOS 26.0, *) { return HandsFreeEngine(labels: labels) }
                return nil
            }
        )
    }
}
