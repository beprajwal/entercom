import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// M3.1 spec §8: the starter's identity and the v2 invite that carries it.
enum StarterFixtures {
    static let seed = Data((0..<32).map { UInt8(0x40 &+ $0) })
    static let signingKey = try! Curve25519.Signing.PrivateKey(rawRepresentation: seed)
    static var publicKey: Data { signingKey.publicKey.rawRepresentation }
    static let node = NodeID(0x1111_2222_3333_4444)
    /// 2026-10-19 08:00:00.123 UTC
    static let startedAt = Date(timeIntervalSince1970: 1_792_396_800.123)

    static var starter: LoopStarter {
        try! LoopStarter(publicKey: publicKey, nodeId: node, name: "ANA", startedAt: startedAt)
    }

    /// `Fixtures.loop` as started on the starter's own phone.
    static var starterLoop: Loop {
        Loop(loopId: Fixtures.loopId, key: Fixtures.key, config: Fixtures.config(), starter: starter, signingKey: signingKey)
    }

    /// The same loop as a member holds it: no signing key.
    static var memberLoop: Loop {
        Loop(loopId: Fixtures.loopId, key: Fixtures.key, config: Fixtures.config(), starter: starter)
    }
}

@Suite struct StarterTests {
    @Test func createMakesTheStarterFromThisPhone() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let loop = Loop.create(name: "SUNDAY RIDE", template: .ride, editor: NodeID(5), starterName: "ANA", now: now)
        let starter = try #require(loop.starter)
        let signing = try #require(loop.signingKey)
        #expect(loop.isStarter)
        #expect(starter.nodeId == NodeID(5))
        #expect(starter.name == "ANA")
        #expect(starter.startedAt == now)
        #expect(starter.publicKey == signing.publicKey.rawRepresentation)
        // Every loop gets its own signing key.
        let other = Loop.create(name: "SUNDAY RIDE", template: .ride, editor: NodeID(5), starterName: "ANA")
        #expect(other.starter?.publicKey != starter.publicKey)
    }

    @Test func starterNameIsAtMostThirtyTwoBytesAndKeyThirtyTwo() {
        #expect(throws: LoopModelError.nameTooLong) {
            try LoopStarter(publicKey: StarterFixtures.publicKey, nodeId: NodeID(1),
                            name: String(repeating: "N", count: 33), startedAt: Date())
        }
        #expect(throws: LoopModelError.badStarterKey) {
            try LoopStarter(publicKey: Data(count: 31), nodeId: NodeID(1), name: "ANA", startedAt: Date())
        }
        // `create` trims an over-long display name instead of failing.
        let loop = Loop.create(name: "R", template: .ride, editor: NodeID(1), starterName: String(repeating: "🚲", count: 9))
        #expect(loop.starter?.name == String(repeating: "🚲", count: 8))
    }

    @Test func aMemberCopyHasNoSigningKey() {
        let member = StarterFixtures.starterLoop.withoutSigningKey
        #expect(member == StarterFixtures.memberLoop)
        #expect(!member.isStarter)
        #expect(member != StarterFixtures.starterLoop)
    }
}

@Suite struct InviteV2Tests {
    /// Spec §8 layout, assembled by hand for `StarterFixtures.starterLoop`:
    /// `02 · loopId · key · starterKey(32) · starterNode(8) · startedAt(8,
    /// ms) · nameLen · name ·` then the v1 config tail.
    static var golden: Data {
        InviteTests.hex("02") + Fixtures.loopId.bytes + Fixtures.keyBytes
            + StarterFixtures.publicKey
            + InviteTests.hex("1111222233334444")
            + InviteTests.hex("000001a1532cb07b") // 1 792 396 800 123 ms
            + InviteTests.hex("03 414e41")
            + InviteTests.golden.dropFirst(1 + 16 + 32)
    }

    @Test func encodesTheGoldenBytes() {
        #expect(UInt64(1_792_396_800_123) == 0x0000_01A1_532C_B07B)
        #expect(LoopInvite.encode(StarterFixtures.starterLoop) == Self.golden)
    }

    @Test func decodesToTheMemberLoop() throws {
        let loop = try LoopInvite.decode(Self.golden)
        #expect(loop == StarterFixtures.memberLoop)
        #expect(loop.starter == StarterFixtures.starter)
        #expect(loop.signingKey == nil)
    }

    @Test func neverCarriesTheSigningKey() {
        let invite = LoopInvite.encode(StarterFixtures.starterLoop)
        #expect(invite.range(of: StarterFixtures.seed) == nil)
        #expect(LoopInvite.encode(StarterFixtures.memberLoop) == invite)
    }

    @Test func aLoopWithoutAStarterStillEncodesVersionOne() throws {
        // Re-inviting from a loop joined with a v1 invite keeps it v1.
        #expect(LoopInvite.encode(Fixtures.loop) == InviteTests.golden)
        let v1 = try LoopInvite.decode(InviteTests.golden)
        #expect(v1.starter == nil)
        #expect(!v1.isStarter)
    }

    @Test func roundTripsCreatedLoops() throws {
        for template in LoopTemplate.builtIns {
            let loop = Loop.create(name: "Café 🚲", template: template, editor: NodeID(.max), starterName: "Zoë 🚲")
            #expect(try LoopInvite.decode(LoopInvite.encode(loop)) == loop.withoutSigningKey)
            #expect(try LoopInvite.decode(url: LoopInvite.url(for: loop)) == loop.withoutSigningKey)
        }
    }

    @Test func rejectsEveryTruncationAndTrailingBytes() {
        for length in 0..<Self.golden.count {
            #expect(throws: LoopDecodeError.self) { try LoopInvite.decode(Self.golden.prefix(length)) }
        }
        #expect(throws: LoopDecodeError.trailingBytes) { try LoopInvite.decode(Self.golden + Data([0])) }
    }

    @Test func rejectsABadStarterName() {
        let nameAt = 1 + 16 + 32 + 32 + 8 + 8
        var long = Self.golden.prefix(nameAt)
        long += Data([33]) + Data(repeating: 0x41, count: 33)
        long += Self.golden.suffix(from: nameAt + 1 + 3)
        #expect(throws: LoopDecodeError.invalidConfig(.nameTooLong)) { try LoopInvite.decode(long) }

        var badUTF8 = Self.golden
        badUTF8[nameAt + 1] = 0xFF
        #expect(throws: LoopDecodeError.invalidUTF8) { try LoopInvite.decode(badUTF8) }
    }

    @Test func rejectsUnknownVersions() {
        var bytes = Self.golden
        bytes[0] = 3
        #expect(throws: LoopDecodeError.unsupportedVersion(3)) { try LoopInvite.decode(bytes) }
        bytes[0] = 0
        #expect(throws: LoopDecodeError.unsupportedVersion(0)) { try LoopInvite.decode(bytes) }
    }
}
