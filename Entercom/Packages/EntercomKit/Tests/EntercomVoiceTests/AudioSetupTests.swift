import Testing
@testable import EntercomVoice

@MainActor
@Suite(.serialized) struct AudioSetupTests {
    @Test func aMediaServicesResetVoidsEveryHold() {
        AudioSetup.resetHolds()
        let a = AudioSetup.acquire()
        let b = AudioSetup.acquire()
        #expect(AudioSetup.holds == 2)
        AudioSetup.resetHolds()
        #expect(!AudioSetup.isHeld)
        #expect(!AudioSetup.isCurrent(a))
        // A part restarted after the reset takes a new hold…
        let c = AudioSetup.acquire()
        #expect(AudioSetup.holds == 1)
        // …and holds from before the reset, given back late, don't count
        // against it (that would deactivate the session under it).
        AudioSetup.release(a)
        AudioSetup.release(b)
        #expect(AudioSetup.holds == 1)
        AudioSetup.release(c)
        #expect(AudioSetup.holds == 0)
        AudioSetup.release(c) // twice: still a no-op past zero
        #expect(AudioSetup.holds == 0)
    }

    @Test func thePTTBeepIsTrimmedOnlyWhileItCouldStillBeHeard() {
        let beep = EarconSynth.targetDuration(of: .listenOpen) // ~0.18 s
        // Recorder started 20 ms after the beep: the rest of it plus the margin.
        let trimmed = VoiceRecorder.earconSamples(.listenOpen, playedAt: 10, recordingStartedAt: 10.02)
        #expect(trimmed == Int((((10 + beep + 0.15) - 10.02) * 16_000).rounded(.up)))
        #expect(Double(trimmed) / 16_000 < 0.35) // a short cut: PTT still feels instant
        // Recorder started after it ended (hands-free took a while to let go).
        #expect(VoiceRecorder.earconSamples(.listenOpen, playedAt: 10, recordingStartedAt: 11) == 0)
        // Speaker ring-out and output latency: still cut just after the beep.
        #expect(VoiceRecorder.earconSamples(.listenOpen, playedAt: 10, recordingStartedAt: 10 + beep + 0.1) > 0)
        // Earcons off: nothing played, nothing cut (caller passes no earcon).
    }
}
