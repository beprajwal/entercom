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
        // Verified at the 1 s retry; the virtual clock may run on to the
        // answer's quiet check (`helloQuietInterval` later), no further.
        #expect(sim.scheduler.now <= .seconds(1) + Messenger.helloQuietInterval)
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
        // 2's first hello reaches 1 (1 verifies 2 at once); its later ones
        // are all lost, so 1 never answers them. Everything 1 sends 2 is lost
        // for 15 s. Only 1's own back-off resend — verified, not confirmed —
        // can then verify the link at 2.
        let sim = MeshSim(count: 2)
        let scheduler = sim.scheduler
        let seenFromTwo = MsgIdBox()
        sim.radio.dropFrames { from, to, frame in
            if from == 1 && to == 2 { return scheduler.now <= .seconds(15) }
            guard from == 2, to == 1, Self.isHello(frame) else { return false }
            if seenFromTwo.value == nil { seenFromTwo.value = 1; return false }
            return true
        }
        sim.connect(1, 2)
        #expect(await sim.settle())
        #expect(sim[1].messenger.isVerified(NodeID(2)))
        #expect(sim[2].messenger.isVerified(NodeID(1)))
        // 1 resent its hello on back-off (none in the 1 s round: it was verified).
        #expect(await sim[1].messenger.helloRetries >= 1)
        #expect(await sim[1].messenger.helloAnswersSent == 0)
        #expect(sim.scheduler.now > .seconds(15))
        #expect(sim.scheduler.now <= .seconds(45))
        #expect(await sim.idle())
        let lateHellosFromOne = sim.radio.transmissions.filter { $0.from == 1 && Self.isHello($0.frame) }
        #expect(!lateHellosFromOne.isEmpty) // delivered only after 15 s, so past the 9 s round
    }

    @Test func linkDownStopsTheBackOffMidway() async {
        // All hellos are lost: the link stays unverified into the back-off.
        // At 12 s (after the first back-off resend, at 11 s) it goes down.
        let sim = MeshSim(count: 2)
        sim.radio.dropFrames { _, _, frame in Self.isHello(frame) }
        let radio = sim.radio, one = sim[1].messenger
        let atDown = MsgIdBox()
        sim.scheduler.spawn(at: .seconds(12), tag: 99) {
            radio.disconnect(1, 2)
            atDown.value = UInt64(await one.helloRetries)
        }
        sim.connect(1, 2)
        #expect(await sim.idle())
        #expect(atDown.value == UInt64(Messenger.helloAttempts)) // the 1 s round and one back-off resend
        #expect(await sim[1].messenger.helloRetries == Messenger.helloAttempts)
        #expect(sim.scheduler.now < .seconds(30)) // nowhere near `helloGiveUp`
    }

    @Test func linkDownCancelsTheRetryTaskAtOnce() async throws {
        // Real-time sleeps: a cancelled retry wakes at once, so the task is
        // gone long before its 5 s wait would have ended.
        let (t, m, _) = SealingTests.scripted(helloRetry: .seconds(5))
        t.emit(.linkUp(LinkInfo(id: VerificationTests.l1, capabilities: VerificationTests.caps, peer: NodeID(9))))
        #expect(await eventually { await m.pendingTasks == 1 }) // the retry loop, asleep
        t.emit(.linkDown(VerificationTests.l1))
        #expect(await eventually { await m.pendingTasks == 0 })
        #expect(await m.helloRetries == 0)
        t.stop()
    }

    final class Counter: @unchecked Sendable {
        private let lock = NSLock()
        private var _value = 0
        var value: Int { lock.withLock { _value } }
        func bump() { lock.withLock { _value += 1 } }
    }

    @Test func aCatchUpDroppedBeforeThePeerVerifiedUsIsRunAgain() async throws {
        // 1 holds 20 presets. Its first hello to 2 is lost, so 2 drops the
        // start of the paced catch-up (unverified link). 2's retry hello
        // arrives mid-catch-up; once 2 verifies, every preset must still get
        // there — the newest, sent first, included.
        let count = 20
        let sim = MeshSim(count: 2, replayPacing: .milliseconds(100))
        var ids: Set<UInt64> = []
        for i in 0 ..< count {
            ids.insert(try await sim[1].messenger.broadcast(.preset, payload: Data("P\(i)".utf8)).msgId)
        }
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in from == 1 && to == 2 && dropper.drop(frame) }
        sim.connect(1, 2)
        #expect(await sim.settle())
        let got = await sim[2].events.wait { events in
            Set(MessengerTests.received(events).map(\.msgId)).isSuperset(of: ids)
        }
        #expect(got)
        #expect(await sim[2].messenger.unverifiedFrames > 0) // the start of the first catch-up was dropped
        #expect(await sim.idle())
    }

    @Test func storedPresetsStillArriveAfterA25sOneWayLoss() async throws {
        // Regression (review probe): 1 holds 5 presets; everything 1 sends
        // 2 is lost for 25 s, so 2 verifies 1 only from a back-off hello. All
        // presets must still reach 2 once the link recovers.
        let count = 5
        let sim = MeshSim(count: 2)
        var ids: Set<UInt64> = []
        for i in 0 ..< count {
            ids.insert(try await sim[1].messenger.broadcast(.preset, payload: Data("P\(i)".utf8)).msgId)
        }
        let clock = sim.clock, scheduler = sim.scheduler
        sim.radio.dropFrames { from, to, _ in from == 1 && to == 2 && scheduler.now <= .seconds(25) }
        scheduler.hold()
        for tick in 1 ... 300 { scheduler.schedule(at: .milliseconds(500 * tick), tag: 98) { clock.advance(by: 0.5) } }
        sim.connect(1, 2)
        scheduler.release()
        #expect(await sim.idle())
        #expect(sim[2].messenger.isVerified(NodeID(1)))
        let got = await sim[2].events.wait { events in
            Set(MessengerTests.received(events).map(\.msgId)).isSuperset(of: ids)
        }
        #expect(got)
    }

    @Test func aOneWayLinkRunsABoundedNumberOfCatchUps() async throws {
        // 1 holds 20 presets and replays them 1 s apart to 2, but nothing 1
        // sends reaches 2 (one-way). 2 keeps saying hello and 1 keeps
        // answering (and resending on back-off); the catch-up is re-run, but
        // a bounded number of times over the ~2 min of retries.
        let count = 20
        let sim = MeshSim(count: 2, replayPacing: .seconds(1))
        for i in 0 ..< count {
            _ = try await sim[1].messenger.broadcast(.preset, payload: Data("P\(i)".utf8))
        }
        let replayed = Counter()
        sim.radio.dropFrames { from, to, frame in
            guard from == 1, to == 2 else { return false }
            if (try? Envelope.decodeHeader(frame))?.isReplayed == true { replayed.bump() }
            return true
        }
        // The messengers' clock (hello answer rate limit) follows virtual time.
        let clock = sim.clock, scheduler = sim.scheduler
        scheduler.hold()
        for tick in 1 ... 300 { scheduler.schedule(at: .milliseconds(500 * tick), tag: 98) { clock.advance(by: 0.5) } }
        sim.connect(1, 2)
        scheduler.release()
        #expect(await sim.idle())
        #expect(await sim[1].messenger.helloAnswersSent >= 3)
        #expect(replayed.value > count) // run again after answers…
        // At most one catch-up per answer or back-off resend (plus the
        // first), coalesced while one runs: 2's hellos are answered at most
        // every 2 s in the 1 s round, then on its 6 back-off resends.
        let one = sim[1].messenger
        let catchUps = await one.catchUpsStarted
        #expect(catchUps <= 1 + (await one.helloAnswersSent) + (await one.helloRetries))
        #expect(catchUps <= 12)
        #expect(replayed.value <= count * catchUps)
    }

    /// Keeps the messengers' clock (hello answer rate limit) in step with
    /// virtual time for `seconds`. Call while the scheduler is held.
    static func ticking(_ sim: MeshSim, seconds: Int = 200) {
        let clock = sim.clock
        for tick in 1 ... 2 * seconds {
            sim.scheduler.schedule(at: .milliseconds(500 * tick), tag: 98) { clock.advance(by: 0.5) }
        }
    }

    static func has(_ sim: MeshSim, _ node: Int, _ ids: Set<UInt64>) async -> Bool {
        await sim[node].events.wait { events in
            Set(MessengerTests.received(events).map(\.msgId)).isSuperset(of: ids)
        }
    }

    @Test func bothSidesCatchUpAfterEverythingIsLostBothWaysFor40s() async throws {
        // Regression (review probe): both nodes hold presets; every frame,
        // both ways, is lost for 40 s. Afterwards both verify and each gets
        // the other's presets.
        let sim = MeshSim(count: 2)
        var fromOne: Set<UInt64> = [], fromTwo: Set<UInt64> = []
        for i in 0 ..< 5 { fromOne.insert(try await sim[1].messenger.broadcast(.preset, payload: Data("A\(i)".utf8)).msgId) }
        for i in 0 ..< 3 { fromTwo.insert(try await sim[2].messenger.broadcast(.preset, payload: Data("B\(i)".utf8)).msgId) }
        let scheduler = sim.scheduler
        sim.radio.dropFrames { _, _, _ in scheduler.now <= .seconds(40) }
        scheduler.hold()
        Self.ticking(sim)
        sim.connect(1, 2)
        scheduler.release()
        #expect(await sim.idle())
        #expect(sim[1].messenger.isVerified(NodeID(2)) && sim[2].messenger.isVerified(NodeID(1)))
        #expect(await Self.has(sim, 2, fromOne))
        #expect(await Self.has(sim, 1, fromTwo))
    }

    @Test func aLinkThatFlapsMidCatchUpStillDeliversEverything() async throws {
        // Regression (review probe): 1's first hello is lost, so 2 drops the
        // start of a paced catch-up; the link then drops at 1.2 s and comes
        // back at 1.5 s. All 20 presets must still reach 2.
        let sim = MeshSim(count: 2, replayPacing: .milliseconds(100))
        var ids: Set<UInt64> = []
        for i in 0 ..< 20 { ids.insert(try await sim[1].messenger.broadcast(.preset, payload: Data("A\(i)".utf8)).msgId) }
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in from == 1 && to == 2 && dropper.drop(frame) }
        let radio = sim.radio
        sim.scheduler.hold()
        Self.ticking(sim)
        sim.scheduler.schedule(at: .milliseconds(1200), tag: 97) { radio.disconnect(1, 2) }
        sim.scheduler.schedule(at: .milliseconds(1500), tag: 97) { radio.connect(1, 2) }
        sim.connect(1, 2)
        sim.scheduler.release()
        #expect(await sim.idle())
        #expect(await Self.has(sim, 2, ids))
    }

    @Test func presetsRelayedOverAStrandedHopStillArrive() async throws {
        // Regression (review probe): line 1 – 2 – 3, with everything 2 sends
        // 3 lost for 25 s. 1's presets at 3 s reach 2 but not 3; once the
        // stranded 2 – 3 link recovers, 3 must still get all of them.
        let sim = MeshSim(count: 3)
        let scheduler = sim.scheduler
        sim.radio.dropFrames { from, to, _ in from == 2 && to == 3 && scheduler.now <= .seconds(25) }
        let one = sim[1].messenger
        scheduler.hold()
        Self.ticking(sim)
        scheduler.spawn(at: .seconds(3), tag: 96) {
            for i in 0 ..< 3 { _ = try? await one.broadcast(.preset, payload: Data("L\(i)".utf8)) }
        }
        sim.connectLine()
        scheduler.release()
        #expect(await sim.idle())
        let got = await sim[3].events.wait { events in
            MessengerTests.received(events).filter { $0.type == .preset }.count >= 3
        }
        #expect(got)
    }

    @Test func aOneWayLinkWithAFullStoreRunsFewCatchUps() async throws {
        // 1 holds 200 presets; nothing it sends reaches 2. While 1's retry
        // task runs unconfirmed, answers to 2's hellos only undo claims:
        // catch-ups start at verification and at 1's back-off resends.
        let sim = MeshSim(count: 2)
        for i in 0 ..< Messenger.reliableCapacity {
            _ = try await sim[1].messenger.broadcast(.preset, payload: Data("S\(i)".utf8))
        }
        sim.radio.dropFrames { from, to, _ in from == 1 && to == 2 }
        sim.scheduler.hold()
        Self.ticking(sim)
        sim.connect(1, 2)
        sim.scheduler.release()
        #expect(await sim.idle())
        // The first, one per back-off resend (6), and one when the retry
        // task ends for the answers since its last resend: 8, not ~18.
        let catchUps = await sim[1].messenger.catchUpsStarted
        #expect(catchUps <= 2 + Messenger.helloRetryWaits(interval: Messenger.helloRetryInterval).count - (Messenger.helloAttempts - 1))
    }

    @Test(arguments: [false, true])
    func aPeerThatVerifiedUsThroughOurAnswerGetsItsCatchUpPromptly(dropPresence: Bool) async throws {
        // Regression (review probe): 1 holds 5 presets; its first hello is
        // lost, so 2 drops the first catch-up. 2's retry (1 s) is answered
        // and 2 verifies 1 — then goes quiet. With `dropPresence`, 2's
        // presences are lost too, so 1 never sees 2 confirm: the catch-up
        // must start once 2's hellos stop, not at 1's next back-off resend.
        let sim = MeshSim(count: 2)
        var ids: Set<UInt64> = []
        for i in 0 ..< 5 { ids.insert(try await sim[1].messenger.broadcast(.preset, payload: Data("A\(i)".utf8)).msgId) }
        let dropper = HelloDropper(1)
        sim.radio.dropFrames { from, to, frame in
            if from == 1 && to == 2 { return dropper.drop(frame) }
            return dropPresence && (try? Envelope.decodeHeader(frame))?.rawType == MessageType.presence.rawValue
        }
        let two = sim[2], wanted = ids
        let byDeadline = MsgIdBox()
        sim.scheduler.hold()
        Self.ticking(sim)
        sim.scheduler.spawn(at: .milliseconds(3600), tag: 95) {
            let all = await two.events.wait { events in
                Set(MessengerTests.received(events).map(\.msgId)).isSuperset(of: wanted)
            }
            byDeadline.value = all ? 1 : 0
        }
        sim.connect(1, 2)
        sim.scheduler.release()
        #expect(await sim.idle())
        #expect(await Self.has(sim, 2, ids))
        #expect(byDeadline.value == 1) // by about 3.5 s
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
