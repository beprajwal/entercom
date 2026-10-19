import Testing
@testable import EntercomBLE

/// Spec §5.2: which BLE peers to hold central links to.
@Suite struct LinkSelectorTests {
    typealias Selector = LinkSelector<String>

    @Test func defaultsAreThreeLinksSixDecibelsTenSeconds() {
        let s = Selector()
        #expect(s.maxLinks == 3)
        #expect(s.hysteresisDB == 6)
        #expect(s.evaluationInterval == 10)
    }

    @Test func admitsNewLinksOnlyBelowTheCap() {
        let s = Selector()
        #expect(s.admits(connectedCount: 0))
        #expect(s.admits(connectedCount: 2))
        #expect(!s.admits(connectedCount: 3))
        #expect(!s.admits(connectedCount: 4))
    }

    @Test func belowTheCapConnectsTheStrongestCandidate() {
        var s = Selector()
        let d = s.evaluate(now: 0, connected: ["a": -60], candidates: ["b": -80, "c": -70])
        #expect(d == .connect("c"))
    }

    @Test func nothingToDoWithoutCandidates() {
        var s = Selector()
        #expect(s.evaluate(now: 0, connected: ["a": -90, "b": -90, "c": -90], candidates: [:]) == nil)
    }

    @Test func atTheCapSwapsOnlyWhenACandidateBeatsTheWeakestBySixDecibels() {
        let connected = ["a": -60, "b": -70, "c": -80]
        var s = Selector()
        #expect(s.evaluate(now: 0, connected: connected, candidates: ["d": -75]) == nil) // 5 dB better
        var t = Selector()
        #expect(t.evaluate(now: 0, connected: connected, candidates: ["d": -74, "e": -90]) == .swap(drop: "c", connect: "d"))
    }

    @Test func swapPicksTheStrongestCandidate() {
        var s = Selector()
        let d = s.evaluate(now: 0, connected: ["a": -60, "b": -70, "c": -80], candidates: ["d": -72, "e": -50])
        #expect(d == .swap(drop: "c", connect: "e"))
    }

    @Test func pinnedLinksAreNeverDropped() {
        var s = Selector()
        let connected = ["a": -60, "b": -70, "c": -90]
        // c is someone's only path: compare against the weakest unpinned link instead.
        #expect(s.evaluate(now: 0, connected: connected, candidates: ["d": -64], pinned: ["c"]) == .swap(drop: "b", connect: "d"))
        var t = Selector()
        #expect(t.evaluate(now: 0, connected: connected, candidates: ["d": -40], pinned: ["a", "b", "c"]) == nil)
    }

    @Test func evaluatesAtMostOncePerInterval() {
        var s = Selector()
        let connected = ["a": -60, "b": -70, "c": -80]
        #expect(s.evaluate(now: 100, connected: connected, candidates: [:]) == nil)
        #expect(s.evaluate(now: 105, connected: connected, candidates: ["d": -40]) == nil) // too soon
        #expect(s.evaluate(now: 110, connected: connected, candidates: ["d": -40]) == .swap(drop: "c", connect: "d"))
    }

    @Test func numbersAreInjectable() {
        var s = Selector(maxLinks: 2, hysteresisDB: 10, evaluationInterval: 1)
        #expect(!s.admits(connectedCount: 2))
        #expect(s.evaluate(now: 0, connected: ["a": -60, "b": -70], candidates: ["c": -61]) == nil)
        #expect(s.evaluate(now: 1, connected: ["a": -60, "b": -70], candidates: ["c": -60]) == .swap(drop: "b", connect: "c"))
    }

    /// Four peers at similar strength, RSSI jittering by a few dB each
    /// evaluation: once the cap is full, nothing swaps back and forth.
    @Test func similarSignalsDoNotFlap() {
        var s = Selector()
        let base = ["a": -70, "b": -72, "c": -74, "d": -73]
        var connected: Set<String> = ["a", "b", "c"]
        var decisions: [Selector.Decision] = []
        let jitter = [0, 2, -2, 1, -1, 2, 0, -2, 1, 2, -1, 0, 2, -2, 1, -1, 0, 2, -2, 1]
        for (step, j) in jitter.enumerated() {
            var rssi: [String: Int] = [:]
            for (i, (peer, value)) in base.sorted(by: { $0.key < $1.key }).enumerated() {
                rssi[peer] = value + (i.isMultiple(of: 2) ? j : -j)
            }
            let d = s.evaluate(
                now: Double(step) * 10,
                connected: rssi.filter { connected.contains($0.key) },
                candidates: rssi.filter { !connected.contains($0.key) }
            )
            if let d {
                decisions.append(d)
                if case .swap(let drop, let add) = d { connected.remove(drop); connected.insert(add) }
            }
        }
        #expect(decisions.isEmpty)
    }

    /// After a swap, the dropped peer is a candidate ≥ 6 dB weaker than the
    /// link that replaced it, so the same readings never swap it back.
    @Test func aSwapIsNotUndoneByTheSameReadings() {
        var s = Selector()
        let rssi = ["a": -60, "b": -65, "c": -85, "d": -70]
        let first = s.evaluate(now: 0, connected: rssi.filter { $0.key != "d" }, candidates: ["d": -70])
        #expect(first == .swap(drop: "c", connect: "d"))
        let second = s.evaluate(now: 10, connected: rssi.filter { $0.key != "c" }, candidates: ["c": -85])
        #expect(second == nil)
    }
}
