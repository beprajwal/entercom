import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// Seeded fuzzing of every decoder that sees untrusted bytes (QR, pasted
/// text, radio): random inputs and mutations of valid ones. The bar is no
/// crash, no trap, and only the decoder's own typed errors.
@Suite struct FuzzTests {
    static let cases = 10_000

    /// Random bytes, length 0..<maxLength.
    static func randomBytes(_ rng: inout SeededRNG, maxLength: Int) -> Data {
        Data((0..<Int.random(in: 0..<maxLength, using: &rng)).map { _ in UInt8.random(in: .min ... .max, using: &rng) })
    }

    /// `base` with 1–4 random edits: flip a bit, overwrite, insert, delete,
    /// truncate or append.
    static func mutate(_ base: Data, _ rng: inout SeededRNG) -> Data {
        var bytes = [UInt8](base)
        for _ in 0..<Int.random(in: 1...4, using: &rng) {
            let index = bytes.isEmpty ? 0 : Int.random(in: 0..<bytes.count, using: &rng)
            switch Int.random(in: 0..<6, using: &rng) {
            case 0 where !bytes.isEmpty: bytes[index] ^= 1 << UInt8.random(in: 0..<8, using: &rng)
            case 1 where !bytes.isEmpty: bytes[index] = UInt8.random(in: .min ... .max, using: &rng)
            case 2: bytes.insert(UInt8.random(in: .min ... .max, using: &rng), at: index)
            case 3 where !bytes.isEmpty: bytes.remove(at: index)
            case 4: bytes = Array(bytes.prefix(index))
            default: bytes.append(UInt8.random(in: .min ... .max, using: &rng))
            }
        }
        return Data(bytes)
    }

    /// Half random, half mutated `valid`.
    static func inputs(seed: UInt64, valid: Data, maxLength: Int = 256) -> [Data] {
        var rng = SeededRNG(state: seed)
        return (0..<cases).map { i in
            i.isMultiple(of: 2) ? randomBytes(&rng, maxLength: maxLength) : mutate(valid, &rng)
        }
    }

    @Test func inviteDecoder() {
        var accepted = 0
        for input in Self.inputs(seed: 1, valid: LoopInvite.encode(Fixtures.loop)) {
            do {
                let loop = try LoopInvite.decode(input)
                accepted += 1
                // Anything accepted is a valid loop that round-trips.
                #expect(try LoopInvite.decode(LoopInvite.encode(loop)) == loop)
            } catch {
                _ = error as LoopDecodeError
            }
        }
        #expect(accepted < Self.cases)
    }

    @Test func inviteTextDecoder() {
        var rng = SeededRNG(state: 2)
        let valid = LoopInvite.url(for: Fixtures.loop).absoluteString
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_+/= \n:éß🚲\u{0}")
        for i in 0..<Self.cases {
            let text: String
            if i.isMultiple(of: 2) {
                text = String((0..<Int.random(in: 0..<200, using: &rng)).map { _ in alphabet.randomElement(using: &rng)! })
            } else {
                text = String(decoding: Self.mutate(Data(valid.utf8), &rng), as: UTF8.self)
            }
            do { _ = try LoopInvite.decode(text: text) } catch { _ = error as LoopDecodeError }
            if let url = URL(string: text) {
                do { _ = try LoopInvite.decode(url: url) } catch { _ = error as LoopDecodeError }
            }
        }
    }

    @Test func base64URLDecoder() {
        var rng = SeededRNG(state: 3)
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_+/=. é🚲")
        for _ in 0..<Self.cases {
            let text = String((0..<Int.random(in: 0..<64, using: &rng)).map { _ in alphabet.randomElement(using: &rng)! })
            if let data = Base64URL.decode(text) {
                // Whatever decodes re-encodes to a decodable string of the same bytes.
                #expect(Base64URL.decode(Base64URL.encode(data)) == data)
            }
        }
    }

    @Test func loopConfigMessageDecoder() {
        for input in Self.inputs(seed: 4, valid: LoopConfigMessage.payload(Fixtures.config())) {
            do {
                let config = try LoopConfigMessage.decode(input)
                #expect(try LoopConfigMessage.decode(LoopConfigMessage.payload(config)) == config)
            } catch {
                _ = error as LoopDecodeError
            }
        }
    }

