import CryptoKit
import Foundation

/// Why a pairing step was refused.
public enum PairingError: Error, Equatable, Sendable {
    /// More than `PairingInviter.validity` since the code was shown; no new
    /// handshake can start.
    case expired
    /// `PairingInviter.maxFailedAttempts` handshakes were started; no new
    /// one can start. Show a new code.
    case locked
    /// The code already admitted someone; it never works twice.
    case used
    /// Another handshake is in flight on this code; try again once it ends
    /// (at most `PairingInviter.defaultPendingTimeout` later).
    case busy
    /// Wrong length or not a usable X25519 key.
    case malformed
    /// The other side didn't know the code, a message was tampered with, or
    /// it belongs to a different (or already finished) handshake.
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

    /// `a · b`: names this exact exchange. Keying on `a` alone would let a
    /// bystander who replays an overheard PAIR1 collide with the honest one.
    var id: Data { a + b }
}

/// The inviter's half of short-code pairing: holds the loop invite and gives
/// it to the first device that proves it knows the code.
///
/// Threat model: bystanders — nearby phones and people who glimpse the
/// screen — not targeted attackers. **This is not a formal PAKE** (SPAKE2,
/// CPace, OPAQUE): CryptoKit has none, and we take no third-party crypto. It
/// is ephemeral X25519 keyed with a PBKDF2 hash of the code:
/// - A passive listener can't open PAIR2: the invite is sealed under a key
///   that needs the ECDH secret. It can test code guesses offline against
///   the advertised 32-bit `pairingTag`, but each guess is a 600 000-round
///   PBKDF2 over a 2^60 space (and the tag alone can't confirm a guess:
///   ~2^28 codes share any tag). See `PairingSecret`.
/// - An active impostor must guess the code while it's live: 1 in 2^60 per
///   attempt, and only `maxFailedAttempts` attempts per code.
/// - An impostor who records its failed run can keep guessing offline (it
///   knows its own ECDH secret, so a guessed code can be checked against
///   PAIR2). Same cost per guess, for a code that dies in 10 minutes anyway.
///   Accepted for a code people can type; a real PAKE would remove this.
///   Documented in spec §2.
///
/// **State follows disclosure.** PAIR2 is where the invite leaves the
/// device, so that is what the state machine tracks:
/// - One handshake in flight per code. A PAIR1 while another session is
///   pending is refused with `.busy` (not charged); a pending session stops
///   blocking after `pendingTimeout` (an impostor with the wrong code never
///   sends PAIR3, so without a timeout it would hold the code forever).
///   Single use is therefore real: at most one device holds a decrypted
///   invite per code unless it times out first and a second one starts.
/// - Every PAIR1 that gets a PAIR2 is charged as a failed attempt up front,
///   and a correct PAIR3 is what clears it (by consuming the code). Charging
///   only on a bad PAIR3 would let an impostor collect unlimited PAIR2s to
///   attack offline by simply never answering.
/// - Locked and expired only stop *new* handshakes. A session that started
///   in time already holds the invite, so its PAIR3 is accepted whenever it
///   arrives, until a newer session replaces it: the fifth honest attempt
///   succeeds, and so does a PAIR3 a second after the 10 minutes. Only
///   `.used` and an unknown session reject a PAIR3.
///
/// A plain value: the caller owns the clock (`now:`) and serialises access.
public struct PairingInviter: Sendable {
    /// How long a code stays valid after it is shown.
    public static let validity: TimeInterval = 10 * 60
    public static let maxFailedAttempts = 5
    /// How long a pending handshake blocks a new PAIR1.
    public static let defaultPendingTimeout: TimeInterval = 15

    public enum Status: Equatable, Sendable {
        case open, used, locked, expired
    }

    private struct Pending: Sendable {
        let id: Data
        let startedAt: Date
    }

    private let invite: Data
    private let kc: SymmetricKey
    /// The code's tag (see `PairingSecret.pairingTag`).
    public let pairingTag: Data
    /// What to advertise while in pairing mode: `nonce · pairingTag`.
    public let advertisement: Data
    public let issuedAt: Date
    public let pendingTimeout: TimeInterval
    /// Attempts charged so far (see the type doc).
    public private(set) var failedAttempts = 0
    /// Devices this code admitted (a confirmed PAIR3): 0 or 1, since a code
    /// is single use. The inviter's L3 shows it ("1 JOINED") and the app
    /// adds it up across codes.
    public private(set) var joinedCount = 0
    private var used: Bool { joinedCount > 0 }
    private var pending: Pending?

