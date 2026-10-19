import CryptoKit
import EntercomCore
import Foundation

/// Why a sealed payload was refused. Every case means: drop the frame, count
/// it, don't relay it, don't let it touch the roster (spec §3).
public enum LoopCipherError: Error, Equatable, Sendable {
    /// The loop tag isn't ours: another loop's traffic. Rejected before any
    /// decryption is attempted.
    case foreignLoop
    /// Our loop tag but AES-GCM authentication failed: tampered, corrupted, a
    /// header changed in an authenticated field, or a 1-in-2^32 tag collision.
    case authFailed
    /// Too short to hold the 32 bytes of framing, or a header that isn't 32 B.
    case malformed
}

/// Seals and opens envelope payloads with the loop key (spec §3).
///
/// Sealed payload: `loopTag(4) · nonce(12) · ciphertext · tag(16)`, so 32
/// bytes of overhead per message. The 32-byte envelope header stays in the
/// clear (relays need ttl, msgId and sender) but is bound to the payload as
/// AES-GCM associated data, so a bystander can't splice a payload under
/// another sender or msgId.
///
/// The fields a relay legitimately rewrites are masked out of that AAD:
/// - `ttl` (byte 2), lowered at every hop;
/// - the header CRC (bytes 30–31), which covers ttl and so changes with it;
///   it is a pure function of the other bytes, so masking it loses nothing;
/// - the `replayedFlag` bit of `flags` (byte 3, bit 0), set by whichever node
///   replays a stored message (M2.2). All other flag bits stay authenticated.
///
/// Nonces are random 96-bit values. At walkie-talkie message rates the
/// birthday bound (~2^48 messages per key) is out of reach.
public struct LoopCipher: Sendable {
    public static let tagSize = 4
    public static let nonceSize = 12
    public static let macSize = 16
    /// Bytes a sealed payload adds to the plaintext.
    public static let overhead = tagSize + nonceSize + macSize

    private let key: SymmetricKey
    /// Lets a receiver reject other loops' frames without trying to decrypt.
    public let loopTag: Data

    public init(key: SymmetricKey) {
        self.key = key
        loopTag = Self.loopTag(for: key)
    }

    public init(loop: Loop) { self.init(key: loop.key) }

    /// First 4 bytes of HMAC-SHA256(key, "entercom-loop-tag"). Derived from
    /// the key rather than the loopId so the tag reveals nothing a bystander
    /// could link to an invite, and so it also travels in discovery (MPC
    /// info, BLE CTRL) without exposing the id.
    public static func loopTag(for key: SymmetricKey) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data("entercom-loop-tag".utf8), using: key)).prefix(tagSize)
    }

    /// The loop tag a sealed payload claims, or nil if it's too short.
    public static func loopTag(of sealed: Data) -> Data? {
        sealed.count >= overhead ? Data(sealed.prefix(tagSize)) : nil
    }

    /// - Parameter header32: the final 32-byte envelope header for this
    ///   message. Its payloadLen must already be `payload.count + overhead`,
    ///   since it is authenticated.
    public func seal(payload: Data, header32: Data) throws(LoopCipherError) -> Data {
        guard header32.count == Envelope.headerSize else { throw .malformed }
        do {
            let box = try AES.GCM.seal(payload, using: key, authenticating: Self.associatedData(header32))
            return loopTag + Data(box.nonce) + box.ciphertext + box.tag
        } catch {
            // Only fails for invalid key/nonce sizes, which the types rule out.
            throw .malformed
        }
    }

    /// The plaintext, or why the frame must be dropped.
    public func open(_ sealed: Data, header32: Data) throws(LoopCipherError) -> Data {
        guard header32.count == Envelope.headerSize, sealed.count >= Self.overhead else { throw .malformed }
        let bytes = Data(sealed) // rebase so indices start at 0
        guard safeCompare(bytes.prefix(Self.tagSize), loopTag) else { throw .foreignLoop }
        let nonceEnd = Self.tagSize + Self.nonceSize
        do {
            let box = try AES.GCM.SealedBox(
                nonce: AES.GCM.Nonce(data: bytes.subdata(in: Self.tagSize..<nonceEnd)),
                ciphertext: bytes.subdata(in: nonceEnd..<bytes.count - Self.macSize),
                tag: bytes.suffix(Self.macSize)
            )
            return try AES.GCM.open(box, using: key, authenticating: Self.associatedData(header32))
        } catch {
            throw .authFailed
        }
    }

    /// The header with the relay-mutable fields zeroed (see the type doc).
    static func associatedData(_ header32: Data) -> Data {
        var aad = Data(header32)
        aad[2] = 0
        aad[3] &= ~Envelope.replayedFlag
        aad[30] = 0
        aad[31] = 0
        return aad
    }
}
