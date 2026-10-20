import EntercomListen
import EntercomVoice

extension HandsFree {
    /// The app's coordinator: the AirPods press-to-mute trigger, EntercomVoice's
    /// session holds, and `HandsFreeEngine` where the OS has SpeechAnalyzer
    /// (iOS / macOS 26); before that there is no engine and Settings hides
    /// the hands-free rows.
    static func live() -> HandsFree {
        // HandsFree holds at most one session hold at a time.
        let held = HeldSession()
        return HandsFree(
            trigger: MuteGestureTrigger(),
            acquireSession: { held.hold = AudioSetup.acquire() },
            releaseSession: {
                if let hold = held.hold { AudioSetup.release(hold) }
                held.hold = nil
            },
            makeBackend: { labels in
                if #available(iOS 26.0, macOS 26.0, *) { return HandsFreeEngine(labels: labels) }
                return nil
            }
        )
    }
}

/// The hands-free coordinator's current session hold.
@MainActor
private final class HeldSession {
    var hold: SessionHold?
}