    /// - Parameters:
    ///   - secret: derived from the code just shown and a fresh nonce
    ///     (`PairingSecret(code:nonce: PairingSecret.randomNonce())`).
    ///   - issuedAt: when the code was shown; it expires `validity` later.
    ///   - pendingTimeout: injectable for tests.
    public init(
        loop: Loop, secret: PairingSecret, issuedAt: Date, pendingTimeout: TimeInterval = defaultPendingTimeout
    ) {
        invite = LoopInvite.encode(loop)
        kc = secret.kc
        pairingTag = secret.pairingTag
        advertisement = secret.advertisement
        self.issuedAt = issuedAt
        self.pendingTimeout = pendingTimeout
    }

    /// Whether a new handshake could start now.
    public func status(now: Date) -> Status {
        if used { return .used }
        if failedAttempts >= Self.maxFailedAttempts { return .locked }
        if now.timeIntervalSince(issuedAt) >= Self.validity { return .expired }
        return .open
    }

    /// Whether a handshake is in flight and still blocking new ones.
    public func isBusy(now: Date) -> Bool {
        guard let pending else { return false }
        return now.timeIntervalSince(pending.startedAt) < pendingTimeout
    }

    /// Answers a PAIR1 with a PAIR2 and charges one attempt.
    /// - Parameter ephemeral: injectable for tests; fresh per handshake.
    public mutating func receivePair1(
        _ pair1: Data, now: Date, ephemeral: Curve25519.KeyAgreement.PrivateKey = .init()
    ) throws(PairingError) -> (pair2: Data, session: PairingSession) {
        switch status(now: now) {
        case .open: break
        case .used: throw .used
        case .locked: throw .locked
        case .expired: throw .expired
        }
        let a = Data(pair1)
        let joinerKey = try PairingCrypto.publicKey(a)
        guard !isBusy(now: now) else { throw .busy }
        guard let shared = try? ephemeral.sharedSecretFromKeyAgreement(with: joinerKey) else { throw .malformed }
        let b = ephemeral.publicKey.rawRepresentation
        let kp = PairingCrypto.sessionKey(shared: shared, kc: kc, a: a, b: b)
        guard let sealed = try? AES.GCM.seal(invite, using: kp).combined else { throw .malformed }

        let session = PairingSession(a: a, b: b, kp: kp)
        failedAttempts += 1
        pending = Pending(id: session.id, startedAt: now) // replaces a timed-out one
        return (b + sealed, session)
    }

    /// Checks the joiner's confirmation. On success the code is used up and
    /// `joinedCount` goes to 1; the caller can leave pairing mode.
    /// Fails only for `.used` or a session that isn't the current one (see
    /// the type doc): `now` is accepted for symmetry and logging.
    public mutating func receivePair3(_ pair3: Data, session: PairingSession, now: Date) throws(PairingError) {
        guard !used else { throw .used }
        guard let current = pending, safeCompare(current.id, session.id) else { throw .authFailed }
        // One PAIR3 per session: a wrong one ends it and frees the code.
        pending = nil
        guard HMAC<SHA256>.isValidAuthenticationCode(pair3, authenticating: PairingCrypto.pair3Label, using: session.kp)
        else { throw .authFailed }
        joinedCount += 1
    }
}

/// The joiner's half: built from the typed code and the nonce read from the
/// inviter's advertisement; sends PAIR1, opens PAIR2, answers with PAIR3.
/// Decrypting PAIR2 is the proof both sides knew the code.
///
/// `receivePair2` commits nothing. The app shows `loop.preview` ("JOIN
/// SUNDAY RIDE (RIDE)?", L4); on confirm it saves the loop and sends PAIR3
/// so the inviter can count the join and retire the code; on cancel it
/// drops both (the inviter's session times out and the code stays open).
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

    /// The loop from the invite (not saved: confirm `loop.preview` first),
    /// and the PAIR3 to send once the user confirms.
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

/// What the joiner is shown before committing to a loop (L4 confirm):
/// enough to recognise it, nothing secret.
public struct LoopPreview: Hashable, Sendable {
    public let name: String
    public let templateId: TemplateID
    public let keyLabels: [String]
    public let urgentLabel: String

    public init(_ loop: Loop) {
        name = loop.config.name
        templateId = loop.config.template.id
        keyLabels = loop.config.template.keys.map(\.label)
        urgentLabel = loop.config.template.keys.first(where: \.urgent)?.label ?? ""
    }

    /// "JOIN SUNDAY RIDE (RIDE)?"
    public var confirmPrompt: String { "JOIN \(name) (\(templateId.displayName))?" }
}

extension Loop {
    /// For the joiner's confirm screen.
    public var preview: LoopPreview { LoopPreview(self) }
}

extension TemplateID {
    /// Upper-case name as shown on the screens.
    public var displayName: String {
        switch self {
        case .ride: "RIDE"
        case .trek: "TREK"
        case .home: "HOME"
        case .custom: "CUSTOM"
        }
    }
}
