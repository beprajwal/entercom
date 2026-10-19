import EntercomCore
import Foundation

/// Loop config message (spec §4): envelope type 6, reliable, stored and
/// replayed like presets. Carries the whole config, not a diff, so any one
/// copy is enough to bring a member up to date, however many edits it missed.
///
/// Payload (sealed like every payload): `configVersion(4) · editor(8) ·
/// nameLen(1) · name · template(1) · 6 × (flags(1) · len(1) · label)` —
/// byte-for-byte the invite's tail after loopId and key. No loopId: the loop
/// key that seals it already binds it to the loop.
public enum LoopConfigMessage {
    /// Envelope type byte. `MessageType` in EntercomCore gains this case when
    /// the loop layer is wired into `Messenger`.
    public static let rawType: UInt8 = 6

    public static func payload(_ config: LoopConfig) -> Data {
        var w = WireWriter()
        ConfigWire.write(config, to: &w)
        return w.data
    }

    public static func decode(_ payload: Data) throws(LoopDecodeError) -> LoopConfig {
        var r = WireReader(payload)
        let config = try ConfigWire.read(from: &r)
        try r.finish()
        return config
    }
}

extension LoopConfig {
    /// Last-writer-wins merge: the config every member ends up with,
    /// whichever order edits arrive in. Higher version, then higher editor
    /// NodeID; identical stamps (which a well-behaved editor never produces)
    /// fall back to comparing encoded bytes so the result is still
    /// order-independent. Commutative, associative and idempotent.
    public static func merge(_ a: LoopConfig, _ b: LoopConfig) -> LoopConfig {
        if a.supersedes(b) { return a }
        if b.supersedes(a) { return b }
        let ea = LoopConfigMessage.payload(a), eb = LoopConfigMessage.payload(b)
        return ea.lexicographicallyPrecedes(eb) ? b : a
    }

    /// The config to switch to when `incoming` arrives, or nil to keep this
    /// one (so the caller knows whether to update the UI and the store).
    public func applying(_ incoming: LoopConfig) -> LoopConfig? {
        let merged = LoopConfig.merge(self, incoming)
        return merged == self ? nil : merged
    }
}
