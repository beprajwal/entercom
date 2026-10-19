import CryptoKit
import EntercomLoop
import Foundation
import Testing
@testable import EntercomCore

/// Link identity in a sealed loop (M3 spec §3, "Verified links"): the node
/// a radio names for a link (BLE CTRL, MPC display name) is a claim anyone
/// can make. A link counts as that node only once the node's sealed hello,
/// addressed to us, opens on it.
@Suite struct VerificationTests {
    static let caps = SealingTests.caps
    static let l1 = LinkID("L1"), l2 = LinkID("L2")

    /// A sealed hello as `sender` sends it to `recipient`: `recipient(8) · name`.
    static func hello(from sender: UInt64, to recipient: UInt64, msgId: UInt64, name: String? = nil) throws -> Data {
        try SealingTests.sealedFrame(
            .hello, msgId: msgId, sender: sender, ttl: 1,
            payload: Hello.payload(displayName: name ?? "N\(sender)", recipient: NodeID(recipient))
        )
    }

    /// Raises `link`, named by the radio as `node`, and lets `node`'s hello
    /// verify it. Waits until the messenger lists it.
    static func verified(_ link: LinkID, as node: UInt64, on t: ScriptedTransport, _ m: Messenger) async throws -> Bool {
        t.emit(.linkUp(LinkInfo(id: link, capabilities: caps, peer: NodeID(node))))
        t.emit(.frame(link, try hello(from: node, to: 1, msgId: UInt64.random(in: 1...UInt64.max))))
        return await eventually { await m.currentPeers.contains { $0.link == link && $0.nodeId == NodeID(node) } }
    }

