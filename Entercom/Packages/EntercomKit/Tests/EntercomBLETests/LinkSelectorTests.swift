import Foundation
import Testing
@testable import EntercomBLE

/// Spec §3: which BLE peers to hold central links to.
@Suite struct LinkSelectorTests {
    typealias Selector = LinkSelector<String>

    /// No smoothing, no minimum link age, a single win swaps: the bare
    /// cap-and-hysteresis rule, for tests about that rule alone.
    static func bare(maxLinks: Int = 3, hysteresisDB: Int = 6, evaluationInterval: TimeInterval = 10) -> Selector {
        Selector(
            maxLinks: maxLinks, hysteresisDB: hysteresisDB, evaluationInterval: evaluationInterval,
            smoothing: 1, minLinkAge: 0, winsToSwap: 1
        )
    }

    /// Feeds one reading per peer (connected: `readRSSI`; candidates: scan),
    /// then evaluates.
    static func step(
        _ s: inout Selector, now: TimeInterval, connected: [String: Int], candidates: [String: Int],
        pinned: Set<String> = [], solePath: Set<String> = []
    ) -> Selector.Decision? {
        for (id, rssi) in connected.sorted(by: { $0.key < $1.key }) { s.observe(id, rssi: rssi, from: .read) }
        for (id, rssi) in candidates.sorted(by: { $0.key < $1.key }) { s.observe(id, rssi: rssi, from: .scan) }
        return s.evaluate(
            now: now, connected: Set(connected.keys), candidates: Set(candidates.keys), pinned: pinned, solePath: solePath
        )
    }

    @Test func defaults() {
        let s = Selector()
        #expect(s.maxLinks == 3)
        #expect(s.hysteresisDB == 6)
        #expect(s.evaluationInterval == 10)
        #expect(s.smoothing == 0.3)
        #expect(s.minLinkAge == 45)
        #expect(s.winsToSwap == 2)
        #expect(s.lonelyAfter == 25)
        #expect(s.ceiling == 5)
    }

    @Test func admitsNewLinksOnlyBelowTheCap() {
        let s = Selector()
        #expect(s.admits(connectedCount: 0))
        #expect(s.admits(connectedCount: 2))
        #expect(!s.admits(connectedCount: 3))
        #expect(!s.admits(connectedCount: 4))
    }

    @Test func belowTheCapConnectsTheStrongestCandidate() {
        var s = Self.bare()
        #expect(Self.step(&s, now: 0, connected: ["a": -60], candidates: ["b": -80, "c": -70]) == .connect("c"))
    }

    @Test func nothingToDoWithoutCandidates() {
        var s = Self.bare()
        #expect(Self.step(&s, now: 0, connected: ["a": -90, "b": -90, "c": -90], candidates: [:]) == nil)
    }

    @Test func atTheCapSwapsOnlyWhenACandidateBeatsTheWeakestBySixDecibels() {
        let connected = ["a": -60, "b": -70, "c": -80]
        var s = Self.bare()
        #expect(Self.step(&s, now: 0, connected: connected, candidates: ["d": -75]) == nil) // 5 dB better
        var t = Self.bare()
        #expect(Self.step(&t, now: 0, connected: connected, candidates: ["d": -74, "e": -90]) == .swap(drop: "c", connect: "d"))
    }

    @Test func swapPicksTheStrongestCandidate() {
        var s = Self.bare()
        let d = Self.step(&s, now: 0, connected: ["a": -60, "b": -70, "c": -80], candidates: ["d": -72, "e": -50])
        #expect(d == .swap(drop: "c", connect: "e"))
    }

    @Test func pinnedLinksAreNeverDropped() {
        var s = Self.bare()
        let connected = ["a": -60, "b": -70, "c": -90]
        // c is someone's only path: compare against the weakest unpinned link instead.
        #expect(Self.step(&s, now: 0, connected: connected, candidates: ["d": -64], pinned: ["c"]) == .swap(drop: "b", connect: "d"))
        var t = Self.bare()
        #expect(Self.step(&t, now: 0, connected: connected, candidates: ["d": -40], pinned: ["a", "b", "c"]) == nil)
    }

    @Test func evaluatesAtMostOncePerInterval() {
        var s = Self.bare()
        let connected = ["a": -60, "b": -70, "c": -80]
        #expect(Self.step(&s, now: 100, connected: connected, candidates: [:]) == nil)
        #expect(Self.step(&s, now: 105, connected: connected, candidates: ["d": -40]) == nil) // too soon
        #expect(Self.step(&s, now: 110, connected: connected, candidates: ["d": -40]) == .swap(drop: "c", connect: "d"))
    }

