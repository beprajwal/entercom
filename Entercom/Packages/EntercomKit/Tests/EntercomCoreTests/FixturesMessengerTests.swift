import CryptoKit
import FixtureKit
import Foundation
import Testing
@testable import EntercomCore
@testable import EntercomLoop

/// Golden vectors for the message layer (android spec §3): `messenger.json`
/// (every `Messenger` constant, `hops(ttl:)`, `helloRetryWaits`, and the
/// relay rule's bytes) and `mesh-graphs.json` (the graphs `PropertyTests`
/// draws, so the Kotlin property suite runs the same meshes). `check()`
/// writes the files with `ENTERCOM_WRITE_FIXTURES=1` and otherwise fails
/// when the code and the checked-in files disagree.
@Suite struct FixturesMessengerTests {
    static func hex<D: Sequence>(_ d: D) -> String where D.Element == UInt8 { Fixture.hex(d) }
    static func h64(_ v: UInt64) -> String { Fixture.hex64(v) }

    /// Whole milliseconds of `d`.
    static func ms(_ d: Duration) -> Int {
        Int(d.components.seconds) * 1000 + Int(d.components.attoseconds / 1_000_000_000_000_000)
    }

    // MARK: messenger.json

    @Test func messenger() throws {
        var cases: [[String: Any]] = []
        let constants: [String: Any] = [
            "defaultTTL": Int(Messenger.defaultTTL),
            "presenceIntervalMs": Self.ms(Messenger.presenceInterval),
            "relayDelayMinMs": Self.ms(Messenger.relayDelayRange.lowerBound),
            "relayDelayMaxMs": Self.ms(Messenger.relayDelayRange.upperBound),
            "linkUpPresenceDelayMs": Self.ms(Messenger.defaultLinkUpPresenceDelay),
            "replayPacingMs": Self.ms(Messenger.defaultReplayPacing),
            "helloRetryIntervalMs": Self.ms(Messenger.helloRetryInterval),
            "helloAttempts": Messenger.helloAttempts,
            "helloBackoffCapMs": Self.ms(Messenger.helloBackoffCap),
            "helloGiveUpMs": Self.ms(Messenger.helloGiveUp),
            "helloQuietIntervalMs": Self.ms(Messenger.helloQuietInterval),
            "helloAnswerIntervalS": Int(Messenger.helloAnswerInterval),
            "ackWindowMs": Self.ms(Messenger.defaultAckWindow),
            "ackJitterMaxMs": Self.ms(Messenger.ackJitterRange.upperBound),
            "reliableRetentionS": Int(Messenger.reliableRetention),
            "reliableCapacity": Messenger.reliableCapacity,
            "clockSkewAllowanceS": Int(Messenger.clockSkewAllowance),
            "reliableMaxOriginAgeS": Int(Messenger.reliableMaxOriginAge),
            "liveMaxOriginAgeS": Int(Messenger.liveMaxOriginAge),
            "dedupRetentionS": Int(Messenger.dedupRetention),
            "dedupCapacity": Messenger.dedupCapacity,
            "reliableDedupRetentionS": Int(Messenger.reliableDedupRetention),
            "reliableDedupCapacity": Messenger.reliableDedupCapacity,
            "expectedMinSegments": Messenger.expectedMinSegments,
            "ackMaxIds": Ack.maxIds,
            "arrivalsCapacity": ArrivalLinks.defaultCapacity,
            "arrivalsMaxAgeS": Int(ArrivalLinks.defaultMaxAge),
            "lowTTLCapacity": Messenger.lowTTLCapacity,
            "lowTTLMaxAgeS": Int(Messenger.lowTTLMaxAge),
        ]
        #expect(Messenger.ackJitterRange.lowerBound == .zero)
        cases.append(["id": "constants", "kind": "constants", "expect": constants])

        for ttl in Array(UInt8(0)...9) + [200, 255] {
            cases.append(["id": "hops-\(ttl)", "kind": "hops", "ttl": Int(ttl), "expect": ["hops": Messenger.hops(ttl: ttl)]])
        }

        for interval in [1000, 20, 5000] {
            let waits = Messenger.helloRetryWaits(interval: .milliseconds(interval)).map(Self.ms)
            cases.append([
                "id": "helloRetryWaits-\(interval)", "kind": "helloRetryWaits", "intervalMs": interval,
                "expect": ["waitsMs": waits, "totalMs": waits.reduce(0, +)],
            ])
        }
        #expect(Messenger.helloRetryWaits(interval: .seconds(1)).map(Self.ms)
            == Array(repeating: 1000, count: 9) + [2000, 4000, 8000, 16000, 30000, 30000])

