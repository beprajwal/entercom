import EntercomCore
import Foundation
import Testing
@testable import EntercomBLE

/// M3 spec §3: the CTRL handshake value is `nodeId(8) · loopTag(4)`.
@Suite struct CtrlValueTests {
    @Test func layoutIsNodeThenTagBigEndian() {
        let value = BLECtrl.encode(node: NodeID(0x0102_0304_0506_0708), tag: 0xA1B2_C3D4)
        #expect(value == Data([1, 2, 3, 4, 5, 6, 7, 8, 0xA1, 0xB2, 0xC3, 0xD4]))
        let decoded = BLECtrl.decode(value)
        #expect(decoded?.node == NodeID(0x0102_0304_0506_0708) && decoded?.tag == 0xA1B2_C3D4)
    }

    @Test func untaggedIsTheM2EightByteForm() {
        let value = BLECtrl.encode(node: NodeID(5), tag: nil)
        #expect(value.count == 8)
        let decoded = BLECtrl.decode(value)
        #expect(decoded?.node == NodeID(5) && decoded?.tag == nil)
    }

    @Test func otherLengthsAreRejected() {
        for count in [0, 7, 9, 11, 13] { #expect(BLECtrl.decode(Data(count: count)) == nil) }
        #expect(BLECtrl.decode(nil) == nil)
    }
}
