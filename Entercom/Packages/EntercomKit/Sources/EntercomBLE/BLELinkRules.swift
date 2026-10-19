import EntercomCore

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
