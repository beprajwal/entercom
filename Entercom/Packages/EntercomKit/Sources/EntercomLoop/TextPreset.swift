import EntercomCore
import Foundation

/// The preset payload codec lives in Core (`TextPreset`) so the message
/// layer and the app share it without CryptoKit; the loop layer adds the
/// bridge from a template key.
extension TextPreset {
    public init(_ key: PresetKey) { self.init(label: key.label, urgent: key.urgent) }
}