    @Test func aStrangerClaimingAMemberStaysOutOfEverythingWithoutItsHello() async throws {
        let (t, m, rec) = SealingTests.scripted()
        #expect(try await Self.verified(Self.l2, as: 5, on: t, m))
        // L1's radio says "node 9", but no hello from 9 ever opens on it.
        t.emit(.linkUp(LinkInfo(id: Self.l1, capabilities: Self.caps, peer: NodeID(9))))
        #expect(await idle(m) { t.emittedFrames })
        #expect(await m.currentPeers.map(\.link) == [Self.l2])
        #expect(!m.isVerified(NodeID(9)))
        #expect(m.isVerified(NodeID(5)))

        // Node 9's preset, relayed to us by node 5: delivered, but 9 is not
        // a direct peer — its ACK floods (not "direct on L1"), its hops come
        // from the ttl, and nothing is relayed or replayed to L1.
        t.emit(.frame(Self.l2, try SealingTests.sealedFrame(msgId: 40, sender: 9, ttl: 7)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [40] })
        #expect(await idle(m) { t.emittedFrames })
        let acks = t.sent.filter { (try? Envelope.decodeHeader($0.frame))?.rawType == MessageType.ack.rawValue }
        #expect(acks.map(\.link) == [Self.l2])
        #expect(acks.allSatisfy { (try? Envelope.decodeHeader($0.frame))?.ttl ?? 0 > 1 })
        #expect(await m.currentRoster.first { $0.nodeId == NodeID(9) }?.hops == 2)
        // The only thing we ever sent on L1 is our own hello.
        #expect(t.sent.filter { $0.link == Self.l1 }.allSatisfy {
            (try? Envelope.decodeHeader($0.frame))?.rawType == MessageType.hello.rawValue
        })

        // Frames on the unverified link are ignored — and don't burn their
        // msgId: the same preset arriving from node 5 is still delivered.
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 41, sender: 9, ttl: 8)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [40])
        t.emit(.frame(Self.l2, try SealingTests.sealedFrame(msgId: 41, sender: 9, ttl: 7)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [40, 41] })
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 41).isEmpty)
    }

    @Test func aHelloAddressedToAnotherNodeOrFromAnotherSenderIsRejected() async throws {
        let (t, m, _) = SealingTests.scripted()
        t.emit(.linkUp(LinkInfo(id: Self.l1, capabilities: Self.caps, peer: NodeID(9))))
        // Captured from 9's link to node 2 and replayed to us.
        t.emit(.frame(Self.l1, try Self.hello(from: 9, to: 2, msgId: 50)))
        // Node 8's genuine hello to us, on a link whose radio claims 9.
        t.emit(.frame(Self.l1, try Self.hello(from: 8, to: 1, msgId: 51)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(await m.currentPeers.isEmpty)
        #expect(await m.rejectedHellos == 2)
        #expect(await m.currentRoster.isEmpty)
        #expect(!m.isVerified(NodeID(9)) && !m.isVerified(NodeID(8)))

        // The real node 9 still links on the same link.
        t.emit(.frame(Self.l1, try Self.hello(from: 9, to: 1, msgId: 52, name: "Nine")))
        #expect(await eventually { await m.currentPeers.map(\.name) == ["Nine"] })
        #expect(m.isVerified(NodeID(9)))
    }

    @Test func ourHelloIsAddressedToTheLinksNode() async throws {
        let (t, m, _) = SealingTests.scripted()
        t.emit(.linkUp(LinkInfo(id: Self.l1, capabilities: Self.caps, peer: NodeID(9))))
        #expect(await idle(m) { t.emittedFrames })
        let frame = try #require(t.sent.first { $0.link == Self.l1 }?.frame)
        let (raw, plaintext) = try SealingTests.open(frame)
        #expect(raw.rawType == MessageType.hello.rawValue)
        let hello = try Hello.decode(bound: plaintext)
        #expect(hello.recipient == NodeID(9))
        #expect(hello.name == "Alice")
    }

    @Test func realMembersStillLinkAndTalkOverLoopback() async throws {
        let (endA, endB) = LoopbackTransport.pair(NodeID(1), NodeID(2))
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: endA,
                          linkUpPresenceDelay: .milliseconds(20), ackWindow: .zero, sealer: SealingTests.cipherA)
        let b = Messenger(nodeId: NodeID(2), displayName: "Bob", transport: endB,
                          linkUpPresenceDelay: .milliseconds(20), ackWindow: .zero, sealer: SealingTests.cipherA)
        let eventsB = EventRecorder(b.events)
        Task { await a.run() }
        Task { await b.run() }
        endA.connect()
        #expect(await eventsB.wait(until: MessengerTests.named("Alice", 1)))
        #expect(await eventually { await a.currentPeers.map(\.name) == ["Bob"] })
        _ = try await a.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await eventsB.wait { MessengerTests.received($0).count == 1 })
        endA.stop()
        endB.stop()
    }

    @Test func aLoweredTtlFirstCopyCannotStopTheRelay() async throws {
        // ttl isn't authenticated: whoever holds a copy can hand it to us
        // with ttl 1 before the genuine one arrives, so dedup would swallow
        // the genuine copy and we'd never relay it on.
        let (t, m, rec) = SealingTests.scripted()
        #expect(try await Self.verified(Self.l1, as: 3, on: t, m))
        #expect(try await Self.verified(Self.l2, as: 5, on: t, m))
        t.emit(.frame(Self.l2, try SealingTests.sealedFrame(msgId: 60, sender: 9, ttl: 1)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [60] })
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 60).isEmpty)
        // The genuine copy: not delivered again, but relayed after all.
        t.emit(.frame(Self.l2, try SealingTests.sealedFrame(msgId: 60, sender: 9, ttl: 6)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [60])
        #expect(t.sent(msgId: 60) == [Self.l1])
        let relayed = try #require(t.sent.first { MeshSim.msgId(of: $0.frame) == 60 })
        #expect(try Envelope.decodeHeader(relayed.frame).ttl == 5)
        // Once only: a third copy changes nothing.
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 60, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 60) == [Self.l1])
    }

    @Test func aTtlOneFrameFromTheLinksOwnNodeIsNotSecondGuessed() async throws {
        let (t, m, rec) = SealingTests.scripted()
        #expect(try await Self.verified(Self.l1, as: 3, on: t, m))
        #expect(try await Self.verified(Self.l2, as: 5, on: t, m))
        // Node 5's own frame with ttl 1 (as a direct ACK goes): meant for us only.
        t.emit(.frame(Self.l2, try SealingTests.sealedFrame(msgId: 62, sender: 5, ttl: 1)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [62] })
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 62, sender: 5, ttl: 6)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 62).isEmpty)
    }
}
