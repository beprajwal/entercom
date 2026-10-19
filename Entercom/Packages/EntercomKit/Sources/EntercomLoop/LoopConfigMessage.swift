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

    /// Largest version step a received config may take over ours.
    public static let maxVersionJump: UInt32 = 1000

    /// The config to switch to when `incoming` arrives in a loop config
    /// message, or nil to keep this one (so the caller knows whether to
    /// update the UI and the store). Throws, and the message is dropped,
    /// when:
    /// - `editor` isn't the envelope's `senderId` (authenticated by the loop
    ///   key): a member may only publish edits under its own NodeID, so it
    ///   can't win LWW ties by claiming a higher one;
    /// - the version is more than `maxVersionJump` past ours: one member
    ///   can't freeze everyone else's edits by publishing UInt32.max.
    /// Real edits move one version at a time, so neither rejects a
    /// well-behaved member (a phone that missed over 1000 edits rejoins).
    ///
    /// - Parameter sender: the envelope's `senderId`. Store-and-forward
    ///   replays keep it, since the header is authenticated end to end.
    public func applying(_ incoming: LoopConfig, sentBy sender: NodeID) throws(LoopConfigRejection) -> LoopConfig? {
        guard incoming.editor == sender else { throw .editorMismatch }
        guard UInt64(incoming.version) <= UInt64(version) + UInt64(Self.maxVersionJump) else { throw .versionJump }
        let merged = LoopConfig.merge(self, incoming)
        return merged == self ? nil : merged
    }
}

/// Why a received loop config message was dropped (see
/// `LoopConfig.applying(_:sentBy:)`).
public enum LoopConfigRejection: Error, Equatable, Sendable {
    /// The config's editor isn't the envelope's sender.
    case editorMismatch
    /// More than `LoopConfig.maxVersionJump` versions ahead of ours.
    case versionJump
}
