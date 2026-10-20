@testable import EntercomListen
import EntercomLoop
import EntercomVoice
import Testing

private let ride = KeyMatcher(labels: LoopTemplate.ride.keys.map(\.label))
private let trek = KeyMatcher(labels: LoopTemplate.trek.keys.map(\.label))

/// Window opened by a button press at wall time 10, audio time 3.
private func buttonWindow(_ matcher: KeyMatcher = ride) -> CommandWindow {
    CommandWindow(matcher: matcher, boundary: .init(audioStart: 3), openedAt: 10)
}

private func untimed(_ text: String, start: Double, end: Double, final: Bool = false) -> TranscriptSegment {
    TranscriptSegment(text: text, start: start, end: end, isFinal: final)
}

struct CommandWindowTests {
    @Test func finalExactPresetClosesAtOnce() {
        var w = buttonWindow()
        #expect(w.ingest(.timed("hazard", start: 3.2, end: 3.7, isFinal: false), now: 10.8) == nil)
        #expect(w.ingest(.timed("Hazard.", start: 3.2, end: 3.7, isFinal: true), now: 11.0) == .preset("HAZARD"))
        #expect(!w.isOpen)
        #expect(w.tick(now: 20) == nil) // closed stays closed
    }

    @Test func volatilePresetWaitsForEndOfSpeech() {
        var w = buttonWindow()
        #expect(w.ingest(.timed("uh hajjad", start: 3.2, end: 3.9, isFinal: false), now: 10.9) == nil)
        #expect(w.tick(now: 12.0) == nil)          // 1.1 s quiet
        #expect(w.tick(now: 12.1) == .preset("HAZARD")) // 1.2 s quiet
    }

    @Test func newWordsPushTheEndOfSpeech() {
        var w = buttonWindow()
        w.ingest(.timed("the bridge", start: 3.2, end: 3.9, isFinal: false), now: 11.0)
        #expect(w.tick(now: 12.1) == nil)
        w.ingest(.timed("the bridge is out", start: 3.2, end: 4.9, isFinal: false), now: 12.1)
        #expect(w.tick(now: 13.2) == nil)
        #expect(w.nextDeadline == 12.1 + 1.2)
        #expect(w.tick(now: 13.3) == .speech)
        #expect(w.heard == "the bridge is out")
        #expect(w.lastWordEnd == 4.9)
    }

    @Test func repeatedIdenticalResultDoesNotExtend() {
        var w = buttonWindow(trek)
        w.ingest(.timed("water", start: 3.2, end: 3.6, isFinal: false), now: 11.0)
        w.ingest(.timed("water", start: 3.2, end: 3.6, isFinal: false), now: 12.0) // same words, re-reported
        #expect(w.tick(now: 12.2) == .preset("WATER"))
    }

    @Test func silenceAfterCapPlusGrace() {
        var w = buttonWindow()
        #expect(w.nextDeadline == 14.7)
        #expect(w.tick(now: 14.0) == nil)
        #expect(w.tick(now: 14.69) == nil)
        #expect(w.tick(now: 14.7) == .silence)
    }

