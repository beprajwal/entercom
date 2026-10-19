import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// A joiner's pairing radio driven by the test: it reports what the guest
/// asks for (`connect`, `send`) to handlers, and the test emits whatever
/// the air would. Lock-guarded, hence `@unchecked Sendable`.
final class ScriptedPairingRadio: PairingRadio, @unchecked Sendable {
    let events: AsyncStream<PairingRadioEvent>
    private let continuation: AsyncStream<PairingRadioEvent>.Continuation
    private let lock = NSLock()
    private var _connects: [PairingPeer] = []
    private var _sent: [(link: LinkID, frame: Data)] = []
    private var onConnect: [PairingPeer: @Sendable () -> Void] = [:]
    private var onSend: [LinkID: @Sendable (Data) -> Void] = [:]

    init() { (events, continuation) = AsyncStream.makeStream(of: PairingRadioEvent.self) }

    var connects: [PairingPeer] { lock.withLock { _connects } }
    var sent: [(link: LinkID, frame: Data)] { lock.withLock { _sent } }

    func whenConnecting(to peer: PairingPeer, _ handler: @escaping @Sendable () -> Void) {
        lock.withLock { onConnect[peer] = handler }
    }

    func whenSending(on link: LinkID, _ handler: @escaping @Sendable (Data) -> Void) {
        lock.withLock { onSend[link] = handler }
    }

    func emit(_ event: PairingRadioEvent) { continuation.yield(event) }

    func start() {}
    func stop() { continuation.finish() }

    func connect(to peer: PairingPeer) {
        let handler = lock.withLock { () -> (@Sendable () -> Void)? in
            _connects.append(peer)
            return onConnect[peer]
        }
        handler?()
    }

    func send(_ frame: Data, to link: LinkID) async throws {
        let handler = lock.withLock { () -> (@Sendable (Data) -> Void)? in
            _sent.append((link, frame))
            return onSend[link]
        }
        handler?(frame)
    }
}

/// A real inviter behind one scripted link: answers PAIR1 as
/// `PairingHost` would (or with whatever `reply` says).
final class InviterOnLink: @unchecked Sendable {
    private let lock = NSLock()
    private var inviter: PairingInviter
    let advertisement: Data

    init(code: PairingCode = PairingGuestTests.code) {
        let secret = PairingSecret(code: code, nonce: PairingSecret.randomNonce(), iterations: PairingGuestTests.iterations)
        inviter = PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: Date())
        advertisement = inviter.advertisement
    }

    func answer(_ frame: Data) -> PairingFrame {
        lock.withLock {
            guard case .pair1(let a)? = try? PairingFrame.decode(frame) else { return .refused(.malformed) }
            do { return .pair2(try inviter.receivePair1(a, now: Date()).pair2) } catch { return .refused(error as? PairingError ?? .malformed) }
        }
    }
}

/// Polls `condition` every 10 ms until it holds or 3 s pass.
func eventually(_ condition: () async -> Bool) async -> Bool {
    for _ in 0..<300 {
        if await condition() { return true }
        try? await Task.sleep(for: .milliseconds(10))
    }
    return await condition()
}

@Suite struct PairingGuestTests {
    static let iterations: UInt32 = 1_000
    static let code = PairingCode(bits: 0x0123_4567_89AB_CDEF)
    static let real = PairingPeer("real"), decoy = PairingPeer("decoy")
    static let realLink = LinkID("link-real"), decoyLink = LinkID("link-decoy")

    struct Rig {
        let radio: ScriptedPairingRadio
        let guest: PairingGuest
        let events: EventRecorder<PairingGuest.Event>
    }

    static func rig(
        linkUpTimeout: Duration = .seconds(10), pair2Timeout: Duration = .seconds(20),
        overallTimeout: Duration = .seconds(600),
        derive: @escaping @Sendable (PairingCode, Data, UInt32) -> PairingSecret = { PairingSecret(code: $0, nonce: $1, iterations: $2) }
    ) -> Rig {
        let radio = ScriptedPairingRadio()
        let guest = PairingGuest(
            code: code, radio: radio, iterations: iterations, busyRetryDelay: .milliseconds(10),
            linkUpTimeout: linkUpTimeout, pair2Timeout: pair2Timeout, overallTimeout: overallTimeout, derive: derive
        )
        let events = EventRecorder(guest.events)
        Task { await guest.run() }
        return Rig(radio: radio, guest: guest, events: events)
    }

    /// The real inviter: connecting raises its link; PAIR1 gets a real PAIR2.
    static func wireReal(_ radio: ScriptedPairingRadio, _ inviter: InviterOnLink) {
        radio.whenConnecting(to: real) { radio.emit(.linkUp(realLink, real)) }
        radio.whenSending(on: realLink) { frame in radio.emit(.frame(realLink, inviter.answer(frame).encoded)) }
    }

    static func invited(_ events: [PairingGuest.Event]) -> Loop? {
        for case .invite(let loop) in events { return loop }
        return nil
    }

    static func failed(_ events: [PairingGuest.Event]) -> Bool {
        events.contains { if case .failed = $0 { true } else { false } }
    }

    /// The decoy is discovered first, advertising a copy of the real advert.
    static func discoverDecoyThenReal(_ radio: ScriptedPairingRadio, _ inviter: InviterOnLink) {
        radio.emit(.discovered(decoy, advertisement: inviter.advertisement))
        radio.emit(.discovered(real, advertisement: inviter.advertisement))
    }

