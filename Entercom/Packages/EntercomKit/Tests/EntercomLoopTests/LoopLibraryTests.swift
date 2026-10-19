import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// M3.1 spec §8: several saved loops, one on air, and the PAST history.
@Suite struct LoopLibraryTests {
    static let t0 = Date(timeIntervalSince1970: 1_792_396_800)
    static func at(_ minutes: Double) -> Date { t0.addingTimeInterval(minutes * 60) }

    static let trek = Loop.create(name: "TREK DAY", template: .trek, editor: NodeID(3), starterName: "BO")

    /// What `body` threw, nil if it didn't (`#expect(throws:)` can't take a
    /// closure that mutates a local).
    static func rejection(_ body: () throws(LoopEndRejection) -> PastLoop?) -> LoopEndRejection? {
        do {
            _ = try body()
            return nil
        } catch {
            return error
        }
    }

    @Test func addingALoopPutsItOnAirAndKeepsTheOthersSaved() throws {
        var library = LoopLibrary()
        #expect(library.active == nil)
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        #expect(library.activeId == Fixtures.loopId)
        #expect(library.active?.joinedAt == Self.at(0))

        try library.add(Self.trek, at: Self.at(5))
        #expect(library.activeId == Self.trek.loopId)
        #expect(library.saved.map(\.loop.loopId) == [Fixtures.loopId, Self.trek.loopId])
        // The one taken off the air remembers when.
        #expect(library.saved(Fixtures.loopId)?.lastOnAir == Self.at(5))
        #expect(library.active?.lastOnAir == nil)
    }

