import Foundation
import Testing
@testable import EntercomCore

/// Spec §6: multi-hop behaviour, proven on the in-memory mesh simulator.
@Suite struct RelayTests {
    static func received(_ node: MeshSim.Node) async -> [Envelope] {
        await node.events.events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    static func rosterSnapshots(_ events: [MessengerEvent]) -> [[RosterEntry]] {
        events.compactMap { if case .rosterChanged(let entries) = $0 { return entries } else { return nil } }
    }

    /// Waits until each listed node has received `count` relayed messages.
    static func waitForReceived(_ sim: MeshSim, nodes: some Sequence<Int>, count: Int = 1) async -> Bool {
        for i in nodes {
            guard await sim[i].events.wait(until: { events in
                events.count { if case .received = $0 { true } else { false } } >= count
            }) else { return false }
        }
        return true
    }

    /// Lets any stray duplicates arrive before asserting "exactly once".
    static func settleStragglers() async throws {
        try await Task.sleep(for: .milliseconds(100))
    }

    // 1
    @Test func lineOfFiveDeliversEverywhereOnce() async throws {
        let sim = MeshSim.line(5)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        try await sim[1].messenger.broadcast(.preset, payload: Preset.regroup.payload)

        #expect(await Self.waitForReceived(sim, nodes: 2...5))
        try await Self.settleStragglers()
        for i in 2...5 {
            let got = await Self.received(sim[i])
            #expect(got.count == 1, "node \(i)")
            #expect(got.first?.senderId == NodeID(1))
        }
        let atFive = try #require(await Self.received(sim[5]).first)
        #expect(Messenger.hops(ttl: atFive.ttl) == 4)
        #expect(await sim[5].messenger.currentRoster.first { $0.nodeId == NodeID(1) }?.hops == 4)
        #expect(await Self.received(sim[1]).isEmpty)
    }

    // 2
    @Test func ringOfSixDeliversEachMessageOnce() async throws {
        let sim = MeshSim.ring(6)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        try await sim[1].messenger.broadcast(.preset, payload: Preset.left.payload)
        try await sim[4].messenger.broadcast(.preset, payload: Preset.right.payload)

        #expect(await Self.waitForReceived(sim, nodes: [2, 3, 5, 6], count: 2))
        #expect(await Self.waitForReceived(sim, nodes: [1, 4], count: 1))
        try await Self.settleStragglers()
        for i in 1...6 {
            let senders = await Self.received(sim[i]).map(\.senderId.raw).sorted()
            let expected: [UInt64] = i == 1 ? [4] : i == 4 ? [1] : [1, 4]
            #expect(senders == expected, "node \(i)")
        }
    }

    // 3
    @Test func ttlStopsAfterEightHops() async throws {
        let sim = MeshSim.line(10)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        try await sim[1].messenger.broadcast(.preset, payload: Preset.hazard.payload)

        #expect(await Self.waitForReceived(sim, nodes: 2...9))
        try await Self.settleStragglers()
        for i in 2...9 {
            let got = await Self.received(sim[i])
            #expect(got.count == 1, "node \(i)")
            #expect(got.first.map { Messenger.hops(ttl: $0.ttl) } == i - 1, "node \(i)")
        }
        #expect(await Self.received(sim[10]).isEmpty)
    }

    // 4
    @Test func helloIsNeverForwarded() async throws {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())
        // Node 1's presence crossing node 2 proves node 2 relays at all.
        #expect(await eventually { await sim[3].messenger.currentRoster.contains { $0.nodeId == NodeID(1) } })
        try await Self.settleStragglers()

        let atThree = sim[3].transport.receivedFrames.compactMap { try? Envelope.decode($0) }
        #expect(atThree.contains { $0.type == .presence && $0.senderId == NodeID(1) })
        #expect(!atThree.contains { $0.type == .hello && $0.senderId == NodeID(1) })
        #expect(atThree.filter { $0.type == .hello }.map(\.senderId) == [NodeID(2)])
        #expect(atThree.allSatisfy { $0.type != .hello || $0.ttl == 1 })
    }

    // 5
    @Test func brokenLineStopsAtTheGap() async throws {
        let sim = MeshSim.line(5)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        sim.disconnect(2, 3)
        sim.disconnect(3, 4)
        #expect(await sim.settle())
        try await sim[1].messenger.broadcast(.preset, payload: Preset.stopping.payload)

        #expect(await Self.waitForReceived(sim, nodes: [2]))
        try await Self.settleStragglers()
        for i in 3...5 {
            #expect(await Self.received(sim[i]).isEmpty, "node \(i)")
        }
    }