        // The relay rule: relays and replays forward the sealed bytes
        // unchanged but for ttl, CRC and the replayed flag.
        let cipher = LoopCipher(key: MeshSim.loopKey)
        let timestamp: UInt64 = 1_792_396_800_123
        let nowMillis = timestamp + 1500
        let plaintext = TextPreset.hazard.payload
        var raw = RawEnvelope(
            rawType: MessageType.preset.rawValue, ttl: Messenger.defaultTTL, flags: 0, msgId: 0x0102_0304_0506_0708,
            senderId: NodeID(2), timestampMillis: timestamp, payload: Data()
        )
        let header = try raw.header(payloadLength: plaintext.count + cipher.overhead)
        raw.payload = try cipher.seal(
            payload: plaintext, header32: header, nonce: AES.GCM.Nonce(data: Fixture.seededBytes(seed: 70, count: 12))
        )
        let frame = try raw.encoded()
        var relayed = raw
        relayed.ttl = min(raw.ttl, Messenger.defaultTTL) - 1
        var replayed = raw
        replayed.ttl = min(raw.ttl, Messenger.defaultTTL) - 1
        replayed.flags |= Envelope.replayedFlag
        var from200 = raw
        from200.ttl = 200
        var capped = from200
        capped.ttl = min(from200.ttl, Messenger.defaultTTL) - 1
        let now = Date(timeIntervalSince1970: TimeInterval(nowMillis) / 1000)
        for copy in [raw, relayed, replayed, capped] {
            let bytes = try copy.encoded()
            #expect(try cipher.open(copy.payload, header32: bytes.prefix(Envelope.headerSize), now: now) == plaintext)
            #expect(copy.payload == raw.payload)
        }
        #expect(try relayed.encoded() != frame)
        cases.append([
            "id": "relay-sealed-preset", "kind": "relay", "key": Self.hex(Data(repeating: 0x5E, count: 32)),
            "frame": Self.hex(frame), "frame200": Self.hex(try from200.encoded()), "nowMillis": Self.h64(nowMillis),
            "expect": [
                "plaintext": Self.hex(plaintext), "relayed": Self.hex(try relayed.encoded()),
                "replayed": Self.hex(try replayed.encoded()), "cappedFrom200": Self.hex(try capped.encoded()),
            ],
        ])
        try Fixture(name: "messenger", cases: cases).check()
    }

    // MARK: mesh-graphs.json

    static func graphCase(_ id: String, kind: String, seed: UInt64, _ graph: PropertyTests.Graph) -> [String: Any] {
        [
            "id": id, "kind": kind, "seed": Int(seed), "n": graph.n,
            "edges": graph.edges.sorted { $0.lexicographicallyPrecedes($1) },
            "messages": 2 * graph.n,
        ]
    }

    /// The graphs `PropertyTests` draws, in draw order, with the same generators.
    @Test func meshGraphs() throws {
        var cases: [[String: Any]] = []
        var sealed = SplitMix64(seed: 2026)
        for i in 0..<30 {
            let graph = i % 3 == 2 ? PropertyTests.tailHeavyGraph(&sealed) : PropertyTests.randomGraph(&sealed)
            #expect(graph.edges.allSatisfy { $0.count == 2 && $0[0] < $0[1] })
            cases.append(Self.graphCase("sealed-\(i)", kind: "sealed", seed: UInt64(i + 1), graph))
        }
        var plain = SplitMix64(seed: 7)
        for i in 0..<10 {
            let graph = i % 2 == 0 ? PropertyTests.tailHeavyGraph(&plain) : PropertyTests.randomGraph(&plain)
            cases.append(Self.graphCase("plaintext-\(i)", kind: "plaintext", seed: UInt64(100 + i), graph))
        }
        var again = SplitMix64(seed: 99)
        cases.append(Self.graphCase("repeat-0", kind: "repeat", seed: 5, PropertyTests.tailHeavyGraph(&again)))
        try Fixture(name: "mesh-graphs", cases: cases).check()
    }
}
