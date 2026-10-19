import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

@Suite struct LoopCipherTests {
    static let cipher = LoopCipher(key: Fixtures.key)
    static let plaintext = Data("HAZARD".utf8)
    /// The envelopes below are stamped at this instant (epoch day 20370).
    static let now = Date(timeIntervalSince1970: 1_760_000_000)
    static let day: UInt32 = 20370

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
    static func bytes<K: ContiguousBytes>(_ key: K) -> Data { key.withUnsafeBytes { Data($0) } }

    /// A real envelope header for a sealed payload of `plaintextCount` bytes:
    /// payloadLen must already be the sealed length when sealing.
    static func envelope(
        ttl: UInt8 = 6, flags: UInt8 = 0, plaintextCount: Int = plaintext.count, at date: Date = now
    ) -> RawEnvelope {
        RawEnvelope(
            rawType: MessageType.preset.rawValue, ttl: ttl, flags: flags, msgId: 0xDEAD_BEEF,
            senderId: NodeID(77), timestampMillis: UInt64(date.timeIntervalSince1970 * 1000),
            payload: Data(count: plaintextCount + LoopCipher.overhead)
        )
    }

    static func header(_ raw: RawEnvelope) throws -> Data { try raw.encoded().prefix(Envelope.headerSize) }

    // MARK: Key separation (HKDF)

