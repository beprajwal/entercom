import CryptoKit
import EntercomCore
import Foundation

/// Why a sealed payload was refused: Core's `PayloadSealError`, so
/// `Messenger` can count drops by reason without knowing about CryptoKit.
/// Every case means: drop the frame, count it, don't relay it, don't let it
/// touch the roster (spec §3).
public typealias LoopCipherError = PayloadSealError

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
/// **Keys.** The loop key is a root key: AES-GCM uses `encKey` and loop
/// tags use `tagKey`, both HKDF-SHA256 outputs with distinct labels, so the
/// value broadcast in discovery is never computed with the encryption key.
///
/// **Freshness.** The header timestamp (bytes 20–27, ms since 1970) is
/// authenticated, so `open` rejects frames stamped more than `maxAge` ago or
/// `maxFutureSkew` ahead (`.stale`). Core's dedup remembers a msgId for
/// 17 min after first sight (`Messenger.dedupRetention`): longer than the
/// most a frame stays openable from then (`maxAge` + `maxFutureSkew` = 16
/// min, for one stamped 2 min ahead), so a captured frame replayed later is
/// either still remembered by dedup or too old to open (spec §3). Core also
/// drops non-reliable frames past its own 2-min live window, whatever this
/// window allows.
///
/// **Nonces** are random 96-bit values, and every loop member encrypts under
/// the same key. NIST SP 800-38D caps random-nonce GCM at 2^32 messages per
/// key (collision probability ≤ 2^-32); a loop of walkie-talkies sending a
/// few messages a second together would need decades to get near it.
public struct LoopCipher: PayloadSealer {
    public static let tagSize = 4
    public static let nonceSize = 12
    public static let macSize = 16
    /// Bytes a sealed payload adds to the plaintext.
    public static let overhead = tagSize + nonceSize + macSize
    /// With `maxFutureSkew`, inside Core's 17-minute dedup memory.
    public static let defaultMaxAge: TimeInterval = 14 * 60
    public static let maxFutureSkew: TimeInterval = 2 * 60

    static let encLabel = Data("entercom-enc-v1".utf8)
    static let tagLabel = Data("entercom-tag-v1".utf8)
    static let loopTagLabel = Data("entercom-loop-tag".utf8)
    static let secondsPerDay: TimeInterval = 86_400

    private let encKey: SymmetricKey
    private let tagKey: SymmetricKey
    /// Oldest authenticated timestamp `open` accepts.
    public let maxAge: TimeInterval

    /// - Parameters:
    ///   - key: the loop's root key (the one in the invite).
    ///   - maxAge: injectable for tests and for integration tuning.
    public init(key: SymmetricKey, maxAge: TimeInterval = defaultMaxAge) {
        encKey = Self.encryptionKey(for: key)
        tagKey = Self.tagKey(for: key)
        self.maxAge = maxAge
    }

    public init(loop: Loop, maxAge: TimeInterval = defaultMaxAge) { self.init(key: loop.key, maxAge: maxAge) }

