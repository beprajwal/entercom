import Foundation
import Testing
@testable import EntercomCore

/// M2.2 spec §5: ACKs, sender delivery tracking and store-and-forward
/// replay, on the mesh simulator and on a scripted transport.
@Suite struct ReliableTests {
    struct Delivery: Equatable, CustomStringConvertible {
        let msgId: UInt64
        let acked: Int
        let expected: Int
        var description: String { "\(msgId): \(acked)/\(expected)" }
    }

    static func deliveries(_ events: [MessengerEvent], of msgId: UInt64? = nil) -> [Delivery] {
        events.compactMap {
            guard case .delivery(let id, let acked, let expected) = $0, msgId == nil || id == msgId else { return nil }
            return Delivery(msgId: id, acked: acked, expected: expected)
        }
    }

    static func received(_ node: MeshSim.Node) async -> [Envelope] {
        await node.events.events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    /// ACK envelopes acknowledging `msgId` that crossed the simulated air
    /// (relayed copies included).
    static func ackTransmissions(_ sim: MeshSim, acking msgId: UInt64) -> [(tx: SimRadio.Transmission, ack: Envelope)] {
        sim.radio.transmissions.compactMap { tx in
            guard let envelope = try? Envelope.decode(tx.frame), envelope.type == .ack,
                  (try? Ack.decode(envelope.payload)) == msgId else { return nil }
            return (tx, envelope)
        }
    }

    /// Waits until `node`'s roster lists exactly `nodes`.
    static func rosterLists(_ node: MeshSim.Node, _ nodes: Set<Int>) async -> Bool {
        await eventually {
            Set(await node.messenger.currentRoster.map { Int($0.nodeId.raw) }) == nodes
        }
    }

    static func waitForReceived(_ sim: MeshSim, nodes: some Sequence<Int>, count: Int = 1) async -> Bool {
        for i in nodes {
            guard await sim[i].events.wait(until: { events in
                events.count { if case .received = $0 { true } else { false } } >= count
            }) else { return false }
        }
        return true
    }

    // MARK: - ACKs and sender tracking (simulator)

    // 1
    @Test func lineOfFourAcksBackToTheSender() async throws {
        let sim = MeshSim.line(4)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3, 4]))
        #expect(await sim.idle())

        let result = try await sim[1].messenger.broadcast(.preset, payload: Preset.hazard.payload)
        let done = Delivery(msgId: result.msgId, acked: 3, expected: 3)
        #expect(await sim[1].events.wait { Self.deliveries($0).last == done })
        #expect(await sim.idle())

        // Once at send with nothing acked, then once per new ACK.
        let seen = Self.deliveries(await sim[1].events.events, of: result.msgId)
        #expect(seen.map(\.acked) == [0, 1, 2, 3])
        #expect(seen.allSatisfy { $0.expected == 3 })
        for i in 2...4 {
            let got = await Self.received(sim[i])
            #expect(got.map(\.msgId) == [result.msgId], "node \(i)")
        }
        // Each rider originated exactly one ACK for it, at full ttl.
        let acks = Self.ackTransmissions(sim, acking: result.msgId)
        var ackIds: [NodeID: Set<UInt64>] = [:]
        for (_, ack) in acks { ackIds[ack.senderId, default: []].insert(ack.msgId) }
        #expect(Set(ackIds.keys) == [NodeID(2), NodeID(3), NodeID(4)])
        #expect(ackIds.values.allSatisfy { $0.count == 1 })
        let originals = acks.filter { $0.tx.from == Int($0.ack.senderId.raw) }
        #expect(originals.allSatisfy { $0.ack.ttl == Messenger.defaultTTL })
    }

    // 2
    @Test func expectedExcludesRidersSilentForOverAMinute() async throws {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3]))
        #expect(await sim.idle())

        // Rider 3 drops off and goes silent; rider 2 stays fresh.
        sim.disconnect(2, 3)
        #expect(await sim.settle())
        #expect(await sim.idle())
        sim.advance(by: 61)
        await sim[2].messenger.tickPresence()
        #expect(await sim.idle())
        #expect(await sim[1].messenger.currentRoster.count == 2) // 3 is still listed, just stale

        let result = try await sim[1].messenger.broadcast(.preset, payload: Preset.stopping.payload)
        #expect(await sim[1].events.wait { Self.deliveries($0, of: result.msgId).count == 2 })
        #expect(await sim.idle())
        #expect(Self.deliveries(await sim[1].events.events, of: result.msgId) == [
            Delivery(msgId: result.msgId, acked: 0, expected: 1),
            Delivery(msgId: result.msgId, acked: 1, expected: 1),
        ])
    }

    // 3
    @Test func acksAreRelayedButNeverDeliveredOrTrackedElsewhere() async throws {
        let sim = MeshSim.line(4)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3, 4]))
        #expect(await sim.idle())

        let result = try await sim[1].messenger.broadcast(.preset, payload: Preset.regroup.payload)
        #expect(await sim[1].events.wait { Self.deliveries($0).last?.acked == 3 })
        #expect(await sim.idle())

        // Rider 4's ACK reached rider 1 only through relays at 3 and 2.
        let fromFour = Self.ackTransmissions(sim, acking: result.msgId).filter { $0.ack.senderId == NodeID(4) }
        #expect(Set(fromFour.map { "\($0.tx.from)>\($0.tx.to)" }) == ["4>3", "3>2", "2>1"])
        for node in sim.nodes {
            #expect(await Self.received(node).allSatisfy { $0.type == .preset }, "node \(node.number)")
            if node.number != 1 {
                #expect(Self.deliveries(await node.events.events).isEmpty, "node \(node.number)")
            }
        }
    }

    // MARK: - ACKs (scripted)

    static let caps = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000, reliable: true)

    /// Node 1 ("Alice") on a scripted transport with a manual clock and zero
    /// relay delay.
    static func scripted(clock: ManualClock = ManualClock()) -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        return (t, m, rec)
    }

    static func up(_ links: [LinkID], on t: ScriptedTransport, _ m: Messenger) async -> Bool {
        await MessengerTests.up(links, on: t, m)
    }

    static func frame(
        _ type: MessageType = .preset, msgId: UInt64, sender: UInt64, ttl: UInt8 = 8, payload: Data? = nil
    ) throws -> Data {
        let body: Data
        if let payload {
            body = payload
        } else {
            body = switch type {
            case .hello, .presence: Hello.payload(displayName: "N\(sender)")
            case .voiceClip: try VoiceClip(packets: [Data([1, 2, 3])]).encoded()
            default: Preset.left.payload
            }
        }
        return try Envelope(
            type: type, ttl: ttl, msgId: msgId, senderId: NodeID(sender), timestampMillis: 0, payload: body
        ).encoded()
    }

    static func ackFrame(msgId: UInt64, acking: UInt64, from sender: UInt64, ttl: UInt8 = 8) throws -> Data {
        try frame(.ack, msgId: msgId, sender: sender, ttl: ttl, payload: Ack.payload(acking: acking))
    }

    /// Our own ACKs among the frames sent, as acked msgIds by link.
    static func ownAcks(_ t: ScriptedTransport) -> [(link: LinkID, acked: UInt64)] {
        t.sent.compactMap { sent in
            guard let e = try? Envelope.decode(sent.frame), e.type == .ack, e.senderId == NodeID(1),
                  let acked = try? Ack.decode(e.payload) else { return nil }
            return (sent.link, acked)
        }
    }

    @Test func onlyAFirstDeliveryOfAReliableMessageIsAcked() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        let preset = try Self.frame(msgId: 960, sender: 9)
        t.emit(.frame(l1, preset))
        t.emit(.frame(l2, preset)) // duplicate: no second ACK
        t.emit(.frame(l1, try Self.frame(.voiceClip, msgId: 961, sender: 9)))
        t.emit(.frame(l1, try Self.frame(.presence, msgId: 962, sender: 9)))
        t.emit(.frame(l1, try Self.ackFrame(msgId: 963, acking: 5, from: 9)))
        t.emit(.frame(l1, try MessengerTests.unknownFrame(msgId: 964, sender: 9)))

        #expect(await rec.wait { MessengerTests.received($0).count == 2 })
        #expect(await idle(m) { t.emittedFrames })
        let acks = Self.ownAcks(t)
        // One ACK, flooded to every link like any message of ours.
        #expect(acks.map(\.acked) == [960, 960])
        #expect(Set(acks.map(\.link)) == [l1, l2])
        let ownAckFrames = t.sent.filter { Self.type(of: $0.frame) == .ack && Self.sender(of: $0.frame) == 1 }
        #expect(Set(ownAckFrames.compactMap { MeshSim.msgId(of: $0.frame) }).count == 1)
    }

    static func type(of frame: Data) -> MessageType? { try? Envelope.decode(frame).type }
    static func sender(of frame: Data) -> UInt64? { (try? Envelope.decodeHeader(frame))?.senderId.raw }

    @Test func senderCountsEachAckerOnceAndNeverAcksAnAck() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        let result = try await m.broadcast(.preset, payload: Preset.puncture.payload)
        // Nobody in the roster yet: nothing expected.
        #expect(await rec.wait { Self.deliveries($0) == [Delivery(msgId: result.msgId, acked: 0, expected: 0)] })

        // Rider 9 acks twice (two ACK msgIds, e.g. two deliveries after a
        // dedup expiry); rider 8's ACK comes in over both links.
        t.emit(.frame(l1, try Self.ackFrame(msgId: 970, acking: result.msgId, from: 9)))
        t.emit(.frame(l1, try Self.ackFrame(msgId: 971, acking: result.msgId, from: 9)))
        t.emit(.frame(l2, try Self.ackFrame(msgId: 972, acking: result.msgId, from: 8, ttl: 6)))
        t.emit(.frame(l1, try Self.ackFrame(msgId: 972, acking: result.msgId, from: 8, ttl: 6)))
        // An ACK for someone else's message is only relayed.
        t.emit(.frame(l1, try Self.ackFrame(msgId: 973, acking: 12345, from: 7)))

        #expect(await idle(m) { t.emittedFrames })
        // A rider who acks was a recipient even if the roster didn't expect it.
        #expect(Self.deliveries(await rec.events) == [
            Delivery(msgId: result.msgId, acked: 0, expected: 0),
            Delivery(msgId: result.msgId, acked: 1, expected: 1),
            Delivery(msgId: result.msgId, acked: 2, expected: 2),
        ])
        #expect(Self.ownAcks(t).isEmpty)
        #expect(t.sent(msgId: 973) == [l2]) // relayed like any message
        #expect(t.sent(msgId: 970) == [l2])
        #expect(MessengerTests.received(await rec.events).isEmpty)
    }

    @Test func voiceIsNotTracked() async throws {
        let (t, m, rec) = Self.scripted()
        #expect(await Self.up([LinkID("L1")], on: t, m))
        let result = try await m.broadcast(.voiceClip, payload: try VoiceClip(packets: [Data([1])]).encoded())
        t.emit(.frame(LinkID("L1"), try Self.ackFrame(msgId: 980, acking: result.msgId, from: 9)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Self.deliveries(await rec.events).isEmpty)
    }

    @Test func malformedAckIsDroppedAndNotRelayed() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        t.emit(.frame(l1, try Self.frame(.ack, msgId: 990, sender: 9, payload: Data([1, 2]))))
        #expect(await idle(m) { t.emittedFrames })
        #expect(await m.droppedFrames == 1)
        #expect(t.sent(msgId: 990).isEmpty)
    }
}
