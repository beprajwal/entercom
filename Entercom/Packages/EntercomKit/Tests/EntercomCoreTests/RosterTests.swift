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

        // A nameless envelope (a clip, a preset) keeps the last known name
        // but takes the latest hops and time.
        roster.heard(node: Self.bob, name: nil, hops: 1, at: 7)
        #expect(roster.entries(now: 7) == [RosterEntry(nodeId: Self.bob, name: "Bob", hops: 1, lastHeard: 7)])

        roster.heard(node: Self.bob, name: "Robert", hops: 3, at: 8)
        #expect(roster.entries(now: 8) == [RosterEntry(nodeId: Self.bob, name: "Robert", hops: 3, lastHeard: 8)])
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
        #expect(roster.segments(for: Self.bob, now: 100) == 4)
        #expect(roster.segments(for: Self.bob, now: 109.9) == 4)
        #expect(roster.segments(for: Self.bob, now: 110) == 2)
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
}
