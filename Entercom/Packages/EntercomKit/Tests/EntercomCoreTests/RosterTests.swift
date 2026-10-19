import Foundation
import Testing
@testable import EntercomCore

@Suite struct RosterTests {
    static let me = NodeID(1)
    static let bob = NodeID(2)
    static let cara = NodeID(3)

    @Test func heardInsertsThenUpdates() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: "Bob", hops: 2, at: 5)
        #expect(roster.entries(now: 5) == [RosterEntry(nodeId: Self.bob, name: "Bob", hops: 2, lastHeard: 5)])

        // A nameless envelope (a clip, a preset) keeps the last known name;
        // fewer hops replace more at once.
        roster.heard(node: Self.bob, name: nil, hops: 1, at: 7)
        #expect(roster.entries(now: 7) == [RosterEntry(nodeId: Self.bob, name: "Bob", hops: 1, lastHeard: 7)])

        // More hops while the shorter path is fresh: name and time update, hops stay.
        roster.heard(node: Self.bob, name: "Robert", hops: 3, at: 8)
        #expect(roster.entries(now: 8) == [RosterEntry(nodeId: Self.bob, name: "Robert", hops: 1, lastHeard: 8)])
    }

    @Test func nodeHeardWithoutANameHasNone() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: nil, hops: 4, at: 0)
        #expect(roster.entries(now: 0).map(\.name) == [nil])
    }

    @Test func localNodeIsNeverStored() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.me, name: "Me", hops: 1, at: 0)
        #expect(roster.entries(now: 0).isEmpty)
    }

    @Test func segmentBoundaries() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: "Bob", hops: 1, at: 100)
        // 4 bars for 1.5 presence intervals, so one late presence doesn't flicker 4 → 2 → 4.
        #expect(Roster.freshAge == 15)
        #expect(roster.segments(for: Self.bob, now: 100) == 4)
        #expect(roster.segments(for: Self.bob, now: 114.9) == 4)
        #expect(roster.segments(for: Self.bob, now: 115) == 2)
        #expect(roster.segments(for: Self.bob, now: 160) == 2)
        #expect(roster.segments(for: Self.bob, now: 160.1) == 1)
        #expect(roster.segments(for: Self.cara, now: 100) == nil)
        #expect(RosterEntry(nodeId: Self.bob, name: nil, hops: 1, lastHeard: 0).segments(now: 61) == 1)
    }

    @Test func sweepRemovesEntriesOlderThanFiveMinutes() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: "Bob", hops: 1, at: 0)
        roster.heard(node: Self.cara, name: "Cara", hops: 1, at: 100)

        var changed = roster.sweep(now: 300)
        #expect(!changed) // exactly 300 s old is kept
        #expect(roster.entries(now: 300).count == 2)

        changed = roster.sweep(now: 300.5)
        #expect(changed)
        #expect(roster.entries(now: 300.5).map(\.nodeId) == [Self.cara])

        changed = roster.sweep(now: 300.5)
        #expect(!changed)
    }

    @Test func entriesSortByHopsThenName() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: NodeID(10), name: "Zed", hops: 1, at: 0)
        roster.heard(node: NodeID(11), name: "Amy", hops: 2, at: 0)
        roster.heard(node: NodeID(12), name: "Ben", hops: 1, at: 0)
        roster.heard(node: NodeID(13), name: nil, hops: 1, at: 0)
        #expect(roster.entries(now: 0).map(\.nodeId) == [NodeID(13), NodeID(12), NodeID(10), NodeID(11)])
    }

    @Test func entriesHideStaleButUnsweptNodes() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: "Bob", hops: 1, at: 0)
        #expect(roster.entries(now: 301).isEmpty)
    }

    @Test func moreHopsWaitUntilTheShorterPathGoesStale() {
        var roster = Roster(localNode: Self.me)
        roster.heard(node: Self.bob, name: "Bob", hops: 2, at: 0)
        // A copy over a longer path, even a later one, doesn't replace it...
        roster.heard(node: Self.bob, name: nil, hops: 4, at: 10)
        #expect(roster.entries(now: 10).first?.hops == 2)
        #expect(roster.entries(now: 10).first?.lastHeard == 10)
        // ...until 2 hops was last confirmed over 15 s ago, even though
        // `lastHeard` was refreshed (by the 4-hop copy) since.
        roster.heard(node: Self.bob, name: nil, hops: 4, at: 15)
        #expect(roster.entries(now: 15).first?.hops == 2)
        roster.heard(node: Self.bob, name: nil, hops: 4, at: 15.5)
        #expect(roster.entries(now: 15.5).first?.hops == 4)
        // Equal hops confirm the minimum again.
        roster.heard(node: Self.bob, name: nil, hops: 4, at: 25)
        roster.heard(node: Self.bob, name: nil, hops: 5, at: 35)
        #expect(roster.entries(now: 35).first?.hops == 4)
    }

    @Test func rosterKeepsAtMost64EvictingTheLongestSilent() {
        var roster = Roster(localNode: Self.me)
        #expect(Roster.maxEntries == 64)
        for i in 0..<64 {
            // Node 100 is heard first, so it is the longest silent.
            roster.heard(node: NodeID(UInt64(100 + i)), name: nil, hops: 1, at: TimeInterval(i))
        }
        roster.heard(node: NodeID(100), name: nil, hops: 1, at: 64) // refreshed: now 101 is oldest
        #expect(roster.entries(now: 64).count == 64)

        roster.heard(node: NodeID(999), name: nil, hops: 1, at: 65)
        let ids = Set(roster.entries(now: 65).map(\.nodeId))
        #expect(ids.count == 64)
        #expect(ids.contains(NodeID(999)))
        #expect(ids.contains(NodeID(100)))
        #expect(!ids.contains(NodeID(101)))
    }
}
