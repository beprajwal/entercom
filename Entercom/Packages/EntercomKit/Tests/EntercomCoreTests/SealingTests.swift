import CryptoKit
import EntercomLoop
import Foundation
import Testing
@testable import EntercomCore

/// M3 spec §3 integration: every payload sealed with the loop key; frames
/// that don't open are dropped, counted by reason, never relayed and never
/// touch the roster. Uses the real `LoopCipher` (Core itself only sees the
/// `PayloadSealer` protocol).
@Suite struct SealingTests {
    static let keyA = SymmetricKey(data: Data(repeating: 0xA1, count: 32))
    static let keyB = SymmetricKey(data: Data(repeating: 0xB2, count: 32))
    static let cipherA = LoopCipher(key: keyA)
    static let cipherB = LoopCipher(key: keyB)
    static let caps = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000, reliable: true)
    static let l1 = LinkID("L1"), l2 = LinkID("L2")

    /// A frame as a sealed node would send it: header with the sealed
    /// length, payload sealed under `cipher`.
    static func sealedFrame(
        _ type: MessageType = .preset, msgId: UInt64, sender: UInt64, ttl: UInt8 = 8,
        payload: Data = TextPreset.left.payload, cipher: LoopCipher = cipherA,
        timestampMillis: UInt64 = wallNowMillis()
    ) throws -> Data {
        var raw = RawEnvelope(
            rawType: type.rawValue, ttl: ttl, flags: 0, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestampMillis, payload: Data(count: payload.count + LoopCipher.overhead)
        )
        let header = try raw.encoded().prefix(Envelope.headerSize)
        raw.payload = try cipher.seal(payload: payload, header32: header)
        return try raw.encoded()
    }

    /// A sealed messenger (node 1, loop A) on a scripted transport.
    /// Hello retries are off (one hello per link) unless `helloRetry` is given.
    static func scripted(
        clock: ManualClock = ManualClock(), helloRetry: Duration? = nil
    ) -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false, replayPacing: .zero,
            ackWindow: .zero, ackJitter: { .zero }, sealer: cipherA, helloRetry: helloRetry
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        return (t, m, rec)
    }

    /// Raises L1 and L2, named by the radio as nodes 3 and 4, and verifies
    /// both with their nodes' hellos (see `VerificationTests`).
    static func verifiedUp(on t: ScriptedTransport, _ m: Messenger) async throws -> Bool {
        let one = try await VerificationTests.verified(l1, as: 3, on: t, m)
        let two = try await VerificationTests.verified(l2, as: 4, on: t, m)
        return one && two
    }

    static func open(_ frame: Data, with cipher: LoopCipher = cipherA) throws -> (RawEnvelope, Data) {
        let raw = try Envelope.decodeHeader(frame)
        return (raw, try cipher.open(raw.payload, header32: frame.prefix(Envelope.headerSize), now: Date()))
    }

    @Test func everyMessageTypeGoesOutSealed() async throws {
        let (endA, endB) = LoopbackTransport.pair(NodeID(1), NodeID(2))
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: endA,
                          linkUpPresenceDelay: .milliseconds(20), ackWindow: .zero, sealer: Self.cipherA)
        let b = Messenger(nodeId: NodeID(2), displayName: "Bob", transport: endB,
                          linkUpPresenceDelay: .milliseconds(20), ackWindow: .zero, sealer: Self.cipherA)
        let eventsA = EventRecorder(a.events), eventsB = EventRecorder(b.events)
        Task { await a.run() }
        Task { await b.run() }
        endA.connect()
        // Hellos open on the other side: each learns the other's name.
        #expect(await eventsA.wait(until: MessengerTests.named("Bob", 2)))
        #expect(await eventsB.wait(until: MessengerTests.named("Alice", 1)))

        let result = try await a.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await eventsB.wait { MessengerTests.received($0).map(\.payload) == [TextPreset.hazard.payload] })
        #expect(await eventsA.wait { ReliableTests.deliveries($0, of: result.msgId).last?.acked == 1 })
        _ = try await a.broadcast(.voiceClip, payload: try VoiceClip(packets: [Data([1, 2, 3])]).encoded())
        _ = try await b.broadcast(.loopConfig, payload: Data("config".utf8))
        await a.tickPresence()
        #expect(await eventsB.wait { MessengerTests.received($0).count == 2 })
        #expect(await eventsA.wait { MessengerTests.received($0).map(\.type) == [.loopConfig] })
        #expect(await eventsB.wait { events in
            events.contains { if case .rosterChanged(let r) = $0 { r.contains { $0.name == "Alice" } } else { false } }
        })

        var types: Set<MessageType> = []
        for frame in endA.sentFrames + endB.sentFrames {
            let (raw, plaintext) = try Self.open(frame)
            types.insert(try #require(MessageType(rawValue: raw.rawType)))
            #expect(raw.payload.count == plaintext.count + LoopCipher.overhead)
            if plaintext.count >= 4 { #expect(raw.payload.range(of: plaintext) == nil) }
            // And nobody else can read it.
            #expect(throws: LoopCipherError.foreignLoop) {
                try Self.cipherB.open(raw.payload, header32: frame.prefix(Envelope.headerSize), now: Date())
            }
        }
        #expect(types == [.hello, .presence, .preset, .ack, .voiceClip, .loopConfig])
        endA.stop()
        endB.stop()
    }

    @Test func replayedStoredFramesGoOutSealedAndStillOpen() async throws {
        // 1 – 2 send a preset and a config; 3 links to 2 later and gets
        // both replayed: the stored sealed bytes, flagged, ttl − 1.
        let sim = MeshSim(count: 3, replayPacing: .zero)
        defer { sim.shutdown() }
        sim.link([(1, 2)])
        #expect(await sim.idle())
        _ = try await sim[1].messenger.broadcast(.preset, payload: TextPreset.hazard.payload)
        _ = try await sim[1].messenger.broadcast(.loopConfig, payload: Data("config".utf8))
        #expect(await sim.idle())
        sim.link([(2, 3)])
        #expect(await sim.idle())
        #expect(Set(await LoopMeshTests.received(sim[3]).map(\.type)) == [.preset, .loopConfig])

        let replayed = sim.radio.transmissions.filter { $0.from == 2 && $0.to == 3 }
            .compactMap { tx in (try? Envelope.decodeHeader(tx.frame)).map { (tx.frame, $0) } }
            .filter { $0.1.isReplayed }
        #expect(Set(replayed.compactMap { MessageType(rawValue: $0.1.rawType) }) == [.preset, .loopConfig])
        for (frame, raw) in replayed {
            #expect(raw.ttl == Messenger.defaultTTL - 1)
            let plaintext = try MeshSim.loopSealer.open(raw.payload, header32: frame.prefix(Envelope.headerSize), now: Date(timeIntervalSince1970: TimeInterval(sim.clock.wallMillis) / 1000))
            #expect(raw.payload.count == plaintext.count + LoopCipher.overhead)
            #expect(raw.payload.range(of: plaintext) == nil)
        }
    }

    @Test func aFrameSealedJustBeforeUtcMidnightOpensJustAfter() async throws {
        // 23:59:59 UTC on day D, received at 00:00:01 on day D + 1: sealed
        // under D's loop tag, which the receiver still accepts as yesterday's.
        let midnight: UInt64 = 20_000 * 86_400_000
        let receiverNow = midnight + 1_000
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            wallClockMillis: { receiverNow }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false, replayPacing: .zero,
            ackWindow: .zero, ackJitter: { .zero }, sealer: Self.cipherA
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        t.emit(.linkUp(LinkInfo(id: Self.l1, capabilities: Self.caps, peer: NodeID(3))))
        t.emit(.frame(Self.l1, try Self.sealedFrame(
            .hello, msgId: 1, sender: 3, ttl: 1, payload: Hello.payload(displayName: "N3", recipient: NodeID(1)),
            timestampMillis: midnight - 2_000
        )))
        let beforeMidnight = midnight - 1_000
        #expect(LoopCipher.epochDay(Date(timeIntervalSince1970: TimeInterval(beforeMidnight) / 1000)) == 19_999)
        t.emit(.frame(Self.l1, try Self.sealedFrame(msgId: 2, sender: 3, timestampMillis: beforeMidnight)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [2] })
        #expect(await m.sealFailures.isEmpty)
    }

    @Test func dedupOutlastsTheSealingWindowFromTheEarliestFirstSight() async throws {
        // A clip stamped 2 min ahead (the most the cipher allows) is first
        // seen at once and replayed 16 min later, when it is 14 min old by
        // its stamp — the oldest the cipher still opens. Dedup must still
        // know it. (The live window is widened so the clip reaches dedup:
        // by default the 2-min rule would already have dropped it.)
        let clock = ManualClock()
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false, replayPacing: .zero,
            ackWindow: .zero, ackJitter: { .zero }, sealer: Self.cipherA, liveMaxOriginAge: 30 * 60
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        #expect(try await VerificationTests.verified(Self.l1, as: 3, on: t, m))
        let clip = try Self.sealedFrame(.voiceClip, msgId: 30, sender: 9, ttl: 7,
                                        payload: try VoiceClip(packets: [Data([1])]).encoded(),
                                        timestampMillis: clock.wallMillis + 119_500)
        t.emit(.frame(Self.l1, clip))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [30] })
        clock.advance(by: 16 * 60 - 1)
        // It does still open…
        let raw = try Envelope.decodeHeader(clip)
        _ = try Self.cipherA.open(raw.payload, header32: clip.prefix(Envelope.headerSize),
                                  now: Date(timeIntervalSince1970: TimeInterval(clock.wallMillis) / 1000))
        // …but isn't delivered twice.
        t.emit(.frame(Self.l1, clip))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [30])
        #expect(await m.sealFailures.isEmpty)
    }

    @Test func foreignLoopFramesAreDroppedCountedAndNeverRelayed() async throws {
        let (t, m, rec) = Self.scripted()
        #expect(try await Self.verifiedUp(on: t, m))
        // Another loop's hello, presence and preset, as its members would send them.
        t.emit(.frame(Self.l1, try Self.sealedFrame(.hello, msgId: 1, sender: 9, ttl: 1,
                                                   payload: Hello.payload(displayName: "Mallory"), cipher: Self.cipherB)))
        t.emit(.frame(Self.l1, try Self.sealedFrame(.presence, msgId: 2, sender: 9,
                                                   payload: Presence.payload(displayName: "Mallory", neighbours: []),
                                                   cipher: Self.cipherB)))
        t.emit(.frame(Self.l1, try Self.sealedFrame(msgId: 3, sender: 9, cipher: Self.cipherB)))
        #expect(await idle(m) { t.emittedFrames })

        #expect(await m.sealFailures == [.foreignLoop: 3])
        #expect(await m.droppedFrames == 0)
        #expect(MessengerTests.received(await rec.events).isEmpty)
        #expect(await !m.currentRoster.contains { $0.nodeId == NodeID(9) })
        #expect(await m.currentPeers.map(\.name) == ["N3", "N4"])
        for msgId: UInt64 in 1...3 { #expect(t.sent(msgId: msgId).isEmpty) }
    }

    @Test func tamperedStaleAndPlaintextFramesAreDroppedByReason() async throws {
        let clock = ManualClock()
        let (t, m, rec) = Self.scripted(clock: clock)
        #expect(try await Self.verifiedUp(on: t, m))

        // Tampered ciphertext (last byte of the GCM tag).
        var tampered = try Self.sealedFrame(msgId: 10, sender: 9)
        tampered[tampered.count - 1] ^= 0x01
        t.emit(.frame(Self.l1, tampered))
        // A changed authenticated header field (msgId), CRC fixed up.
        var spliced = try Envelope.decodeHeader(try Self.sealedFrame(msgId: 11, sender: 9))
        spliced.msgId = 12
        t.emit(.frame(Self.l1, try spliced.encoded()))
        // Authentic but 15 minutes old: a captured frame replayed later.
        t.emit(.frame(Self.l1, try Self.sealedFrame(msgId: 13, sender: 9, timestampMillis: clock.wallMillis - 15 * 60_000)))
        // An M2 (unsealed) frame: too short to hold the framing.
        t.emit(.frame(Self.l1, try MessengerTests.frame(msgId: 14, sender: 9)))
        #expect(await idle(m) { t.emittedFrames })

        #expect(await m.sealFailures == [.authFailed: 2, .stale: 1, .malformed: 1])
        #expect(MessengerTests.received(await rec.events).isEmpty)
        #expect(await !m.currentRoster.contains { $0.nodeId == NodeID(9) })
        for msgId: UInt64 in 10...14 { #expect(t.sent(msgId: msgId).isEmpty) }

        // A rejected copy doesn't burn the msgId: the genuine frame still lands.
        t.emit(.frame(Self.l1, try Self.sealedFrame(msgId: 10, sender: 9)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [10] })
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 10) == [Self.l2])
    }

    @Test func relayedAndReplayedCopiesStillOpen() async throws {
        let (t, m, rec) = Self.scripted()
        #expect(try await Self.verifiedUp(on: t, m))
        t.emit(.frame(Self.l1, try Self.sealedFrame(msgId: 20, sender: 9, ttl: 5)))
        #expect(await rec.wait { MessengerTests.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
        // Our relay: ttl − 1 and a fresh CRC, payload untouched, still opens.
        let relayed = try #require(t.sent.first { $0.link == Self.l2 && MeshSim.msgId(of: $0.frame) == 20 })
        let (raw, plaintext) = try Self.open(relayed.frame)
        #expect(raw.ttl == 4 && plaintext == TextPreset.left.payload)
        // The delivered envelope carries the plaintext.
        #expect(MessengerTests.received(await rec.events).first?.payload == TextPreset.left.payload)
    }

    @Test func payloadLimitLeavesRoomForTheSealingOverhead() async throws {
        let (t, m, _) = Self.scripted()
        #expect(m.maxPayload == Envelope.maxPayload - LoopCipher.overhead)
        #expect(try await Self.verifiedUp(on: t, m))
        _ = try await m.broadcast(.voiceClip, payload: Data(count: m.maxPayload))
        await #expect(throws: Envelope.EncodeError.payloadTooLarge(m.maxPayload + 1)) {
            try await m.broadcast(.voiceClip, payload: Data(count: m.maxPayload + 1))
        }
        // Unsealed, the whole envelope payload is available.
        let plain = Messenger(nodeId: NodeID(5), displayName: "P", transport: ScriptedTransport())
        #expect(plain.maxPayload == Envelope.maxPayload)
    }

    @Test func busyMeshDedupRemembersFourteenMinutesOfMsgIds() async throws {
        // Unsealed: dedup is independent of sealing. 5 000 messages in 14
        // minutes (≈ 6/s, more than a busy loop sends) and the first one
        // replayed at the end must still be recognised.
        let clock = ManualClock()
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        #expect(await MessengerTests.up([Self.l1], on: t, m))
        let first = try MessengerTests.frame(.voiceClip, msgId: 1, sender: 9, ttl: 1)
        t.emit(.frame(Self.l1, first))
        for i: UInt64 in 2...5_000 {
            if i % 6 == 0 { clock.advance(by: 1) }
            t.emit(.frame(Self.l1, try MessengerTests.frame(.voiceClip, msgId: i, sender: 9, ttl: 1)))
        }
        #expect(clock.now < 14 * 60)
        t.emit(.frame(Self.l1, first))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).count == 5_000)
    }
}
