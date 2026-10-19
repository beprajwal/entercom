import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// A wall clock that moves only when a test says so. Lock-guarded, hence
/// `@unchecked Sendable`.
final class TestClock: @unchecked Sendable {
    private let lock = NSLock()
    private var _now: Date
    init(_ start: Date = Date(timeIntervalSince1970: 1_760_000_000)) { _now = start }
    var now: Date { lock.withLock { _now } }
    func advance(by seconds: TimeInterval) { lock.withLock { _now += seconds } }
}

/// The air between pairing radios: every started joiner discovers every
/// started inviter's advertisement; `connect` raises one link between the
/// two; frames cross it in order. Lock-guarded, hence `@unchecked Sendable`.
final class FakePairingAir: @unchecked Sendable {
    fileprivate let lock = NSLock()
    fileprivate var radios: [FakePairingRadio] = []
    private var nextId = 0
    /// Every frame sent, by sender, in order.
    private(set) var sentLocked: [(from: PairingPeer, frame: Data)] = []
    var sent: [(from: PairingPeer, frame: Data)] { lock.withLock { sentLocked } }

    func radio(_ role: PairingRole) -> FakePairingRadio {
        lock.withLock {
            nextId += 1
            let radio = FakePairingRadio(role: role, peer: PairingPeer("dev-\(nextId)"), air: self)
            radios.append(radio)
            return radio
        }
    }

    fileprivate func startedLocked(_ radio: FakePairingRadio) {
        radio.started = true
        for other in radios where other.started && other !== radio {
            if case .inviter(let ad) = radio.role, other.role == .joiner {
                other.continuation.yield(.discovered(radio.peer, advertisement: ad))
            }
            if case .inviter(let ad) = other.role, radio.role == .joiner {
                radio.continuation.yield(.discovered(other.peer, advertisement: ad))
            }
        }
    }

    fileprivate func connectLocked(_ joiner: FakePairingRadio, to peer: PairingPeer) {
        guard let inviter = radios.first(where: { $0.peer == peer && $0.started && !$0.stopped }),
              joiner.links[peer] == nil else { return }
        joiner.links[peer] = inviter
        inviter.links[joiner.peer] = joiner
        joiner.continuation.yield(.linkUp(LinkID(peer.raw), peer))
        inviter.continuation.yield(.linkUp(LinkID(joiner.peer.raw), joiner.peer))
    }

    fileprivate func sendLocked(_ frame: Data, from radio: FakePairingRadio, to link: LinkID) throws {
        guard !radio.stopped, let other = radio.links[PairingPeer(link.raw)] else { throw TransportError.noSuchLink }
        sentLocked.append((radio.peer, frame))
        other.continuation.yield(.frame(LinkID(radio.peer.raw), frame))
    }

    fileprivate func stopLocked(_ radio: FakePairingRadio) {
        guard !radio.stopped else { return }
        radio.stopped = true
        for (peer, other) in radio.links {
            other.links[radio.peer] = nil
            other.continuation.yield(.linkDown(LinkID(radio.peer.raw)))
            radio.continuation.yield(.linkDown(LinkID(peer.raw)))
        }
        radio.links = [:]
        radio.continuation.finish()
    }
}

/// One device's pairing radio on a `FakePairingAir`. State is owned by the
/// air and only touched under its lock, hence `@unchecked Sendable`.
final class FakePairingRadio: PairingRadio, @unchecked Sendable {
    let role: PairingRole
    let peer: PairingPeer
    let events: AsyncStream<PairingRadioEvent>
    fileprivate let continuation: AsyncStream<PairingRadioEvent>.Continuation
    private let air: FakePairingAir
    fileprivate var started = false
    fileprivate var stopped = false
    fileprivate var links: [PairingPeer: FakePairingRadio] = [:]
    private var _connects: [PairingPeer] = []
    /// Peers `connect` was called for, in order.
    var connects: [PairingPeer] { air.lock.withLock { _connects } }

    fileprivate init(role: PairingRole, peer: PairingPeer, air: FakePairingAir) {
        self.role = role
        self.peer = peer
        self.air = air
        (events, continuation) = AsyncStream.makeStream(of: PairingRadioEvent.self)
    }

    func start() { air.lock.withLock { air.startedLocked(self) } }
    func stop() { air.lock.withLock { air.stopLocked(self) } }
    func connect(to peer: PairingPeer) {
        air.lock.withLock {
            _connects.append(peer)
            air.connectLocked(self, to: peer)
        }
    }
    func send(_ frame: Data, to link: LinkID) async throws {
        try air.lock.withLock { try air.sendLocked(frame, from: self, to: link) }
    }
}

