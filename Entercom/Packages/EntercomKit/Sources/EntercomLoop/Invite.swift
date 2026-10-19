import CryptoKit
import EntercomCore
import Foundation

/// A loop invite: everything a phone needs to join, key included. Shown as a
/// QR (`entercom://join/<base64url>`), pasted as text on a Mac, or sent
/// inside a short-code pairing handshake (see `PairingInviter`).
///
/// Binary layout (spec §2), big-endian:
/// `version(1)=1 · loopId(16) · key(32) · configVersion(4) · editor(8) ·
/// nameLen(1) · name · template(1) · 6 × (flags(1) · len(1) · label)`.
///
/// Version 2 (M3.1 spec §8) adds the starter after the key:
/// `version(1)=2 · loopId(16) · key(32) · starterKey(32) · starterNode(8) ·
/// startedAt(8, ms since 1970) · starterNameLen(1) · starterName ·` then the
/// same config tail. The starter's *public* key only: the signing key never
/// leaves the starter's phone. A loop without a starter (joined with a v1
/// invite) is still encoded as v1; both versions decode.
///
/// Anyone holding an invite is in the loop (threat model: bystanders). A
/// leaked invite means leave and start a new loop.
public enum LoopInvite {
    /// The version written for a loop with a starter.
    public static let version: UInt8 = 2
    /// The M3 format: no starter.
    public static let versionWithoutStarter: UInt8 = 1
    public static let urlPrefix = "entercom://join/"

    public static func encode(_ loop: Loop) -> Data {
        var w = WireWriter()
        w.u8(loop.starter == nil ? versionWithoutStarter : version)
        w.bytes(loop.loopId.bytes)
        w.bytes(loop.keyData)
        if let starter = loop.starter {
            w.bytes(starter.publicKey)
            w.u64(starter.nodeId.raw)
            w.u64(starter.startedAtMillis)
            w.shortString(starter.name)
        }
        ConfigWire.write(loop.config, to: &w)
        return w.data
    }

    /// Strict: unknown version, truncation, trailing bytes and invalid
    /// templates are all rejected, since a half-understood invite would put
    /// the joiner in a loop whose keys don't match everyone else's.
    public static func decode(_ data: Data) throws(LoopDecodeError) -> Loop {
        var r = WireReader(data)
        let v = try r.u8()
        guard v == version || v == versionWithoutStarter else { throw .unsupportedVersion(v) }
        let loopId = LoopID(try r.bytes(LoopID.size))!
        let key = SymmetricKey(data: try r.bytes(Loop.keySize))
        var starter: LoopStarter?
        if v == version {
            let publicKey = try r.bytes(LoopStarter.publicKeySize)
            let node = NodeID(try r.u64())
            let startedAt = Date(timeIntervalSince1970: TimeInterval(try r.u64()) / 1000)
            let name = try r.shortString()
            do throws(LoopModelError) {
                starter = try LoopStarter(publicKey: publicKey, nodeId: node, name: name, startedAt: startedAt)
            } catch {
                throw .invalidConfig(error)
            }
        }
        let config = try ConfigWire.read(from: &r)
        try r.finish()
        return Loop(loopId: loopId, key: key, config: config, starter: starter)
    }

    /// The QR contents.
    public static func url(for loop: Loop) -> URL {
        URL(string: urlPrefix + Base64URL.encode(encode(loop)))!
    }

    public static func decode(url: URL) throws(LoopDecodeError) -> Loop {
        guard url.scheme == "entercom", url.host == "join" else { throw .notAnInvite }
        return try decode(text: url.absoluteString)
    }

    /// Pasted text: the full URL or just its base64url part, surrounding
    /// whitespace ignored.
    public static func decode(text: String) throws(LoopDecodeError) -> Loop {
        var payload = Substring(text.trimmingCharacters(in: .whitespacesAndNewlines))
        if payload.hasPrefix(urlPrefix) { payload = payload.dropFirst(urlPrefix.count) }
        guard let data = Base64URL.decode(String(payload)) else { throw .notAnInvite }
        return try decode(data)
    }
}

/// RFC 4648 §5 base64url without padding: URL-safe and as short as base64
/// gets, which keeps the QR at a low version (bigger modules, easier scans).
public enum Base64URL {
    public static func encode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// Nil for characters outside the alphabet or an impossible length.
    public static func decode(_ text: String) -> Data? {
        guard text.count % 4 != 1 else { return nil }
        var base64 = text
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        base64 += String(repeating: "=", count: (4 - base64.count % 4) % 4)
        return Data(base64Encoded: base64)
    }
}