    @Test func numbersAreInjectable() {
        var s = Self.bare(maxLinks: 2, hysteresisDB: 10, evaluationInterval: 1)
        #expect(!s.admits(connectedCount: 2))
        #expect(Self.step(&s, now: 0, connected: ["a": -60, "b": -70], candidates: ["c": -61]) == nil)
        #expect(Self.step(&s, now: 1, connected: ["a": -60, "b": -70], candidates: ["c": -60]) == .swap(drop: "b", connect: "c"))
    }

    /// After a swap, the dropped peer is a candidate ≥ 6 dB weaker than the
    /// link that replaced it, so the same readings never swap it back.
    @Test func aSwapIsNotUndoneByTheSameReadings() {
        var s = Self.bare()
        let rssi = ["a": -60, "b": -65, "c": -85, "d": -70]
        let first = Self.step(&s, now: 0, connected: rssi.filter { $0.key != "d" }, candidates: ["d": -70])
        #expect(first == .swap(drop: "c", connect: "d"))
        let second = Self.step(&s, now: 10, connected: rssi.filter { $0.key != "c" }, candidates: ["c": -85])
        #expect(second == nil)
    }

    // MARK: - Smoothing, minimum link age, two wins (review finding 3)

    @Test func rssiIsAnExponentialAverage() {
        var s = Selector()
        #expect(s.rssi(of: "x") == nil)
        s.observe("x", rssi: -70, from: .scan) // the first sample seeds it
        #expect(s.rssi(of: "x") == -70)
        // A plain mean while 1/n is above the 0.3 weight…
        s.observe("x", rssi: -60, from: .scan)
        #expect(abs(s.rssi(of: "x")! - -65) < 1e-9)
        s.observe("x", rssi: -80, from: .scan)
        #expect(abs(s.rssi(of: "x")! - -70) < 1e-9)
        // …then 0.3 × −60 + 0.7 × −70.
        s.observe("x", rssi: -60, from: .scan)
        #expect(abs(s.rssi(of: "x")! - -67) < 1e-9)
    }

    /// Scan RSSI of a peer we're linked to comes from advertising packets,
    /// often on another antenna path and coalesced by iOS; `readRSSI` on the
    /// connection is the reading that matters, and the only one used.
    @Test func linkedPeersIgnoreScanReadings() {
        var s = Selector()
        s.observe("a", rssi: -60, from: .scan)
        s.linkUp("a", now: 0)
        s.observe("a", rssi: -95, from: .scan)
        #expect(s.rssi(of: "a") == -60)
        s.observe("a", rssi: -50, from: .read)
        #expect(abs(s.rssi(of: "a")! - -55) < 1e-9)
        s.linkDown("a")
        s.observe("a", rssi: -70, from: .scan)
        #expect(abs(s.rssi(of: "a")! - -60) < 1e-9)
    }

    @Test func aNewLinkIsNotDroppedBeforeItsMinimumAge() {
        var s = Selector(smoothing: 1, winsToSwap: 1)
        for id in ["a", "b", "c"] { s.linkUp(id, now: 0) }
        let connected = ["a": -60, "b": -62, "c": -80]
        #expect(Self.step(&s, now: 10, connected: connected, candidates: ["d": -50]) == nil)
        #expect(Self.step(&s, now: 40, connected: connected, candidates: ["d": -50]) == nil)
        #expect(Self.step(&s, now: 50, connected: connected, candidates: ["d": -50]) == .swap(drop: "c", connect: "d"))
    }

    @Test func aYoungLinkIsSkippedForAnOlderWeakOne() {
        var s = Selector(smoothing: 1, winsToSwap: 1)
        s.linkUp("a", now: 0)
        s.linkUp("b", now: 0)
        s.linkUp("c", now: 40) // weakest, but only 10 s old
        let d = Self.step(&s, now: 50, connected: ["a": -60, "b": -70, "c": -90], candidates: ["d": -55])
        #expect(d == .swap(drop: "b", connect: "d"))
    }

    @Test func aCandidateMustWinTwiceInARow() {
        var s = Selector(smoothing: 1, minLinkAge: 0)
        let connected = ["a": -60, "b": -62, "c": -80]
        #expect(Self.step(&s, now: 0, connected: connected, candidates: ["d": -60]) == nil)   // first win
        #expect(Self.step(&s, now: 10, connected: connected, candidates: ["d": -78]) == nil)  // lost: streak reset
        #expect(Self.step(&s, now: 20, connected: connected, candidates: ["d": -60]) == nil)  // first win again
        #expect(Self.step(&s, now: 30, connected: connected, candidates: ["d": -60]) == .swap(drop: "c", connect: "d"))
    }

