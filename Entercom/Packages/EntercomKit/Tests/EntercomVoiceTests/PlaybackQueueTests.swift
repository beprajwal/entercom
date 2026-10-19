import Testing
@testable import EntercomVoice

/// Records what the queue asked the "speaker" to do; the test decides when
/// each sound finishes.
@MainActor
final class FakeOutput: AudioOutput {
    var log: [String] = []
    var pausePosition = 0
    private var finish: (@MainActor () -> Void)?

    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        log.append("clip\(samples.count)@\(frame)")
        finish = onFinish
    }

    func pauseClip() -> Int {
        log.append("pause")
        let stale = finish
        finish = nil
        stale?() // a real player fires its completion on stop; the queue must ignore it
        return pausePosition
    }

    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        log.append("say:\(text)")
        finish = onFinish
    }

    func stopSpeaking() {
        log.append("stopSpeaking")
        let stale = finish
        finish = nil
        stale?() // didCancel fires the completion; the queue must ignore it
    }

    func playbackDidBecomeIdle() {
        log.append("idle")
    }

    func finishCurrent() {
        let f = finish
        finish = nil
        f?()
    }
}

@MainActor
@Suite struct PlaybackQueueTests {
    @Test func clipsPlayInArrivalOrderWithoutInterrupting() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueClip([Float](repeating: 0, count: 20))
        #expect(out.log == ["clip10@0"])
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "clip20@0"])
        out.finishCurrent()
        #expect(q.isIdle)
    }

    @Test func normalSpeechQueuesBehindClip() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Regroup", urgent: false)
        #expect(out.log == ["clip10@0"])
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "say:Regroup"])
    }

    @Test func urgentSpeechPreemptsClipThenClipResumes() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 16_000))
        q.enqueueSpeech("Regroup", urgent: false)
        out.pausePosition = 4_000
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["clip16000@0", "pause", "say:Hazard"])
        out.finishCurrent()
        #expect(out.log.last == "clip16000@4000")
        out.finishCurrent()
        #expect(out.log.last == "say:Regroup")
        out.finishCurrent()
        #expect(q.isIdle)
    }

    @Test func urgentDuringSpeechPlaysNext() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Stopping", urgent: false)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["say:Stopping"])
        out.finishCurrent()
        #expect(out.log.last == "say:Hazard")
        out.finishCurrent()
        #expect(out.log.last == "clip10@0")
    }

    @Test func twoUrgentBehindSpeechKeepArrivalOrder() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Stopping", urgent: false)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Hazard left", urgent: true)
        q.enqueueSpeech("Hazard right", urgent: true)
        out.finishCurrent()
        #expect(out.log.last == "say:Hazard left")
        out.finishCurrent()
        #expect(out.log.last == "say:Hazard right")
        out.finishCurrent()
        #expect(out.log.last == "clip10@0")
    }

    @Test func idleReportedOnceAfterLastItemOnly() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Regroup", urgent: false)
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "say:Regroup"])
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "say:Regroup", "idle"])
        out.finishCurrent() // nothing playing: no second idle
        #expect(out.log.filter { $0 == "idle" }.count == 1)
    }

    @Test func flushStopsTheClipAndDropsEverythingQueued() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Regroup", urgent: false)
        q.enqueueSpeech("Hazard", urgent: true)
        // The hazard paused the clip; flushing stops the hazard and drops
        // the clip's resume and the queued speech.
        let before = ["clip10@0", "pause", "say:Hazard"]
        #expect(out.log == before)
        q.flush()
        #expect(q.isIdle)
        #expect(out.log == before + ["stopSpeaking", "idle"])
        out.finishCurrent() // nothing left to start
        #expect(out.log == before + ["stopSpeaking", "idle"])
        // The queue works normally afterwards; no hazard jumps the next clip.
        q.enqueueClip([Float](repeating: 0, count: 5))
        q.enqueueSpeech("Left", urgent: false)
        #expect(out.log.last == "clip5@0")
        out.finishCurrent()
        #expect(out.log.last == "say:Left")
    }

    @Test func flushStopsSpeechAndIgnoresItsLateCompletion() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Hazard", urgent: true)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.flush()
        #expect(out.log == ["say:Hazard", "stopSpeaking", "idle"])
        #expect(q.isIdle)
    }

    @Test func flushWhenIdleDoesNothing() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.flush()
        #expect(out.log.isEmpty)
    }

    @Test func urgentWhenIdlePlaysImmediately() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["say:Hazard"])
    }
}
