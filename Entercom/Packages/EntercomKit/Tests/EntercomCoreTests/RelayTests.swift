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


    // 1
    @Test func lineOfFiveDeliversEverywhereOnce() async throws {
        let sim = MeshSim.line(5)
        defer { sim.shutdown() }
        #expect(await sim.settle())

        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.regroup.payload)

        #expect(await Self.waitForReceived(sim, nodes: 2...5))
        #expect(await sim.idle())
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

        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.left.payload)
        try await sim[4].messenger.broadcast(.preset, payload: TextPreset.right.payload)

        #expect(await Self.waitForReceived(sim, nodes: [2, 3, 5, 6], count: 2))
        #expect(await Self.waitForReceived(sim, nodes: [1, 4], count: 1))
        #expect(await sim.idle())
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

        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)

        #expect(await Self.waitForReceived(sim, nodes: 2...9))
        #expect(await sim.idle())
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
        #expect(await sim.idle())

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
        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.stopping.payload)

        #expect(await Self.waitForReceived(sim, nodes: [2]))
        #expect(await sim.idle())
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

        for (advance, segments) in [(15.0, 2), (46.0, 1)] {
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
        #expect(await sim.idle())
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

    // MARK: - Broadcast storm

    /// Floods one preset from node 1 once the mesh is quiet, waits for every
    /// node to get it and the mesh to go quiet again, and returns every
    /// delivered copy of it. Checks the invariants that hold on any topology.
    static func floodOnce(_ sim: MeshSim) async throws -> [SimRadio.Transmission] {
        #expect(await sim.settle())
        #expect(await sim.idle())
        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.regroup.payload)
        let others = 2...sim.nodes.count
        #expect(await waitForReceived(sim, nodes: others))
        #expect(await sim.idle())
        let msgId = try #require(await received(sim[2]).first?.msgId)
        let tx = sim.transmissions(of: msgId)

        for i in others {
            #expect(await received(sim[i]).count == 1, "node \(i) gets it exactly once")
        }
        // The originator sends to each neighbour once and never gets an echo.
        #expect(tx.filter { $0.from == 1 }.count == sim.radio.neighbours(of: 1).count)
        #expect(!tx.contains { $0.to == 1 })
        // No node sends it back over the link it first arrived on.
        for i in others {
            let parent = try #require(tx.first { $0.to == i }?.from)
            #expect(!tx.contains { $0.from == i && $0.to == parent }, "node \(i) echoed to \(parent)")
        }
        return tx
    }

    /// Relay delays staggered by node (node i waits 20·i ms) fix the order
    /// of relays, and so the count. The simulator runs them on virtual time,
    /// so that order holds however loaded the machine is.
    static let staggered: @Sendable (Int) -> Duration = { .milliseconds(20 * $0) }

    /// Every node floods a presence, one after another, and the mesh goes
    /// quiet, so each node knows its neighbours' neighbours before a test
    /// floods a message.
    static func exchangePresence(_ sim: MeshSim) async {
        #expect(await sim.settle())
        #expect(await sim.idle())
        for node in sim.nodes {
            await node.messenger.tickPresence()
            #expect(await sim.idle())
        }
    }

    @Test func fullMeshOfSixStaysBelowTheStorm() async throws {
        for run in 1...5 {
            let sim = MeshSim(count: 6, relayDelay: Self.staggered)
            sim.connectFullMesh()
            await Self.exchangePresence(sim)
            let tx = try await Self.floodOnce(sim)
            sim.shutdown()
            // Plain flooding: 5 from node 1 + 4 from each of the 5 others =
            // (N−1)² = 25. Served-link pruning alone: node 1 sends 5; node 2
            // (40 ms) relays to 3–6: 4; node 3 (60 ms) heard 1 and 2: 3; node
            // 4: 2; node 5: 1; node 6: 0 — 15. Neighbour coverage (M2.3): every
            // node's first copy comes from node 1, whose presence lists them
            // all (and each lists node 1), so no one relays: exactly 5.
            #expect(tx.count == 5, "run \(run)")
        }
    }

    @Test func ringOfSixSendsEachLinkAtMostOnce() async throws {
        let sim = MeshSim(count: 6, relayDelay: Self.staggered)
        defer { sim.shutdown() }
        sim.connectRing()

        await Self.exchangePresence(sim)
        let tx = try await Self.floodOnce(sim)
        // Node 1 sends to 2 and 6 at 0 ms. Node 2 relays to 3 at 40 ms; node 3
        // to 4 at 100 ms; node 6 to 5 at 120 ms; node 4 to 5 at 180 ms; node
        // 5 (due at 220 ms) by then has copies from both sides: nothing left.
        // 2 + 1 + 1 + 1 + 1 = 6, never two copies over one link one way.
        // (1>2 and 1>6 go out at the same instant, in either order.)
        let directed = tx.map { "\($0.from)>\($0.to)" }
        #expect(Set(directed.prefix(2)) == ["1>2", "1>6"])
        #expect(Array(directed.dropFirst(2)) == ["2>3", "3>4", "6>5", "4>5"])
    }

    /// Riders 1–4 are fully linked; rider 5 hears only rider 4. Rider 4 holds
    /// its relay longest, so it has copies from 1, 2 and 3 before it fires.
    /// Count-based cancellation would silence it and strand rider 5.
    static func tailRiderMesh(relayDelay: @escaping @Sendable (Int) -> Duration) -> MeshSim {
        let sim = MeshSim(count: 5, relayDelay: relayDelay, linkDelay: { _, _ in .milliseconds(2) })
        sim.link([(1, 2), (1, 3), (1, 4), (2, 3), (2, 4), (3, 4), (4, 5)])
        return sim
    }

    @Test func busyNodeStillRelaysToItsTailRider() async throws {
        let sim = Self.tailRiderMesh { $0 == 4 ? .milliseconds(120) : .milliseconds(10) }
        defer { sim.shutdown() }

        let tx = try await Self.floodOnce(sim)
        #expect(await Self.received(sim[5]).count == 1)
        #expect(tx.filter { $0.from == 4 }.map(\.to) == [5])
    }

    @Test func tailRiderGetsEveryMessageWithRandomDelays() async throws {
        let sim = Self.tailRiderMesh(relayDelay: MeshSim.seededRelayDelays(seed: 7))
        defer { sim.shutdown() }
        #expect(await sim.settle())
        #expect(await sim.idle())

        await Self.exchangePresence(sim)

        let messages = 20
        var msgIds: [UInt64] = []
        for n in 1...messages {
            let result = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.regroup.payload)
            msgIds.append(result.msgId)
            #expect(await Self.waitForReceived(sim, nodes: [5], count: n), "message \(n) never reached rider 5")
            #expect(await sim.idle())
        }
        #expect(await Self.received(sim[5]).count == messages)
        let total = msgIds.reduce(0) { $0 + sim.transmissions(of: $1).count }
        // Node 1 sends 3; node 4 must relay to 5. Coverage lets nodes 2 and 3
        // skip everyone (node 1 sent to 3 and 4, and both list node 1), so
        // exactly 4 per message, whatever the delays.
        #expect(total == messages * 4)
    }

    /// Triangle 1–2–3: link 1–3 drops. Node 1's last periodic presence still
    /// listed node 3; were node 2 to trust it, it would skip node 3 and node
    /// 3 would miss node 1's messages. The presence node 1 sends on link-down
    /// corrects that before the next message.
    @Test func droppedLinkIsNotCoveredAnyMore() async throws {
        let sim = MeshSim(count: 3, relayDelay: Self.staggered)
        defer { sim.shutdown() }
        sim.connectFullMesh()
        await Self.exchangePresence(sim)
        sim.disconnect(1, 3)
        #expect(await sim.settle())
        #expect(await sim.idle())

        try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await Self.waitForReceived(sim, nodes: [2, 3]))
    }

    /// The point of virtual time: the same seeded run, twice, sends exactly
    /// the same frames over exactly the same links in the same order.
    @Test func seededRunsRepeatExactly() async throws {
        func run() async throws -> [String] {
            let sim = Self.tailRiderMesh(relayDelay: MeshSim.seededRelayDelays(seed: 3))
            defer { sim.shutdown() }
            await Self.exchangePresence(sim)
            let start = sim.radio.transmissions.count
            for n in 1...5 {
                try await sim[1 + n % 3].messenger.broadcast(.preset, payload: TextPreset.left.payload)
                #expect(await Self.waitForReceived(sim, nodes: [5], count: n))
                #expect(await sim.idle())
            }
            // msgIds are random: compare paths and message order instead.
            var index: [UInt64: Int] = [:]
            return sim.radio.transmissions.dropFirst(start).map { tx in
                let id = MeshSim.msgId(of: tx.frame) ?? 0
                if index[id] == nil { index[id] = index.count }
                return "\(index[id]!):\(tx.from)>\(tx.to)"
            }
        }
        let first = try await run(), second = try await run()
        #expect(!first.isEmpty)
        #expect(first == second)
    }

    @Test func lineOfFiveIsUnchangedByCoverage() async throws {
        let sim = MeshSim(count: 5, relayDelay: Self.staggered)
        defer { sim.shutdown() }
        sim.connectLine()
        await Self.exchangePresence(sim)
        let tx = try await Self.floodOnce(sim)
        // Each node passes it one step on: 4, as before.
        #expect(tx.count == 4)
    }

    // MARK: - Hop stability

    /// Ticks every node's presence `ticks` times (10 s apart, all at once)
    /// and checks after each that every roster shows the fewest hops, and
    /// that no roster published in between showed anything else.
    static func expectStableShortestHops(_ sim: MeshSim, ticks: Int = 4) async {
        #expect(await sim.settle())
        #expect(await sim.idle())
        let expected = Dictionary(uniqueKeysWithValues: sim.nodes.map { node in
            (node.number, sim.shortestHops(from: node.number).filter { $0.key != node.number })
        })
        func hops(_ entries: [RosterEntry]) -> [Int: Int] {
            Dictionary(uniqueKeysWithValues: entries.map { (Int($0.nodeId.raw), $0.hops) })
        }
        var published: [Int: Int] = [:]
        for tick in 1...ticks {
            sim.advance(by: 10)
            await withTaskGroup(of: Void.self) { group in
                for node in sim.nodes { group.addTask { await node.messenger.tickPresence() } }
            }
            #expect(await sim.idle())
            for node in sim.nodes {
                let roster = hops(await node.messenger.currentRoster)
                #expect(roster == expected[node.number], "tick \(tick), node \(node.number)")
                let snapshots = rosterSnapshots(await node.events.events)
                if tick == 1 {
                    published[node.number] = snapshots.count
                } else {
                    // Every roster change since tick 1 still showed the fewest hops.
                    for snapshot in snapshots.dropFirst(published[node.number] ?? 0) {
                        #expect(hops(snapshot) == expected[node.number], "tick \(tick), node \(node.number)")
                    }
                }
            }
        }
    }

    /// Random relay delays for the hop tests: 20–80 ms rather than the full
    /// 20–150 ms. With the full range, a copy the long way round can reach a
    /// node and be relayed back to the middle node before the middle node's
    /// own relay fires; the middle node then rightly skips that link, and
    /// the far node genuinely hears only the long path that tick. Two such
    /// ticks in a row outlast the 15 s grace — real behaviour, but a flaky
    /// test. The narrower range keeps that out while the long way still often
    /// wins the first-copy race (which is what made hops flap).
    static func hopTestRelayDelay(seed: UInt64) -> @Sendable (Int) -> Duration {
        MeshSim.seededRelayDelays(seed: seed, in: 20...80)
    }

    /// Ring of 5 with one slow link (2–3) and random relay delays: a relayed
    /// copy the longer way round often beats the one over the slow link,
    /// and must not displace the shorter path's hop count.
    ///
    /// The slow link (30 ms) stays well under the quickest 3-hop detour
    /// (3 × 2 ms + 3 × 20 ms = 66 ms), so a node's *own* frame always crosses
    /// it first; otherwise its neighbour could hear it the long way first,
    /// never relay the direct copy, and the far node would genuinely see
    /// only the longer path.
    @Test func hopsStayAtTheShortestPathOnARing() async {
        let sim = MeshSim(
            count: 5, relayDelay: Self.hopTestRelayDelay(seed: 11),
            linkDelay: { a, b in Set([a, b]) == [2, 3] ? .milliseconds(30) : .milliseconds(2) }
        )
        defer { sim.shutdown() }
        sim.connectRing()
        await Self.expectStableShortestHops(sim)
    }

    /// Line 1–2–3–4–5 with a chord 1–3 and random relay delays.
    @Test func hopsStayAtTheShortestPathOnALineWithAChord() async {
        let sim = MeshSim(
            count: 5, relayDelay: Self.hopTestRelayDelay(seed: 12), linkDelay: { _, _ in .milliseconds(2) }
        )
        defer { sim.shutdown() }
        sim.connectLine()
        sim.connect(1, 3)
        await Self.expectStableShortestHops(sim)
    }
}