    /// `HKDF-SHA256(loopKey, salt: empty, info: "entercom-enc-v1")`, 32 B.
    static func encryptionKey(for root: SymmetricKey) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: root, info: encLabel, outputByteCount: 32)
    }

    /// `HKDF-SHA256(loopKey, salt: empty, info: "entercom-tag-v1")`, 32 B.
    static func tagKey(for root: SymmetricKey) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: root, info: tagLabel, outputByteCount: 32)
    }

    /// Whole UTC days since 1970 (negative dates clamp to 0).
    public static func epochDay(_ date: Date) -> UInt32 {
        UInt32(clamping: Int64((date.timeIntervalSince1970 / secondsPerDay).rounded(.down)))
    }

    /// First 4 bytes of `HMAC-SHA256(tagKey, "entercom-loop-tag" · day)`,
    /// `day` as a big-endian UInt32. Derived from a key rather than the
    /// loopId so it reveals nothing linkable to an invite, and rotated daily
    /// so a bystander can't follow one loop's tag across days.
    public func tag(epochDay day: UInt32) -> Data {
        var message = Self.loopTagLabel
        withUnsafeBytes(of: day.bigEndian) { message.append(contentsOf: $0) }
        return Data(HMAC<SHA256>.authenticationCode(for: message, using: tagKey)).prefix(Self.tagSize)
    }

    /// The tags `open` accepts at `now`: today's, yesterday's and
    /// tomorrow's (clock skew around midnight), today's first. Transports
    /// advertise the first (MPC discovery, BLE CTRL) and accept any.
    public func currentTags(now: Date) -> [Data] {
        let day = Self.epochDay(now)
        return [tag(epochDay: day), tag(epochDay: day &- 1), tag(epochDay: day &+ 1)]
    }

    /// `currentTags(now:)` as big-endian words, for the radios (BLE CTRL,
    /// MPC discovery info): today's first.
    public func tags(now: Date) -> [UInt32] {
        currentTags(now: now).map { $0.reduce(UInt32(0)) { $0 << 8 | UInt32($1) } }
    }

    /// `PayloadSealer`: the bytes `seal` adds.
    public var overhead: Int { Self.overhead }

    /// The loop tag a sealed payload claims, or nil if it's too short.
    public static func loopTag(of sealed: Data) -> Data? {
        sealed.count >= overhead ? Data(sealed.prefix(tagSize)) : nil
    }

    /// The header's timestamp (bytes 20–27, big-endian ms since 1970).
    static func timestamp(_ header32: Data) -> Date {
        let ms = Data(header32).subdata(in: 20..<28).reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        return Date(timeIntervalSince1970: TimeInterval(ms) / 1000)
    }

    /// - Parameter header32: the final 32-byte envelope header for this
    ///   message. Its payloadLen must already be `payload.count + overhead`,
    ///   since it is authenticated. The loop tag is the one for the day of
    ///   its timestamp.
    public func seal(payload: Data, header32: Data) throws(LoopCipherError) -> Data {
        try seal(payload: payload, header32: header32, nonce: AES.GCM.Nonce())
    }

    /// `seal` with an explicit nonce: the golden vectors pin exact bytes
    /// (android spec §3). Never reuse a nonce outside tests.
    func seal(payload: Data, header32: Data, nonce: AES.GCM.Nonce) throws(LoopCipherError) -> Data {
        guard header32.count == Envelope.headerSize else { throw .malformed }
        do {
            let box = try AES.GCM.seal(payload, using: encKey, nonce: nonce, authenticating: Self.associatedData(header32))
            return tag(epochDay: Self.epochDay(Self.timestamp(header32))) + Data(box.nonce) + box.ciphertext + box.tag
        } catch {
            // Only fails for invalid key/nonce sizes, which the types rule out.
            throw .malformed
        }
    }

    /// The plaintext, or why the frame must be dropped.
    /// - Parameter now: the receiver's clock, for the loop tag epoch and the
    ///   freshness window.
    public func open(_ sealed: Data, header32: Data, now: Date) throws(LoopCipherError) -> Data {
        guard header32.count == Envelope.headerSize, sealed.count >= Self.overhead else { throw .malformed }
        let bytes = Data(sealed) // rebase so indices start at 0
        let claimed = bytes.prefix(Self.tagSize)
        guard currentTags(now: now).contains(where: { safeCompare(claimed, $0) }) else { throw .foreignLoop }
        let nonceEnd = Self.tagSize + Self.nonceSize
        let plaintext: Data
        do {
            let box = try AES.GCM.SealedBox(
                nonce: AES.GCM.Nonce(data: bytes.subdata(in: Self.tagSize..<nonceEnd)),
                ciphertext: bytes.subdata(in: nonceEnd..<bytes.count - Self.macSize),
                tag: bytes.suffix(Self.macSize)
            )
            plaintext = try AES.GCM.open(box, using: encKey, authenticating: Self.associatedData(header32))
        } catch {
            throw .authFailed
        }
        // Checked after authentication, so `.stale` means an authentic but
        // old (or far-future) frame, i.e. a replay, not noise.
        let age = now.timeIntervalSince(Self.timestamp(header32))
        guard age <= maxAge, -age <= Self.maxFutureSkew else { throw .stale }
        return plaintext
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
