import Foundation

/// The loop a radio speaks for (M3 spec §3): radios advertise today's loop
/// tag (BLE CTRL value, MPC discovery info) and only link to peers showing
/// one of the current tags, so phones of other loops never take a link slot.
/// The tags come from the loop's `PayloadSealer` (`LoopCipher.tags(now:)`:
/// today's, yesterday's and tomorrow's, today's first) and rotate at UTC
/// midnight.
public struct LoopTags: Sendable {
    private let provider: @Sendable (Date) -> [UInt32]

    public init(_ provider: @escaping @Sendable (Date) -> [UInt32]) { self.provider = provider }

    public init(sealer: any PayloadSealer) { self.init { sealer.tags(now: $0) } }

    /// The tags a peer may show at `now`.
    public func current(now: Date = Date()) -> [UInt32] { provider(now) }

    /// What to advertise at `now`: today's tag.
    public func advertised(now: Date = Date()) -> UInt32? { provider(now).first }

    /// The accept rule both radios share. A tagged radio takes only peers
    /// showing one of its current tags; an untagged one (`ours` nil: no
    /// loop, tests, M2 behaviour) only untagged peers.
    public static func accepts(peerTag: UInt32?, ours: LoopTags?, now: Date = Date()) -> Bool {
        guard let ours else { return peerTag == nil }
        guard let peerTag else { return false }
        return ours.current(now: now).contains(peerTag)
    }

    /// Eight lower-case hex digits (MPC discovery info).
    public static func hex(_ tag: UInt32) -> String { String(format: "%08x", tag) }

    public static func parse(hex: String?) -> UInt32? {
        guard let hex, hex.count == 8, hex.allSatisfy(\.isHexDigit) else { return nil }
        return UInt32(hex, radix: 16)
    }

    /// Big-endian bytes (BLE CTRL value, MPC invitation context).
    public static func bytes(_ tag: UInt32) -> Data { withUnsafeBytes(of: tag.bigEndian) { Data($0) } }

    public static func tag(from data: Data?) -> UInt32? {
        guard let data, data.count == 4 else { return nil }
        return data.reduce(0) { $0 << 8 | UInt32($1) }
    }
}