    @Test func encryptionAndTagKeysAreDerivedWithHKDF() {
        // Expected values from Python's hmac/hashlib (RFC 5869, empty salt).
        #expect(Self.hex(Self.bytes(LoopCipher.encryptionKey(for: Fixtures.key)))
            == "a0577a4e4d6345fcaaf37be30883d4fb4eab81a8b29bacaef436609b9f4c3921")
        #expect(Self.hex(Self.bytes(LoopCipher.tagKey(for: Fixtures.key)))
            == "82bb221184065c1125682ce3fcfcafa72ca9c80e0ff57983bc7d8cc3db7deec2")
    }

    @Test func payloadsAreSealedWithTheDerivedKeyNotTheRootKey() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        let box = try AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: sealed.subdata(in: 4..<16)),
            ciphertext: sealed.subdata(in: 16..<sealed.count - 16), tag: sealed.suffix(16)
        )
        let aad = LoopCipher.associatedData(header)
        #expect(try AES.GCM.open(box, using: LoopCipher.encryptionKey(for: Fixtures.key), authenticating: aad) == Self.plaintext)
        #expect(throws: (any Error).self) { try AES.GCM.open(box, using: Fixtures.key, authenticating: aad) }
    }

    // MARK: Epoch loop tags

    @Test func epochDayIsUTCDaysSince1970() {
        #expect(LoopCipher.epochDay(Self.now) == Self.day)
        #expect(LoopCipher.epochDay(Date(timeIntervalSince1970: 0)) == 0)
        #expect(LoopCipher.epochDay(Date(timeIntervalSince1970: 86_399.999)) == 0)
        #expect(LoopCipher.epochDay(Date(timeIntervalSince1970: 86_400)) == 1)
    }

    @Test func loopTagIsTruncatedHMACOfLabelAndEpochDay() {
        // first 4 B of HMAC-SHA256(tagKey, "entercom-loop-tag" · day(UInt32 BE)), from Python.
        #expect(Self.hex(Self.cipher.tag(epochDay: Self.day - 1)) == "669f4f79")
        #expect(Self.hex(Self.cipher.tag(epochDay: Self.day)) == "72f5d93f")
        #expect(Self.hex(Self.cipher.tag(epochDay: Self.day + 1)) == "580eb47e")
        #expect(LoopCipher(key: SymmetricKey(size: .bits256)).tag(epochDay: Self.day) != Self.cipher.tag(epochDay: Self.day))
    }

    @Test func currentTagsAreTodayYesterdayAndTomorrow() {
        #expect(Self.cipher.currentTags(now: Self.now)
            == [Self.cipher.tag(epochDay: Self.day), Self.cipher.tag(epochDay: Self.day - 1), Self.cipher.tag(epochDay: Self.day + 1)])
    }

    @Test func sealUsesTheHeaderTimestampsDay() throws {
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: Self.header(Self.envelope()))
        #expect(LoopCipher.loopTag(of: sealed) == Self.cipher.tag(epochDay: Self.day))
    }

    @Test func opensAcrossMidnightEitherWay() throws {
        let midnight = Date(timeIntervalSince1970: Double(Self.day + 1) * 86_400)
        // Sent just before midnight, heard just after: yesterday's tag.
        let late = try Self.header(Self.envelope(at: midnight.addingTimeInterval(-30)))
        let sealedLate = try Self.cipher.seal(payload: Self.plaintext, header32: late)
        #expect(try Self.cipher.open(sealedLate, header32: late, now: midnight.addingTimeInterval(30)) == Self.plaintext)
        // Sender's clock a minute ahead: tomorrow's tag.
        let early = try Self.header(Self.envelope(at: midnight.addingTimeInterval(30)))
        let sealedEarly = try Self.cipher.seal(payload: Self.plaintext, header32: early)
        #expect(try Self.cipher.open(sealedEarly, header32: early, now: midnight.addingTimeInterval(-30)) == Self.plaintext)
    }

    @Test func tagsFromOtherDaysAreForeign() throws {
        let header = try Self.header(Self.envelope())
        var sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for day in [Self.day - 2, Self.day + 2] {
            sealed.replaceSubrange(0..<4, with: Self.cipher.tag(epochDay: day))
            #expect(throws: LoopCipherError.foreignLoop) { try Self.cipher.open(sealed, header32: header, now: Self.now) }
        }
    }

    // MARK: Freshness

    @Test func freshnessWindowIsFourteenMinutesBackTwoForward() {
        #expect(LoopCipher.defaultMaxAge == 14 * 60)
        #expect(LoopCipher.maxFutureSkew == 2 * 60)
        #expect(Self.cipher.maxAge == LoopCipher.defaultMaxAge)
    }

    @Test func staleFramesAreRejected() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(try Self.cipher.open(sealed, header32: header, now: Self.now.addingTimeInterval(14 * 60)) == Self.plaintext)
        #expect(throws: LoopCipherError.stale) {
            try Self.cipher.open(sealed, header32: header, now: Self.now.addingTimeInterval(14 * 60 + 1))
        }
        // Injectable.
        let strict = LoopCipher(key: Fixtures.key, maxAge: 60)
        #expect(try strict.open(sealed, header32: header, now: Self.now.addingTimeInterval(60)) == Self.plaintext)
        #expect(throws: LoopCipherError.stale) { try strict.open(sealed, header32: header, now: Self.now.addingTimeInterval(61)) }
    }

    @Test func futureFramesAreRejected() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(try Self.cipher.open(sealed, header32: header, now: Self.now.addingTimeInterval(-120)) == Self.plaintext)
        #expect(throws: LoopCipherError.stale) {
            try Self.cipher.open(sealed, header32: header, now: Self.now.addingTimeInterval(-121))
        }
    }

    @Test func freshFramesOpen() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for offset: TimeInterval in [-60, 0, 1, 300, 600] {
            #expect(try Self.cipher.open(sealed, header32: header, now: Self.now.addingTimeInterval(offset)) == Self.plaintext)
        }
    }

    @Test func aForgedFreshTimestampFailsAuthentication() throws {
        // Re-stamping an old frame to look fresh changes authenticated bytes.
        let old = try Self.header(Self.envelope(at: Self.now.addingTimeInterval(-3600)))
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: old)
        let restamped = try Self.header(Self.envelope())
        #expect(throws: LoopCipherError.authFailed) { try Self.cipher.open(sealed, header32: restamped, now: Self.now) }
    }

    // MARK: AEAD

    @Test func roundTripsWithTheDocumentedLayout() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(sealed.count == Self.plaintext.count + 32)
        #expect(sealed.prefix(4) == Self.cipher.tag(epochDay: Self.day))
        #expect(try Self.cipher.open(sealed, header32: header, now: Self.now) == Self.plaintext)

        // Fresh random nonce each time.
        let again = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        #expect(again.subdata(in: 4..<16) != sealed.subdata(in: 4..<16))

        // Empty payloads seal too (32 bytes of overhead only).
        let emptyHeader = try Self.header(Self.envelope(plaintextCount: 0))
        let empty = try Self.cipher.seal(payload: Data(), header32: emptyHeader)
        #expect(empty.count == 32)
        #expect(try Self.cipher.open(empty, header32: emptyHeader, now: Self.now) == Data())
    }

    @Test func otherLoopsAreForeign() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        let stranger = LoopCipher(key: SymmetricKey(size: .bits256))
        #expect(throws: LoopCipherError.foreignLoop) { try stranger.open(sealed, header32: header, now: Self.now) }
    }

    @Test func wrongKeyBehindAMatchingTagFailsAuthentication() throws {
        // A colliding 4-byte tag (1 in 2^32) must still not decrypt.
        let header = try Self.header(Self.envelope())
        let stranger = LoopCipher(key: SymmetricKey(size: .bits256))
        var sealed = try stranger.seal(payload: Self.plaintext, header32: header)
        sealed.replaceSubrange(0..<4, with: Self.cipher.tag(epochDay: Self.day))
        #expect(throws: LoopCipherError.authFailed) { try Self.cipher.open(sealed, header32: header, now: Self.now) }
    }

    @Test func tamperedCiphertextOrTagFails() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for index in 4..<sealed.count { // nonce, ciphertext, tag
            var tampered = sealed
            tampered[index] ^= 0x01
            #expect(throws: LoopCipherError.authFailed) { try Self.cipher.open(tampered, header32: header, now: Self.now) }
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
                try Self.cipher.open(sealed, header32: changed, now: Self.now)
            }
        }
    }

    @Test func relayHopsStillAuthenticate() throws {
        // A relay lowers ttl and re-encodes the header (new CRC); a
        // store-and-forward replay also sets the replayed flag.
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: Self.header(Self.envelope(ttl: 6)))
        let relayed = try Self.header(Self.envelope(ttl: 5))
        #expect(try Self.cipher.open(sealed, header32: relayed, now: Self.now) == Self.plaintext)
        let replayed = try Self.header(Self.envelope(ttl: 2, flags: Envelope.replayedFlag))
        #expect(try Self.cipher.open(sealed, header32: replayed, now: Self.now) == Self.plaintext)
    }

    @Test func malformedInputIsRejected() throws {
        let header = try Self.header(Self.envelope())
        let sealed = try Self.cipher.seal(payload: Self.plaintext, header32: header)
        for length in 0..<32 {
            #expect(throws: LoopCipherError.malformed) {
                try Self.cipher.open(sealed.prefix(length), header32: header, now: Self.now)
            }
        }
        #expect(LoopCipher.loopTag(of: Data([1, 2, 3])) == nil)
        #expect(throws: LoopCipherError.malformed) { try Self.cipher.open(sealed, header32: header.prefix(31), now: Self.now) }
        #expect(throws: LoopCipherError.malformed) { try Self.cipher.seal(payload: Self.plaintext, header32: Data(count: 33)) }
    }
}
