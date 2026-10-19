import CryptoKit
import Foundation

/// Why a pairing step was refused.
public enum PairingError: Error, Equatable, Sendable {
    /// More than `PairingInviter.validity` since the code was shown.
    case expired
    /// `PairingInviter.maxFailedAttempts` attempts failed; show a new code.
    case locked
    /// The code already admitted someone; it never works twice.
    case used
    /// Wrong length or not a usable X25519 key.
    case malformed
    /// The other side didn't know the code, a message was tampered with, or
    /// it belongs to a different handshake.
    case authFailed
}

/// Messages (spec §2), sent by any transport that can carry a few bytes
/// each way between two phones:
/// - `PAIR1` joiner → inviter: ephemeral X25519 public key A (32 B).
/// - `PAIR2` inviter → joiner: ephemeral public key B (32 B) ·
///   AES-GCM(Kp, invite) as `nonce(12) · ciphertext · tag(16)`.
/// - `PAIR3` joiner → inviter: HMAC-SHA256(Kp, "ok") (32 B).
///
/// `Kp = HKDF-SHA256(ikm: X25519(a, B), salt: Kc, info: "entercom-pair" · A · B)`.
enum PairingCrypto {
    static let publicKeySize = 32
    static let pair3Label = Data("ok".utf8)

    /// Both ephemeral keys go into `info`, in joiner-then-inviter order, so
    /// Kp is bound to this exact exchange: a relay that swaps either key, or
    /// a confused peer that mixes up roles, derives a different key.
    static func sessionKey(shared: SharedSecret, kc: SymmetricKey, a: Data, b: Data) -> SymmetricKey {
        let salt = kc.withUnsafeBytes { Data($0) }
        return shared.hkdfDerivedSymmetricKey(
            using: SHA256.self, salt: salt, sharedInfo: Data("entercom-pair".utf8) + a + b, outputByteCount: 32
        )
    }

    static func confirmation(_ kp: SymmetricKey) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: pair3Label, using: kp))
    }

    static func publicKey(_ raw: Data) throws(PairingError) -> Curve25519.KeyAgreement.PublicKey {
        guard raw.count == publicKeySize,
              let key = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: raw) else { throw .malformed }
        return key
    }
}

/// One in-flight handshake on the inviter's side, returned with its PAIR2.
/// The transport keeps it with the link it came from and hands it back
/// with that link's PAIR3.
public struct PairingSession: Sendable {
    /// The joiner's ephemeral public key (PAIR1).
    public let a: Data
    /// The inviter's ephemeral public key (first half of PAIR2).
    public let b: Data
    let kp: SymmetricKey
}

/// The inviter's half of short-code pairing: holds the loop invite and gives
/// it to the first device that proves it knows the code.
///
/// Threat model: bystanders — nearby phones and people who glimpse the
/// screen — not targeted attackers. **This is not a formal PAKE** (SPAKE2,
/// CPace, OPAQUE): CryptoKit has none, and we take no third-party crypto. It
/// is ephemeral X25519 keyed with a PBKDF2 hash of the code:
/// - A passive listener learns nothing: the invite is sealed under a key that
///   needs the ECDH secret.
/// - An active impostor must guess the code while it's live: 1 in 2^60 per
///   attempt, and only `maxFailedAttempts` attempts per code.
/// - An impostor who records its failed run can keep guessing offline (it
///   knows its own ECDH secret, so a guessed code can be checked against
///   PAIR2). Each guess costs a 600 000-iteration PBKDF2, over a 2^60 space,
///   for a code that dies in 10 minutes anyway. Accepted for a code people
///   can type; a real PAKE would remove this. Documented in spec §2.
///
/// Every PAIR1 is charged as a failed attempt up front, and a correct PAIR3
/// is what clears it (by consuming the code). Charging only on a bad PAIR3
/// would let an impostor collect unlimited PAIR2s to attack offline by
/// simply never answering. The cost: a nearby phone can lock the code by
/// spamming PAIR1s, and five interrupted honest tries do the same; the fix
/// for both is a new code.
///
/// A plain value: the caller owns the clock (`now:`) and serialises access.
public struct PairingInviter: Sendable {
    /// How long a code stays valid after it is shown.
    public static let validity: TimeInterval = 10 * 60
    public static let maxFailedAttempts = 5

    public enum Status: Equatable, Sendable {
        case open, used, locked, expired
    }

    private let invite: Data
    private let kc: SymmetricKey
    /// To advertise while in pairing mode (see `PairingSecret.pairingTag`).
    public let pairingTag: Data
    public let issuedAt: Date
    /// Attempts charged so far (see the type doc).
    public private(set) var failedAttempts = 0
    private var used = false
    private var openSessions: Set<Data> = []

