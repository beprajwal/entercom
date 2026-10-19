import Foundation
import Testing
@testable import EntercomCore

/// Random-topology property: on any connected mesh, after presences are
/// exchanged, flooding with served-link pruning and neighbour coverage still
/// delivers every message to every rider exactly once.
@Suite struct PropertyTests {
    /// An undirected graph on nodes 1…n, as edges (a < b).
    struct Graph: CustomStringConvertible {
        let n: Int
        let edges: Set<[Int]>
        var description: String { "n=\(n) " + edges.sorted { $0.lexicographicallyPrecedes($1) }.map { "\($0[0])-\($0[1])" }.joined(separator: " ") }
        var averageDegree: Double { Double(2 * edges.count) / Double(n) }
    }

    /// A random spanning tree plus random extra edges up to an average
    /// degree drawn from 2…5 (as far as n allows).
    static func randomGraph(_ rng: inout SplitMix64) -> Graph {
        let n = Int.random(in: 5...12, using: &rng)
        var edges: Set<[Int]> = []
        for node in 2...n { edges.insert([Int.random(in: 1..<node, using: &rng), node]) }
        let maxEdges = n * (n - 1) / 2
        let target = min(maxEdges, max(n - 1, Int((Double(n) * Double.random(in: 2...5, using: &rng) / 2).rounded())))
        while edges.count < target {
            let a = Int.random(in: 1...n, using: &rng), b = Int.random(in: 1...n, using: &rng)
            if a != b { edges.insert([min(a, b), max(a, b)]) }
        }
        return Graph(n: n, edges: edges)
    }

    /// Tail-rider-heavy: a dense core (every core pair linked with
    /// probability 0.8, plus a path so it's connected) and the rest hanging
    /// off it as single riders or short chains — the riders a busy core
    /// node is the only way to reach.
    static func tailHeavyGraph(_ rng: inout SplitMix64) -> Graph {
        let n = Int.random(in: 6...12, using: &rng)
        let core = Int.random(in: 3...max(3, n / 2), using: &rng)
        var edges: Set<[Int]> = []
        for a in 1..<core { edges.insert([a, a + 1]) }
        for a in 1..<core {
            for b in (a + 1)...core where Double.random(in: 0..<1, using: &rng) < 0.8 { edges.insert([a, b]) }
        }
        for tail in (core + 1)...n {
            // Half the time extend the previous tail into a chain.
            let anchor = tail > core + 1 && Bool.random(using: &rng) ? tail - 1 : Int.random(in: 1...core, using: &rng)
            edges.insert([anchor, tail])
        }
        return Graph(n: n, edges: edges)
    }