@Suite struct PairingFrameTests {
    @Test func framesAreAKindByteThenTheBody() throws {
        let body = Data([1, 2, 3])
        #expect(PairingFrame.pair1(body).encoded == Data([1, 1, 2, 3]))
        #expect(PairingFrame.pair2(body).encoded == Data([2, 1, 2, 3]))
        #expect(PairingFrame.pair3(body).encoded == Data([3, 1, 2, 3]))
        for error in [PairingError.busy, .expired, .locked, .used, .malformed, .authFailed] {
            #expect(try PairingFrame.decode(PairingFrame.refused(error).encoded) == .refused(error))
        }
        for frame in [PairingFrame.pair1(body), .pair2(body), .pair3(body)] {
            #expect(try PairingFrame.decode(frame.encoded) == frame)
        }
    }

    @Test func junkIsMalformed() {
        for junk in [Data(), Data([0]), Data([9, 1]), Data([4]), Data([4, 99]), Data([4, 1, 1])] {
            #expect(throws: PairingError.malformed) { try PairingFrame.decode(junk) }
        }
    }
}

@Suite struct PairingLinkTests {
    /// Fast PBKDF2 for tests; production uses 600 000.
    static let iterations: UInt32 = 1_000
    static let code = PairingCode(bits: 0x0123_4567_89AB_CDEF)
    static let otherCode = PairingCode(bits: 0x0FED_CBA9_8765_4321)

    struct Inviting {
        let radio: FakePairingRadio
        let host: PairingHost
        let events: EventRecorder<PairingHost.Event>
    }

    static func inviting(
        on air: FakePairingAir, code: PairingCode = code, loop: Loop = Fixtures.loop, clock: TestClock = TestClock(),
        pendingTimeout: TimeInterval = PairingInviter.defaultPendingTimeout
    ) -> Inviting {
        let secret = PairingSecret(code: code, nonce: PairingSecret.randomNonce(), iterations: iterations)
        let inviter = PairingInviter(loop: loop, secret: secret, issuedAt: clock.now, pendingTimeout: pendingTimeout)
        let radio = air.radio(.inviter(advertisement: inviter.advertisement))
        let host = PairingHost(inviter: inviter, radio: radio, now: { clock.now })
        let events = EventRecorder(host.events)
        Task { await host.run() }
        radio.start()
        return Inviting(radio: radio, host: host, events: events)
    }

    struct Joining {
        let radio: FakePairingRadio
        let guest: PairingGuest
        let events: EventRecorder<PairingGuest.Event>
    }

    static func joining(on air: FakePairingAir, code: PairingCode = code) -> Joining {
        let radio = air.radio(.joiner)
        let guest = PairingGuest(code: code, radio: radio, iterations: iterations, busyRetryDelay: .milliseconds(20))
        let events = EventRecorder(guest.events)
        Task { await guest.run() }
        radio.start()
        return Joining(radio: radio, guest: guest, events: events)
    }

    static func invited(_ events: [PairingGuest.Event]) -> Loop? {
        for case .invite(let loop) in events { return loop }
        return nil
    }

    static func pair3Count(_ air: FakePairingAir) -> Int {
        air.sent.count { (try? PairingFrame.decode($0.frame)).map { if case .pair3 = $0 { true } else { false } } ?? false }
    }

    @Test func inviterAndJoinerEndWithTheIdenticalLoop() async throws {
        let air = FakePairingAir()
        let inviting = Self.inviting(on: air)
        let joining = Self.joining(on: air)

        #expect(await joining.events.wait { Self.invited($0) != nil })
        let offered = try #require(Self.invited(await joining.events.events))
        #expect(offered == Fixtures.loop)
        #expect(offered.preview.confirmPrompt == "JOIN SUNDAY RIDE (RIDE)?")
        // Nothing committed until the user confirms.
        #expect(await inviting.host.joinedCount == 0)
        #expect(Self.pair3Count(air) == 0)

        let joined = try await joining.guest.confirm()
        #expect(joined == Fixtures.loop)
        #expect(await inviting.events.wait { $0.contains(.joined(count: 1)) })
        #expect(await inviting.host.status() == .used)
        #expect(await joining.events.wait { $0.contains(.joined) })
        inviting.radio.stop()
        joining.radio.stop()
    }

