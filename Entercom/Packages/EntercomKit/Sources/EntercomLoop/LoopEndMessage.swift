import CryptoKit
import EntercomCore
import Foundation

/// "End for everyone" (M3.1 spec §8): envelope type 7, reliable — acked,
/// stored and replayed like presets and configs, so a member who was out
/// of range still gets it from whoever carries it.
///
/// Payload (sealed like every payload): `loopId(16) · endedAt(8, ms since
/// 1970, big-endian) · signature(64)`, the signature an Ed25519 signature by
/// the starter's signing key over `"entercom-loop-end" · loopId · endedAt`.
///
/// Why a signature when the loop key already authenticates the frame: every
/// member holds the loop key, so any member could seal an "end". Only the
/// starter's phone holds the signing key, and every member got its public
/// half in the invite, so a member can't end the loop for the others.
public enum LoopEndMessage {
    public static let rawType: UInt8 = 7
    public static let signatureSize = 64
    public static let payloadSize = LoopID.size + 8 + signatureSize
    static let domain = Data("entercom-loop-end".utf8)

    /// The bytes the starter signs.
    public static func signedBytes(loopId: LoopID, endedAtMillis: UInt64) -> Data {
        var w = WireWriter()
        w.bytes(domain)
        w.bytes(loopId.bytes)
        w.u64(endedAtMillis)
        return w.data
    }

    /// The end message for `loop`, signed with its signing key: only the
    /// starter's phone can make one.
    public static func payload(ending loop: Loop, at endedAt: Date) throws(LoopEndError) -> Data {
        guard let signingKey = loop.signingKey else { throw .notStarter }
        let millis = LoopStarter.millis(endedAt)
        guard let signature = try? signingKey.signature(for: signedBytes(loopId: loop.loopId, endedAtMillis: millis)) else {
            throw .signingFailed
        }
        var w = WireWriter()
        w.bytes(loop.loopId.bytes)
        w.u64(millis)
        w.bytes(signature)
        return w.data
    }
}

/// A verified end: the starter ended `loopId` at `endedAt`.
public struct LoopEnd: Hashable, Sendable {
    public let loopId: LoopID
    public let endedAt: Date
    /// The starter's name from the invite.
    public let endedBy: String
}

/// Why this phone couldn't make an end message.
public enum LoopEndError: Error, Equatable, Sendable {
    /// Only the starter's phone (holding the signing key) can end a loop.
    case notStarter
    case signingFailed
}

/// Why a received end message was dropped (and counted).
public enum LoopEndRejection: Error, Equatable, Sendable {
    /// Not `loopId · endedAt · signature` of the right length.
    case malformed
    /// The loop has no starter on record (joined with a v1 invite): nobody
    /// can end it, members can only leave.
    case noStarter
    /// Names another loop.
    case wrongLoop
    /// Not signed by the starter's key (forged by a member, tampered, or
    /// unsigned).
    case badSignature
}

extension Loop {
    /// Checks a received end message against the starter's public key from
    /// the invite.
    public func verifyEnd(_ payload: Data) throws(LoopEndRejection) -> LoopEnd {
        guard payload.count == LoopEndMessage.payloadSize else { throw .malformed }
        guard let starter else { throw .noStarter }
        var r = WireReader(payload)
        guard let id = try? r.bytes(LoopID.size), let millis = try? r.u64(),
              let signature = try? r.bytes(LoopEndMessage.signatureSize), let loopId = LoopID(id) else { throw .malformed }
        guard loopId == self.loopId else { throw .wrongLoop }
        let signed = LoopEndMessage.signedBytes(loopId: loopId, endedAtMillis: millis)
        guard starter.verifyingKey.isValidSignature(signature, for: signed) else { throw .badSignature }
        return LoopEnd(
            loopId: loopId, endedAt: Date(timeIntervalSince1970: TimeInterval(millis) / 1000), endedBy: starter.name
        )
    }
}
