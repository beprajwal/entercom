import Foundation
import Testing
@testable import EntercomCore
import EntercomLoop

/// "Hello retry" (Messenger): a lost hello must not leave a link unverified.
@Suite struct HelloRetryTests {
    static func isHello(_ frame: Data) -> Bool {
        (try? Envelope.decodeHeader(frame))?.rawType == MessageType.hello.rawValue
    }

    /// Lets through everything but the first `count` hellos from → to.
    final class HelloDropper: @unchecked Sendable {
        private let lock = NSLock()
        private var left: Int
        init(_ count: Int) { left = count }
        func drop(_ frame: Data) -> Bool {
            guard HelloRetryTests.isHello(frame) else { return false }
            return lock.withLock {
                guard left > 0 else { return false }
                left -= 1
                return true
            }
        }
    }

    @Test func aLostFirstHelloStillVerifiesBothSidesWithinSeconds() async {
        let sim = MeshSim(count: 2)
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        #expect(await sim.settle()) // both list each other: both verified
        #expect(sim[1].messenger.isVerified(NodeID(2)))
        #expect(sim[2].messenger.isVerified(NodeID(1)))
        // 2 never got 1's hello: it resent its own, and 1 answered.
        #expect(await sim[2].messenger.helloRetries >= 1)
        #expect(await sim[1].messenger.helloAnswersSent == 1)
        #expect(sim.scheduler.now <= .seconds(3))
        #expect(await sim.idle()) // retries stop once verified
    }

    @Test func storedMessagesStillReachAPeerWhoseFirstHelloFromUsWasLost() async throws {
        // Node 1 holds a preset and a loop config from before the link. Its
        // hello to 2 is lost, so 2 drops the catch-up replayed right after
        // (unverified link) — the replay must run again once 2 verifies us.
        let sim = MeshSim(count: 2)
        let preset = try await sim[1].messenger.broadcast(.preset, payload: Data("HAZARD".utf8))
        let config = try await sim[1].messenger.broadcast(.loopConfig, payload: Data("CFG".utf8))
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        #expect(await sim.settle())
        let got = await sim[2].events.wait { events in
            Set(MessengerTests.received(events).map(\.msgId)).isSuperset(of: [preset.msgId, config.msgId])
        }
        #expect(got)
        #expect(await sim[2].messenger.unverifiedFrames > 0) // the first replay was dropped
        #expect(await sim.idle())
    }

    final class MsgIdBox: @unchecked Sendable {
        private let lock = NSLock()
        private var _value: UInt64?
        var value: UInt64? {
            get { lock.withLock { _value } }
            set { lock.withLock { _value = newValue } }
        }
    }

