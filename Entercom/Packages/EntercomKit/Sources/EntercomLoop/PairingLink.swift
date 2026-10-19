import EntercomCore
import Foundation

/// What travels over a `PairingRadio` link (spec §2): `kind(1) · body`.
/// - `1` PAIR1 joiner → inviter: ephemeral public key A.
/// - `2` PAIR2 inviter → joiner: B · sealed invite.
/// - `3` PAIR3 joiner → inviter: confirmation HMAC.
/// - `4` REFUSED inviter → joiner: one reason byte (`PairingError`). Lets
///   the joiner tell "busy, try again" from "this code is dead".
public enum PairingFrame: Equatable, Sendable {
    case pair1(Data)
    case pair2(Data)
    case pair3(Data)
    case refused(PairingError)

    public var encoded: Data {
        switch self {
        case .pair1(let body): Data([1]) + body
        case .pair2(let body): Data([2]) + body
        case .pair3(let body): Data([3]) + body
        case .refused(let error): Data([4, Self.code(error)])
        }
    }

    public static func decode(_ data: Data) throws(PairingError) -> PairingFrame {
        let bytes = Data(data)
        guard let kind = bytes.first else { throw .malformed }
        let body = bytes.dropFirst()
        switch kind {
        case 1 where !body.isEmpty: return .pair1(Data(body))
        case 2 where !body.isEmpty: return .pair2(Data(body))
        case 3 where !body.isEmpty: return .pair3(Data(body))
        case 4 where body.count == 1:
            guard let error = error(body.first!) else { throw .malformed }
            return .refused(error)
        default: throw .malformed
        }
    }

    private static let reasons: [(PairingError, UInt8)] = [
        (.busy, 1), (.expired, 2), (.locked, 3), (.used, 4), (.malformed, 5), (.authFailed, 6),
    ]

    private static func code(_ error: PairingError) -> UInt8 { reasons.first { $0.0 == error }!.1 }
    private static func error(_ code: UInt8) -> PairingError? { reasons.first { $0.1 == code }?.0 }
}

/// The inviter's side on the radio: answers each joiner link's PAIR1 with
/// PAIR2 (or a refusal), checks its PAIR3, and reports joins. All the rules
/// (one handshake in flight, attempts, expiry, single use) are
/// `PairingInviter`'s; this only routes frames and keeps each link's session.
public actor PairingHost {
    public enum Event: Sendable, Equatable {
        /// A PAIR2 went out on this link (one attempt charged).
        case handshake(LinkID)
        /// A joiner confirmed; `count` is `joinedCount` (L3: "1 JOINED").
        case joined(count: Int)
        /// A frame was refused with this reason (and the joiner told).
        case refused(PairingError)
    }

    public nonisolated let events: AsyncStream<Event>
    private let continuation: AsyncStream<Event>.Continuation
    private var inviter: PairingInviter
    private let radio: any PairingRadio
    private let now: @Sendable () -> Date
    private var sessions: [LinkID: PairingSession] = [:]
    private var running = false

    /// - Parameter now: the wall clock for expiry and the pending timeout.
    public init(inviter: PairingInviter, radio: any PairingRadio, now: @escaping @Sendable () -> Date = { Date() }) {
        self.inviter = inviter
        self.radio = radio
        self.now = now
        (events, continuation) = AsyncStream.makeStream(of: Event.self)
    }

    public var joinedCount: Int { inviter.joinedCount }

    public func status() -> PairingInviter.Status { inviter.status(now: now()) }

    /// Handles radio events until the radio stops. Call once.
    public func run() async {
        guard !running else { return }
        running = true
        for await event in radio.events {
            switch event {
            case .frame(let link, let data): await receive(data, on: link)
            case .linkDown(let link): sessions[link] = nil
            case .linkUp, .discovered, .connectFailed: break
            }
        }
        continuation.finish()
    }

    private func receive(_ data: Data, on link: LinkID) async {
        let reply: PairingFrame
        do {
            switch try PairingFrame.decode(data) {
            case .pair1(let a):
                let (pair2, session) = try inviter.receivePair1(a, now: now())
                sessions[link] = session
                continuation.yield(.handshake(link))
                reply = .pair2(pair2)
            case .pair3(let mac):
                guard let session = sessions.removeValue(forKey: link) else { throw PairingError.authFailed }
                try inviter.receivePair3(mac, session: session, now: now())
                continuation.yield(.joined(count: inviter.joinedCount))
                return
            case .pair2, .refused:
                throw PairingError.malformed // inviter-to-joiner frames
            }
        } catch {
            let error = error as? PairingError ?? .malformed
            continuation.yield(.refused(error))
            reply = .refused(error)
        }
        try? await radio.send(reply.encoded, to: link)
    }
}