    @Test func aDecoyThatNeverAnswersTimesOutAndTheRealInviterPairs() async throws {
        let rig = Self.rig(pair2Timeout: .milliseconds(80))
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        rig.radio.whenConnecting(to: Self.decoy) { rig.radio.emit(.linkUp(Self.decoyLink, Self.decoy)) }
        Self.discoverDecoyThenReal(rig.radio, inviter)
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
        #expect(rig.radio.connects == [Self.decoy, Self.real])
        #expect(!Self.failed(await rig.events.events))
    }

    @Test func aDecoyWhosePair2DoesNotOpenIsSkipped() async throws {
        let rig = Self.rig()
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        rig.radio.whenConnecting(to: Self.decoy) { rig.radio.emit(.linkUp(Self.decoyLink, Self.decoy)) }
        rig.radio.whenSending(on: Self.decoyLink) { _ in
            rig.radio.emit(.frame(Self.decoyLink, PairingFrame.pair2(Data(repeating: 7, count: 120)).encoded))
        }
        Self.discoverDecoyThenReal(rig.radio, inviter)
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
        #expect(rig.radio.connects == [Self.decoy, Self.real])
        #expect(!Self.failed(await rig.events.events))
    }

    @Test func aDroppedLinkMovesOnToTheNextMatch() async throws {
        let rig = Self.rig()
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        rig.radio.whenConnecting(to: Self.decoy) { rig.radio.emit(.linkUp(Self.decoyLink, Self.decoy)) }
        rig.radio.whenSending(on: Self.decoyLink) { _ in rig.radio.emit(.linkDown(Self.decoyLink)) }
        Self.discoverDecoyThenReal(rig.radio, inviter)
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
        #expect(rig.radio.connects == [Self.decoy, Self.real])
    }

    @Test func aFailedConnectMovesOnToTheNextMatch() async throws {
        let rig = Self.rig()
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        rig.radio.whenConnecting(to: Self.decoy) { rig.radio.emit(.connectFailed(Self.decoy)) }
        Self.discoverDecoyThenReal(rig.radio, inviter)
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
        #expect(rig.radio.connects == [Self.decoy, Self.real])
    }

    @Test func aLinkThatNeverComesUpTimesOut() async throws {
        let rig = Self.rig(linkUpTimeout: .milliseconds(80))
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        // The decoy's connect goes nowhere.
        Self.discoverDecoyThenReal(rig.radio, inviter)
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
        #expect(rig.radio.connects == [Self.decoy, Self.real])
    }

    @Test func aRealInviterDiscoveredLaterIsStillPicked() async throws {
        // Only the decoy is around at first; once it has failed, the real
        // inviter turns up.
        let rig = Self.rig()
        let inviter = InviterOnLink()
        Self.wireReal(rig.radio, inviter)
        rig.radio.whenConnecting(to: Self.decoy) { rig.radio.emit(.connectFailed(Self.decoy)) }
        rig.radio.emit(.discovered(Self.decoy, advertisement: inviter.advertisement))
        #expect(await eventually { rig.radio.connects == [Self.decoy] })
        try await Task.sleep(for: .milliseconds(50))
        #expect(!Self.failed(await rig.events.events))
        rig.radio.emit(.discovered(Self.real, advertisement: inviter.advertisement))
        #expect(await rig.events.wait { Self.invited($0) == Fixtures.loop })
    }

    @Test func busyRetriesStopAtTheOverallDeadline() async throws {
        let rig = Self.rig(overallTimeout: .milliseconds(300))
        rig.radio.whenConnecting(to: Self.real) { rig.radio.emit(.linkUp(Self.realLink, Self.real)) }
        rig.radio.whenSending(on: Self.realLink) { _ in
            rig.radio.emit(.frame(Self.realLink, PairingFrame.refused(.busy).encoded))
        }
        rig.radio.emit(.discovered(Self.real, advertisement: InviterOnLink().advertisement))
        #expect(await rig.events.wait { $0.contains(.failed(.expired)) })
        let attempts = rig.radio.sent.count
        try await Task.sleep(for: .milliseconds(100))
        #expect(rig.radio.sent.count == attempts) // and no more after it
    }

    @Test func pbkdf2DerivationsAreCappedInFlightAndInTotal() async throws {
        final class Counter: @unchecked Sendable {
            let lock = NSLock()
            var running = 0, maxRunning = 0, total = 0
        }
        let counter = Counter()
        let rig = Self.rig { code, nonce, iterations in
            counter.lock.withLock {
                counter.running += 1
                counter.total += 1
                counter.maxRunning = max(counter.maxRunning, counter.running)
            }
            Thread.sleep(forTimeInterval: 0.02)
            defer { counter.lock.withLock { counter.running -= 1 } }
            return PairingSecret(code: code, nonce: nonce, iterations: iterations)
        }
        // Forty phones advertising other codes, each with its own nonce.
        for i in 0..<40 {
            let other = PairingSecret(code: PairingCode(bits: UInt64(i)), nonce: PairingSecret.randomNonce(), iterations: 1)
            rig.radio.emit(.discovered(PairingPeer("p\(i)"), advertisement: other.advertisement))
        }
        #expect(await eventually { counter.lock.withLock { counter.total } == PairingGuest.maxDerivations })
        try await Task.sleep(for: .milliseconds(200))
        counter.lock.withLock {
            #expect(counter.total == PairingGuest.maxDerivations)
            #expect(counter.maxRunning <= PairingGuest.maxConcurrentDerivations)
        }
        #expect(await rig.guest.secretCount <= PairingGuest.maxDerivations)
        #expect(rig.radio.connects.isEmpty)
    }
}
