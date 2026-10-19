import EntercomCore
import Foundation
import Testing
@testable import EntercomBLE

/// The accept / refuse decisions `BLETransport` makes at the CTRL
/// handshake, as pure functions (M3 spec §3, §7).
@Suite struct BLELinkPolicyTests {
    static let us = NodeID(50)
    static let ours = LoopTags { _ in [0xAAAA_0001, 0xAAAA_0000, 0xAAAA_0002] }
    static let theirs: UInt32 = 0xBBBB_0001

    static func ctrl(_ node: UInt64, _ tag: UInt32?) -> Data { BLECtrl.encode(node: NodeID(node), tag: tag) }

    // MARK: Peripheral side: a central writes its CTRL

    @Test func aLowerIdCentralOfOurLoopIsAccepted() {
        let d = BLELinkRules.onCtrlWrite(Self.ctrl(10, 0xAAAA_0001), us: Self.us, tags: Self.ours, verifiedLink: { _ in false })
        #expect(d == .accept(NodeID(10)))
        // Yesterday's tag still counts (skew around midnight).
        #expect(BLELinkRules.onCtrlWrite(Self.ctrl(10, 0xAAAA_0000), us: Self.us, tags: Self.ours, verifiedLink: { _ in false })
            == .accept(NodeID(10)))
    }

    @Test func anotherLoopsCentralIsRefusedAsForeign() {
        #expect(BLELinkRules.onCtrlWrite(Self.ctrl(10, Self.theirs), us: Self.us, tags: Self.ours, verifiedLink: { _ in false })
            == .foreignLoop)
        // Untagged while we have a loop, and tagged while we have none.
        #expect(BLELinkRules.onCtrlWrite(Self.ctrl(10, nil), us: Self.us, tags: Self.ours, verifiedLink: { _ in false })
            == .foreignLoop)
        #expect(BLELinkRules.onCtrlWrite(Self.ctrl(10, 1), us: Self.us, tags: nil, verifiedLink: { _ in false })
            == .foreignLoop)
    }

    @Test func aHigherIdFallbackIsRefusedOnlyWhenWeHoldAVerifiedLinkToIt() {
        let higher = Self.ctrl(70, 0xAAAA_0001)
        #expect(BLELinkRules.onCtrlWrite(higher, us: Self.us, tags: Self.ours, verifiedLink: { _ in false })
            == .accept(NodeID(70)))
        #expect(BLELinkRules.onCtrlWrite(higher, us: Self.us, tags: Self.ours, verifiedLink: { $0 == NodeID(70) })
            == .duplicate)
        // A lower-ID central is the normal case: accepted even then (the
        // transport keeps one link per node afterwards).
        #expect(BLELinkRules.onCtrlWrite(Self.ctrl(10, 0xAAAA_0001), us: Self.us, tags: Self.ours, verifiedLink: { _ in true })
            == .accept(NodeID(10)))
    }

    @Test func junkIsMalformed() {
        for value in [nil, Data(), Data(count: 7), Data(count: 13)] {
            #expect(BLELinkRules.onCtrlWrite(value, us: Self.us, tags: Self.ours, verifiedLink: { _ in false }) == .malformed)
        }
    }

    // MARK: Central side: we read a peripheral's CTRL

    @Test func aHigherIdPeripheralOfOurLoopIsLinked() {
        #expect(BLELinkRules.onCtrlRead(Self.ctrl(70, 0xAAAA_0001), us: Self.us, tags: Self.ours, lonely: false,
                                        verifiedLink: { _ in false }) == .proceed(NodeID(70)))
    }

    @Test func anotherLoopsPeripheralIsForeign() {
        #expect(BLELinkRules.onCtrlRead(Self.ctrl(70, Self.theirs), us: Self.us, tags: Self.ours, lonely: true,
                                        verifiedLink: { _ in false }) == .foreignLoop)
    }

    @Test func aLowerIdPeripheralIsLeftToConnectToUsUnlessLonely() {
        let lower = Self.ctrl(10, 0xAAAA_0001)
        #expect(BLELinkRules.onCtrlRead(lower, us: Self.us, tags: Self.ours, lonely: false,
                                        verifiedLink: { _ in false }) == .backOff(NodeID(10)))
        #expect(BLELinkRules.onCtrlRead(lower, us: Self.us, tags: Self.ours, lonely: true,
                                        verifiedLink: { _ in false }) == .proceed(NodeID(10)))
        // Lonely, but a verified link to that node already exists.
        #expect(BLELinkRules.onCtrlRead(lower, us: Self.us, tags: Self.ours, lonely: true,
                                        verifiedLink: { $0 == NodeID(10) }) == .backOff(NodeID(10)))
    }

    @Test func junkReadIsMalformed() {
        #expect(BLELinkRules.onCtrlRead(Data(count: 5), us: Self.us, tags: Self.ours, lonely: true,
                                        verifiedLink: { _ in false }) == .malformed)
    }
}