    @Test func aDifferentWinnerRestartsTheStreak() {
        var s = Selector(smoothing: 1, minLinkAge: 0)
        let connected = ["a": -60, "b": -62, "c": -80]
        #expect(Self.step(&s, now: 0, connected: connected, candidates: ["d": -60, "e": -70]) == nil)
        #expect(Self.step(&s, now: 10, connected: connected, candidates: ["d": -70, "e": -60]) == nil)
        #expect(Self.step(&s, now: 20, connected: connected, candidates: ["d": -70, "e": -60]) == .swap(drop: "c", connect: "e"))
    }

    /// Runs `evaluations` rounds 10 s apart over peers whose true RSSI is
    /// `truth`, each reading off by up to ±`noise` dB (seeded), carrying out
    /// every decision. Returns the number of swaps and the decision log.
    static func simulate(
        _ s: inout Selector, truth: [String: Int], linked initial: Set<String>, from start: TimeInterval = 0,
        evaluations: Int, noise: Int, seed: UInt64
    ) -> (swaps: Int, linked: Set<String>, log: [(TimeInterval, Selector.Decision)]) {
        var rng = SplitMix64(seed: seed)
        var linked = initial
        var log: [(TimeInterval, Selector.Decision)] = []
        for i in 0..<evaluations {
            let now = start + Double(i) * 10
            var connected: [String: Int] = [:], candidates: [String: Int] = [:]
            for (id, value) in truth.sorted(by: { $0.key < $1.key }) {
                let reading = value + Int.random(in: -noise...noise, using: &rng)
                if linked.contains(id) { connected[id] = reading } else { candidates[id] = reading }
            }
            guard let d = step(&s, now: now, connected: connected, candidates: candidates) else { continue }
            log.append((now, d))
            switch d {
            case .connect(let id):
                linked.insert(id)
                s.linkUp(id, now: now)
            case .swap(let drop, let add):
                linked.remove(drop)
                s.linkDown(drop)
                linked.insert(add)
                s.linkUp(add, now: now)
            case .disconnect(let id):
                linked.remove(id)
                s.linkDown(id)
            }
        }
        let swaps = log.count { if case .swap = $0.1 { true } else { false } }
        return (swaps, linked, log)
    }

    /// Two groups of three at about the same strength, every reading off by
    /// up to ±5 dB: over 60 evaluations (10 minutes) at most one swap.
    @Test func noisySimilarGroupsDoNotFlap() {
        let truth = ["a": -70, "b": -71, "c": -70, "d": -71, "e": -70, "f": -70]
        var worst = 0
        for seed in 1...20 as ClosedRange<UInt64> {
            var s = Selector()
            for id in ["a", "b", "c"] { s.linkUp(id, now: -100) }
            let run = Self.simulate(&s, truth: truth, linked: ["a", "b", "c"], evaluations: 60, noise: 5, seed: seed)
            #expect(run.swaps <= 1, "seed \(seed): \(run.log)")
            worst = max(worst, run.swaps)
        }
        // The same readings through the bare rule (no smoothing, no age,
        // one win) flap: what the three defences are for.
        var bare = Self.bare()
        for id in ["a", "b", "c"] { bare.linkUp(id, now: -100) }
        let flapping = Self.simulate(&bare, truth: truth, linked: ["a", "b", "c"], evaluations: 60, noise: 5, seed: 1)
        print("noisy groups: worst \(worst) swaps over 60 evaluations; bare rule: \(flapping.swaps)")
        #expect(flapping.swaps > 1)
    }

    /// A peer 10 dB stronger than the weakest link, through the same noise,
    /// still takes its place within three evaluations once the link is old
    /// enough to drop (links up at 0 s; evaluations at 50, 60, 70 s).
    ///
    /// Not every time: with ±5 dB readings the smoothed gap has a spread of
    /// about 1.7 dB, so now and then a run of unlucky readings keeps it under
    /// the 6 dB hysteresis for an evaluation or two. Over 50 seeded runs, at
    /// least 95 % swap within three evaluations, and every one swaps soon after.
    @Test func aGenuinelyStrongerCandidateStillSwapsPromptly() {
        let truth = ["a": -60, "b": -62, "c": -70, "d": -60]
        var prompt = 0
        let seeds = 50
        for seed in 1...UInt64(seeds) {
            var s = Selector()
            for id in ["a", "b", "c"] { s.linkUp(id, now: 0) }
            let run = Self.simulate(&s, truth: truth, linked: ["a", "b", "c"], evaluations: 12, noise: 5, seed: seed)
            #expect(run.log.map(\.1) == [.swap(drop: "c", connect: "d")], "seed \(seed): \(run.log)")
            guard let at = run.log.first?.0 else { continue }
            #expect(at >= 45, "seed \(seed): dropped a link younger than the minimum age")
            if at <= 70 { prompt += 1 }
        }
        print("10 dB stronger candidate: swapped within 3 evaluations of the minimum age in \(prompt)/\(seeds) runs")
        #expect(prompt * 100 >= seeds * 95)
    }
}