/// The joiner's side on the radio: derives the code's secret for each
/// advertised nonce (PBKDF2, off this actor), connects to an inviter whose
/// tag matches, sends PAIR1, opens PAIR2 into an invite for the user to
/// confirm (L4), and sends PAIR3 on `confirm()`.
///
/// **Decoys and stalls.** An advertisement is public, so any phone can copy
/// the real inviter's (nonce · tag). Every matching `(peer, advertisement)`
/// is remembered, and the current target is given up — added to a skip set,
/// and the next remembered match tried — when its link doesn't come up
/// within `linkUpTimeout` (or the radio reports `connectFailed`), when no
/// PAIR2 arrives within `pair2Timeout` of the link (a `busy` reply restarts
/// that wait), when the link drops before PAIR2, or when its PAIR2 doesn't
/// open. A refusal other than `busy` (expired, locked, used…) moves on too
/// while other matches remain, and ends the attempt (`.failed`) when none
/// do. A `busy` inviter (someone else's handshake in flight) is retried
/// every `busyRetryDelay` with a fresh ephemeral key, but nothing goes on
/// past `overallTimeout` (the code's own validity): then `.failed(.expired)`.
///
/// **Bounded work.** PBKDF2 is deliberately slow, so at most
/// `maxConcurrentDerivations` run at once and `maxDerivations` per guest in
/// all (one per distinct nonce): a crowd of phones advertising other codes
/// can't keep the CPU busy, at the price that past 16 distinct nonces a
/// late real inviter is no longer derived for.
public actor PairingGuest {
    public enum Event: Sendable, Equatable {
        /// An inviter advertising this code; connecting.
        case found(PairingPeer)
        /// The invite opened: show `loop.preview`, then `confirm()` or `cancel()`.
        case invite(Loop)
        /// The handshake failed for good (wrong code, locked, expired, used…).
        case failed(PairingError)
        /// PAIR3 sent after `confirm()`: save the loop.
        case joined
    }

    public static let defaultLinkUpTimeout: Duration = .seconds(10)
    public static let defaultPair2Timeout: Duration = .seconds(20)
    /// The code's validity: past it, no inviter would answer anyway.
    public static let defaultOverallTimeout: Duration = .seconds(PairingInviter.validity)
    public static let maxConcurrentDerivations = 2
    public static let maxDerivations = 16
    /// Peers remembered per nonce while its secret is being derived.
    static let maxPeersPerNonce = 8

    public nonisolated let events: AsyncStream<Event>
    private let continuation: AsyncStream<Event>.Continuation
    private let code: PairingCode
    private let radio: any PairingRadio
    private let iterations: UInt32
    private let busyRetryDelay: Duration
    private let linkUpTimeout: Duration
    private let pair2Timeout: Duration
    private let overallTimeout: Duration
    private nonisolated let sleeper: (@Sendable (Duration) async -> Void)?
    private let derive: @Sendable (PairingCode, Data, UInt32) -> PairingSecret

    /// Secrets derived so far, by nonce (each cost one PBKDF2).
    private var secrets: [Data: PairingSecret] = [:]
    private var deriving: Set<Data> = []
    /// Nonces waiting for a derivation slot, oldest first.
    private var queued: [Data] = []
    /// Derivations started so far.
    private var derivations = 0
    /// Who advertised each nonce still being derived.
    private var advertisers: [Data: [(peer: PairingPeer, advertisement: Data)]] = [:]
    /// Inviters showing our code, not yet tried, in discovery order.
    private var candidates: [(peer: PairingPeer, secret: PairingSecret)] = []
    /// Inviters given up on (see the type doc).
    private var skipped: Set<PairingPeer> = []
    /// The inviter we're trying, its secret, and our link to it once up.
    private var target: (peer: PairingPeer, secret: PairingSecret)?
    private var link: LinkID?
    /// Bumped whenever the current wait changes (new target, link up, busy,
    /// PAIR2), so a timer armed for an older one does nothing.
    private var attempt: UInt64 = 0
    private var joiner: PairingJoiner?
    private var offered: (loop: Loop, pair3: Data)?
    private var finished = false
    private var running = false

    /// - Parameters:
    ///   - iterations: PBKDF2 rounds; tests pass a small number.
    ///   - busyRetryDelay: wait before re-sending PAIR1 to a busy inviter.
    ///   - linkUpTimeout, pair2Timeout, overallTimeout: see the type doc.
    ///   - sleep: how waits are slept; nil = `Messenger.realSleep`, called
    ///     directly (not through a closure made from it — see there).
    public init(
        code: PairingCode, radio: any PairingRadio, iterations: UInt32 = PairingSecret.defaultIterations,
        busyRetryDelay: Duration = .seconds(2),
        linkUpTimeout: Duration = PairingGuest.defaultLinkUpTimeout,
        pair2Timeout: Duration = PairingGuest.defaultPair2Timeout,
        overallTimeout: Duration = PairingGuest.defaultOverallTimeout,
        sleep: (@Sendable (Duration) async -> Void)? = nil
    ) {
        self.init(
            code: code, radio: radio, iterations: iterations, busyRetryDelay: busyRetryDelay,
            linkUpTimeout: linkUpTimeout, pair2Timeout: pair2Timeout, overallTimeout: overallTimeout,
            sleep: sleep, derive: { PairingSecret(code: $0, nonce: $1, iterations: $2) }
        )
    }

    /// - Parameter derive: the PBKDF2 step, injectable so tests can count it.
    init(
        code: PairingCode, radio: any PairingRadio, iterations: UInt32 = PairingSecret.defaultIterations,
        busyRetryDelay: Duration = .seconds(2),
        linkUpTimeout: Duration = PairingGuest.defaultLinkUpTimeout,
        pair2Timeout: Duration = PairingGuest.defaultPair2Timeout,
        overallTimeout: Duration = PairingGuest.defaultOverallTimeout,
        sleep: (@Sendable (Duration) async -> Void)? = nil,
        derive: @escaping @Sendable (PairingCode, Data, UInt32) -> PairingSecret
    ) {
        self.code = code
        self.radio = radio
        self.iterations = iterations
        self.busyRetryDelay = busyRetryDelay
        self.linkUpTimeout = linkUpTimeout
        self.pair2Timeout = pair2Timeout
        self.overallTimeout = overallTimeout
        sleeper = sleep
        self.derive = derive
        (events, continuation) = AsyncStream.makeStream(of: Event.self)
    }

    /// Secrets held (at most `maxDerivations`).
    var secretCount: Int { secrets.count }

    /// Handles radio events until the radio stops. Call once.
    public func run() async {
        guard !running else { return }
        running = true
        let overall = overallTimeout, sleeper = sleeper
        Task { [weak self] in
            await Self.wait(overall, sleeper)
            await self?.overallDeadlinePassed()
        }
        for await event in radio.events {
            switch event {
            case .discovered(let peer, let advertisement): discovered(peer, advertisement)
            case .linkUp(let id, let peer): linkUp(id, peer: peer)
            case .linkDown(let id): if id == link { linkLost() }
            case .connectFailed(let peer): if peer == target?.peer, link == nil { giveUpTarget() }
            case .frame(let id, let data): if id == link { await receive(data) }
            }
        }
        continuation.finish()
    }

    /// Sends PAIR3 (best effort: if the link has dropped, the inviter just
    /// never counts the join) and returns the loop to save. Throws
    /// `.authFailed` when there is no opened invite (none yet, or cancelled).
    public func confirm() async throws(PairingError) -> Loop {
        guard let offered, !finished else { throw .authFailed }
        finished = true
        if let link { try? await radio.send(PairingFrame.pair3(offered.pair3).encoded, to: link) }
        continuation.yield(.joined)
        return offered.loop
    }

    /// Drops the invite without telling the inviter (its session times out).
    public func cancel() {
        finished = true
        offered = nil
    }

    private var searching: Bool { !finished && offered == nil }

    // MARK: Discovery and derivation

    private func discovered(_ peer: PairingPeer, _ advertisement: Data) {
        guard searching, let (nonce, _) = PairingSecret.parseAdvertisement(advertisement) else { return }
        if let secret = secrets[nonce] { return consider(peer, secret, advertisement) }
        if advertisers[nonce] != nil {
            if advertisers[nonce]!.count < Self.maxPeersPerNonce, !advertisers[nonce]!.contains(where: { $0.peer == peer }) {
                advertisers[nonce]!.append((peer, advertisement))
            }
            return
        }
        guard derivations + queued.count < Self.maxDerivations else { return }
        advertisers[nonce] = [(peer, advertisement)]
        queued.append(nonce)
        startDerivations()
    }

    private func startDerivations() {
        while deriving.count < Self.maxConcurrentDerivations, !queued.isEmpty {
            let nonce = queued.removeFirst()
            deriving.insert(nonce)
            derivations += 1
            let (code, iterations, derive) = (code, iterations, derive)
            // PBKDF2 takes a noticeable fraction of a second: off the actor.
            Task.detached { [weak self] in
                let secret = derive(code, nonce, iterations)
                await self?.derived(secret)
            }
        }
    }

    private func derived(_ secret: PairingSecret) {
        deriving.remove(secret.nonce)
        secrets[secret.nonce] = secret
        for (peer, advertisement) in advertisers.removeValue(forKey: secret.nonce) ?? [] {
            consider(peer, secret, advertisement)
        }
        startDerivations()
    }

    /// Remembers `peer` if its advertisement shows our code, and tries it
    /// when nothing else is being tried.
    private func consider(_ peer: PairingPeer, _ secret: PairingSecret, _ advertisement: Data) {
        guard searching, secret.matches(advertisement: advertisement), !skipped.contains(peer),
              target?.peer != peer, !candidates.contains(where: { $0.peer == peer }) else { return }
        candidates.append((peer, secret))
        pickNext()
    }

    // MARK: Targets

    private func pickNext() {
        guard target == nil, searching else { return }
        while !candidates.isEmpty {
            let next = candidates.removeFirst()
            guard !skipped.contains(next.peer) else { continue }
            target = next
            link = nil
            joiner = nil
            continuation.yield(.found(next.peer))
            arm(linkUpTimeout)
            radio.connect(to: next.peer)
            return
        }
    }

    /// Gives up the current target for good and tries the next match.
    private func giveUpTarget() {
        guard let current = target else { return }
        skipped.insert(current.peer)
        target = nil
        link = nil
        joiner = nil
        attempt &+= 1
        pickNext()
    }

    private func linkLost() {
        // After PAIR2 the invite is ours: `confirm()` works without a link.
        if offered != nil { link = nil } else { giveUpTarget() }
    }

    /// Starts a fresh wait of `timeout` for the current step; when it runs
    /// out with nothing having moved on, the target is given up.
    private func arm(_ timeout: Duration) {
        attempt &+= 1
        let armed = attempt, sleeper = sleeper
        Task { [weak self] in
            await Self.wait(timeout, sleeper)
            await self?.timedOut(armed)
        }
    }

    private func timedOut(_ armed: UInt64) {
        guard armed == attempt, target != nil, searching else { return }
        giveUpTarget()
    }

    private func overallDeadlinePassed() {
        guard searching else { return }
        fail(.expired)
    }

    private static func wait(_ duration: Duration, _ sleeper: (@Sendable (Duration) async -> Void)?) async {
        if let sleeper { await sleeper(duration) } else { await Messenger.realSleep(duration) }
    }

    // MARK: Handshake

    private func linkUp(_ id: LinkID, peer: PairingPeer?) {
        guard let target, peer == target.peer, searching, link == nil else { return }
        link = id
        arm(pair2Timeout)
        Task { await self.sendPair1(on: id) }
    }

    /// A fresh ephemeral key per attempt, so a retried PAIR1 is a new session.
    private func sendPair1(on id: LinkID) async {
        guard let target, link == id, searching else { return }
        let joiner = PairingJoiner(secret: target.secret)
        self.joiner = joiner
        try? await radio.send(PairingFrame.pair1(joiner.pair1).encoded, to: id)
    }

    private func receive(_ data: Data) async {
        guard searching, let link else { return }
        switch try? PairingFrame.decode(data) {
        case .pair2(let pair2)?:
            guard let joiner else { return }
            do {
                let (loop, pair3) = try joiner.receivePair2(pair2)
                offered = (loop, pair3)
                attempt &+= 1 // no more timeouts: the user decides now
                continuation.yield(.invite(loop))
            } catch {
                // Not our code's inviter after all (a decoy copying the advert).
                giveUpTarget()
            }
        case .refused(.busy)?:
            // Alive, just busy: a fresh wait, and PAIR1 again after a pause.
            arm(pair2Timeout)
            let (delay, sleeper) = (busyRetryDelay, sleeper)
            Task {
                await Self.wait(delay, sleeper)
                await self.sendPair1(on: link)
            }
        case .refused(let error)?:
            if candidates.contains(where: { !skipped.contains($0.peer) }) { giveUpTarget() } else { fail(error) }
        default:
            break
        }
    }

    private func fail(_ error: PairingError) {
        finished = true
        target = nil
        attempt &+= 1
        continuation.yield(.failed(error))
    }
}
