import EntercomCore
import Foundation
import Testing
@testable import EntercomMPC

/// M3 spec §3: MPC discovery info gets `loop=<hex tag>`; invitations carry
/// the inviter's tag so the acceptor checks it too.
@Suite struct DiscoveryTests {
    @Test func discoveryInfoNamesNodeAndLoop() {
        let info = MPCDiscovery.info(node: NodeID(0xABC), tag: 0x00DE_AD01)
        #expect(info == ["node": NodeID(0xABC).description, "loop": "00dead01"])
        #expect(MPCDiscovery.tag(of: info) == 0x00DE_AD01)
        #expect(MPCDiscovery.info(node: NodeID(1), tag: nil) == ["node": NodeID(1).description])
        #expect(MPCDiscovery.tag(of: ["node": "1"]) == nil)
        #expect(MPCDiscovery.tag(of: nil) == nil)
    }

    @Test func invitationContextIsTheTag() {
        #expect(MPCDiscovery.context(tag: 0x0102_0304) == Data([1, 2, 3, 4]))
        #expect(MPCDiscovery.context(tag: nil) == nil)
        #expect(MPCDiscovery.tag(fromContext: Data([1, 2, 3, 4])) == 0x0102_0304)
        #expect(MPCDiscovery.tag(fromContext: nil) == nil)
    }
}
