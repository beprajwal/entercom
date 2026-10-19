import CryptoKit
import EntercomLoop
import Foundation
import Testing
@testable import EntercomCore

/// M3 spec §6 on the simulator: loops sharing the air stay apart, and loop
/// config edits converge.
@Suite struct LoopMeshTests {
    static let otherLoop = LoopCipher(key: SymmetricKey(data: Data(repeating: 0x0B, count: 32)))

    static func received(_ node: MeshSim.Node) async -> [Envelope] {
        await node.events.events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    @Test func twoLoopsInOneMeshNeverDeliverOrRelayEachOthersFrames() async throws {
        // Loop A = {1, 2, 3}, loop B = {4, 5, 6}, interleaved on the air:
        //   1 – 2 – 3        (A's own line)
        //   4 – 5 – 6        (B's own line)
        //   1 – 4, 2 – 5, 3 – 6, 2 – 4 (radios of different loops in range)
        let sim = MeshSim(count: 6, sealer: { $0 <= 3 ? MeshSim.loopSealer : Self.otherLoop })
        defer { sim.shutdown() }
        sim.link([(1, 2), (2, 3), (4, 5), (5, 6), (1, 4), (2, 5), (3, 6), (2, 4)])
        // Only same-loop links verify (their hellos open): links into the
        // other loop stay up on the radio but never become peers.
        #expect(await eventually {
            for node in sim.nodes {
                let loop: Set<Int> = node.number <= 3 ? [1, 2, 3] : [4, 5, 6]
                let peers = await node.messenger.currentPeers.compactMap { SimTransport.node(of: $0.link) }.sorted()
                if peers != sim.radio.neighbours(of: node.number).filter(loop.contains) { return false }
            }
            return true
        })
        #expect(await sim.idle())
        for node in sim.nodes { await node.messenger.tickPresence() }
        #expect(await sim.idle())

        let fromA = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        let fromB = try await sim[4].messenger.broadcast(.preset, payload: TextPreset.left.payload)
        let clipB = try await sim[6].messenger.broadcast(.voiceClip, payload: try VoiceClip(packets: [Data([9])]).encoded())
        #expect(await sim.idle())

        let loopA: Set<Int> = [1, 2, 3], loopB: Set<Int> = [4, 5, 6]
        for node in sim.nodes {
            let mine = loopA.contains(node.number) ? loopA : loopB
            let got = await Self.received(node)
            #expect(got.allSatisfy { mine.contains(Int($0.senderId.raw)) }, "node \(node.number) heard the other loop")
            // Roster and peer names only ever show the node's own loop.
            let roster = Set(await node.messenger.currentRoster.map { Int($0.nodeId.raw) })
            #expect(roster == mine.subtracting([node.number]), "node \(node.number)")
            let named = await node.messenger.currentPeers.filter { $0.name != nil }.compactMap { $0.nodeId.map { Int($0.raw) } }
            #expect(Set(named).isSubset(of: mine), "node \(node.number)")
            // Each node has links into the other loop, so it saw (and dropped) its traffic.
            #expect(await node.messenger.sealFailures[.foreignLoop, default: 0] > 0, "node \(node.number)")
            #expect(await node.messenger.sealFailures.keys.allSatisfy { $0 == .foreignLoop })
        }
        #expect(await Self.received(sim[2]).map(\.msgId) == [fromA.msgId])
        #expect(await Self.received(sim[3]).map(\.msgId) == [fromA.msgId])
        #expect(Set(await Self.received(sim[5]).map(\.msgId)) == [fromB.msgId, clipB.msgId])