    /// - Parameters:
    ///   - secret: derived from the code just shown (`PairingSecret(code:)`).
    ///   - issuedAt: when the code was shown; it expires `validity` later.
    public init(loop: Loop, secret: PairingSecret, issuedAt: Date) {
        invite = LoopInvite.encode(loop)
        kc = secret.kc
        pairingTag = secret.pairingTag
        self.issuedAt = issuedAt
    }

    public func status(now: Date) -> Status {
        if used { return .used }
        if failedAttempts >= Self.maxFailedAttempts { return .locked }
        if now.timeIntervalSince(issuedAt) >= Self.validity { return .expired }
        return .open
    }

    private func requireOpen(now: Date) throws(PairingError) {
        switch status(now: now) {
        case .open: return
        case .used: throw .used
        case .locked: throw .locked
        case .expired: throw .expired
        }
    }

    /// Answers a PAIR1 with a PAIR2 and charges one attempt.
    /// - Parameter ephemeral: injectable for tests; fresh per handshake.
    public mutating func receivePair1(
        _ pair1: Data, now: Date, ephemeral: Curve25519.KeyAgreement.PrivateKey = .init()
    ) throws(PairingError) -> (pair2: Data, session: PairingSession) {
        try requireOpen(now: now)
        let a = Data(pair1)
        let joinerKey = try PairingCrypto.publicKey(a)
        guard let shared = try? ephemeral.sharedSecretFromKeyAgreement(with: joinerKey) else { throw .malformed }
        let b = ephemeral.publicKey.rawRepresentation
        let kp = PairingCrypto.sessionKey(shared: shared, kc: kc, a: a, b: b)
        guard let sealed = try? AES.GCM.seal(invite, using: kp).combined else { throw .malformed }

        failedAttempts += 1
        openSessions.insert(a)
        return (b + sealed, PairingSession(a: a, b: b, kp: kp))
    }

    /// Checks the joiner's confirmation. On success the code is used up and
    /// the joiner has the loop; the caller can leave pairing mode.
    public mutating func receivePair3(_ pair3: Data, session: PairingSession, now: Date) throws(PairingError) {
        try requireOpen(now: now)
        // One PAIR3 per session: a wrong guess ends it.
        guard openSessions.remove(session.a) != nil,
              HMAC<SHA256>.isValidAuthenticationCode(pair3, authenticating: PairingCrypto.pair3Label, using: session.kp)
        else { throw .authFailed }
        used = true
        openSessions.removeAll()
    }
}

/// The joiner's half: built from the typed code, sends PAIR1, opens PAIR2,
/// answers with PAIR3. Decrypting PAIR2 is the proof both sides knew the
/// code; the joiner then stores the loop and sends PAIR3 so the inviter can
/// retire the code.
public struct PairingJoiner: Sendable {
    private let kc: SymmetricKey
    private let ephemeral: Curve25519.KeyAgreement.PrivateKey

    /// - Parameter ephemeral: injectable for tests; fresh per attempt.
    public init(secret: PairingSecret, ephemeral: Curve25519.KeyAgreement.PrivateKey = .init()) {
        kc = secret.kc
        self.ephemeral = ephemeral
    }

    /// PAIR1: the ephemeral public key A. Send it once the transport has
    /// found a peer advertising this code's `PairingSecret.pairingTag`.
    public var pair1: Data { ephemeral.publicKey.rawRepresentation }

    /// The loop from the invite, and the PAIR3 to send back.
    public func receivePair2(_ pair2: Data) throws(PairingError) -> (loop: Loop, pair3: Data) {
        let bytes = Data(pair2)
        guard bytes.count >= PairingCrypto.publicKeySize + 12 + 16 else { throw .malformed }
        let b = bytes.prefix(PairingCrypto.publicKeySize)
        let inviterKey = try PairingCrypto.publicKey(b)
        guard let shared = try? ephemeral.sharedSecretFromKeyAgreement(with: inviterKey) else { throw .malformed }
        let kp = PairingCrypto.sessionKey(shared: shared, kc: kc, a: pair1, b: b)
        let plaintext: Data
        do {
            let box = try AES.GCM.SealedBox(combined: bytes.dropFirst(PairingCrypto.publicKeySize))
            plaintext = try AES.GCM.open(box, using: kp)
        } catch {
            throw .authFailed
        }
        // Authenticated, so it came from the inviter; a bad invite is a bug
        // or version skew, not an attack.
        guard let loop = try? LoopInvite.decode(plaintext) else { throw .malformed }
        return (loop, PairingCrypto.confirmation(kp))
    }
}