    @Test func hardCapWhileStillTalking() {
        var w = buttonWindow()
        var t = 10.5
        var words: [String] = []
        while t < 19.9 {
            words.append("blah\(words.count)")
            #expect(w.ingest(.timed(words.joined(separator: " "), start: 3.1, end: 3.1 + Double(words.count) * 0.3,
                                    isFinal: false), now: t) == nil)
            #expect(w.tick(now: t) == nil)
            t += 0.5
        }
        #expect(w.tick(now: 20.0) == .speech) // 10 s after opening
    }

    @Test func freeSpeechContainingALabelIsSpeech() {
        var w = buttonWindow()
        w.ingest(.timed("turn left at the lights", start: 3.2, end: 4.8, isFinal: true), now: 11.5)
        #expect(w.tick(now: 12.7) == .speech)
    }

    @Test func multiWordPreset() {
        var w = buttonWindow(trek)
        #expect(w.ingest(.timed("Which way?", start: 3.3, end: 3.9, isFinal: true), now: 11) == .preset("WHICH WAY?"))
    }

    @Test func wordsBeforeTheBoundaryAreIgnored() {
        // Button pressed at audio 3.0 mid-conversation.
        var w = buttonWindow()
        let seg = TranscriptSegment(text: "left it at home hazard", start: 1.0, end: 3.6, isFinal: false, words: [
            .init("left", start: 1.0, end: 1.3), .init("it", start: 1.4, end: 1.5), .init("at", start: 1.6, end: 1.7),
            .init("home", start: 1.8, end: 2.2), .init("hazard", start: 3.1, end: 3.6),
        ])
        w.ingest(seg, now: 11)
        #expect(w.heard == "hazard")
        #expect(w.tick(now: 12.2) == .preset("HAZARD"))
    }

    @Test func untimedSegmentStartingBeforeBoundaryIsIgnored() {
        var w = buttonWindow()
        w.ingest(untimed("left it at home", start: 1.0, end: 2.5), now: 11)
        #expect(w.heard == "")
        #expect(w.tick(now: 14.7) == .silence)
    }

    @Test func untimedSegmentAfterBoundaryCountsWhole() {
        var w = buttonWindow()
        w.ingest(untimed("regroup", start: 3.4, end: 3.9, final: true), now: 11)
        #expect(!w.isOpen)
        #expect(w.outcome == .preset("REGROUP"))
    }

    // MARK: Wake-opened windows

    private func wakeWindow() -> CommandWindow {
        let hit = WakeHit(variant: "intercom", wordEnd: 1.6, segmentStart: 1.0, wordsThroughWake: 1, after: "")
        return CommandWindow(matcher: ride, boundary: .init(wake: hit), openedAt: 10)
    }

    @Test func sameBreathTimedWords() {
        var w = wakeWindow()
        let seg = TranscriptSegment(text: "intercom hazard", start: 1.0, end: 2.3, isFinal: true, words: [
            .init("intercom", start: 1.0, end: 1.6), .init("hazard", start: 1.7, end: 2.3),
        ])
        #expect(w.ingest(seg, now: 10.2) == .preset("HAZARD"))
    }

    @Test func refinementRewordsTheWakeWordButTimingSurvives() {
        // The recognizer re-spells "intercom" as "inter calm" in a refined
        // result: choosing words by audio time still finds the command.
        var w = wakeWindow()
        let seg = TranscriptSegment(text: "inter calm hazard", start: 1.0, end: 2.3, isFinal: true, words: [
            .init("inter", start: 1.0, end: 1.3), .init("calm", start: 1.3, end: 1.6), .init("hazard", start: 1.7, end: 2.3),
        ])
        #expect(w.ingest(seg, now: 10.2) == .preset("HAZARD"))
    }

    @Test func untimedRefinementOfWakeSegmentUsesPosition() {
        var w = wakeWindow()
        w.ingest(untimed("intercom", start: 1.0, end: 1.6), now: 10.0)
        #expect(w.heard == "")
        w.ingest(untimed("intercom right", start: 1.0, end: 2.2), now: 10.4)
        #expect(w.heard == "right")
        #expect(w.tick(now: 11.6) == .preset("RIGHT"))
    }

    @Test func finalSupersedesGuessesInsideIt() {
        var w = buttonWindow()
        w.ingest(untimed("the", start: 3.2, end: 3.5), now: 10.5)
        w.ingest(untimed("bridge out", start: 3.6, end: 4.2), now: 10.8)
        #expect(w.heard == "the bridge out")
        w.ingest(.timed("the bridge is out", start: 3.2, end: 4.4, isFinal: true), now: 11.0)
        #expect(w.heard == "the bridge is out")
        w.ingest(untimed("over there", start: 4.6, end: 5.2), now: 11.4)
        #expect(w.heard == "the bridge is out over there")
    }

    @Test func emptiedRefinementForgetsWords() {
        var w = buttonWindow()
        w.ingest(untimed("um", start: 3.2, end: 3.4), now: 10.5)
        w.ingest(untimed("", start: 3.2, end: 3.4), now: 10.7)
        #expect(w.heard == "")
        #expect(w.tick(now: 12) == nil)
        #expect(w.tick(now: 14.7) == .silence)
    }

    @Test func customTiming() {
        var timing = CommandWindow.Timing()
        timing.endOfSpeech = 0.5
        timing.noSpeechTimeout = 2
        timing.recognizerGrace = 0
        var w = CommandWindow(matcher: ride, boundary: .init(audioStart: 0), openedAt: 0, timing: timing)
        #expect(w.tick(now: 1.9) == nil)
        #expect(w.tick(now: 2.0) == .silence)
        var w2 = CommandWindow(matcher: ride, boundary: .init(audioStart: 0), openedAt: 0, timing: timing)
        w2.ingest(.timed("left", start: 0.3, end: 0.6, isFinal: false), now: 1)
        #expect(w2.tick(now: 1.5) == .preset("LEFT"))
    }
}
