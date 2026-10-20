import EntercomLoop
import EntercomVoice
import Foundation
import Testing
@testable import EntercomListen

@MainActor
private final class FakeClock {
    var wall: Double = 0
    var audio: Double = 0
}

private func seg(_ words: [(String, Double, Double)], final: Bool = false) -> TranscriptSegment {
    TranscriptSegment(text: words.map(\.0).joined(separator: " "), start: words.first?.1 ?? 0,
                      end: words.last?.2 ?? 0, isFinal: final,
                      words: words.map { .init($0.0, start: $0.1, end: $0.2) })
}

@MainActor
struct WakeWordDetectorTests {
    @Test func detectsVariantsAndWordsAfter() {
        let clock = FakeClock()
        let d = WakeWordDetector(now: { clock.wall })
        clock.wall = 100
        let hit = d.ingest(seg([("Intercom,", 1.0, 1.6), ("hazard", 1.7, 2.2)]))
        #expect(hit == WakeHit(variant: "intercom", wordEnd: 1.6, segmentStart: 1.0, wordsThroughWake: 1, after: "hazard"))
    }

    @Test func multiWordVariantEndsAtItsLastWord() {
        let clock = FakeClock()
        let d = WakeWordDetector(now: { clock.wall })
        clock.wall = 100
        let hit = d.ingest(seg([("so", 0.2, 0.4), ("enter", 1.0, 1.3), ("calm", 1.3, 1.7)]))
        #expect(hit?.variant == "enter calm")
        #expect(hit?.wordEnd == 1.7)
        #expect(hit?.wordsThroughWake == 3)
    }

    @Test func untimedResultFallsBackToSegmentEnd() {
        let d = WakeWordDetector(now: { 100 })
        let hit = d.ingest(TranscriptSegment(text: "entercom", start: 4, end: 4.8, isFinal: false))
        #expect(hit?.wordEnd == 4.8)
    }

    @Test(arguments: ["internet is down", "enter the room", "come on", "", "commercial"])
    func ignoresOrdinarySpeech(text: String) {
        let d = WakeWordDetector(now: { 100 })
        #expect(d.ingest(.timed(text, start: 0, end: 1, isFinal: true)) == nil)
    }

    @Test func refinementsOfTheSameUtteranceFireOnce() {
        let clock = FakeClock()
        let d = WakeWordDetector(now: { clock.wall })
        clock.wall = 100
        #expect(d.ingest(seg([("intercom", 1.0, 1.6)])) != nil)
        clock.wall = 103 // past the debounce, but the same audio
        #expect(d.ingest(seg([("enter", 1.0, 1.3), ("com", 1.3, 1.7)], final: true)) == nil)
    }

    @Test func debounceTwoSeconds() {
        let clock = FakeClock()
        let d = WakeWordDetector(now: { clock.wall })
        clock.wall = 100
        #expect(d.ingest(seg([("entercom", 1, 1.5)])) != nil)
        clock.wall = 101.5
        #expect(d.ingest(seg([("entercom", 5, 5.5)])) == nil)
        clock.wall = 102.1
        #expect(d.ingest(seg([("entercom", 7, 7.5)])) != nil)
    }

    @Test func suppressIgnoresEarlierAudio() {
        let clock = FakeClock()
        let d = WakeWordDetector(now: { clock.wall })
        clock.wall = 100
        d.suppress(through: 6)
        #expect(d.ingest(seg([("entercom", 5, 5.5)], final: true)) == nil)
        #expect(d.ingest(seg([("entercom", 6.5, 7)])) != nil)
        d.resetAudioClock()
        clock.wall = 110
        #expect(d.ingest(seg([("entercom", 0.5, 1)])) != nil)
    }

    @Test func editableVariants() {
        let clock = FakeClock()
        let d = WakeWordDetector(variants: ["Hey Loop"], now: { clock.wall })
        clock.wall = 100
        #expect(d.ingest(.timed("intercom", start: 0, end: 1, isFinal: true)) == nil)
        #expect(d.ingest(.timed("hey loop", start: 0, end: 1, isFinal: true))?.variant == "hey loop")
        d.variants = ["intercom"]
        clock.wall = 105
        #expect(d.ingest(.timed("intercom", start: 5, end: 6, isFinal: true))?.variant == "intercom")
    }
}

@MainActor
struct CommandListenerTests {
    private let matcher = KeyMatcher(labels: LoopTemplate.ride.keys.map(\.label))

    private func make(_ clock: FakeClock, boundary: Double = 2, cuts: Box<[(Double, Double)]>,
                      results: Box<[CommandResult]>, samples: [Float] = [0.1, 0.2]) -> CommandListener {
        CommandListener(
            matcher: matcher, boundary: .init(audioStart: boundary), trigger: .button,
            now: { clock.wall }, audioNow: { clock.audio },
            cutClip: { from, to in cuts.value.append((from, to)); return samples },
            onFinish: { results.value.append($0) }
        )
    }

