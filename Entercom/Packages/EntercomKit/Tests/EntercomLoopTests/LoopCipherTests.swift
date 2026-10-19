import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

@Suite struct LoopCipherTests {
    static let cipher = LoopCipher(key: Fixtures.key)
    static let plaintext = Data("HAZARD".utf8)

    /// A real envelope header for a sealed payload of `plaintextCount` bytes:
    /// payloadLen must already be the sealed length when sealing.
    static func envelope(ttl: UInt8 = 6, flags: UInt8 = 0, plaintextCount: Int = plaintext.count) -> RawEnvelope {
        RawEnvelope(
            rawType: MessageType.preset.rawValue, ttl: ttl, flags: flags, msgId: 0xDEAD_BEEF,
            senderId: NodeID(77), timestampMillis: 1_760_000_000_000,
            payload: Data(count: plaintextCount + LoopCipher.overhead)
        )
    }

    static func header(_ raw: RawEnvelope) throws -> Data { try raw.encoded().prefix(Envelope.headerSize) }

    @Test func loopTagIsTruncatedHMACOfTheLabel() {
        let mac = HMAC<SHA256>.authenticationCode(for: Data("entercom-loop-tag".utf8), using: Fixtures.key)
        #expect(Self.cipher.loopTag == Data(mac).prefix(4))
        #expect(LoopCipher.loopTag(for: Fixtures.key) == Self.cipher.loopTag)
        #expect(LoopCipher(key: SymmetricKey(size: .bits256)).loopTag != Self.cipher.loopTag)
    }

    @Test func roundTripsWithTheDocumentedLayout() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(sealed.count == Self.plaintext.count + 32)
        #expect(sealed.prefix(4) == Self.cipher.loopTag)
        #expect(LoopCipher.loopTag(of: sealed) == Self.cipher.loopTag)
        #expect(try Self.cipher.open(sealed, header32: header) == Self.plaintext)

        // Fresh random nonce each time.
        let again = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(again.subdata(in: 4..<16) != sealed.subdata(in: 4..<16))

        // Empty payloads seal too (32 bytes of overhead only).
        let emptyHeader = try Self.header(Self.envelope(plaintextCount: 0))
        let empty = try Self.cipher.seal(payload: Data(), header32: emptyHeader)
        #expect(empty.count == 32)
        #expect(try Self.cipher.open(empty, header32: emptyHeader) == Data())
    }

    @Test func otherLoopsAreForeign() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        let stranger = LoopCipher(key: SymmetricKey(size: .bits256))
        #expect(throws: LoopCipherError.foreignLoop) { try stranger.open(sealed, header32: header) }
    }

    @Test func wrongKeyBehindAMatchingTagFailsAuthentication() throws {
        // A colliding 4-byte tag (1 in 2^32) must still not decrypt.
        let header = try Self.header(Self.envelope())
        let stranger = LoopCipher(key: SymmetricKey(size: .bits256))
        var sealed = try stranger.seal(payload: Self.plaintext, header32: header)
        sealed.replaceSubrange(0..<4, with: Self.cipher.loopTag)
        #expect(throws: LoopCipherError.authFailed) { try Self.cipher.open(sealed, header32: header) }
    }

    @Test func tamperedCiphertextOrTagFails() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for index in 4..<sealed.count { // nonce, ciphertext, tag
            var tampered = sealed
            tampered[index] ^= 0x01
            #expect(throws: LoopCipherError.authFailed) { try Self.cipher.open(tampered, header32: header) }
        }
    }

    @Test func everyHeaderByteButTTLIsAuthenticated() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for index in 0..<Envelope.headerSize where index != 2 && index != 30 && index != 31 {
            var changed = header
            // Bit 1 avoids the replayed flag (bit 0 of byte 3), tested below.
            changed[index] ^= 0x02
            #expect(throws: LoopCipherError.authFailed, "header byte \(index)") {
                try Self.cipher.open(sealed, header32: changed)
            }
        }
    }

    @Test func relayHopsStillAuthenticate() throws {
        // A relay lowers ttl and re-encodes the header (new CRC); a
        // store-and-forward replay also sets the replayed flag.
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: Self.header(Self.envelope(ttl: 6)))
        let relayed = try Self.header(Self.envelope(ttl: 5))
        #expect(try Self.cipher.open(sealed, header32: relayed) == Self.plaintext)
        let replayed = try Self.header(Self.envelope(ttl: 2, flags: Envelope.replayedFlag))
        #expect(try Self.cipher.open(sealed, header32: replayed) == Self.plaintext)
    }

    @Test func malformedInputIsRejected() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for length in 0..<32 {
            #expect(throws: LoopCipherError.malformed) { try Self.cipher.open(sealed.prefix(length), header32: header) }
        }
        #expect(LoopCipher.loopTag(of: Data([1, 2, 3])) == nil)
        #expect(throws: LoopCipherError.malformed) { try Self.cipher.open(sealed, header32: header.prefix(31)) }
        #expect(throws: LoopCipherError.malformed) { try Self.cipher.seal(payload: Self.plaintext, header32: Data(count: 33)) }
    }
}