    @Test func switchingRemembersWhenTheOldOneWasLastOnAir() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        try library.add(Self.trek, at: Self.at(5))
        let switched = library.activate(Fixtures.loopId, at: Self.at(9))
        #expect(switched)
        #expect(library.activeId == Fixtures.loopId)
        #expect(library.saved(Self.trek.loopId)?.lastOnAir == Self.at(9))
        let switchedToUnknown = library.activate(LoopID.random(), at: Self.at(10))
        #expect(!switchedToUnknown)
        #expect(library.activeId == Fixtures.loopId)
    }

    @Test func joiningASavedLoopAgainKeepsItsHistoryAndNewestConfig() throws {
        var library = LoopLibrary()
        var edited = StarterFixtures.memberLoop
        edited.config = try edited.config.edited(by: NodeID(9), name: "EDITED")
        try library.add(edited, at: Self.at(0))
        _ = library.noteMembers(["CY"], in: Fixtures.loopId)
        try library.add(Self.trek, at: Self.at(1))
        try library.add(StarterFixtures.memberLoop, at: Self.at(2)) // an old QR of the same loop
        #expect(library.saved.count == 2)
        #expect(library.activeId == Fixtures.loopId)
        #expect(library.active?.loop.config == edited.config)
        #expect(library.active?.joinedAt == Self.at(0))
        #expect(library.active?.membersSeen == ["CY"])
    }

    @Test func membersSeenAccumulateOnceEach() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        let first = library.noteMembers(["ANA", "BO"], in: Fixtures.loopId)
        #expect(first)
        let repeats = library.noteMembers(["bo", "ANA", "", "  "], in: Fixtures.loopId)
        #expect(!repeats)
        let newcomer = library.noteMembers(["CY"], in: Fixtures.loopId)
        #expect(newcomer)
        #expect(library.active?.membersSeen == ["ANA", "BO", "CY"])
        let elsewhere = library.noteMembers(["DI"], in: LoopID.random())
        #expect(!elsewhere)
    }

    @Test func leavingMovesTheLoopToPastWithoutItsKey() throws {
        var library = LoopLibrary()
        try library.add(Self.trek, at: Self.at(0))
        try library.add(StarterFixtures.memberLoop, at: Self.at(1))
        _ = library.noteMembers(["ANA", "BO"], in: Fixtures.loopId)
        let past = try #require(library.retire(Fixtures.loopId, reason: .left, at: Self.at(30)) as PastLoop?)
        #expect(library.activeId == nil)
        #expect(library.saved.map(\.loop.loopId) == [Self.trek.loopId]) // the other loop stays
        #expect(library.past == [past])
        #expect(past.loopId == Fixtures.loopId)
        #expect(past.name == "SUNDAY RIDE")
        #expect(past.templateId == .ride)
        #expect(past.keys == LoopTemplate.ride.keys)
        #expect(past.starterName == "ANA")
        #expect(!past.startedByYou)
        #expect(past.joinedAt == Self.at(1))
        #expect(past.endedAt == Self.at(30))
        #expect(past.reason == .left)
        #expect(past.members == ["ANA", "BO"])
        #expect(library.retire(Fixtures.loopId, reason: .left, at: Self.at(31)) == nil)
    }

    @Test func pastIsNewestFirstAndCanBeRemoved() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        try library.add(Self.trek, at: Self.at(1))
        library.retire(Fixtures.loopId, reason: .left, at: Self.at(2))
        library.retire(Self.trek.loopId, reason: .endedBy("BO"), at: Self.at(3))
        #expect(library.past.map(\.loopId) == [Self.trek.loopId, Fixtures.loopId])
        #expect(library.past.first?.startedByYou == true) // trek was created here
        library.removePast(Self.trek.loopId)
        #expect(library.past.map(\.loopId) == [Fixtures.loopId])
    }

    @Test func aValidEndMovesTheLoopToPastEndedByTheStarter() throws {
        var library = LoopLibrary()
        try library.add(Self.trek, at: Self.at(0))
        try library.add(StarterFixtures.memberLoop, at: Self.at(1))
        let end = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.at(20))
        let applied = try library.applyEnd(end, to: Fixtures.loopId)
        let past = try #require(applied)
        #expect(past.reason == .endedBy("ANA"))
        #expect(past.endedAt == Self.at(20))
        #expect(library.activeId == nil)
        #expect(library.saved.map(\.loop.loopId) == [Self.trek.loopId])
        // Another copy of the same end (or any end) for a loop no longer saved: nothing to do.
        let again = try library.applyEnd(end, to: Fixtures.loopId)
        #expect(again == nil)
    }

    @Test func aForgedEndChangesNothing() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        let before = library
        let forger = Curve25519.Signing.PrivateKey()
        let forged = Fixtures.loopId.bytes + Data(count: 8)
            + (try forger.signature(for: LoopEndMessage.signedBytes(loopId: Fixtures.loopId, endedAtMillis: 0)))
        #expect(Self.rejection { () throws(LoopEndRejection) -> PastLoop? in try library.applyEnd(forged, to: Fixtures.loopId) } == .badSignature)
        #expect(library == before)

        // A loop from a v1 invite has no starter: it can't be ended at all.
        var v1 = LoopLibrary()
        try v1.add(Fixtures.loop, at: Self.at(0))
        let genuine = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.at(1))
        #expect(Self.rejection { () throws(LoopEndRejection) -> PastLoop? in try v1.applyEnd(genuine, to: Fixtures.loopId) } == .noStarter)
        #expect(v1.active != nil)
    }

    @Test func anEndedLoopCannotBeJoinedAgainButALeftOneCan() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        library.retire(Fixtures.loopId, reason: .endedBy("ANA"), at: Self.at(1))
        do {
            try library.add(StarterFixtures.memberLoop, at: Self.at(2))
            Issue.record("an ended loop was joined again")
        } catch {
            #expect(error == .ended)
        }
        #expect(library.saved.isEmpty)

        try library.add(Self.trek, at: Self.at(3))
        library.retire(Self.trek.loopId, reason: .left, at: Self.at(4))
        try library.add(Self.trek, at: Self.at(5)) // invited back
        #expect(library.activeId == Self.trek.loopId)
        #expect(library.past.map(\.loopId) == [Fixtures.loopId])
    }

    @Test func anEndedLoopStaysRefusedAfterRemoveFromHistory() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        let end = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.at(1))
        _ = try library.applyEnd(end, to: Fixtures.loopId)
        library.removePast(Fixtures.loopId)
        #expect(library.past.isEmpty)
        #expect(library.hasEnded(Fixtures.loopId))
        #expect(throws: LoopLibraryError.ended) { var copy = library; try copy.add(StarterFixtures.memberLoop, at: Self.at(2)) }

        // A loop this device left is not "ended".
        try library.add(Self.trek, at: Self.at(3))
        library.retire(Self.trek.loopId, reason: .left, at: Self.at(4))
        library.removePast(Self.trek.loopId)
        #expect(!library.hasEnded(Self.trek.loopId))
    }

    @Test func endedIdsAlsoComeFromPast() {
        let library = LoopLibrary(past: [
            PastLoop(loopId: Fixtures.loopId, name: "A", templateId: .ride, keys: [], starterName: "ANA",
                     startedByYou: false, joinedAt: Self.t0, endedAt: Self.t0, reason: .endedBy("ANA"), members: []),
            PastLoop(loopId: Self.trek.loopId, name: "B", templateId: .trek, keys: [], starterName: nil,
                     startedByYou: false, joinedAt: Self.t0, endedAt: Self.t0, reason: .left, members: []),
        ])
        #expect(library.endedLoopIds == [Fixtures.loopId])
    }

    @Test func aV1LoopAdoptsTheStarterFromALaterInviteWithTheSameKey() throws {
        var library = LoopLibrary()
        try library.add(Fixtures.loop, at: Self.at(0)) // v1: no starter
        #expect(library.active?.loop.starter == nil)
        _ = library.noteNodes([StarterFixtures.node], in: Fixtures.loopId) // heard on the loop
        try library.add(StarterFixtures.memberLoop, at: Self.at(1))
        #expect(library.active?.loop.starter == StarterFixtures.starter)
        #expect(library.active?.loop.isStarter == false)
        #expect(library.active?.joinedAt == Self.at(0)) // history kept
        // Now the starter's end is honoured.
        let end = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.at(2))
        #expect(try library.applyEnd(end, to: Fixtures.loopId) != nil)
    }

    @Test func aStarterNeverHeardOnTheLoopIsNotAdopted() throws {
        var library = LoopLibrary()
        try library.add(Fixtures.loop, at: Self.at(0))
        _ = library.noteNodes([NodeID(42)], in: Fixtures.loopId)
        try library.add(StarterFixtures.memberLoop, at: Self.at(1)) // same key, but node never heard
        #expect(library.active?.loop.starter == nil)
    }

    @Test func aStarterFromAnInviteWithAnotherKeyIsNotAdopted() throws {
        var library = LoopLibrary()
        try library.add(Fixtures.loop, at: Self.at(0))
        _ = library.noteNodes([StarterFixtures.node], in: Fixtures.loopId)
        let forged = Loop(
            loopId: Fixtures.loopId, key: SymmetricKey(size: .bits256), config: Fixtures.config(),
            starter: StarterFixtures.starter
        )
        try library.add(forged, at: Self.at(1))
        #expect(library.active?.loop.starter == nil)
        #expect(library.active?.loop.keyData == Fixtures.keyBytes)
    }

    @Test func aSavedStarterIsNeverReplaced() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        let other = try LoopStarter(
            publicKey: Curve25519.Signing.PrivateKey().publicKey.rawRepresentation, nodeId: NodeID(9),
            name: "EVE", startedAt: Self.at(0)
        )
        try library.add(Loop(loopId: Fixtures.loopId, key: Fixtures.key, config: Fixtures.config(), starter: other), at: Self.at(1))
        #expect(library.active?.loop.starter == StarterFixtures.starter)
    }

    @Test func configEditsReplaceTheSavedLoop() throws {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.at(0))
        var edited = StarterFixtures.memberLoop
        edited.config = try edited.config.edited(by: NodeID(9), template: .trek)
        let updated = library.update(edited)
        #expect(updated)
        #expect(library.active?.loop == edited)
        let notSaved = library.update(Self.trek)
        #expect(!notSaved)
    }
}
