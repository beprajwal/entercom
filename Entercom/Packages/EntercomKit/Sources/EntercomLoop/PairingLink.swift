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
            case .linkUp, .discovered: break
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
/// advertised nonce (PBKDF2, off this actor), connects to the inviter whose
/// tag matches, sends PAIR1, opens PAIR2 into an invite for the user to
/// confirm (L4), and sends PAIR3 on `confirm()`. A `busy` inviter (someone
/// else's handshake in flight) is retried every `busyRetryDelay` with a fresh
/// ephemeral key; any other refusal ends the attempt (`.failed`).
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

    public nonisolated let events: AsyncStream<Event>
    private let continuation: AsyncStream<Event>.Continuation
    private let code: PairingCode
    private let radio: any PairingRadio
    private let iterations: UInt32
    private let busyRetryDelay: Duration
    private let sleep: @Sendable (Duration) async -> Void

    /// Secrets derived so far, by nonce (each costs one PBKDF2).
    private var secrets: [Data: PairingSecret] = [:]
    private var deriving: Set<Data> = []
    /// The inviter we chose, its secret, and our link to it once up.
    private var target: (peer: PairingPeer, secret: PairingSecret)?
    private var link: LinkID?
    private var joiner: PairingJoiner?
    private var offered: (loop: Loop, pair3: Data)?
    private var finished = false
    private var running = false

    /// - Parameters:
    ///   - iterations: PBKDF2 rounds; tests pass a small number.
    ///   - busyRetryDelay: wait before re-sending PAIR1 to a busy inviter.
    public init(
        code: PairingCode, radio: any PairingRadio, iterations: UInt32 = PairingSecret.defaultIterations,
        busyRetryDelay: Duration = .seconds(2),
        // `Messenger.realSleep`, not `Task.sleep(for:)`: through a stored
        // async closure the latter corrupts the task allocator on this
        // toolchain (see `Messenger.realSleep`).
        sleep: @escaping @Sendable (Duration) async -> Void = Messenger.realSleep
    ) {
        self.code = code
        self.radio = radio
        self.iterations = iterations
        self.busyRetryDelay = busyRetryDelay
        self.sleep = sleep
        (events, continuation) = AsyncStream.makeStream(of: Event.self)
    }

    /// Handles radio events until the radio stops. Call once.
    public func run() async {
        guard !running else { return }
        running = true
        for await event in radio.events {
            switch event {
            case .discovered(let peer, let advertisement): discovered(peer, advertisement)
            case .linkUp(let id, let peer): linkUp(id, peer: peer)
            case .linkDown(let id): if id == link { link = nil }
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

    private func discovered(_ peer: PairingPeer, _ advertisement: Data) {
        guard target == nil, !finished, let (nonce, _) = PairingSecret.parseAdvertisement(advertisement) else { return }
        if let secret = secrets[nonce] { return choose(peer, secret, advertisement) }
        guard deriving.insert(nonce).inserted else { return }
        let (code, iterations) = (code, iterations)
        // PBKDF2 takes a noticeable fraction of a second: off the actor.
        Task.detached { [weak self] in
            let secret = PairingSecret(code: code, nonce: nonce, iterations: iterations)
            await self?.derived(secret, for: peer, advertisement: advertisement)
        }
    }

    private func derived(_ secret: PairingSecret, for peer: PairingPeer, advertisement: Data) {
        secrets[secret.nonce] = secret
        deriving.remove(secret.nonce)
        choose(peer, secret, advertisement)
    }

    private func choose(_ peer: PairingPeer, _ secret: PairingSecret, _ advertisement: Data) {
        guard target == nil, !finished, secret.matches(advertisement: advertisement) else { return }
        target = (peer, secret)
        continuation.yield(.found(peer))
        radio.connect(to: peer)
    }

    private func linkUp(_ id: LinkID, peer: PairingPeer?) {
        guard let target, peer == target.peer, !finished else { return }
        link = id
        Task { await self.sendPair1() }
    }

    /// A fresh ephemeral key per attempt, so a retried PAIR1 is a new session.
    private func sendPair1() async {
        guard let target, let link, offered == nil, !finished else { return }
        let joiner = PairingJoiner(secret: target.secret)
        self.joiner = joiner
        try? await radio.send(PairingFrame.pair1(joiner.pair1).encoded, to: link)
    }

    private func receive(_ data: Data) async {
        guard !finished else { return }
        switch try? PairingFrame.decode(data) {
        case .pair2(let pair2)?:
            guard let joiner, offered == nil else { return }
            do {
                let (loop, pair3) = try joiner.receivePair2(pair2)
                offered = (loop, pair3)
                continuation.yield(.invite(loop))
            } catch {
                fail(error)
            }
        case .refused(.busy)?:
            let delay = busyRetryDelay
            Task {
                await self.sleep(delay)
                await self.sendPair1()
            }
        case .refused(let error)?:
            fail(error)
        default:
            break
        }
    }

    private func fail(_ error: PairingError) {
        finished = true
        continuation.yield(.failed(error))
    }
}