    @Test func aLivePresetSentBeforeThePeerVerifiedUsStillReachesIt() async {
        // 1's hello to 2 is lost. 1 has verified 2 (2's hello arrived) and
        // sends a preset live at 0.5 s; 2, still unverified, drops it. Once
        // 2's retry is answered (1 s), the preset must be replayed.
        let sim = MeshSim(count: 2)
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in from == 1 && to == 2 && dropper.drop(frame) }
        let sent = MsgIdBox()
        sim.scheduler.hold()
        sim.radio.connect(1, 2)
        let one = sim[1].messenger
        sim.scheduler.spawn(at: .milliseconds(500), tag: 99) {
            sent.value = try? await one.broadcast(.preset, payload: Data("HAZARD".utf8)).msgId
        }
        sim.scheduler.release()
        #expect(await sim.settle())
        let got = await sim[2].events.wait { events in
            guard let id = sent.value else { return false }
            return MessengerTests.received(events).contains { $0.msgId == id }
        }
        #expect(got)
        #expect(await sim[2].messenger.unverifiedFrames > 0) // the live copy was dropped
        #expect(await sim.idle())
    }

    @Test func severalLostHellosAreStillRecovered() async {
        let sim = MeshSim(count: 2)
        let dropper = HelloDropper(4)
        sim.radio.dropFrames { _, _, frame in dropper.drop(frame) }
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(sim[1].messenger.isVerified(NodeID(2)) && sim[2].messenger.isVerified(NodeID(1)))
        #expect(await sim.idle())
    }

    @Test func noRetriesWhenNothingIsLost() async {
        let sim = MeshSim(count: 2)
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(await sim.idle())
        for node in [sim[1], sim[2]] {
            #expect(await node.messenger.helloRetries == 0)
            #expect(await node.messenger.helloAnswersSent == 0)
        }
    }

    @Test func aStrangerIsTriedForTwoMinutesThenLeftAlone() async {
        // Node 2 is in another loop: its hellos never open for node 1, and
        // 1's never for 2. Each side gives up after `helloGiveUp`: the 1 s
        // round, then a few back-off resends.
        let sim = MeshSim(count: 2, sealer: { $0 == 1 ? MeshSim.loopSealer : LoopMeshTests.otherLoop })
        sim.connect(1, 2)
        #expect(await sim.idle())
        let waits = Messenger.helloRetryWaits(interval: Messenger.helloRetryInterval)
        #expect(waits.count == Messenger.helloAttempts - 1 + 6) // back-off: 2, 4, 8, 16, 30, 30 s
        #expect(waits.reduce(.zero, +) <= Messenger.helloGiveUp)
        #expect(await sim[1].messenger.helloRetries == waits.count)
        #expect(sim.radio.transmissions.filter { $0.from == 1 && Self.isHello($0.frame) }.count == waits.count + 1)
        #expect(await sim[1].messenger.currentPeers.isEmpty)
    }

    @Test func aLinkWhoseHellosAreAllLostFor15sStillVerifiesBothSides() async {
        // Every hello, both ways, is lost for the first 15 s — longer than
        // the 1 s round (`helloAttempts`). The link stays up, so the back-off
        // retries must still verify it on both sides afterwards.
        let sim = MeshSim(count: 2)
        let scheduler = sim.scheduler
        sim.radio.dropFrames { _, _, frame in Self.isHello(frame) && scheduler.now <= .seconds(15) }
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(sim[1].messenger.isVerified(NodeID(2)))
        #expect(sim[2].messenger.isVerified(NodeID(1)))
        #expect(sim.scheduler.now > .seconds(15))
        #expect(sim.scheduler.now <= .seconds(45))
        #expect(await sim.idle()) // retries stop once verified and confirmed
    }

    @Test func aVerifiedButUnconfirmedLinkKeepsSayingHello() async {
        // 2's hellos reach 1 (1 verifies 2 at once), but everything 1 sends
        // 2 is lost for 15 s, so 2 never verifies 1 in the 1 s round. 2's
        // back-off retries are answered by 1 once the path is clear.
        let sim = MeshSim(count: 2)
        let scheduler = sim.scheduler
        sim.radio.dropFrames { from, to, _ in from == 1 && to == 2 && scheduler.now <= .seconds(15) }
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(sim[2].messenger.isVerified(NodeID(1)))
        #expect(await sim.idle())
    }

    @Test func replayClaimsStayBoundedOnALinkThatNeverConfirms() async throws {
        // 1 verifies 2 (2's hello arrives) but nothing 1 sends ever reaches
        // 2: the link never confirms, and every reliable message 1 sends is
        // claimed for it. The claims must not outgrow what can be replayed.
        let sim = MeshSim(count: 2)
        sim.radio.dropFrames { from, to, _ in from == 1 && to == 2 }
        sim.connect(1, 2)
        #expect(await eventually { sim[1].messenger.isVerified(NodeID(2)) })
        sim.scheduler.hold() // no retry (and so no answer clearing claims) meanwhile
        for i in 0 ..< 3 * Messenger.reliableCapacity {
            _ = try await sim[1].messenger.broadcast(.preset, payload: Data("P\(i)".utf8))
        }
        let claims = await sim[1].messenger.replayClaimCount(on: SimTransport.link(to: 2))
        sim.scheduler.release()
        #expect(claims > 0)
        #expect(claims <= Messenger.reliableCapacity)
        sim.shutdown()
    }

    final class WeakBox: @unchecked Sendable {
        weak var value: Messenger?
    }

    @Test func helloRetriesStopWithTheTransportAndDontKeepTheMessengerAlive() async throws {
        let box = WeakBox()
        do {
            let (t, m, _) = SealingTests.scripted(helloRetry: .milliseconds(20))
            box.value = m
            // Node 9 never answers: the link stays unverified.
            t.emit(.linkUp(LinkInfo(id: VerificationTests.l1, capabilities: VerificationTests.caps, peer: NodeID(9))))
            #expect(await eventually { await m.helloRetries >= 1 })
            t.stop() // the app's stopTransport
            #expect(await eventually { await m.pendingTasks == 0 })
            let retries = await m.helloRetries
            try await Task.sleep(for: .milliseconds(150))
            #expect(await m.helloRetries == retries)
            #expect(retries < Messenger.helloAttempts - 1)
        }
        #expect(await eventually { box.value == nil })
    }

    @Test func helloAnswersAreRateLimitedPerLink() async throws {
        let clock = ManualClock()
        let (t, m, _) = SealingTests.scripted(clock: clock)
        let link = VerificationTests.l1
        #expect(try await VerificationTests.verified(link, as: 5, on: t, m))
        func hellosSent() -> Int { t.sent.filter { $0.link == link && Self.isHello($0.frame) }.count }
        #expect(await idle(m) { t.emittedFrames })
        let base = hellosSent()
        // 5 says hello again: it hasn't heard ours. Answered once…
        t.emit(.frame(link, try VerificationTests.hello(from: 5, to: 1, msgId: 901)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(hellosSent() == base + 1)
        t.emit(.frame(link, try VerificationTests.hello(from: 5, to: 1, msgId: 902)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(hellosSent() == base + 1) // …not again within 2 s
        clock.advance(by: Messenger.helloAnswerInterval)
        t.emit(.frame(link, try VerificationTests.hello(from: 5, to: 1, msgId: 903)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(hellosSent() == base + 2)
        #expect(await m.helloAnswersSent == 2)
    }
}
