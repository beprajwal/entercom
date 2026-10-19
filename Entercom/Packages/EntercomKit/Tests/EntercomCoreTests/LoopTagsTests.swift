import Foundation
import Testing
@testable import EntercomCore

/// M3 spec §3: radios carry the loop tag and only link to their own loop.
@Suite struct LoopTagsTests {
    static let tags = LoopTags { date in
        // Day-dependent like LoopCipher's: today's first, then yesterday's and tomorrow's.
        let day = UInt32(date.timeIntervalSince1970 / 86_400)
        return [0x1000 + day, 0x1000 + day - 1, 0x1000 + day + 1]
    }
    static let noon = Date(timeIntervalSince1970: 20_000 * 86_400 + 43_200)

    @Test func advertisesTodaysTagAndAcceptsAnyCurrentOne() {
        #expect(Self.tags.advertised(now: Self.noon) == UInt32(0x1000 + 20_000))
        for tag: UInt32 in [0x1000 + 19_999, 0x1000 + 20_000, 0x1000 + 20_001] {
            #expect(LoopTags.accepts(peerTag: tag, ours: Self.tags, now: Self.noon))
        }
        #expect(!LoopTags.accepts(peerTag: 0x1000 + 20_002, ours: Self.tags, now: Self.noon))
        #expect(!LoopTags.accepts(peerTag: nil, ours: Self.tags, now: Self.noon)) // an untagged M2 build
    }

    @Test func anUntaggedRadioOnlyLinksToUntaggedPeers() {
        #expect(LoopTags.accepts(peerTag: nil, ours: nil, now: Self.noon))
        #expect(!LoopTags.accepts(peerTag: 7, ours: nil, now: Self.noon))
    }

    @Test func theAdvertisedTagRollsOverAtUTCMidnight() {
        let beforeMidnight = Date(timeIntervalSince1970: 20_001 * 86_400 - 1)
        let afterMidnight = Date(timeIntervalSince1970: 20_001 * 86_400)
        #expect(Self.tags.advertised(now: beforeMidnight) != Self.tags.advertised(now: afterMidnight))
    }

    @Test func hexIsEightLowerCaseDigits() {
        #expect(LoopTags.hex(0x00AB_12CD) == "00ab12cd")
        #expect(LoopTags.parse(hex: "00ab12cd") == 0x00AB_12CD)
        #expect(LoopTags.parse(hex: "00AB12CD") == 0x00AB_12CD)
        #expect(LoopTags.parse(hex: "ab12cd") == nil)
        #expect(LoopTags.parse(hex: "zzzzzzzz") == nil)
        #expect(LoopTags.parse(hex: nil) == nil)
    }

    @Test func bigEndianBytes() {
        #expect(LoopTags.bytes(0x0102_0304) == Data([1, 2, 3, 4]))
        #expect(LoopTags.tag(from: Data([1, 2, 3, 4])) == 0x0102_0304)
        #expect(LoopTags.tag(from: Data([1, 2, 3])) == nil)
    }
}