    @Test func textPresetDecoder() {
        for input in Self.inputs(seed: 5, valid: TextPreset(label: "HAZARD", urgent: true).payload, maxLength: 24) {
            do {
                let preset = try TextPreset.decode(input)
                #expect(preset.label.utf8.count <= TextPreset.maxLabelBytes)
            } catch {
                _ = error as PayloadError
            }
        }
    }

    @Test func joinerReceivePair2() throws {
        let secret = PairingSecret(code: PairingCode("K7QM-4XRD-P2AB")!, nonce: Data(count: 8), iterations: 1000)
        var inviter = PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: Date(timeIntervalSince1970: 0))
        let joiner = PairingJoiner(secret: secret)
        let (pair2, _) = try inviter.receivePair1(joiner.pair1, now: Date(timeIntervalSince1970: 0))
        var opened = 0
        for input in Self.inputs(seed: 6, valid: pair2, maxLength: 260) {
            do {
                _ = try joiner.receivePair2(input)
                // A mutation can cancel itself out (overwrite with the same
                // byte); only the genuine PAIR2 may open.
                if input != pair2 { opened += 1 }
            } catch {
                _ = error as PairingError
            }
        }
        #expect(opened == 0)
    }

    @Test func inviterReceivePair1() {
        let secret = PairingSecret(code: PairingCode("K7QM-4XRD-P2AB")!, nonce: Data(count: 8), iterations: 1000)
        let template = PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: Date(timeIntervalSince1970: 0))
        let valid = PairingJoiner(secret: secret).pair1
        for input in Self.inputs(seed: 7, valid: valid, maxLength: 64) {
            var inviter = template // fresh state: no lock-out or busy masking later cases
            do {
                let (pair2, session) = try inviter.receivePair1(input, now: Date(timeIntervalSince1970: 1))
                #expect(input.count == 32)
                #expect(pair2.count > 32 && session.a == input)
            } catch {
                _ = error as PairingError
                #expect(inviter.failedAttempts == 0) // rejected input is never charged
            }
        }
    }

    @Test func cipherOpen() throws {
        let cipher = LoopCipher(key: Fixtures.key)
        let now = Date(timeIntervalSince1970: 1_760_000_000)
        let header = try LoopCipherTests.header(LoopCipherTests.envelope())
        let sealed = try cipher.seal(payload: LoopCipherTests.plaintext, header32: header)
        var opened = 0
        var rng = SeededRNG(state: 8)
        for input in Self.inputs(seed: 9, valid: sealed, maxLength: 80) {
            let h = rng.next().isMultiple(of: 4) ? Self.mutate(header, &rng) : header
            do {
                _ = try cipher.open(input, header32: h, now: now)
                // Only the genuine frame may open: same sealed bytes, and a
                // header equal in every authenticated bit (a mutation that
                // only touched ttl, the CRC or the replayed bit is fine).
                let genuine = input == sealed && h.count == header.count
                    && LoopCipher.associatedData(h) == LoopCipher.associatedData(header)
                if !genuine { opened += 1 }
            } catch {
                _ = error as LoopCipherError
            }
        }
        #expect(opened == 0)
    }

    @Test func clearingTheReplayedBitStillOpens() throws {
        // The replayed bit is masked out of the AAD in both directions: a
        // copy sealed by a replaying node (bit set) opens with it cleared,
        // as well as the reverse (relayHopsStillAuthenticate).
        let cipher = LoopCipherTests.cipher
        let now = LoopCipherTests.now
        let replayedHeader = try LoopCipherTests.header(LoopCipherTests.envelope(flags: Envelope.replayedFlag))
        let sealed = try cipher.seal(payload: LoopCipherTests.plaintext, header32: replayedHeader)
        let cleared = try LoopCipherTests.header(LoopCipherTests.envelope(flags: 0))
        #expect(replayedHeader[3] & Envelope.replayedFlag != 0)
        #expect(cleared[3] & Envelope.replayedFlag == 0)
        #expect(try cipher.open(sealed, header32: cleared, now: now) == LoopCipherTests.plaintext)
        #expect(try cipher.open(sealed, header32: replayedHeader, now: now) == LoopCipherTests.plaintext)
    }
}
