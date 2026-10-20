import EntercomCore
import Foundation

/// Why bytes from a QR, a pasted code or the radio didn't decode into a loop,
/// a config or a preset. Untrusted input always fails with one of these,
/// never a crash.
public enum LoopDecodeError: Error, Equatable, Sendable {
    case unsupportedVersion(UInt8)
    /// The input ended mid-field.
    case truncated
    /// Bytes left over after the last field: a different or corrupted format.
    case trailingBytes
    case invalidUTF8
    case unknownTemplate(UInt8)
    /// Well-formed bytes describing an invalid loop (e.g. two urgent keys).
    case invalidConfig(LoopModelError)
    /// The text or URL isn't an `entercom://join/` invite.
    case notAnInvite
}

/// Big-endian writer. EntercomCore's `ByteWriter` is internal to Core, and
/// Core is not ours to change in this milestone slice, so the loop formats
/// carry this small twin.
struct WireWriter {
    private(set) var data = Data()

    mutating func u8(_ v: UInt8) { data.append(v) }
    mutating func u32(_ v: UInt32) { withUnsafeBytes(of: v.bigEndian) { data.append(contentsOf: $0) } }
    mutating func u64(_ v: UInt64) { withUnsafeBytes(of: v.bigEndian) { data.append(contentsOf: $0) } }
    mutating func bytes(_ d: Data) { data.append(d) }

    /// `len(1) · UTF-8 bytes`. Callers have already bounded the length.
    mutating func shortString(_ s: String) {
        u8(UInt8(s.utf8.count))
        data.append(contentsOf: s.utf8)
    }
}

/// Big-endian reader that throws `LoopDecodeError.truncated` on underrun.
struct WireReader {
    private let bytes: [UInt8]
    private(set) var offset = 0

    init(_ data: Data) { bytes = [UInt8](data) }

    var remaining: Int { bytes.count - offset }

    mutating func u8() throws(LoopDecodeError) -> UInt8 {
        guard remaining >= 1 else { throw .truncated }
        defer { offset += 1 }
        return bytes[offset]
    }

    mutating func u32() throws(LoopDecodeError) -> UInt32 {
        try bytes(4).reduce(0) { $0 << 8 | UInt32($1) }
    }

    mutating func u64() throws(LoopDecodeError) -> UInt64 {
        try bytes(8).reduce(0) { $0 << 8 | UInt64($1) }
    }

    mutating func bytes(_ count: Int) throws(LoopDecodeError) -> Data {
        guard count >= 0, remaining >= count else { throw .truncated }
        defer { offset += count }
        return Data(bytes[offset..<offset + count])
    }

    /// `len(1) · UTF-8 bytes`; the length is checked by the caller's model
    /// initialiser so the error says which rule was broken.
    mutating func shortString() throws(LoopDecodeError) -> String {
        let length = Int(try u8())
        guard let s = String(bytes: try bytes(length), encoding: .utf8) else { throw .invalidUTF8 }
        return s
    }

    func finish() throws(LoopDecodeError) {
        guard remaining == 0 else { throw .trailingBytes }
    }
}

/// The loop config fields shared by invites and loop config messages:
/// `configVersion(4) · editor(8) · nameLen(1) · name · template(1) ·
/// 6 × (flags(1: bit0 urgent) · len(1) · label)`.
enum ConfigWire {
    static let urgentFlag: UInt8 = 1 << 0

    static func write(_ config: LoopConfig, to w: inout WireWriter) {
        w.u32(config.version)
        w.u64(config.editor.raw)
        w.shortString(config.name)
        w.u8(config.template.id.rawValue)
        for key in config.template.keys {
            w.u8(key.urgent ? urgentFlag : 0)
            w.shortString(key.label)
        }
    }

    /// Reserved flag bits (1–7) are ignored, so a later build can add key
    /// attributes without old builds rejecting the whole config.
    static func read(from r: inout WireReader) throws(LoopDecodeError) -> LoopConfig {
        let version = try r.u32()
        let editor = NodeID(try r.u64())
        let name = try r.shortString()
        let rawTemplate = try r.u8()
        var keys: [PresetKey] = []
        for _ in 0..<LoopTemplate.keyCount {
            let flags = try r.u8()
            keys.append(PresetKey(label: try r.shortString(), urgent: flags & urgentFlag != 0))
        }
        guard let id = TemplateID(rawValue: rawTemplate) else { throw .unknownTemplate(rawTemplate) }
        do {
            return try LoopConfig(name: name, template: LoopTemplate(decoding: id, keys: keys), version: version, editor: editor)
        } catch {
            throw .invalidConfig(error)
        }
    }
}
