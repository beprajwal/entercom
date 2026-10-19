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

    @Test func aPhoneFoundForeignAgainIsLeftAloneLonger() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("a", now: 0)
        #expect(!foreign.contains("a", now: 31)) // 30 s
        foreign.insert("a", now: 40)
        #expect(foreign.contains("a", now: 40 + 119))
        #expect(!foreign.contains("a", now: 40 + 121)) // then 2 min
        foreign.insert("a", now: 200)
        #expect(foreign.contains("a", now: 200 + 599))
        #expect(!foreign.contains("a", now: 200 + 601)) // then 10 min
        foreign.insert("a", now: 700) // within 10 min of the last strike
        #expect(foreign.contains("a", now: 700 + 599)) // and stays there
        #expect(!foreign.contains("a", now: 700 + 601))
        // Other phones start at 30 s.
        foreign.insert("b", now: 700)
        #expect(!foreign.contains("b", now: 731))
    }

    @Test func strikesOlderThanTenMinutesArePruned() {
        var foreign = ForeignPeers<Int>(tag: 1)
        for i in 0..<100 { foreign.insert(i, now: 0) }
        #expect(foreign.strikeCount == 100)
        foreign.insert(1000, now: 10 * 60 + 1)
        #expect(foreign.strikeCount == 1) // the old ones don't pile up all ride
        // A phone seen foreign long ago starts over at 30 s.
        foreign.insert(5, now: 2000)
        foreign.insert(5, now: 2000 + 10 * 60 + 1)
        #expect(!foreign.contains(5, now: 2000 + 10 * 60 + 32))
    }

    @Test func clearingAPhoneResetsItsBackOff() {
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("a", now: 0)
        foreign.insert("a", now: 40)
        foreign.clear("a", node: nil)
        foreign.insert("a", now: 100)
        #expect(!foreign.contains("a", now: 131)) // back to 30 s
    }

    @Test func aCtrlWriteWithOurTagUnignoresOnlyWhatWasForeign() {
        // Node 7's phone: one identifier marked foreign (old loop's tag),
        // another ignored by the normal back-off (7 should be central).
        var foreign = ForeignPeers<String>(tag: 1)
        foreign.insert("p-foreign", node: NodeID(7), now: 0)
        var ignored: Set<String> = ["p-foreign", "p-backoff", "other"]
        ForeignPeers.forgetJoined("central-7", node: NodeID(7), foreign: &foreign, ignored: &ignored)
        #expect(!foreign.contains("p-foreign", now: 1))
        #expect(ignored == ["p-backoff", "other"]) // the back-off stays, no reconnect loop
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
