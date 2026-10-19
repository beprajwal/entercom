import EntercomCore
import Foundation

/// Who connects to whom over BLE, so that each pair of riders ends up with
/// one link. Shared by `BLETransport` and the policy simulation in tests.
public enum BLELinkRules {
    /// Normally the lower node ID is central: the higher one backs off when
    /// it reads the lower ID at CTRL, and the pair gets exactly one link.
    public static func centralIsExpected(us: NodeID, peer: NodeID) -> Bool { us < peer }

    /// Peripheral side, on a central's CTRL write: a lower-ID central is the
    /// normal case. A higher-ID one is a lonely fallback (we never connected
    /// to it ourselves, see `LinkSelector.lonelyAfter`): taken unless we
    /// already hold a link to that node.
    public static func acceptsCentral(us: NodeID, central: NodeID, linkedToCentral: Bool) -> Bool {
        central < us || !linkedToCentral
    }

    /// When a fallback and a normal link to the same node both come up, the
    /// one with the lower node ID as central stays: true when that's the
    /// link where we are central. Both ends apply the same rule, so they
    /// agree on which goes.
    public static func keepsOurCentralLink(us: NodeID, peer: NodeID) -> Bool { us < peer }
}

/// The CTRL characteristic's value (M3 spec §3): `nodeId(8) · loopTag(4)`,
/// big-endian, read from the peripheral and written by the central. An
/// untagged radio (no loop) uses M2's bare 8-byte node ID.
public enum BLECtrl {
    public static func encode(node: NodeID, tag: UInt32?) -> Data {
        var value = withUnsafeBytes(of: node.raw.bigEndian) { Data($0) }
        if let tag { value.append(LoopTags.bytes(tag)) }
        return value
    }

    /// Nil unless 8 (untagged) or 12 (tagged) bytes.
    public static func decode(_ data: Data?) -> (node: NodeID, tag: UInt32?)? {
        guard let data, data.count == 8 || data.count == 12 else { return nil }
        let bytes = Data(data)
        let node = NodeID(bytes.prefix(8).reduce(0) { $0 << 8 | UInt64($1) })
        return (node, bytes.count == 12 ? LoopTags.tag(from: bytes.suffix(4)) : nil)
    }
}