    @Test func joinerPicksTheInviterShowingItsCode() async throws {
        let air = FakePairingAir()
        let decoyLoop = Loop.create(name: "OTHER", template: .trek, editor: NodeID(9))
        let decoy = Self.inviting(on: air, code: Self.otherCode, loop: decoyLoop)
        let right = Self.inviting(on: air)
        let joining = Self.joining(on: air)

        #expect(await joining.events.wait { Self.invited($0) != nil })
        #expect(Self.invited(await joining.events.events) == Fixtures.loop)
        // It never even opened a link to the decoy.
        #expect(joining.radio.connects == [right.radio.peer])
        #expect(await joining.events.events.contains(.found(right.radio.peer)))
        #expect(await decoy.events.events.isEmpty)
        for radio in [decoy.radio, right.radio, joining.radio] { radio.stop() }
    }

    @Test func aBusyInviterIsRetriedUntilItsPendingHandshakeTimesOut() async throws {
        let air = FakePairingAir()
        let clock = TestClock()
        let inviting = Self.inviting(on: air, clock: clock)
        // First joiner gets the invite but never confirms (walks off).
        let first = Self.joining(on: air)
        #expect(await first.events.wait { Self.invited($0) != nil })

        let second = Self.joining(on: air)
        #expect(await inviting.events.wait { $0.contains(.refused(.busy)) })
        // Still retrying, not given up.
        #expect(await !second.events.events.contains { if case .failed = $0 { true } else { false } })
        #expect(Self.invited(await second.events.events) == nil)

        clock.advance(by: PairingInviter.defaultPendingTimeout + 1)
        #expect(await second.events.wait { Self.invited($0) != nil })
        _ = try await second.guest.confirm()
        #expect(await inviting.events.wait { $0.contains(.joined(count: 1)) })
        // The first joiner already holds the invite (state follows
        // disclosure), but its late PAIR3 counts for nothing: the code is used.
        #expect(try await first.guest.confirm() == Fixtures.loop)
        #expect(await inviting.events.wait { $0.contains(.refused(.used)) })
        #expect(await inviting.host.joinedCount == 1)
        for radio in [inviting.radio, first.radio, second.radio] { radio.stop() }
    }

    @Test func cancellingSendsNoPair3AndLeavesTheCodeOpen() async throws {
        let air = FakePairingAir()
        let clock = TestClock()
        let inviting = Self.inviting(on: air, clock: clock)
        let joining = Self.joining(on: air)
        #expect(await joining.events.wait { Self.invited($0) != nil })
        await joining.guest.cancel()
        #expect(Self.pair3Count(air) == 0)
        await #expect(throws: PairingError.self) { _ = try await joining.guest.confirm() }
        #expect(await inviting.host.status() == .open)
        #expect(await inviting.host.joinedCount == 0)
        inviting.radio.stop()
    }

    @Test func aJunkFrameIsRefusedAsMalformed() async throws {
        let air = FakePairingAir()
        let inviting = Self.inviting(on: air)
        let radio = air.radio(.joiner)
        let rec = EventRecorder(radio.events)
        radio.start()
        radio.connect(to: inviting.radio.peer)
        try await radio.send(Data([0xEE]), to: LinkID(inviting.radio.peer.raw))
        #expect(await rec.wait { events in
            events.contains { if case .frame(_, let data) = $0 { (try? PairingFrame.decode(data)) == .refused(.malformed) } else { false } }
        })
        // A PAIR3 with no session is refused too, and charges nothing.
        try await radio.send(PairingFrame.pair3(Data(count: 32)).encoded, to: LinkID(inviting.radio.peer.raw))
        #expect(await inviting.events.wait { $0.contains(.refused(.authFailed)) })
        #expect(await inviting.host.status() == .open)
        inviting.radio.stop()
        radio.stop()
    }
}

/// Records every event from a single-consumer stream so tests can wait for
/// a condition without racing the consumer.
actor EventRecorder<Event: Sendable> {
    private(set) var events: [Event] = []

    init(_ stream: AsyncStream<Event>) {
        Task { [weak self] in
            for await event in stream { await self?.append(event) }
        }
    }

    private func append(_ event: Event) { events.append(event) }

    func wait(until predicate: ([Event]) -> Bool) async -> Bool {
        for _ in 0..<300 {
            if predicate(events) { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return predicate(events)
    }
}
