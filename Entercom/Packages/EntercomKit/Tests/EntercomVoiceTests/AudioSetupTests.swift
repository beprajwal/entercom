import Testing
@testable import EntercomVoice

@MainActor
@Suite(.serialized) struct AudioSetupTests {
    @Test func aMediaServicesResetVoidsEveryHold() {
        AudioSetup.resetHolds()
        AudioSetup.acquire()
        AudioSetup.acquire()
        #expect(AudioSetup.holds == 2)
        AudioSetup.resetHolds()
        #expect(!AudioSetup.isHeld)
        // A part that held one before the reset gives it back: a no-op.
        AudioSetup.release()
        #expect(AudioSetup.holds == 0)
        AudioSetup.acquire()
        #expect(AudioSetup.holds == 1)
        AudioSetup.release()
        #expect(AudioSetup.holds == 0)
    }

    @Test func thePTTBeepIsTrimmedOnlyWhileItCouldStillBeHeard() {
        let beep = EarconSynth.targetDuration(of: .listenOpen) // ~0.18 s
        // Recorder started 20 ms after the beep: the rest of it plus the margin.
        let trimmed = VoiceRecorder.earconSamples(.listenOpen, playedAt: 10, recordingStartedAt: 10.02)
        #expect(trimmed == Int(((beep + 0.04 - 0.02) * 16_000).rounded(.up)))
        #expect(Double(trimmed) / 16_000 < 0.25) // a short cut: PTT still feels instant
        // Recorder started after it ended (hands-free took a while to let go).
        #expect(VoiceRecorder.earconSamples(.listenOpen, playedAt: 10, recordingStartedAt: 11) == 0)
        // Earcons off: nothing played, nothing cut (caller passes no earcon).
    }
}
