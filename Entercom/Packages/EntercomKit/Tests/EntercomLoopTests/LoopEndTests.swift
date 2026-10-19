import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// M3.1 spec §8: "end for everyone" is signed by the starter's key and
/// checked against the starter's public key from the invite.
@Suite struct LoopEndTests {
    static let endedAt = Date(timeIntervalSince1970: 1_792_400_000.5)

    @Test func payloadIsLoopIdEndedAtSignature() throws {
        let payload = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.endedAt)
        #expect(payload.count == 16 + 8 + 64)
        #expect(payload.prefix(16) == Fixtures.loopId.bytes)
        #expect(payload.dropFirst(16).prefix(8) == InviteTests.hex("000001a1535d85f4")) // 1 792 400 000 500 ms
        #expect(LoopEndMessage.rawType == MessageType.loopEnd.rawValue)

        // The signature covers the domain string, loopId and endedAt.
        let signed = Data("entercom-loop-end".utf8) + payload.prefix(24)
        #expect(LoopEndMessage.signedBytes(loopId: Fixtures.loopId, endedAtMillis: 1_792_400_000_500) == signed)
        #expect(StarterFixtures.signingKey.publicKey.isValidSignature(payload.suffix(64), for: signed))
    }

    @Test func aMemberAcceptsTheStartersEnd() throws {
        let payload = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.endedAt)
        let end = try StarterFixtures.memberLoop.verifyEnd(payload)
        #expect(end.loopId == Fixtures.loopId)
        #expect(end.endedAt == Self.endedAt)
        #expect(end.endedBy == "ANA")
    }

    @Test func onlyTheStarterCanSign() {
        #expect(throws: LoopEndError.notStarter) {
            try LoopEndMessage.payload(ending: StarterFixtures.memberLoop, at: Self.endedAt)
        }
        #expect(throws: LoopEndError.notStarter) { try LoopEndMessage.payload(ending: Fixtures.loop, at: Self.endedAt) }
    }

    @Test func aMemberForgingAnEndIsRejected() throws {
        // A member holds the loop key (it can seal any frame) but not the
        // signing key: whatever it signs with doesn't verify.
        let forger = Curve25519.Signing.PrivateKey()
        let loopId = Fixtures.loopId
        let millis: UInt64 = 1_792_400_000_500
        var forged = loopId.bytes + InviteTests.hex("000001a1535d85f4")
        forged += try forger.signature(for: LoopEndMessage.signedBytes(loopId: loopId, endedAtMillis: millis))
        #expect(throws: LoopEndRejection.badSignature) { try StarterFixtures.memberLoop.verifyEnd(forged) }
        #expect(throws: LoopEndRejection.badSignature) { try StarterFixtures.starterLoop.verifyEnd(forged) }

        // Nor can it sign as the starter of a loop it started itself.
        let ownLoop = Loop.create(name: "MINE", template: .ride, editor: NodeID(7), starterName: "EVE")
        let foreign = try LoopEndMessage.payload(ending: ownLoop, at: Self.endedAt)
        #expect(throws: LoopEndRejection.wrongLoop) { try StarterFixtures.memberLoop.verifyEnd(foreign) }
        let rebound = Fixtures.loopId.bytes + foreign.dropFirst(16)
        #expect(throws: LoopEndRejection.badSignature) { try StarterFixtures.memberLoop.verifyEnd(rebound) }
    }

    @Test func tamperingAnyByteIsRejected() throws {
        let payload = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.endedAt)
        for i in 16..<payload.count {
            var tampered = payload
            tampered[i] ^= 0x01
            #expect(throws: LoopEndRejection.badSignature) { try StarterFixtures.memberLoop.verifyEnd(tampered) }
        }
    }

    @Test func malformedAndUnsignedAreRejected() throws {
        let payload = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.endedAt)
        #expect(throws: LoopEndRejection.malformed) { try StarterFixtures.memberLoop.verifyEnd(payload.dropLast()) }
        #expect(throws: LoopEndRejection.malformed) { try StarterFixtures.memberLoop.verifyEnd(payload + Data([0])) }
        #expect(throws: LoopEndRejection.malformed) { try StarterFixtures.memberLoop.verifyEnd(Data()) }
        // Unsigned: right length, zero signature.
        let unsigned = payload.prefix(24) + Data(count: 64)
        #expect(throws: LoopEndRejection.badSignature) { try StarterFixtures.memberLoop.verifyEnd(unsigned) }
    }

    @Test func aLoopWithoutAStarterCannotBeEnded() throws {
        // v1 invite: nobody holds a key the loop recognises, so members can
        // only leave.
        let payload = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: Self.endedAt)
        #expect(throws: LoopEndRejection.noStarter) { try Fixtures.loop.verifyEnd(payload) }
    }
}
