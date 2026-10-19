import EntercomCore
import Foundation

/// Preset payload (spec §4, sealed like every payload):
/// `flags(1: bit0 urgent) · label(UTF-8, 1…16 B)`.
///
/// Replaces M1's one-byte preset ids: presets come from each loop's
/// template, so the label itself travels and the receiver speaks whatever
/// text it gets. RIDE, TREK, HOME and CUSTOM loops share one wire format, and
/// a member whose config is a version behind still hears the right words.
public struct TextPreset: Hashable, Sendable {
    public static let maxLabelBytes = PresetKey.maxLabelBytes
    public static let urgentFlag: UInt8 = 1 << 0

    public let label: String
    /// Urgent presets preempt clip playback on the receiver.
    public let urgent: Bool

    /// Trims `label` on a character boundary to `maxLabelBytes` (same rule
    /// as `Hello.payload`), so the payload is always valid UTF-8.
    public init(label: String, urgent: Bool) {
        var trimmed = Substring(label)
        while trimmed.utf8.count > Self.maxLabelBytes { trimmed = trimmed.dropLast() }
        self.label = String(trimmed)
        self.urgent = urgent
    }

    public init(_ key: PresetKey) { self.init(label: key.label, urgent: key.urgent) }

    public var payload: Data {
        Data([urgent ? Self.urgentFlag : 0]) + Data(label.utf8)
    }

    /// Reserved flag bits are ignored for forward compatibility.
    public static func decode(_ payload: Data) throws(PayloadError) -> TextPreset {
        guard let flags = payload.first, payload.count > 1 else { throw .malformed }
        let labelBytes = payload.dropFirst()
        guard labelBytes.count <= maxLabelBytes else { throw .tooLong }
        guard let label = String(bytes: labelBytes, encoding: .utf8) else { throw .malformed }
        return TextPreset(label: label, urgent: flags & urgentFlag != 0)
    }

    /// What the receiver's TTS says: labels are shouted in caps on the
    /// keys, and many voices spell all-caps words letter by letter, so speak
    /// them in sentence case ("WHICH WAY?" → "Which way?").
    public var spokenText: String {
        let lower = label.lowercased()
        guard let first = lower.first else { return lower }
        return first.uppercased() + lower.dropFirst()
    }
}
