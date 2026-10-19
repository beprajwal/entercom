import EntercomCore
import Foundation
import Testing
@testable import EntercomBLE

/// What the BLE radios remember about peers, and for how long.
@Suite struct RadioMemoryTests {
    // MARK: Other loops' phones (BLETransport)

    @Test func aForeignPhoneIsIgnoredForThirtySeconds() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("a", now: 0)
        #expect(foreign.contains("a", now: 1))
        #expect(foreign.contains("a", now: ForeignPeers<String>.ttl - 1))
        #expect(!foreign.contains("a", now: ForeignPeers<String>.ttl + 1))
        #expect(!foreign.contains("b", now: 1))
        #expect(ForeignPeers<String>.ttl == 30)
    }

    @Test func aPhoneThatJoinedOurLoopIsForgottenAtOnce() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("peripheral-a", node: NodeID(7), now: 0)
        foreign.insert("b", node: NodeID(8), now: 0)
        // The same phone writes CTRL with our tag as a central (another
        // identifier for it): matched by its node.
        #expect(foreign.clear("central-a", node: NodeID(7)) == ["peripheral-a"])
        #expect(!foreign.contains("peripheral-a", now: 1))
        #expect(foreign.contains("b", now: 1))
        // By its identifier too, node or not.
        foreign.insert("c", now: 2)
        #expect(foreign.clear("c", node: nil) == ["c"])
        #expect(!foreign.contains("c", now: 3))
        #expect(foreign.clear("nobody", node: NodeID(9)).isEmpty)
        #expect(foreign.count == 1)
    }

    @Test func expiredEntriesTakeTheirNodesWithThem() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("a", node: NodeID(7), now: 0)
        foreign.insert("b", now: ForeignPeers<String>.ttl + 1)
        // "a" expired: a clear by its node finds nothing.
        #expect(foreign.clear("x", node: NodeID(7)).isEmpty)
    }

    @Test func aNewLoopTagForgetsEveryForeignPhone() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("a", now: 0)
        foreign.note(tag: 1)
        #expect(foreign.contains("a", now: 1))
        // UTC midnight (or a new loop): yesterday's strangers may match now.
        foreign.note(tag: 2)
        #expect(!foreign.contains("a", now: 1))
    }

    @Test func expiredEntriesAreDropped() {
        var foreign = ForeignPeers<Int>(tag: nil)
        for i in 0..<100 { foreign.insert(i, now: 0) }
        foreign.insert(1000, now: ForeignPeers<Int>.ttl + 1)
        #expect(foreign.count == 1)
    }

    // MARK: Advertisements read (BLEPairingRadio, joiner)

    private func probe(_ log: inout ProbeLog<String>, _ id: String, _ now: TimeInterval) -> Bool {
        log.shouldProbe(id, now: now)
    }

    @Test func aProbedPhoneIsReadAgainAfterFifteenSeconds() {
        var probes = ProbeLog<String>()
        #expect(probe(&probes, "a", 0) == true)
        #expect(probe(&probes, "a", 1) == false)
        #expect(probe(&probes, "a", ProbeLog<String>.ttl - 0.5) == false)
        // A new code on the same phone gets read.
        #expect(probe(&probes, "a", ProbeLog<String>.ttl + 0.5) == true)
        #expect(probe(&probes, "a", ProbeLog<String>.ttl + 1) == false)
        #expect(ProbeLog<String>.ttl == 15)
    }

    @Test func aFailedProbeCanBeRetriedAtOnce() {
        var probes = ProbeLog<String>()
        #expect(probe(&probes, "a", 0) == true)
        probes.forget("a")
        #expect(probe(&probes, "a", 0.1) == true)
    }
}
