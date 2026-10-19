import Foundation

/// Why a sealed payload was refused. Every case means the same to
/// `Messenger`: drop the frame, count it under its reason, don't relay it,
/// don't let it touch the roster or dedup (M3 spec §3).
public enum PayloadSealError: Error, Hashable, Sendable {
    /// Not our loop's tag (for yesterday, today or tomorrow): another loop's
    /// traffic, rejected before any decryption.
    case foreignLoop
    /// Our loop tag but authentication failed: tampered, corrupted, or a
    /// header changed in an authenticated field.
    case authFailed
    /// Too short to hold the sealing overhead (e.g. an unsealed M2 frame),
    /// or a header that isn't 32 bytes.
    case malformed
    /// Authentic, but its authenticated timestamp is outside the freshness
    /// window: a replay of an old frame, or a sender whose clock is far off.
    case stale
}

/// Seals and opens envelope payloads for one loop. `Messenger` takes one
/// (nil = plaintext, as in M1/M2) so Core stays free of CryptoKit: the
/// implementation is `LoopCipher` in EntercomLoop.
///
/// Contract with `Messenger`:
/// - `seal` gets the final 32-byte header, whose payloadLen is already
///   `payload.count + overhead`, and returns exactly that many bytes.
/// - `open` must accept the frame after relays changed `ttl`, the header
///   CRC and `Envelope.replayedFlag` (and nothing else).
/// - `tags(now:)` are the loop tags a radio advertises (first) and accepts
///   (any) at `now`.
public protocol PayloadSealer: Sendable {
    /// Bytes `seal` adds to a payload.
    var overhead: Int { get }
    func seal(payload: Data, header32: Data) throws(PayloadSealError) -> Data
    func open(_ sealed: Data, header32: Data, now: Date) throws(PayloadSealError) -> Data
    /// The loop tags valid at `now`, the one to advertise first.
    func tags(now: Date) -> [UInt32]
}
