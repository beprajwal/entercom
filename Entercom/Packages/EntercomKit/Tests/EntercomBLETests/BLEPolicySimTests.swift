import EntercomCore
import Foundation
import Testing
@testable import EntercomBLE

/// The BLE connection rules of `BLETransport`, played out over a whole group
/// without radios: each node runs a real `LinkSelector` and the shared
/// `BLELinkRules`; links form instantly; presence is modelled as perfect
/// knowledge of the current link graph (who each neighbour is linked to).
///
/// Per round (one `evaluationInterval`), each node in ID order: hears every
/// in-range peer (scan, or `readRSSI` for its central links), connects newly
/// heard peers while below the cap (as `didDiscover` does), then evaluates.
/// A connect attempt follows the CTRL handshake: toward a lower-ID peer it
/// backs off (`deferToPeer`) unless that peer has become lonely.
struct BLEPolicySim: Sendable {
    struct Pair: Hashable {
        let low: NodeID, high: NodeID
        init(_ a: NodeID, _ b: NodeID) { (low, high) = (min(a, b), max(a, b)) }
    }

    let ids: [NodeID]
    /// Static RSSI between each pair in range; absent pairs can't hear each other.
    let rssi: [Pair: Int]
    var selectors: [NodeID: LinkSelector<NodeID>]
    /// Live links, by pair: which end is central.
    var links: [Pair: NodeID] = [:]
    /// Peers each node has abandoned at CTRL (`BLETransport.ignored`).
    var ignored: [NodeID: Set<NodeID>] = [:]
    var now: TimeInterval = 0

    init(rssi: [(UInt64, UInt64, Int)], selector: LinkSelector<NodeID> = LinkSelector()) {
        var table: [Pair: Int] = [:]
        var nodes: Set<NodeID> = []
        for (a, b, value) in rssi {
            table[Pair(NodeID(a), NodeID(b))] = value
            nodes.formUnion([NodeID(a), NodeID(b)])
        }
        self.rssi = table
        ids = nodes.sorted()
        selectors = Dictionary(uniqueKeysWithValues: ids.map { ($0, selector) })
    }

    func inRange(of u: NodeID) -> [NodeID] {
        ids.filter { $0 != u && rssi[Pair(u, $0)] != nil }
            .sorted { rssi[Pair(u, $0)]! > rssi[Pair(u, $1)]! } // strongest first, as scans tend to report
    }

    func neighbours(of u: NodeID) -> Set<NodeID> {
        Set(links.keys.compactMap { $0.low == u ? $0.high : $0.high == u ? $0.low : nil })
    }

    func centrals(of u: NodeID) -> Set<NodeID> {
        Set(links.compactMap { pair, central in central == u ? (pair.low == u ? pair.high : pair.low) : nil })
    }

    func reachable(from u: NodeID) -> Set<NodeID> {
        var seen: Set<NodeID> = [u], queue = [u]
        while let next = queue.popLast() {
            for n in neighbours(of: next) where seen.insert(n).inserted { queue.append(n) }
        }
        return seen
    }

    /// What `Messenger.isSolePath` tells `u` about `x`: x isn't in u's
    /// roster (unreachable), or no direct neighbour of u other than x lists x.
    func isSolePath(_ u: NodeID, _ x: NodeID) -> Bool {
        guard reachable(from: u).contains(x) else { return true }
        return !neighbours(of: u).contains { $0 != x && neighbours(of: $0).contains(x) }
    }

    var isConnected: Bool { reachable(from: ids[0]).count == ids.count }

    /// `u` tries to become central to `p` (connect, read CTRL, write ours, subscribe).
    mutating func attempt(_ u: NodeID, _ p: NodeID) {
        guard links[Pair(u, p)] == nil else { return }
        if !BLELinkRules.centralIsExpected(us: u, peer: p) {
            // Lower peer: it should be central. Unless it's left us alone too long.
            guard selectors[u]!.isLonely(p, now: now) else {
                selectors[u]!.deferToPeer(p, now: now)
                ignored[u, default: []].insert(p)
                return
            }
        }
        // Peripheral side: does p take u as central?
        guard BLELinkRules.acceptsCentral(us: p, central: u, linkedToCentral: links[Pair(u, p)] != nil) else { return }
        links[Pair(u, p)] = u
        selectors[u]!.linkUp(p, now: now)
    }

