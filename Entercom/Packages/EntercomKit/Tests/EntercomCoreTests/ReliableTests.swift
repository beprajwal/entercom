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
            guard let envelope = MeshSim.opened(tx.frame), envelope.type == .ack,
                  (try? Ack.decode(envelope.payload))?.contains(msgId) == true else { return nil }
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

        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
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
        // Each rider originated exactly one ACK for it: the direct peer at
        // ttl 1 to the sender only, the others at (hops travelled + 1).
        let acks = Self.ackTransmissions(sim, acking: result.msgId)
        var ackIds: [NodeID: Set<UInt64>] = [:]
        for (_, ack) in acks { ackIds[ack.senderId, default: []].insert(ack.msgId) }
        #expect(Set(ackIds.keys) == [NodeID(2), NodeID(3), NodeID(4)])
        #expect(ackIds.values.allSatisfy { $0.count == 1 })
        let originals = acks.filter { $0.tx.from == Int($0.ack.senderId.raw) }
        var ttls: [Int: Set<UInt8>] = [:]
        for (tx, ack) in originals { ttls[tx.from, default: []].insert(ack.ttl) }
        #expect(ttls == [2: [1], 3: [3], 4: [4]])
        #expect(originals.filter { $0.tx.from == 2 }.map(\.tx.to) == [1])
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

        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.stopping.payload)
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

        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.regroup.payload)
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

    /// Node 1 ("Alice") on a scripted transport with a manual clock, zero
    /// relay delay and zero replay pacing.
    static func scripted(
        clock: ManualClock = ManualClock(), ackWindow: Duration = .zero, replayPacing: Duration = .zero,
        sleep: (@Sendable (Duration) async -> Void)? = nil
    ) -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false, replayPacing: replayPacing,
            ackWindow: ackWindow, ackJitter: { .zero }, sleep: sleep
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        return (t, m, rec)
    }

    static func up(_ links: [LinkID], on t: ScriptedTransport, _ m: Messenger) async -> Bool {
        await MessengerTests.up(links, on: t, m)
    }

    static func frame(
        _ type: MessageType = .preset, msgId: UInt64, sender: UInt64, ttl: UInt8 = 8, payload: Data? = nil,
        flags: UInt8 = 0, timestampMillis: UInt64 = wallNowMillis()
    ) throws -> Data {
        let body: Data
        if let payload {
            body = payload
        } else {
            body = switch type {
            case .hello, .presence: Hello.payload(displayName: "N\(sender)")
            case .voiceClip: try VoiceClip(packets: [Data([1, 2, 3])]).encoded()
            default: TextPreset.left.payload
            }
        }
        return try Envelope(
            type: type, ttl: ttl, flags: flags, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestampMillis, payload: body
        ).encoded()
    }

    static func ackFrame(msgId: UInt64, acking: UInt64, from sender: UInt64, ttl: UInt8 = 8) throws -> Data {
        try frame(.ack, msgId: msgId, sender: sender, ttl: ttl, payload: Ack.payload(acking: acking))
    }

    /// Our own ACKs among the frames sent, as acked msgIds by link.
    static func ownAcks(_ t: ScriptedTransport) -> [(link: LinkID, acked: UInt64)] {
        t.sent.flatMap { sent -> [(link: LinkID, acked: UInt64)] in
            guard let e = try? Envelope.decode(sent.frame), e.type == .ack, e.senderId == NodeID(1),
                  let acked = try? Ack.decode(e.payload) else { return [] }
            return acked.map { (sent.link, $0) }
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
        let result = try await m.broadcast(.preset, payload: TextPreset.puncture.payload)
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

    // MARK: - Store-and-forward (simulator)

    // 4
    @Test func partitionCatchesUpOnReconnect() async throws {
        let sim = MeshSim.line(4)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3, 4]))
        #expect(await sim.idle())

        sim.disconnect(2, 3) // {1, 2} | {3, 4}
        #expect(await sim.settle())
        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await Self.waitForReceived(sim, nodes: [2]))
        #expect(await sim.idle())
        #expect(await Self.received(sim[3]).isEmpty)
        #expect(await Self.received(sim[4]).isEmpty)
        #expect(Self.deliveries(await sim[1].events.events).last == Delivery(msgId: result.msgId, acked: 1, expected: 3))

        sim.connect(2, 3)
        #expect(await Self.waitForReceived(sim, nodes: [3, 4]))
        #expect(await sim[1].events.wait { Self.deliveries($0).last?.acked == 3 })
        #expect(await sim.idle())
        for i in 2...4 {
            #expect(await Self.received(sim[i]).map(\.msgId) == [result.msgId], "node \(i)")
        }
        #expect(Self.deliveries(await sim[1].events.events, of: result.msgId).map(\.acked) == [0, 1, 2, 3])
        // Node 2 stored it as it arrived straight from 1 (ttl 8) and replays
        // it over the new link as a relay (ttl − 1); node 3 relays it on to 4.
        let tx = sim.transmissions(of: result.msgId)
        let replayed = try #require(tx.first { $0.from == 2 && $0.to == 3 })
        #expect(try Envelope.decode(replayed.frame).ttl == Messenger.defaultTTL - 1)
        #expect(try Envelope.decode(replayed.frame).isReplayed)
        // The relay of a replayed frame stays marked as replayed.
        let onward = try #require(tx.first { $0.from == 3 && $0.to == 4 })
        #expect(try Envelope.decode(onward.frame).isReplayed)
        // So it never refreshed the originator in 3's or 4's roster.
        let ownBroadcast = sim.transmissions(of: result.msgId).filter { $0.from == 1 }
        #expect(ownBroadcast.allSatisfy { try! !Envelope.decode($0.frame).isReplayed })
    }

    // M3 §4: a loop config message is reliable like a preset — delivered,
    // acked, stored and replayed to a rider who was cut off when it went out.
    @Test func loopConfigIsDeliveredAckedStoredAndReplayed() async throws {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3]))
        #expect(await sim.idle())

        sim.disconnect(2, 3)
        #expect(await sim.settle())
        let config = Data("opaque config bytes".utf8)
        let result = try await sim[1].messenger.broadcast(.loopConfig, payload: config)
        #expect(await Self.waitForReceived(sim, nodes: [2]))
        #expect(await sim[1].events.wait { Self.deliveries($0, of: result.msgId).last?.acked == 1 })
        #expect(await sim.idle())
        #expect(await Self.received(sim[3]).isEmpty)

        sim.connect(2, 3)
        #expect(await Self.waitForReceived(sim, nodes: [3]))
        #expect(await sim[1].events.wait { Self.deliveries($0, of: result.msgId).last?.acked == 2 })
        #expect(await sim.idle())
        for i in 2...3 {
            let got = await Self.received(sim[i])
            #expect(got.map(\.msgId) == [result.msgId], "node \(i)")
            #expect(got.first?.type == .loopConfig && got.first?.payload == config)
            #expect(got.first?.senderId == NodeID(1)) // the editor check needs the originator
        }
        let replayed = try #require(sim.transmissions(of: result.msgId).first { $0.from == 2 && $0.to == 3 })
        #expect(try Envelope.decode(replayed.frame).isReplayed)
    }

    // 6 — in-sync peers re-linking replay nothing: each knows the other holds it.
    @Test func inSyncPeersRelinkingReplayNothing() async throws {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3]))
        #expect(await sim.idle())
        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.left.payload)
        #expect(await sim[1].events.wait { Self.deliveries($0).last?.acked == 2 })
        #expect(await sim.idle())
        let before = sim.transmissions(of: result.msgId).count

        // Both ends of a flapped link replay what they hold to each other.
        sim.disconnect(1, 2)
        #expect(await sim.settle())
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(await sim.idle())

        let replays = sim.transmissions(of: result.msgId).dropFirst(before).map { "\($0.from)>\($0.to)" }
        #expect(replays.isEmpty)
        for i in 1...3 {
            let expected = i == 1 ? [] : [result.msgId]
            #expect(await Self.received(sim[i]).map(\.msgId) == expected, "node \(i)")
        }
        #expect(Self.deliveries(await sim[1].events.events, of: result.msgId).map(\.acked) == [0, 1, 2])
    }

    // MARK: - Store-and-forward (scripted)

    /// Our frames sent on `link` of `type`, in send order.
    static func sent(_ t: ScriptedTransport, on link: LinkID, type: MessageType) -> [Envelope] {
        t.sent.filter { $0.link == link }.compactMap { try? Envelope.decode($0.frame) }.filter { $0.type == type }
    }

    // 5
    @Test func replayDropsMessagesOlderThanTenMinutes() async throws {
        let clock = ManualClock()
        let (t, m, rec) = Self.scripted(clock: clock)
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 801, sender: 9, timestampMillis: clock.wallMillis)))
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        clock.advance(by: 300)
        t.emit(.frame(l1, try Self.frame(msgId: 802, sender: 9, timestampMillis: clock.wallMillis)))
        #expect(await rec.wait { MessengerTests.received($0).count == 2 })
        #expect(await idle(m) { t.emittedFrames })
        // 801 is 631 s old (past retention plus the 30 s skew allowance), 802 is 331 s old.
        clock.advance(by: 331)

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        let replayed = Self.sent(t, on: l2, type: .preset)
        #expect(replayed.map(\.msgId) == [802])
        #expect(replayed.map(\.ttl) == [Messenger.defaultTTL - 1])
        #expect(t.sent(msgId: 802) == [l2]) // the new link only
    }

    // 5
    @Test func replayKeepsTheNewestTwoHundredNewestFirst() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        let ids = (1000 as UInt64)..<1205
        for id in ids { t.emit(.frame(l1, try Self.frame(msgId: id, sender: 9))) }
        #expect(await rec.wait { MessengerTests.received($0).count == ids.count })
        #expect(await idle(m) { t.emittedFrames })

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Self.sent(t, on: l2, type: .preset).map(\.msgId) == Array(ids.suffix(200).reversed()))
        // Hello first: the peer learns who we are before the catch-up.
        #expect(t.sent.first { $0.link == l2 }.flatMap { Self.type(of: $0.frame) } == .hello)
    }

    @Test func ownReliableMessagesReplayAsRelays() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        let result = try await m.broadcast(.preset, payload: TextPreset.right.payload)
        #expect(await idle(m) { t.emittedFrames })

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        let replayed = Self.sent(t, on: l2, type: .preset)
        #expect(replayed.map(\.msgId) == [result.msgId])
        #expect(replayed.map(\.ttl) == [Messenger.defaultTTL - 1])
        #expect(replayed.map(\.senderId) == [NodeID(1)])
        #expect(replayed.allSatisfy { $0.flags & Envelope.replayedFlag != 0 })
    }

    // 7
    @Test func onlyReliableMessagesAreStored() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        t.emit(.frame(l1, try Self.frame(.hello, msgId: 900, sender: 9, ttl: 1)))
        t.emit(.frame(l1, try Self.frame(.voiceClip, msgId: 901, sender: 9)))
        t.emit(.frame(l1, try Self.frame(.presence, msgId: 902, sender: 9)))
        t.emit(.frame(l1, try Self.ackFrame(msgId: 903, acking: 5, from: 9)))
        t.emit(.frame(l1, try MessengerTests.unknownFrame(msgId: 904, sender: 9)))
        t.emit(.frame(l1, try Self.frame(msgId: 905, sender: 9)))
        #expect(await rec.wait { MessengerTests.received($0).count == 2 })
        let voice = try await m.broadcast(.voiceClip, payload: try VoiceClip(packets: [Data([1])]).encoded())
        #expect(await idle(m) { t.emittedFrames })
        let ownAckIds = Set(t.sent.filter { Self.type(of: $0.frame) == .ack }.compactMap { MeshSim.msgId(of: $0.frame) })
        #expect(ownAckIds.count == 1)

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        let onL2 = t.sent.filter { $0.link == l2 }.compactMap { try? Envelope.decodeHeader($0.frame) }
        let notStored: Set<UInt64> = Set([900, 901, 902, 903, 904, voice.msgId]).union(ownAckIds)
        #expect(onL2.allSatisfy { !notStored.contains($0.msgId) })
        #expect(onL2.filter { $0.rawType == MessageType.preset.rawValue }.map(\.msgId) == [905])
        // What else crossed: our hello and the coalesced link-up presence.
        #expect(onL2.map(\.rawType).sorted() == [MessageType.preset, .hello, .presence].map(\.rawValue).sorted())
    }

    // 8
    @Test func storedFrameWithTTLOneIsNotReplayed() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 951, sender: 9, ttl: 1)))
        t.emit(.frame(l1, try Self.frame(msgId: 952, sender: 9, ttl: 2)))
        #expect(await rec.wait { MessengerTests.received($0).count == 2 })
        #expect(await idle(m) { t.emittedFrames })

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        let replayed = Self.sent(t, on: l2, type: .preset)
        #expect(replayed.map(\.msgId) == [952])
        #expect(replayed.map(\.ttl) == [1])
    }

    @Test func replayStopsWhenTheLinkDrops() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        for id in (1300 as UInt64)..<1303 { t.emit(.frame(l1, try Self.frame(msgId: id, sender: 9))) }
        #expect(await rec.wait { MessengerTests.received($0).count == 3 })
        #expect(await idle(m) { t.emittedFrames })

        t.hold(l2) // our hello parks, so the replay (which follows it) hasn't started
        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        t.emit(.linkDown(l2))
        #expect(await eventually { await m.currentPeers.allSatisfy { $0.link != l2 } })
        t.release(l2)
        #expect(await idle(m) { t.emittedFrames })
        #expect(Self.sent(t, on: l2, type: .preset).isEmpty)
    }

    // MARK: - Stale re-delivery (review #1)

    /// Raises `link` and has its peer `peer` say hello on it.
    static func upWithHello(_ link: LinkID, peer: UInt64, on t: ScriptedTransport, _ m: Messenger) async throws -> Bool {
        guard await Self.up([link], on: t, m) else { return false }
        t.emit(.frame(link, try Self.frame(.hello, msgId: UInt64.random(in: 1...UInt64.max), sender: peer, ttl: 1)))
        return await eventually { await m.currentPeers.contains { $0.link == link && $0.nodeId == NodeID(peer) } }
    }

    /// Our own ACKs of `msgId`, as distinct ACK envelopes (by their msgId).
    static func ownAckEnvelopes(_ t: ScriptedTransport, acking msgId: UInt64) -> Set<UInt64> {
        Set(t.sent.compactMap { sent -> UInt64? in
            guard let e = try? Envelope.decode(sent.frame), e.type == .ack, e.senderId == NodeID(1),
                  (try? Ack.decode(e.payload))?.contains(msgId) == true else { return nil }
            return e.msgId
        })
    }

    @Test func presetForgottenBySharedDedupIsNotDeliveredAgain() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1")
        #expect(await Self.up([l1], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 700, sender: 9)))
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        // More than the shared dedup holds (500) of other traffic pushes 700 out of it.
        for id in (10_000 as UInt64)..<10_600 { t.emit(.frame(l1, try Self.frame(.presence, msgId: id, sender: 8))) }
        #expect(await idle(m) { t.emittedFrames })

        // A neighbour replays it (one hop further on).
        t.emit(.frame(l1, try Self.frame(msgId: 700, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [700])
        #expect(Self.ownAckEnvelopes(t, acking: 700).count == 1)
    }

    @Test func presetPastRetentionByOriginAgeIsDroppedEntirely() async throws {
        let clock = ManualClock()
        let (t, m, rec) = Self.scripted(clock: clock)
        let l1 = LinkID("L1"), l2 = LinkID("L2"), l3 = LinkID("L3")
        #expect(await Self.up([l1, l2], on: t, m))
        clock.advance(by: 700)
        let stale = clock.wallMillis - 631_000 // retention + 30 s skew + 1 s
        t.emit(.frame(l1, try Self.frame(msgId: 710, sender: 9, timestampMillis: stale)))
        t.emit(.frame(l1, try Self.frame(msgId: 711, sender: 9, timestampMillis: clock.wallMillis - 620_000)))
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [711]) // within the skew allowance
        #expect(t.sent(msgId: 710).isEmpty) // not relayed
        #expect(Self.ownAckEnvelopes(t, acking: 710).isEmpty)

        #expect(try await Self.upWithHello(l3, peer: 5, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 710).isEmpty) // not stored, so not replayed
    }

    @Test func carriedPresetExpiresByOriginAgeNotLocalStoreTime() async throws {
        let sim = MeshSim(count: 3)
        defer { sim.shutdown() }
        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        sim.advance(by: 9 * 60)
        // 1 carries it to 2 at 9 min: still fresh, so 2 delivers and stores it.
        sim.connect(1, 2)
        #expect(await Self.waitForReceived(sim, nodes: [2]))
        #expect(await sim.idle())
        sim.disconnect(1, 2)
        #expect(await sim.settle())
        sim.advance(by: 2 * 60) // 11 min since 1 sent it, 2 min since 2 stored it
        sim.connect(2, 3)
        #expect(await sim.settle())
        #expect(await sim.idle())
        #expect(await Self.received(sim[2]).map(\.msgId) == [result.msgId])
        #expect(await Self.received(sim[3]).isEmpty)
        #expect(sim.transmissions(of: result.msgId).allSatisfy { $0.to != 3 })
    }

    // MARK: - Replayed frames and the roster (review #2)

    @Test func replayedOrOldPresetLeavesTheRosterAlone() async throws {
        let clock = ManualClock()
        let (t, m, rec) = Self.scripted(clock: clock)
        let l1 = LinkID("L1")
        #expect(await Self.up([l1], on: t, m))
        // Rider 9 is three hops away, last heard at 0.
        t.emit(.frame(l1, try Self.frame(.presence, msgId: 600, sender: 9, ttl: 6, timestampMillis: clock.wallMillis)))
        #expect(await eventually { await Self.hops(of: 9, in: m) == 3 })
        clock.advance(by: 61)
        #expect(await m.currentRoster.first { $0.nodeId == NodeID(9) }?.segments(now: clock.now) == 1)

        // A replayed preset (fresh timestamp, flagged) and an unflagged one carried for
        // three minutes (past the 2-min live window), both arriving over one hop.
        t.emit(.frame(l1, try Self.frame(
            msgId: 601, sender: 9, ttl: 8, flags: Envelope.replayedFlag, timestampMillis: clock.wallMillis
        )))
        t.emit(.frame(l1, try Self.frame(msgId: 602, sender: 9, ttl: 8, timestampMillis: clock.wallMillis - 180_000)))
        // A duplicate of the replayed one too.
        t.emit(.frame(l1, try Self.frame(
            msgId: 601, sender: 9, ttl: 7, flags: Envelope.replayedFlag, timestampMillis: clock.wallMillis
        )))
        #expect(await rec.wait { MessengerTests.received($0).count == 2 })
        #expect(await idle(m) { t.emittedFrames })

        let entry = try #require(await m.currentRoster.first { $0.nodeId == NodeID(9) })
        #expect(entry.lastHeard == 0)
        #expect(entry.hops == 3)
        #expect(entry.segments(now: clock.now) == 1)
        // Still silent for over a minute, so our own preset doesn't expect it.
        let result = try await m.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await rec.wait { Self.deliveries($0, of: result.msgId) == [Delivery(msgId: result.msgId, acked: 0, expected: 0)] })
    }

    static func hops(of node: UInt64, in m: Messenger) async -> Int? {
        await m.currentRoster.first { $0.nodeId == NodeID(node) }?.hops
    }

    // MARK: - ACK cost (review #3)

    /// msgIds an ACK payload acknowledges.
    static func ackedIds(_ payload: Data) -> [UInt64] {
        (try? Ack.decode(payload)) ?? []
    }

    /// ACK envelopes that crossed the air acknowledging any of `msgIds`.
    static func ackTransmissionCount(_ sim: MeshSim, acking msgIds: Set<UInt64>) -> Int {
        sim.radio.transmissions.count { tx in
            guard let e = MeshSim.opened(tx.frame), e.type == .ack else { return false }
            return !msgIds.isDisjoint(with: Self.ackedIds(e.payload))
        }
    }

    /// Node 1 sends a preset once every node knows every other; returns its
    /// ACK transmissions once all `n − 1` riders have acked.
    static func ackCostOfOnePreset(_ sim: MeshSim, riders: Int) async throws -> Int {
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], Set(2...(riders + 1))))
        #expect(await sim.idle())
        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await sim[1].events.wait { Self.deliveries($0, of: result.msgId).last?.acked == riders })
        #expect(await sim.idle())
        #expect(Self.deliveries(await sim[1].events.events, of: result.msgId).last
            == Delivery(msgId: result.msgId, acked: riders, expected: riders))
        return Self.ackTransmissionCount(sim, acking: [result.msgId])
    }

    @Test func fullMeshOfSixAcksOverDirectLinksOnly() async throws {
        let sim = MeshSim(count: 6)
        defer { sim.shutdown() }
        sim.connectFullMesh()
        let count = try await Self.ackCostOfOnePreset(sim, riders: 5)
        print("ACK transmissions, full mesh of 6:", count)
        // Every rider is the sender's direct peer: one ttl-1 ACK each.
        #expect(count == 5)
    }

    /// Line 1 – … – n, preset from 1: rider k is k − 1 hops out. Rider 2 acks
    /// straight back (1 transmission). Rider k ≥ 3 floods with ttl k: k − 1
    /// transmissions back to 1 (whose only other link is served) and
    /// min(n − k, k) onward. For n = 6: 1 + 5 + 5 + 5 + 5 = 21.
    static func lineAckBound(_ n: Int) -> Int {
        1 + (3...n).reduce(0) { $0 + ($1 - 1) + min(n - $1, $1) }
    }

    @Test func lineOfSixAcksWithinTheHopLimitedBound() async throws {
        let sim = MeshSim.line(6)
        defer { sim.shutdown() }
        let count = try await Self.ackCostOfOnePreset(sim, riders: 5)
        print("ACK transmissions, line of 6:", count, "bound", Self.lineAckBound(6))
        #expect(Self.lineAckBound(6) == 21)
        #expect(count <= Self.lineAckBound(6))
    }

    /// {1, 2} and {3, 4, 5, 6} (both lines) merge over 2 – 3 while 1 holds
    /// S = 20 presets the right side missed. Each of the |B| = 4 riders
    /// batches its ACKs into ⌈S/32⌉ = 1 envelope; an envelope floods at most
    /// once over each link in each direction (every node relays a msgId
    /// once, never back over a served link), so its cost is ≤ 2E = 10 for
    /// the merged line's E = 5 links. Bound: 4 × 1 × 10 = 40.
    @Test func partitionMergeBatchesAcks() async throws {
        let sim = MeshSim(count: 6, replayPacing: .zero, ackWindow: .milliseconds(300))
        defer { sim.shutdown() }
        sim.connect(1, 2)
        for i in 3..<6 { sim.connect(i, i + 1) }
        #expect(await sim.settle())
        #expect(await sim.idle())
        var ids: Set<UInt64> = []
        for _ in 0..<20 {
            ids.insert(try await sim[1].messenger.broadcast(.preset, payload: TextPreset.regroup.payload).msgId)
        }
        #expect(await Self.waitForReceived(sim, nodes: [2], count: 20))
        #expect(await sim.idle())
        let before = Self.ackTransmissionCount(sim, acking: ids)

        sim.connect(2, 3)
        #expect(await Self.waitForReceived(sim, nodes: 3...6, count: 20))
        #expect(await sim[1].events.wait { events in
            ids.allSatisfy { Self.deliveries(events, of: $0).last?.acked == 5 }
        })
        #expect(await sim.idle())
        let merge = Self.ackTransmissionCount(sim, acking: ids) - before
        let bound = 4 * ((20 + 31) / 32) * (2 * 5)
        print("ACK transmissions, partition merge S=20 |B|=4:", merge, "bound", bound)
        #expect(merge <= bound)
    }

    @Test func ackToADirectPeerGoesOverItsLinkOnlyWithTTLOne() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(try await Self.upWithHello(l1, peer: 9, on: t, m))
        #expect(try await Self.upWithHello(l2, peer: 8, on: t, m))
        // 9's preset reaches us the long way round, via 8: still acked straight to 9.
        t.emit(.frame(l2, try Self.frame(msgId: 720, sender: 9, ttl: 7)))
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
        let acks = Self.sent(t, on: l1, type: .ack) + Self.sent(t, on: l2, type: .ack)
        #expect(acks.count == 1)
        #expect(Self.sent(t, on: l1, type: .ack).map(\.ttl) == [1])
        #expect(try acks.map { try Ack.decode($0.payload) } == [[720]])
    }

    @Test func ackFloodTTLIsHopsTravelledPlusOne() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 730, sender: 9, ttl: 5))) // 4 hops
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
        let acks = Self.sent(t, on: l1, type: .ack) + Self.sent(t, on: l2, type: .ack)
        #expect(acks.map(\.ttl) == [5, 5])
        #expect(Set(acks.map(\.msgId)).count == 1)
    }

    @Test func acksWithinTheWindowShareEnvelopesOfAtMost32() async throws {
        // The window is held shut until every frame is in, so the split does
        // not depend on how fast the machine receives 40 frames.
        let window = Duration.milliseconds(300)
        let gate = SleepGate(holding: window)
        let (t, m, rec) = Self.scripted(ackWindow: window, sleep: { await gate.sleep($0) })
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        let ids = (2000 as UInt64)..<2040
        // Two hops and eight: the batch floods at the larger ttl.
        for id in ids { t.emit(.frame(l1, try Self.frame(msgId: id, sender: 9, ttl: id == 2000 ? 1 : 7))) }
        #expect(await rec.wait { MessengerTests.received($0).count == ids.count })
        #expect(Self.sent(t, on: l2, type: .ack).isEmpty)
        #expect(await eventually { gate.parked == 1 })
        gate.open()
        #expect(await idle(m) { t.emittedFrames })
        let acks = Self.sent(t, on: l2, type: .ack)
        #expect(acks.count == 2)
        let batches = try acks.map { try Ack.decode($0.payload) }
        #expect(batches.map(\.count).sorted() == [8, 32])
        #expect(Set(batches.flatMap { $0 }) == Set(ids))
        #expect(acks.allSatisfy { $0.ttl == Messenger.defaultTTL })
        #expect(Self.sent(t, on: l1, type: .ack).count == 2)
    }

    // MARK: - Replay: holders and per-link generation (review #4, #5)

    @Test func staleReplayStopsWhenItsLinkFlapsMidReplay() async throws {
        let (t, m, rec) = Self.scripted(replayPacing: .milliseconds(200))
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1], on: t, m))
        let ids = (1400 as UInt64)..<1404
        for id in ids { t.emit(.frame(l1, try Self.frame(msgId: id, sender: 9))) }
        #expect(await rec.wait { MessengerTests.received($0).count == ids.count })
        #expect(await idle(m) { t.emittedFrames })

        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await eventually { Self.sent(t, on: l2, type: .preset).count == 1 })
        // Down and straight back up while the first replay sleeps between frames.
        t.emit(.linkDown(l2))
        #expect(await eventually { await m.currentPeers.allSatisfy { $0.link != l2 } })
        let mark = t.sent.count
        #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
        #expect(await idle(m) { t.emittedFrames })

        let after = t.sent.dropFirst(mark).filter { $0.link == l2 }
            .compactMap { try? Envelope.decode($0.frame) }.filter { $0.type == .preset }.map(\.msgId)
        #expect(after.count == Set(after).count, "sent twice after the re-link: \(after)")
    }

    @Test func flappingLinkReplaysEachMessageOncePerPeer() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(try await Self.upWithHello(l1, peer: 8, on: t, m))
        let ids = (1500 as UInt64)..<1503
        for id in ids { t.emit(.frame(l1, try Self.frame(msgId: id, sender: 9, ttl: 7))) }
        #expect(await rec.wait { MessengerTests.received($0).count == ids.count })
        #expect(await idle(m) { t.emittedFrames })

        for _ in 0..<10 {
            #expect(try await Self.upWithHello(l2, peer: 7, on: t, m))
            #expect(await idle(m) { t.emittedFrames })
            t.emit(.linkDown(l2))
            #expect(await eventually { await m.currentPeers.allSatisfy { $0.link != l2 } })
        }
        let replayed = Self.sent(t, on: l2, type: .preset).map(\.msgId)
        print("replayed over a link flapping 10 times:", replayed.count, "frames for", ids.count, "msgIds")
        #expect(replayed.sorted() == Array(ids))
        // Never back to the neighbour it came from, nor its originator.
        #expect(Self.sent(t, on: l1, type: .preset).isEmpty)
    }

    @Test func joiningNodeGetsEachMissingPresetOncePerNeighbour() async throws {
        let sim = MeshSim(count: 4)
        defer { sim.shutdown() }
        sim.connect(1, 2); sim.connect(1, 3); sim.connect(2, 3)
        #expect(await sim.settle())
        #expect(await Self.rosterLists(sim[1], [2, 3]))
        #expect(await sim.idle())
        let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await sim[1].events.wait { Self.deliveries($0).last?.acked == 2 })
        #expect(await sim.idle())
        let amongThree = sim.transmissions(of: result.msgId).count

        // Rider 4 arrives within range of all three at once.
        for i in 1...3 { sim.connect(i, 4) }
        #expect(await Self.waitForReceived(sim, nodes: [4]))
        #expect(await sim.idle())
        let toFour = sim.transmissions(of: result.msgId).filter { $0.to == 4 }.map(\.from)
        print("copies of the missing preset sent to the joining node (K = 3):", toFour.count)
        #expect(toFour.count <= 3)
        #expect(toFour.count == Set(toFour).count) // each neighbour at most once
        #expect(await Self.received(sim[4]).map(\.msgId) == [result.msgId])
        // And nobody replays it among 1, 2, 3, who all hold it.
        #expect(sim.transmissions(of: result.msgId).filter { $0.to != 4 && $0.from != 4 }.count == amongThree)
    }
}