        // Nobody relays a frame of the other loop: every copy of a message
        // on the air was sent by a member of its own loop.
        for (msgId, members) in [(fromA.msgId, loopA), (fromB.msgId, loopB), (clipB.msgId, loopB)] {
            let senders = Set(sim.transmissions(of: msgId).map(\.from))
            #expect(senders.isSubset(of: members), "\(msgId) sent by \(senders)")
        }
        // No ACK, presence or hello of one loop is ever forwarded by the other.
        for tx in sim.radio.transmissions {
            guard let raw = try? Envelope.decodeHeader(tx.frame) else { continue }
            let origin = Int(raw.senderId.raw)
            if tx.from != origin {
                #expect(loopA.contains(origin) == loopA.contains(tx.from), "\(tx.from) relayed \(origin)'s frame")
            }
        }
    }

    /// What the app does with each node's events: apply loop config
    /// messages with `LoopConfig.applying(_:sentBy:)`, starting from the
    /// node's own config (including its own edit, if any).
    static func applied(_ node: MeshSim.Node, start: LoopConfig) async -> LoopConfig {
        var config = start
        for envelope in await received(node) where envelope.type == .loopConfig {
            guard let incoming = try? LoopConfigMessage.decode(envelope.payload),
                  let next = try? config.applying(incoming, sentBy: envelope.senderId) else { continue }
            config = next
        }
        return config
    }

    @Test func concurrentConfigEditsConvergeOnEveryNode() async throws {
        let base = try LoopConfig(name: "SUNDAY RIDE", template: .ride, version: 1, editor: NodeID(1))
        let sim = MeshSim.line(5)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await sim.idle())

        // Split {1, 2} | {3, 4, 5}; nodes 1 and 5 both edit version 1 at
        // the same moment, unaware of each other.
        sim.disconnect(2, 3)
        #expect(await sim.settle())
        let editOne = try base.edited(by: NodeID(1), name: "MORNING RIDE")
        let editFive = try base.edited(by: NodeID(5), template: .trek)
        _ = try await sim[1].messenger.broadcast(.loopConfig, payload: LoopConfigMessage.payload(editOne))
        _ = try await sim[5].messenger.broadcast(.loopConfig, payload: LoopConfigMessage.payload(editFive))
        #expect(await sim.idle())
        #expect(await Self.applied(sim[2], start: base) == editOne)
        #expect(await Self.applied(sim[3], start: base) == editFive)

        // Heal: store-and-forward carries each edit across, and every node
        // settles on the same winner (same version, higher editor NodeID).
        sim.connect(2, 3)
        #expect(await sim.idle())
        let expected = LoopConfig.merge(editOne, editFive)
        #expect(expected == editFive)
        for node in sim.nodes {
            let start = node.number == 1 ? editOne : node.number == 5 ? editFive : base
            #expect(await Self.applied(node, start: start) == expected, "node \(node.number)")
        }
    }

    @Test func aConfigForgedUnderAnotherEditorIsRejected() async throws {
        // A member publishing a config stamped with someone else's NodeID
        // (to win ties) is caught by the authenticated envelope sender.
        let base = try LoopConfig(name: "RIDE", template: .ride, version: 1, editor: NodeID(1))
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        let forged = try base.edited(by: NodeID(99), name: "MINE NOW")
        _ = try await sim[3].messenger.broadcast(.loopConfig, payload: LoopConfigMessage.payload(forged))
        #expect(await sim.idle())
        let got = try #require(await Self.received(sim[1]).first)
        #expect(got.senderId == NodeID(3))
        #expect(throws: LoopConfigRejection.editorMismatch) {
            try base.applying(try LoopConfigMessage.decode(got.payload), sentBy: got.senderId)
        }
        #expect(await Self.applied(sim[1], start: base) == base)
    }

    // MARK: - M3.1 §8: end for everyone

    /// The simulator's loop as its starter, node 1, holds it.
    static func starterLoop() throws -> Loop {
        let signingKey = Curve25519.Signing.PrivateKey()
        let starter = try LoopStarter(
            publicKey: signingKey.publicKey.rawRepresentation, nodeId: NodeID(1), name: "N1", startedAt: Date()
        )
        return Loop(
            loopId: LoopID(Data(repeating: 0x1D, count: 16))!, key: MeshSim.loopKey,
            config: try LoopConfig(name: "SUNDAY RIDE", template: .ride, version: 1, editor: NodeID(1)),
            starter: starter, signingKey: signingKey
        )
    }

    /// What the app does with a node's loop end messages: verify each
    /// against the starter's key from the invite. The first valid one ends
    /// the loop; the rest are counted.
    static func ends(_ node: MeshSim.Node, loop: Loop) async -> (ended: LoopEnd?, rejected: [LoopEndRejection]) {
        var ended: LoopEnd?
        var rejected: [LoopEndRejection] = []
        for envelope in await received(node) where envelope.type == .loopEnd {
            do {
                let end = try loop.verifyEnd(envelope.payload)
                if ended == nil { ended = end }
            } catch {
                rejected.append(error)
            }
        }
        return (ended, rejected)
    }

    @Test func theStartersEndReachesEveryMemberIncludingOneThatRejoinsLater() async throws {
        let starterLoop = try Self.starterLoop()
        let memberLoop = starterLoop.withoutSigningKey
        // 1 – 2 – 3 on air; 4 is out of range when the loop ends.
        let sim = MeshSim(count: 4)
        defer { sim.shutdown() }
        sim.link([(1, 2), (2, 3)])
        #expect(await sim.settle())
        #expect(await sim.idle())

        let endedAt = Date(timeIntervalSince1970: TimeInterval(sim.clock.wallMillis) / 1000)
        let payload = try LoopEndMessage.payload(ending: starterLoop, at: endedAt)
        let sent = try await sim[1].messenger.broadcast(.loopEnd, payload: payload)
        #expect(await sim.idle())
        for i in 2...3 {
            let result = await Self.ends(sim[i], loop: memberLoop)
            #expect(result.ended?.endedBy == "N1", "node \(i)")
            #expect(result.ended?.loopId == starterLoop.loopId)
            #expect(result.rejected.isEmpty)
        }
        #expect(await Self.ends(sim[4], loop: memberLoop).ended == nil)
        // Reliable: every member on air acked it.
        #expect(await sim[1].events.wait { ReliableTests.deliveries($0, of: sent.msgId).last?.acked == 2 })

        // The starter and 2 finish their grace and go off the air; 3 is
        // still in its grace when 4 comes into range, and replays the end.
        sim[1].transport.stop()
        sim[2].transport.stop()
        sim.connect(3, 4)
        #expect(await sim.idle())
        let late = await Self.ends(sim[4], loop: memberLoop)
        #expect(late.ended?.endedBy == "N1")
        #expect(abs(try #require(late.ended).endedAt.timeIntervalSince(endedAt)) < 0.001)
        let got = try #require(await Self.received(sim[4]).first { $0.type == .loopEnd })
        #expect(got.isReplayed)
        #expect(got.senderId == NodeID(1))

        // Everyone has ended: every radio is off and nothing is linked.
        sim[3].transport.stop()
        sim[4].transport.stop()
        #expect(await sim.idle())
        for node in sim.nodes { #expect(sim.radio.neighbours(of: node.number).isEmpty, "node \(node.number)") }
        // An end on a loop with no one left on air carries nowhere.
        #expect(sim.transmissions(of: sent.msgId).allSatisfy { $0.from != 4 })
    }

    @Test func aMemberCannotEndTheLoopForEveryone() async throws {
        // Node 2 has the loop key (its frames seal and open fine) but not
        // the starter's signing key.
        let memberLoop = try Self.starterLoop().withoutSigningKey
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await sim.idle())

        let forger = Curve25519.Signing.PrivateKey()
        let millis = sim.clock.wallMillis
        var forged = memberLoop.loopId.bytes
        withUnsafeBytes(of: millis.bigEndian) { forged.append(contentsOf: $0) }
        forged += try forger.signature(for: LoopEndMessage.signedBytes(loopId: memberLoop.loopId, endedAtMillis: millis))
        _ = try await sim[2].messenger.broadcast(.loopEnd, payload: forged)
        // And one with no signature at all.
        _ = try await sim[2].messenger.broadcast(.loopEnd, payload: forged.prefix(24) + Data(count: 64))
        #expect(await sim.idle())

        for i in [1, 3] {
            let result = await Self.ends(sim[i], loop: memberLoop)
            #expect(result.ended == nil, "node \(i) ended on a member's word")
            #expect(result.rejected == [.badSignature, .badSignature], "node \(i)")
        }
    }
}
