import Testing
@testable import EntercomVoice

/// M4 locked spec §4.2: a clip cut from live input by audio time — 300 ms
/// pre-roll before the tap, 10 s cap, the listen-open beep left out.
@Suite struct InputRingTests {
    static let rate = 16_000

    @Test func theDefaultsAreThreeHundredMillisecondsAndTenSeconds() {
        let ring = InputRing()
        #expect(ring.preRollFrames == 4_800)
        #expect(ring.capFrames == 160_000)
        // The ring holds a whole capped clip plus slack.
        #expect(InputRing.defaultSeconds >= InputRing.capSeconds + InputRing.preRollSeconds + 1)
    }

    @Test func aMarkStartsThePreRollBeforeTheTap() {
        #expect(InputRing.mark(written: 50_000, oldest: 0, preRoll: 4_800) == .init(start: 45_200, tappedAt: 50_000))
        // Not before the ring's first frame (a tap right after start)…
        #expect(InputRing.mark(written: 1_000, oldest: 0, preRoll: 4_800) == .init(start: 0, tappedAt: 1_000))
        // …nor before the oldest frame still held.
        #expect(InputRing.mark(written: 300_000, oldest: 297_000, preRoll: 4_800) == .init(start: 297_000, tappedAt: 300_000))
    }

    @Test func aClipRunsFromTheMarkToNowCappedAtTenSeconds() {
        let mark = InputRing.Mark(start: 45_200, tappedAt: 50_000)
        #expect(InputRing.clipRanges(mark, written: 82_000, cap: 160_000, skipAfterTap: 0) == [45_200..<82_000])
        // The cap counts from the clip's start (pre-roll included).
        #expect(InputRing.clipRanges(mark, written: 400_000, cap: 160_000, skipAfterTap: 0) == [45_200..<205_200])
        // Ended at the tap's own instant: only the pre-roll.
        #expect(InputRing.clipRanges(mark, written: 50_000, cap: 160_000, skipAfterTap: 0) == [45_200..<50_000])
        // Nothing written since the start: empty.
        #expect(InputRing.clipRanges(.init(start: 9, tappedAt: 9), written: 9, cap: 160_000, skipAfterTap: 0).isEmpty)
    }

    @Test func theBeepAfterTheTapIsLeftOut() {
        let mark = InputRing.Mark(start: 45_200, tappedAt: 50_000)
        #expect(InputRing.clipRanges(mark, written: 82_000, cap: 160_000, skipAfterTap: 5_000)
            == [45_200..<50_000, 55_000..<82_000])
        // Ended inside the beep: the pre-roll only.
        #expect(InputRing.clipRanges(mark, written: 52_000, cap: 160_000, skipAfterTap: 5_000) == [45_200..<50_000])
        // A pre-roll clamped to the ring's start still skips from the tap.
        let early = InputRing.Mark(start: 0, tappedAt: 1_000)
        #expect(InputRing.clipRanges(early, written: 20_000, cap: 160_000, skipAfterTap: 2_000)
            == [0..<1_000, 3_000..<20_000])
        // Capped before the beep ends.
        #expect(InputRing.clipRanges(mark, written: 99_000, cap: 6_000, skipAfterTap: 5_000) == [45_200..<50_000])
    }

    @Test func cuttingReturnsTheRingsSamples() {
        // 1 s ring, 0.1 s pre-roll, 0.5 s cap, at 16 kHz.
        let ring = InputRing(seconds: 1, preRollSeconds: 0.1, capSeconds: 0.5)
        ring.append((0..<3_200).map(Float.init)) // 0.2 s
        let mark = ring.mark()
        #expect(mark == .init(start: 1_600, tappedAt: 3_200))
        ring.append((3_200..<6_400).map(Float.init))
        let clip = ring.cut(mark)
        #expect(clip.count == 4_800)
        #expect(clip.first == 1_600 && clip.last == 6_399)
        // Past the cap: 0.5 s from the start, the rest dropped.
        ring.append((6_400..<16_000).map(Float.init))
        let capped = ring.cut(mark)
        #expect(capped.count == 8_000)
        #expect(capped.first == 1_600 && capped.last == 9_599)
        // With the beep skipped.
        let skipped = ring.cut(mark, skipAfterTap: 1_000)
        #expect(skipped.count == 7_000)
        #expect(skipped[1_599] == 3_199 && skipped[1_600] == 4_200)
    }

    @Test func aClipOlderThanTheRingKeepsOnlyWhatIsLeft() {
        let ring = InputRing(seconds: 1, preRollSeconds: 0.1, capSeconds: 10)
        ring.append([Float](repeating: 0, count: 3_200))
        let mark = ring.mark()
        ring.append((0..<32_000).map(Float.init)) // 2 s: the start is overwritten
        let clip = ring.cut(mark)
        #expect(clip.count == 16_000)
        #expect(clip.last == 31_999)
        #expect(ring.audioNow == Double(35_200) / 16_000)
    }

    @Test func aMarkNeverReachesBeforeTheRunStart() {
        let ring = InputRing(seconds: 2, preRollSeconds: 0.3, capSeconds: 1)
        ring.append([Float](repeating: 9, count: 10_000))
        ring.noteRunStart() // the engine restarted after a call
        ring.append([Float](repeating: 1, count: 1_000))
        #expect(ring.mark() == .init(start: 10_000, tappedAt: 11_000))
        ring.append([Float](repeating: 1, count: 9_000))
        // Long into the run: the full pre-roll again.
        #expect(ring.mark() == .init(start: 15_200, tappedAt: 20_000))
    }

    @Test func piecesCarryTheirStartFrames() {
        let ring = InputRing(seconds: 2, preRollSeconds: 0.1, capSeconds: 1)
        ring.append((0..<3_200).map(Float.init))
        let mark = ring.mark()
        ring.append((3_200..<8_000).map(Float.init))
        let pieces = ring.cutPieces(mark, skipAfterTap: 1_000)
        #expect(pieces.map(\.start) == [1_600, 4_200])
        #expect(pieces[1].samples.first == 4_200)
    }
}
