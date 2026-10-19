import CryptoKit
import EntercomLoop
import Foundation
import Testing
@testable import EntercomCore

/// Replay of authentic non-reliable frames (M3 spec §3, "Freshness"): the
/// cipher opens anything up to 14 min old, so the messenger itself drops
/// hello, presence, ACK and voice older than `liveMaxOriginAge` (2 min),
/// and only presences newer than the sender's last one touch the roster or
/// coverage.
@Suite struct FreshnessTests {
    static let l1 = SealingTests.l1

    /// A sealed messenger (node 1) whose L1 is verified as node 3.
    static func rig(clock: ManualClock = ManualClock()) async throws -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let (t, m, rec) = SealingTests.scripted(clock: clock)
        #expect(try await VerificationTests.verified(Self.l1, as: 3, on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        return (t, m, rec)
    }

    static func presence(from sender: UInt64, msgId: UInt64, name: String? = nil, neighbours: [UInt64] = [],
                         ttl: UInt8 = 7, at millis: UInt64) throws -> Data {
        try SealingTests.sealedFrame(
            .presence, msgId: msgId, sender: sender, ttl: ttl,
            payload: Presence.payload(displayName: name ?? "N\(sender)", neighbours: neighbours.map { NodeID($0) }),
            timestampMillis: millis
        )
    }

    static func clip(from sender: UInt64, msgId: UInt64, at millis: UInt64) throws -> Data {
        try SealingTests.sealedFrame(
            .voiceClip, msgId: msgId, sender: sender, ttl: 7,
            payload: try VoiceClip(packets: [Data([1, 2])]).encoded(), timestampMillis: millis
        )
    }

    @Test func authenticPresenceAndClipReplayedThreeMinutesLaterAreDropped() async throws {
        let clock = ManualClock()
        let (t, m, rec) = try await Self.rig(clock: clock)
        let threeMinutesAgo = clock.wallMillis - 3 * 60_000
        t.emit(.frame(Self.l1, try Self.presence(from: 9, msgId: 70, at: threeMinutesAgo)))
        t.emit(.frame(Self.l1, try Self.clip(from: 9, msgId: 71, at: threeMinutesAgo)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).isEmpty)
        #expect(await !m.currentRoster.contains { $0.nodeId == NodeID(9) })
        #expect(t.sent(msgId: 70).isEmpty && t.sent(msgId: 71).isEmpty)
        #expect(await m.staleFrames == 2)
        // They didn't open as stale (the cipher's window is 14 min): the
        // messenger dropped them.
        #expect(await m.sealFailures.isEmpty)
    }

    @Test func framesWithinTwoMinutesAreHandledNormally() async throws {
        let clock = ManualClock()
        let (t, m, rec) = try await Self.rig(clock: clock)
        let ninetySecondsAgo = clock.wallMillis - 90_000
        t.emit(.frame(Self.l1, try Self.presence(from: 9, msgId: 72, at: ninetySecondsAgo)))
        t.emit(.frame(Self.l1, try Self.clip(from: 9, msgId: 73, at: ninetySecondsAgo)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [73] })
        #expect(await eventually { await m.currentRoster.contains { $0.nodeId == NodeID(9) } })
        #expect(await m.staleFrames == 0)
    }

    @Test func aStalePresenceFromADirectPeerLeavesItsCoverageAlone() async throws {
        let clock = ManualClock()
        let (t, m, _) = try await Self.rig(clock: clock)
        // Node 4 is heard (two hops away), so it isn't unknown.
        t.emit(.frame(Self.l1, try Self.presence(from: 4, msgId: 74, at: clock.wallMillis)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(m.isSolePath(NodeID(4)))
        // Node 3's presence from three minutes ago, listing 4.
        t.emit(.frame(Self.l1, try Self.presence(from: 3, msgId: 75, neighbours: [1, 4], ttl: 8,
                                                at: clock.wallMillis - 3 * 60_000)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(m.isSolePath(NodeID(4)))
        // A current one counts.
        t.emit(.frame(Self.l1, try Self.presence(from: 3, msgId: 76, neighbours: [1, 4], ttl: 8, at: clock.wallMillis)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(!m.isSolePath(NodeID(4)))
    }

    @Test func anOlderPresenceNeverRefreshesTheRoster() async throws {
        let clock = ManualClock()
        let (t, m, _) = try await Self.rig(clock: clock)
        let now = clock.wallMillis
        t.emit(.frame(Self.l1, try Self.presence(from: 9, msgId: 77, name: "NINE", at: now - 5_000)))
        #expect(await idle(m) { t.emittedFrames })
        // An authentic presence 9 sent earlier, never seen here: it says
        // nothing newer about 9, so it neither renames nor refreshes it.
        clock.advance(by: 30)
        t.emit(.frame(Self.l1, try Self.presence(from: 9, msgId: 78, name: "OLD NINE", at: now - 20_000)))
        #expect(await idle(m) { t.emittedFrames })
        let entry = try #require(await m.currentRoster.first { $0.nodeId == NodeID(9) })
        #expect(entry.name == "NINE")
        #expect(entry.lastHeard == 0)
    }

    @Test func reliableFramesKeepTheirTenAndAHalfMinuteRule() async throws {
        let clock = ManualClock()
        let (t, m, rec) = try await Self.rig(clock: clock)
        // Carried for five minutes: still news, but no sign of life.
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 79, sender: 9, ttl: 7,
                                                            timestampMillis: clock.wallMillis - 5 * 60_000)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [79] })
        #expect(await idle(m) { t.emittedFrames })
        #expect(await !m.currentRoster.contains { $0.nodeId == NodeID(9) })
        // Ninety seconds old: live (2 min allows for clock skew).
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 80, sender: 9, ttl: 7,
                                                            timestampMillis: clock.wallMillis - 90_000)))
        #expect(await rec.wait { MessengerTests.received($0).map(\.msgId) == [79, 80] })
        #expect(await eventually { await m.currentRoster.contains { $0.nodeId == NodeID(9) } })
        // Eleven minutes: dead, dropped and counted.
        t.emit(.frame(Self.l1, try SealingTests.sealedFrame(msgId: 81, sender: 9, ttl: 7,
                                                            timestampMillis: clock.wallMillis - 11 * 60_000)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).map(\.msgId) == [79, 80])
        #expect(await m.staleFrames == 1)
    }

    @Test func theLiveWindowIsInjectableAndCountsSealerStaleToo() async throws {
        let clock = ManualClock()
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis }, relayDelay: { .zero },
            linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false, replayPacing: .zero,
            ackWindow: .zero, ackJitter: { .zero }, sealer: SealingTests.cipherA, liveMaxOriginAge: 10
        )
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        #expect(try await VerificationTests.verified(Self.l1, as: 3, on: t, m))
        t.emit(.frame(Self.l1, try Self.clip(from: 9, msgId: 82, at: clock.wallMillis - 20_000)))
        // Fifteen minutes: past the cipher's own window.
        t.emit(.frame(Self.l1, try Self.clip(from: 9, msgId: 83, at: clock.wallMillis - 15 * 60_000)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(MessengerTests.received(await rec.events).isEmpty)
        #expect(await m.staleFrames == 2)
        #expect(await m.sealFailures == [.stale: 1])
    }
}
