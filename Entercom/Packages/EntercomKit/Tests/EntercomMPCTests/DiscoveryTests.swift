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

    static let ours = LoopTags { _ in [0xAAAA_0001, 0xAAAA_0000, 0xAAAA_0002] }

    @Test func onlyTheLowerNodeInvitesAndOnlyWithinTheLoop() {
        let us = NodeID(0x50)
        let higher = MPCDiscovery.info(node: NodeID(0x70), tag: 0xAAAA_0001)
        #expect(MPCDiscovery.invitee(us: us, info: higher, tags: Self.ours) == NodeID(0x70))
        // Yesterday's tag still counts.
        #expect(MPCDiscovery.invitee(us: us, info: MPCDiscovery.info(node: NodeID(0x70), tag: 0xAAAA_0000), tags: Self.ours)
            == NodeID(0x70))
        // The lower node invites; we wait for it.
        #expect(MPCDiscovery.invitee(us: us, info: MPCDiscovery.info(node: NodeID(0x10), tag: 0xAAAA_0001), tags: Self.ours) == nil)
        // Another loop, an untagged phone, or no node at all.
        #expect(MPCDiscovery.invitee(us: us, info: MPCDiscovery.info(node: NodeID(0x70), tag: 0xBBBB), tags: Self.ours) == nil)
        #expect(MPCDiscovery.invitee(us: us, info: MPCDiscovery.info(node: NodeID(0x70), tag: nil), tags: Self.ours) == nil)
        #expect(MPCDiscovery.invitee(us: us, info: ["loop": "aaaa0001"], tags: Self.ours) == nil)
        #expect(MPCDiscovery.invitee(us: us, info: nil, tags: nil) == nil)
        // Untagged radios link to untagged peers only.
        #expect(MPCDiscovery.invitee(us: us, info: MPCDiscovery.info(node: NodeID(0x70), tag: nil), tags: nil) == NodeID(0x70))
        #expect(MPCDiscovery.invitee(us: us, info: higher, tags: nil) == nil)
    }

    @Test func invitationsAreAcceptedOnlyWithOneOfOurTags() {
        #expect(MPCDiscovery.acceptsInvitation(context: MPCDiscovery.context(tag: 0xAAAA_0002), tags: Self.ours))
        #expect(!MPCDiscovery.acceptsInvitation(context: MPCDiscovery.context(tag: 0xBBBB_0001), tags: Self.ours))
        #expect(!MPCDiscovery.acceptsInvitation(context: nil, tags: Self.ours))
        #expect(!MPCDiscovery.acceptsInvitation(context: Data([1, 2, 3]), tags: Self.ours))
        #expect(MPCDiscovery.acceptsInvitation(context: nil, tags: nil))
        #expect(!MPCDiscovery.acceptsInvitation(context: MPCDiscovery.context(tag: 1), tags: nil))
    }
}

@Suite struct PairingPeerNamesTests {
    final class Instance: NSObject {}

    @Test func twoPeersWithOneDisplayNameGetDistinctNames() {
        // A decoy can pick the real inviter's display name; it must not
        // take over the name the joiner connects to.
        var names = PairingPeerNames<Instance>()
        let real = Instance(), decoy = Instance()
        let realName = names.name(for: real, displayName: "pair-1234abcd")
        let decoyName = names.name(for: decoy, displayName: "pair-1234abcd")
        #expect(realName != decoyName)
        #expect(names.instance(named: realName) === real)
        #expect(names.instance(named: decoyName) === decoy)
        // The same instance found again keeps its name.
        let again = names.name(for: real, displayName: "pair-1234abcd")
        #expect(again == realName)
    }
}

@Suite struct PairingDiscoveryTests {
    @Test func advertisementTravelsAsHex() {
        let ad = Data([0, 1, 0xAB, 0xFF, 9, 8, 7, 6, 5, 4, 3, 2])
        #expect(MPCPairingRadio.hex(ad) == "0001abff0908070605040302")
        #expect(MPCPairingRadio.data(hex: MPCPairingRadio.hex(ad)) == ad)
        #expect(MPCPairingRadio.data(hex: "abc") == nil)
        #expect(MPCPairingRadio.data(hex: "zz") == nil)
        #expect(MPCPairingRadio.data(hex: nil) == nil)
        #expect(MPCPairingRadio.serviceType.count <= 15) // Bonjour limit
    }
}