    static func received(_ node: MeshSim.Node) async -> [Envelope] {
        await node.events.events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    struct Outcome {
        var messages = 0
        var deliveries = 0
        var transmissions = 0
    }

    /// Builds the mesh for `graph`, exchanges presences, then has every node
    /// originate one preset and one voice clip at random virtual times with
    /// random relay delays and link airtimes (all seeded), and checks that
    /// every node got every other node's two messages exactly once. Sealed
    /// (one loop, real `LoopCipher`) unless `sealed` is false.
    static func check(_ graph: Graph, seed: UInt64, sealed: Bool = true) async throws -> Outcome {
        let sim = MeshSim(
            count: graph.n,
            relayDelay: MeshSim.seededRelayDelays(seed: seed),
            linkDelay: { a, b in .milliseconds(1 + Int((UInt64(a * 31 + b * 17) &+ seed) % 5)) },
            ackWindow: .milliseconds(300),
            sealer: { _ in sealed ? MeshSim.loopSealer : nil }
        )
        defer { sim.shutdown() }
        sim.link(graph.edges.sorted { $0.lexicographicallyPrecedes($1) }.map { ($0[0], $0[1]) })
        #expect(await sim.settle())
        #expect(await sim.idle())
        for node in sim.nodes {
            await node.messenger.tickPresence()
            #expect(await sim.idle())
        }

        var rng = SplitMix64(seed: seed ^ 0xC11B)
        let clip = try VoiceClip(packets: (0..<10).map { Data(repeating: UInt8($0), count: 40) }).encoded()
        let start = sim.scheduler.now
        let txBefore = sim.radio.transmissions.count
        // Held while scheduling, or the first origination could fire (and
        // move the clock past the later ones' times) before the rest are in.
        sim.scheduler.hold()
        for node in sim.nodes {
            for (type, payload) in [(MessageType.preset, TextPreset.hazard.payload), (.voiceClip, clip)] {
                let at = start + .milliseconds(Int.random(in: 0...2000, using: &rng))
                let messenger = node.messenger
                sim.scheduler.spawn(at: at, tag: node.number) {
                    _ = try? await messenger.broadcast(type, payload: payload)
                }
            }
        }
        sim.scheduler.release()
        #expect(await sim.idle(), "\(graph)")

        var outcome = Outcome(messages: 2 * graph.n)
        for node in sim.nodes {
            let got = await received(node)
            outcome.deliveries += got.count
            // Every other node's preset and clip, each exactly once.
            var counts: [String: Int] = [:]
            for e in got { counts["\(e.senderId.raw)/\(e.type)", default: 0] += 1 }
            let expected = sim.nodes.filter { $0.number != node.number }.flatMap { other in
                ["\(other.number)/\(MessageType.preset)", "\(other.number)/\(MessageType.voiceClip)"]
            }
            #expect(Set(counts.keys) == Set(expected), "node \(node.number) missed some: \(graph)")
            #expect(counts.values.allSatisfy { $0 == 1 }, "node \(node.number) got duplicates: \(graph)")
            // Every relayed and replayed copy still opened.
            #expect(await node.messenger.sealFailures.isEmpty, "node \(node.number): \(graph)")
        }
        outcome.transmissions = sim.radio.transmissions.count - txBefore
        return outcome
    }

    @Test func everyRiderGetsEveryMessageExactlyOnceOnRandomMeshes() async throws {
        var rng = SplitMix64(seed: 2026)
        var total = Outcome(), graphs = 0, tailHeavy = 0
        var degrees: [Double] = []
        for i in 0..<30 {
            let heavy = i % 3 == 2
            let graph = heavy ? Self.tailHeavyGraph(&rng) : Self.randomGraph(&rng)
            let outcome = try await Self.check(graph, seed: UInt64(i + 1))
            graphs += 1
            if heavy { tailHeavy += 1 }
            degrees.append(graph.averageDegree)
            total.messages += outcome.messages
            total.deliveries += outcome.deliveries
            total.transmissions += outcome.transmissions
        }
        print(String(
            format: "property (sealed): %d graphs (%d tail-heavy), avg degree %.1f–%.1f, %d messages, %d deliveries, %d transmissions",
            graphs, tailHeavy, degrees.min() ?? 0, degrees.max() ?? 0, total.messages, total.deliveries, total.transmissions
        ))
        #expect(graphs == 30)
    }

    /// The same property without sealing (nil sealer: M2's plaintext wire).
    @Test func plaintextMeshesStillDeliverExactlyOnce() async throws {
        var rng = SplitMix64(seed: 7)
        for i in 0..<10 {
            let graph = i % 2 == 0 ? Self.tailHeavyGraph(&rng) : Self.randomGraph(&rng)
            _ = try await Self.check(graph, seed: UInt64(100 + i), sealed: false)
        }
    }

    /// Virtual time makes the whole run repeat exactly: same graph and seed,
    /// same number of frames on the air.
    @Test func aRandomMeshRunRepeatsExactly() async throws {
        var rng = SplitMix64(seed: 99)
        let graph = Self.tailHeavyGraph(&rng)
        let first = try await Self.check(graph, seed: 5), second = try await Self.check(graph, seed: 5)
        #expect(first.transmissions == second.transmissions)
        #expect(first.deliveries == second.deliveries)
    }
}