extension LinkSelectorTests {
    // MARK: - Lonely fallback and sole-path admission (review finding 1)

    /// A lower-ID peer should be central to us, so we back off — but if it
    /// hasn't linked to us within `lonelyAfter`, it may never (its own cap
    /// is full), and it becomes a candidate again.
    @Test func aLonelyCandidateIsAdmittedAfterTheWait() {
        var s = Self.bare()
        s.deferToPeer("low", now: 0)
        #expect(!s.isLonely("low", now: 24))
        #expect(s.isLonely("low", now: 25))
        #expect(Self.step(&s, now: 10, connected: [:], candidates: ["low": -60], solePath: ["low"]) == nil)
        #expect(Self.step(&s, now: 20, connected: [:], candidates: ["low": -60], solePath: ["low"]) == nil)
        #expect(Self.step(&s, now: 30, connected: [:], candidates: ["low": -60], solePath: ["low"]) == .connect("low"))
    }

    /// …but only while it is a sole path: one we reach through a neighbour
    /// needs no extra link.
    @Test func aLonelyPeerReachableAnotherWayStaysDeferred() {
        var s = Self.bare()
        s.deferToPeer("low", now: 0)
        #expect(Self.step(&s, now: 30, connected: [:], candidates: ["low": -60]) == nil)
    }

    @Test func deferringAgainKeepsTheFirstTime() {
        var s = Self.bare()
        s.deferToPeer("low", now: 0)
        s.deferToPeer("low", now: 20)
        #expect(s.isLonely("low", now: 25))
    }

    @Test func aDeferredPeerStillWaitsWhileOthersConnect() {
        var s = Self.bare()
        s.deferToPeer("low", now: 0)
        #expect(Self.step(&s, now: 10, connected: [:], candidates: ["low": -40, "high": -80], solePath: ["low"]) == .connect("high"))
    }

    /// At the cap, a candidate that is our only way to its node (not in the
    /// roster, or listed by no neighbour) still gets a link, up to two over.
    @Test func aSolePathCandidateIsAdmittedBeyondTheCapUpToTheCeiling() {
        // Links all younger than the minimum age, so none is trimmed meanwhile.
        var s = Selector(smoothing: 1, winsToSwap: 1)
        for id in ["a", "b", "c"] { s.linkUp(id, now: 0) }
        let strong = ["a": -50, "b": -50, "c": -50]
        var connected = strong
        #expect(Self.step(&s, now: 0, connected: connected, candidates: ["x": -90, "y": -88, "z": -85]) == nil)
        let sole: Set<String> = ["x", "y", "z"]
        #expect(Self.step(&s, now: 10, connected: connected, candidates: ["x": -90, "y": -88, "z": -85], solePath: sole) == .connect("z"))
        connected["z"] = -85
        // Once linked, a sole path is pinned.
        #expect(Self.step(&s, now: 20, connected: connected, candidates: ["x": -90, "y": -88], pinned: ["z"], solePath: sole)
            == .connect("y"))
        connected["y"] = -88
        #expect(Self.step(&s, now: 30, connected: connected, candidates: ["x": -90], pinned: ["y", "z"], solePath: sole) == nil)
    }

    @Test func belowTheCapASolePathCandidateGoesFirst() {
        var s = Self.bare()
        #expect(Self.step(&s, now: 0, connected: [:], candidates: ["x": -90, "y": -50], solePath: ["x"]) == .connect("x"))
    }

    /// Over the cap (sole-path links admitted earlier), a link whose node has
    /// another path again is let go — the oldest-enough, weakest one.
    @Test func overTheCapTheWeakestDroppableLinkIsLetGo() {
        var s = Selector(smoothing: 1)
        for id in ["a", "b", "c"] { s.linkUp(id, now: 0) }
        s.linkUp("x", now: 30)
        let connected = ["a": -50, "b": -55, "c": -60, "x": -90]
        // x is still sole-path (pinned); c is the weakest of the rest.
        #expect(Self.step(&s, now: 50, connected: connected, candidates: [:], pinned: ["x"]) == .disconnect("c"))
        // Too young or pinned: nothing goes.
        var t = Selector(smoothing: 1)
        for id in ["a", "b", "c", "x"] { t.linkUp(id, now: 30) }
        #expect(Self.step(&t, now: 50, connected: connected, candidates: [:], pinned: ["x"]) == nil)
    }
}

/// Small seedable generator so noisy runs repeat exactly.
struct SplitMix64: RandomNumberGenerator {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}