    // 6
    @Test func presenceFillsEveryRosterWithHopsAndNames() async throws {
        let sim = MeshSim.line(5)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        for node in sim.nodes { await node.messenger.tickPresence() }

        for i in 1...5 {
            let expected = (1...5).filter { $0 != i }
                .sorted { abs($0 - i) != abs($1 - i) ? abs($0 - i) < abs($1 - i) : $0 < $1 }
                .map { j in "N\(j)·\(abs(j - i))" }
            let ok = await eventually {
                await sim[i].messenger.currentRoster.map { "\($0.name ?? "?")·\($0.hops)" } == expected
            }
            let roster = await sim[i].messenger.currentRoster
            #expect(ok, "node \(i): \(roster)")
        }
        // Presence feeds the roster only; it is never surfaced as a message.
        for node in sim.nodes { #expect(await Self.received(node).isEmpty) }
    }

    // 7
    @Test func signalAgeFadesThenDropsWithEvents() async throws {
        let sim = MeshSim.line(2)
        defer { sim.shutdown() }
        // Node 2 sends node 1 exactly a hello and a link-up presence, then
        // stays silent; wait until node 1 has handled both, so no late frame
        // refreshes `lastHeard` after the clock moves.
        let caughtUp = await eventually {
            guard sim[1].transport.receivedFrames.count == 2 else { return false }
            return await sim[1].messenger.framesHandled == 2
        }
        #expect(caughtUp)
        let n2 = NodeID(2)
        let events = sim[1].events
        #expect(await events.wait { Self.rosterSnapshots($0).last?.map(\.nodeId) == [n2] })
        let initial = Self.rosterSnapshots(await events.events)
        #expect(initial.last?.map(\.nodeId) == [n2])
        #expect(initial.last?.first?.segments(now: sim.clock.now) == 4)
        var seen = initial.count

        for (advance, segments) in [(10.0, 2), (51.0, 1)] {
            sim.advance(by: advance)
            await sim[1].messenger.tickPresence()
            let expected = seen + 1
            #expect(await events.wait { Self.rosterSnapshots($0).count >= expected }, "at \(sim.clock.now) s")
            let snapshots = Self.rosterSnapshots(await events.events)
            #expect(snapshots.count == expected, "at \(sim.clock.now) s")
            #expect(snapshots.last?.map(\.nodeId) == [n2])
            #expect(snapshots.last?.first?.segments(now: sim.clock.now) == segments, "at \(sim.clock.now) s")
            seen = snapshots.count
        }

        // A tick with no change in bars emits nothing.
        sim.advance(by: 100)
        await sim[1].messenger.tickPresence()
        try await Self.settleStragglers()
        #expect(Self.rosterSnapshots(await events.events).count == seen)

        sim.advance(by: 140) // 301 s since node 2 was last heard
        await sim[1].messenger.tickPresence()
        let expected = seen + 1
        #expect(await events.wait { Self.rosterSnapshots($0).count >= expected })
        let snapshots = Self.rosterSnapshots(await events.events)
        #expect(snapshots.count == expected)
        #expect(snapshots.last == [])
        #expect(await sim[1].messenger.currentRoster.isEmpty)
    }

    // 8
    @Test func relayedClipIsByteIdentical() async throws {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        let clip = VoiceClip(packets: (0..<50).map { i in Data((0..<40).map { UInt8((i * 7 + $0) & 0xFF) }) })
        let payload = try clip.encoded()
        try await sim[1].messenger.broadcast(.voiceClip, payload: payload)

        #expect(await Self.waitForReceived(sim, nodes: [3]))
        let sent = try #require(sim[2].transport.receivedFrames.compactMap { try? Envelope.decode($0) }
            .first { $0.type == .voiceClip })
        let relayed = try #require(await Self.received(sim[3]).first)
        #expect(relayed.payload == payload)
        #expect(try VoiceClip.decode(relayed.payload) == clip)
        #expect(relayed.msgId == sent.msgId)
        #expect(relayed.senderId == NodeID(1))
        #expect(relayed.timestampMillis == sent.timestampMillis)
        #expect(sent.ttl == Messenger.defaultTTL)
        #expect(relayed.ttl == Messenger.defaultTTL - 1)
    }
}