    @Test func clipCutFromBoundaryToLastWordPlusTail() {
        let clock = FakeClock()
        clock.wall = 50
        clock.audio = 2
        let cuts = Box<[(Double, Double)]>([]), results = Box<[CommandResult]>([])
        let l = make(clock, cuts: cuts, results: results)
        clock.wall = 51
        clock.audio = 4
        l.ingest(.timed("the bridge is out", start: 2.2, end: 3.8, isFinal: true))
        clock.wall = 52.3
        clock.audio = 5.3
        l.tick()
        #expect(results.value == [.clip([0.1, 0.2])])
        #expect(cuts.value.count == 1)
        #expect(abs(cuts.value[0].0 - 2) < 1e-9 && abs(cuts.value[0].1 - 4.2) < 1e-9)
        l.tick()
        l.cancel()
        #expect(results.value.count == 1) // finishes exactly once
    }

    @Test func presetAndSilenceAndCancel() {
        let clock = FakeClock()
        let cuts = Box<[(Double, Double)]>([]), results = Box<[CommandResult]>([])
        let a = make(clock, cuts: cuts, results: results)
        a.ingest(.timed("puncture", start: 2.1, end: 2.6, isFinal: true))
        let b = make(clock, cuts: cuts, results: results)
        clock.wall = 4.7
        b.tick()
        let c = make(clock, cuts: cuts, results: results)
        c.cancel()
        #expect(results.value == [.preset("PUNCTURE"), .silence, .cancelled])
        #expect(cuts.value.isEmpty)
        #expect(!a.isOpen && !b.isOpen && !c.isOpen)
    }

    @Test func emptyClipBecomesSilence() {
        let clock = FakeClock()
        let cuts = Box<[(Double, Double)]>([]), results = Box<[CommandResult]>([])
        let l = make(clock, cuts: cuts, results: results, samples: [])
        l.ingest(.timed("blah blah blah", start: 2.1, end: 2.6, isFinal: false))
        clock.wall = 2
        l.tick()
        #expect(results.value == [.silence])
    }

    @Test func timerClosesTheWindowInRealTime() async throws {
        var timing = CommandWindow.Timing()
        timing.noSpeechTimeout = 0.05
        timing.recognizerGrace = 0
        let results = Box<[CommandResult]>([])
        let l = CommandListener(
            matcher: matcher, boundary: .init(audioStart: 0), trigger: .wake, timing: timing,
            now: { ProcessInfo.processInfo.systemUptime }, audioNow: { 0 },
            cutClip: { _, _ in [] }, onFinish: { results.value.append($0) }
        )
        l.startTimer()
        for _ in 0..<100 where l.isOpen { try await Task.sleep(for: .milliseconds(20)) }
        #expect(results.value == [.silence])
    }

    @Test func clipRange() {
        let r1 = CommandListener.clipRange(boundary: 2, lastWordEnd: 3.8, audioNow: 5.3)
        #expect(r1.from == 2 && abs(r1.to - 4.2) < 1e-9)
        // No word timing: up to now.
        let r2 = CommandListener.clipRange(boundary: 2, lastWordEnd: nil, audioNow: 5)
        #expect(r2.from == 2 && r2.to == 5)
        // Capped at 10 s.
        let r3 = CommandListener.clipRange(boundary: 1, lastWordEnd: 20, audioNow: 21)
        #expect(r3.from == 1 && r3.to == 11)
        // Tail never runs past what's recorded; never negative.
        let r4 = CommandListener.clipRange(boundary: -0.1, lastWordEnd: 1, audioNow: 1.1)
        #expect(r4.from == 0 && r4.to == 1.1)
    }
}

@MainActor
final class Box<T> {
    var value: T
    init(_ value: T) { self.value = value }
}

struct SampleRingTests {
    @Test func holdsTheTailAndSlicesByAbsoluteFrame() {
        var ring = SampleRing(capacity: 4)
        ring.append([1, 2, 3])
        #expect(ring.slice(from: 0, to: 3) == [1, 2, 3])
        ring.append([4, 5, 6])
        #expect(ring.written == 6)
        #expect(ring.oldest == 2)
        #expect(ring.slice(from: 0, to: 10) == [3, 4, 5, 6])
        #expect(ring.slice(from: 3, to: 5) == [4, 5])
        #expect(ring.slice(from: 5, to: 5) == [])
        ring.append((7...16).map(Float.init))
        #expect(ring.written == 16)
        #expect(ring.slice(from: 0, to: 16) == [13, 14, 15, 16])
    }
}

struct PressGateTests {
    @Test func debounces() {
        var g = PressGate(debounce: 0.35)
        let accepted = [1.0, 1.2, 1.4, 1.5].map { g.accept(at: $0) }
        #expect(accepted == [true, false, true, false])
    }
}