    mutating func drop(_ u: NodeID, _ p: NodeID) {
        guard links[Pair(u, p)] == u else { return }
        links[Pair(u, p)] = nil
        selectors[u]!.linkDown(p)
    }

    mutating func round() {
        for u in ids {
            let heard = inRange(of: u)
            let mine = centrals(of: u)
            for p in heard {
                selectors[u]!.observe(p, rssi: rssi[Pair(u, p)]!, from: mine.contains(p) ? .read : .scan)
            }
            // didDiscover: connect at once while below the cap.
            for p in heard where links[Pair(u, p)] == nil && !(ignored[u]?.contains(p) ?? false)
                && selectors[u]!.admits(connectedCount: centrals(of: u).count) {
                attempt(u, p)
            }
            let connected = centrals(of: u)
            let candidates = Set(heard.filter { links[Pair(u, $0)] == nil })
            let pinned = connected.filter { isSolePath(u, $0) }
            let solePath = candidates.filter { isSolePath(u, $0) }
            switch selectors[u]!.evaluate(
                now: now, connected: connected, candidates: candidates, pinned: pinned, solePath: solePath
            ) {
            case .connect(let p)?: attempt(u, p)
            case .swap(let d, let p)?:
                // Re-checked right before cancelling, as BLETransport does.
                guard !isSolePath(u, d) else { break }
                drop(u, d)
                attempt(u, p)
            case .disconnect(let d)?:
                guard !isSolePath(u, d) else { break }
                drop(u, d)
            case nil: break
            }
        }
        now += 10
    }

    mutating func run(rounds: Int) {
        for _ in 0..<rounds { round() }
    }
}

@Suite struct BLEPolicySimTests {
    /// Nodes 1–6 hear each other strongly; node 9 hears only 1, 2 and 3,
    /// weakly. Every one of 1–3 has three stronger higher-ID peers to be
    /// central to, and 9 is higher than all of them: with central links only
    /// toward higher IDs, nobody ever picks 9.
    static let strandedHighRider: [(UInt64, UInt64, Int)] = {
        var pairs: [(UInt64, UInt64, Int)] = []
        for a in 1...5 as ClosedRange<UInt64> {
            for b in (a + 1)...6 { pairs.append((a, b, -50 - Int(b))) }
        }
        return pairs + [(1, 9, -85), (2, 9, -86), (3, 9, -87)]
    }()

    @Test func aHighIDRiderHeardOnlyByBusyLowerNodesIsNotStranded() {
        var sim = BLEPolicySim(rssi: Self.strandedHighRider)
        sim.run(rounds: 12)
        #expect(sim.isConnected, "links: \(sim.links)")
        for id in sim.ids { #expect(sim.centrals(of: id).count <= LinkSelector<NodeID>().ceiling) }
    }

    /// The lonely fallback alone rescues it: 9 becomes central to a lower node.
    @Test func theLonelyFallbackAloneReachesThatRider() {
        var sim = BLEPolicySim(rssi: Self.strandedHighRider, selector: LinkSelector(solePathExtra: 0))
        sim.run(rounds: 12)
        #expect(sim.isConnected, "links: \(sim.links)")
        #expect(!sim.centrals(of: NodeID(9)).isEmpty)
        for id in sim.ids { #expect(sim.centrals(of: id).count <= 3) }
    }

    /// Without either exception to the cap, 9 is cut off for good — the bug.
    @Test func withoutTheExceptionsThatRiderIsStranded() {
        var sim = BLEPolicySim(rssi: Self.strandedHighRider, selector: LinkSelector(lonelyAfter: .infinity, solePathExtra: 0))
        sim.run(rounds: 12)
        #expect(sim.neighbours(of: NodeID(9)).isEmpty)
    }

    /// Two groups of four, each fully linked and each node at its cap, with
    /// one weak bridge between node 1 (group {1, 5, 6, 7}) and node 2 (group
    /// {2, 3, 4, 8}). Neither the cap nor hysteresis would ever spend a slot
    /// on the bridge; it is the only path between the groups.
    static let bridgedGroups: [(UInt64, UInt64, Int)] = {
        var pairs: [(UInt64, UInt64, Int)] = []
        for group in [[1, 5, 6, 7], [2, 3, 4, 8]] as [[UInt64]] {
            for (i, a) in group.enumerated() {
                for b in group[(i + 1)...] { pairs.append((a, b, -50)) }
            }
        }
        return pairs + [(1, 2, -90)]
    }()

    @Test func theOnlyBridgeBetweenTwoGroupsIsLinkedBeyondTheCap() {
        var sim = BLEPolicySim(rssi: Self.bridgedGroups)
        sim.run(rounds: 12)
        #expect(sim.isConnected, "links: \(sim.links)")
        #expect(sim.links[BLEPolicySim.Pair(NodeID(1), NodeID(2))] != nil)
        for id in sim.ids { #expect(sim.centrals(of: id).count <= LinkSelector<NodeID>().ceiling) }
    }

    @Test func solePathAdmissionAloneBridgesThem() {
        var sim = BLEPolicySim(rssi: Self.bridgedGroups, selector: LinkSelector(lonelyAfter: .infinity))
        sim.run(rounds: 12)
        #expect(sim.isConnected, "links: \(sim.links)")
    }

    @Test func withoutTheExceptionsTheGroupsStayApart() {
        var sim = BLEPolicySim(rssi: Self.bridgedGroups, selector: LinkSelector(lonelyAfter: .infinity, solePathExtra: 0))
        sim.run(rounds: 12)
        #expect(!sim.isConnected)
    }

    /// Random groups (seeded): 6–14 riders, each pair in range with
    /// probability 0.5 at −45…−90 dBm. Whenever the radios could connect
    /// everyone, the links do, within the caps.
    @Test func randomGroupsEndUpConnectedWithinTheCaps() {
        var checked = 0
        for seed in 1...40 as ClosedRange<UInt64> {
            var rng = SplitMix64(seed: seed)
            let n = UInt64.random(in: 6...14, using: &rng)
            var pairs: [(UInt64, UInt64, Int)] = []
            for a in 1..<n {
                for b in (a + 1)...n where Bool.random(using: &rng) {
                    pairs.append((a, b, Int.random(in: -90 ... -45, using: &rng)))
                }
            }
            var sim = BLEPolicySim(rssi: pairs)
            guard sim.ids.count == Int(n) else { continue } // someone hears nobody
            // Could the radios connect everyone at all?
            var inRange = BLEPolicySim(rssi: pairs)
            for (a, b, _) in pairs { inRange.links[BLEPolicySim.Pair(NodeID(a), NodeID(b))] = NodeID(a) }
            guard inRange.isConnected else { continue }
            checked += 1
            sim.run(rounds: 20)
            #expect(sim.isConnected, "seed \(seed): \(sim.links)")
            for id in sim.ids { #expect(sim.centrals(of: id).count <= LinkSelector<NodeID>().ceiling, "seed \(seed)") }
        }
        print("BLE policy: \(checked) random connectable groups, all connected")
        #expect(checked >= 20)
    }

    /// Once both groups are joined, the extra links stay put: no churn.
    @Test func joinedGroupsSettle() {
        var sim = BLEPolicySim(rssi: Self.bridgedGroups)
        sim.run(rounds: 12)
        let settled = sim.links
        sim.run(rounds: 30)
        #expect(sim.links == settled)
    }
}

@Suite struct BLELinkRulesTests {
    @Test func theLowerNodeIsCentral() {
        #expect(BLELinkRules.centralIsExpected(us: NodeID(1), peer: NodeID(2)))
        #expect(!BLELinkRules.centralIsExpected(us: NodeID(2), peer: NodeID(1)))
    }

    /// A higher-ID central is a lonely fallback: taken unless we already
    /// hold a link to that node.
    @Test func aPeripheralTakesAHigherCentralOnlyWithoutAnotherLinkToIt() {
        #expect(BLELinkRules.acceptsCentral(us: NodeID(5), central: NodeID(1), linkedToCentral: true))
        #expect(BLELinkRules.acceptsCentral(us: NodeID(1), central: NodeID(5), linkedToCentral: false))
        #expect(!BLELinkRules.acceptsCentral(us: NodeID(1), central: NodeID(5), linkedToCentral: true))
    }

    /// Two links between the same pair (a fallback crossing the normal one):
    /// the one with the lower ID as central stays.
    @Test func ofTwoLinksToOneNodeTheLowerCentralOneStays() {
        #expect(BLELinkRules.keepsOurCentralLink(us: NodeID(1), peer: NodeID(5)))
        #expect(!BLELinkRules.keepsOurCentralLink(us: NodeID(5), peer: NodeID(1)))
    }
}
