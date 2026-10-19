import CoreGraphics
import EntercomCore
import EntercomLoop
import Foundation
import Security

/// L3: the code on screen.
struct CodeSession: Equatable {
    enum State: Equatable {
        /// PBKDF2 for the code is running; the radios aren't up yet.
        case preparing
        /// Pairing radios up, waiting for a joiner.
        case open
        /// Someone joined with it; a code works once.
        case used
        /// Five handshakes failed.
        case locked
        /// Ten minutes passed.
        case expired
    }

    let code: PairingCode
    let issuedAt: Date
    var state: State

    var expiresAt: Date { issuedAt.addingTimeInterval(PairingInviter.validity) }
    /// Whether NEW CODE should be offered.
    var isSpent: Bool { [.used, .locked, .expired].contains(state) }
}

/// L4: how a join is going.
enum JoinPhase: Equatable {
    case idle
    /// Typed a code: looking for the phone showing it.
    case searching
    /// Found it, handshaking.
    case found
    /// The inviter is pairing someone else; the guest retries every 2 s.
    case busy
    /// Invite opened (or QR scanned): "JOIN SUNDAY RIDE (RIDE)?".
    case confirm(LoopPreview)
    case saving
    case failed(String)

    var isWorking: Bool { [.searching, .found, .busy, .saving].contains(self) }
}

extension AppModel {
    /// How long a typed code may look for its phone before "NOT FOUND NEARBY".
    static let searchTimeout: Duration = .seconds(30)
    /// How long a found inviter may take to answer (busy retries included:
    /// another joiner's pending session blocks for up to 15 s).
    static let handshakeTimeout: Duration = .seconds(45)
    /// After a code expires or locks, a handshake that started in time may
    /// still confirm (spec §2); keep the radios up that much longer.
    static let pairingGrace: Duration = .seconds(PairingInviter.defaultPendingTimeout)

    // MARK: - Lifecycle

    /// Reads the stored loop. A throw is "try again" (L1 is never shown for
    /// a loop we merely couldn't read; nothing is deleted).
    func loadLoop() async {
        loopLoad = .loading
        let store = self.store
        do {
            let loaded = try await Task.detached { try store.load() }.value
            loopLoad = .ready
            if let loaded {
                activate(loaded, route: .talk)
            } else {
                route = .noLoop
            }
        } catch {
            loopLoad = .failed(Self.describe(error))
        }
    }

    /// Makes `loop` the active one: new cipher, tags, Messenger, radios.
    private func activate(_ loop: Loop, route: Route) {
        self.loop = loop
        clearTraffic()
        self.route = route
        startTransport()
    }

    static func describe(_ error: Error) -> String {
        if case LoopStoreError.keychain(let status) = error {
            // macOS without an application-identifier entitlement (unsigned
            // or ad-hoc build): see project.yml.
            if status == errSecMissingEntitlement { return "KEYCHAIN NEEDS A SIGNED BUILD (\(status))" }
            return "KEYCHAIN ERROR \(status)"
        }
        return "STORAGE ERROR"
    }

    /// L2 CREATE: a new loop with a fresh key, saved, then its code (L3).
    func createLoop(name: String, template: LoopTemplate) {
        let fitted = LoopConfig.fittingName(name.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        let loop = Loop.create(name: fitted, template: template, editor: nodeId)
        do {
            try store.save(loop)
        } catch {
            loopError = "COULDN'T SAVE THE LOOP · \(Self.describe(error))"
            return
        }
        loopError = nil
        activate(loop, route: .talk)
        log("LOOP \(loop.name) STARTED")
        openCode(from: .talk)
    }

    /// L5 LEAVE LOOP: deletes the key and the config, stops the radios, L1.
    func leaveLoop() {
        closeCode(to: .loop)
        stopTransport()
        do {
            try store.delete()
        } catch {
            // The store removes the file first, so a failed key delete may
            // still have left us without a loop: believe the store.
            if (try? store.load()) != nil {
                loopError = "COULDN'T LEAVE · \(Self.describe(error))"
                startTransport()
                return
            }
        }
        loopError = nil
        loop = nil
        clearTraffic()
        route = .noLoop
    }

    // MARK: - Config edits

    /// EDIT KEYS → SAVE: next version stamped with us, persisted, flooded
    /// as a loop config message, applied here at once.
    @discardableResult
    func saveKeys(_ template: LoopTemplate) -> Bool {
        guard var loop, template != loop.config.template else { return true }
        guard let next = try? loop.config.edited(by: nodeId, template: template) else { return false }
        loop.config = next
        do {
            try store.save(loop)
        } catch {
            loopError = "COULDN'T SAVE THE KEYS · \(Self.describe(error))"
            return false
        }
        loopError = nil
        self.loop = loop
        log("YOU · KEYS UPDATED")
        if let messenger {
            Task { _ = try? await messenger.broadcast(.loopConfig, payload: LoopConfigMessage.payload(next)) }
        }
        return true
    }

    /// A loop config message: last-writer-wins, editor must be the sender.
    func applyReceivedConfig(_ incoming: LoopConfig, sentBy sender: NodeID, who: String) {
        guard var loop, let next = try? loop.config.applying(incoming, sentBy: sender) else { return }
        loop.config = next
        self.loop = loop
        do {
            try store.save(loop)
        } catch {
            log("KEYS NOT SAVED · \(Self.describe(error))")
        }
        log("KEYS UPDATED BY \(who)")
    }

    // MARK: - L3: show the code

    /// Opens L3 with a fresh code and nonce (never reused across visits).
    func openCode(from origin: Route = .loop) {
        guard let loop else { return }
        codeOrigin = origin
        route = .showCode
        joinedThisVisit = 0
        inviteModules = QRModules(for: loop)
        newCode()
    }

    /// Leaves L3: pairing stops with it.
    func closeCode(to next: Route) {
        stopHost()
        codeSession = nil
        inviteModules = nil
        if route == .showCode { route = next }
    }

    /// A new code + nonce; PBKDF2 runs off the main actor, then the BLE and
    /// MPC pairing radios come up behind one `PairingHost`.
    func newCode() {
        stopHost()
        let code = PairingCode.generate()
        let nonce = PairingSecret.randomNonce()
        let issuedAt = Date()
        codeSession = CodeSession(code: code, issuedAt: issuedAt, state: .preparing)
        Task {
            let secret = await Task.detached { PairingSecret(code: code, nonce: nonce) }.value
            guard let loop, route == .showCode, codeSession?.code == code, codeSession?.state == .preparing else { return }
            startHost(PairingInviter(loop: loop, secret: secret, issuedAt: issuedAt), code: code)
        }
    }

    private func startHost(_ inviter: PairingInviter, code: PairingCode) {
        let radio = CompositePairingRadio.both(.inviter(advertisement: inviter.advertisement))
        let host = PairingHost(inviter: inviter, radio: radio)
        hostRadio = radio
        pairingHost = host
        codeSession?.state = .open
        Task { [weak self] in
            for await event in host.events {
                guard let self, self.pairingHost === host else { return }
                self.hostEvent(event)
            }
        }
        Task { await host.run() }
        radio.start()
        let remaining = max(0, inviter.issuedAt.addingTimeInterval(PairingInviter.validity).timeIntervalSinceNow)
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(remaining))
            guard let self, self.pairingHost === host, self.codeSession?.state == .open else { return }
            self.codeSession?.state = .expired
            self.stopHost(after: Self.pairingGrace)
        }
    }

    private func hostEvent(_ event: PairingHost.Event) {
        switch event {
        case .handshake:
            break
        case .joined:
            joinedThisVisit += 1
            codeSession?.state = .used
            log("\(joinedThisVisit) JOINED BY CODE")
            stopHost()
        case .refused(.locked):
            codeSession?.state = .locked
            stopHost(after: Self.pairingGrace)
        case .refused(.expired):
            codeSession?.state = .expired
            stopHost(after: Self.pairingGrace)
        case .refused:
            break
        }
    }

    /// Stops pairing now, or after `delay` if the same host is still current
    /// (a handshake already in flight may still confirm).
    private func stopHost(after delay: Duration? = nil) {
        guard let delay else {
            hostRadio?.stop()
            hostRadio = nil
            pairingHost = nil
            return
        }
        let host = pairingHost
        Task { [weak self] in
            try? await Task.sleep(for: delay)
            guard let self, let host, self.pairingHost === host else { return }
            self.stopHost()
        }
    }

    // MARK: - L4: join

    func openJoin() {
        loopError = nil
        joinPhase = .idle
        route = .join
    }

    func closeJoin() {
        cancelJoin()
        route = .noLoop
    }

    /// A QR from the camera. The QR carries the whole invite: no handshake.
    func scanned(_ text: String) {
        switch joinPhase {
        case .idle, .failed: break
        default: return
        }
        guard let loop = try? LoopInvite.decode(text: text) else {
            joinPhase = .failed("NOT AN ENTERCOM QR")
            return
        }
        offer(loop, viaCode: false)
    }

    /// OR TYPE THE CODE → JOIN. Also takes a pasted invite (Mac).
    func join(typed: String) {
        cancelJoin()
        if let code = PairingCode(typed) {
            startGuest(code)
        } else if let loop = try? LoopInvite.decode(text: typed) {
            offer(loop, viaCode: false)
        } else {
            joinPhase = .failed("CHECK THE CODE · 12 CHARACTERS")
        }
    }

    private func startGuest(_ code: PairingCode) {
        let radio = CompositePairingRadio.both(.joiner) { [weak self] frame in
            guard case .refused(.busy)? = try? PairingFrame.decode(frame) else { return }
            Task { @MainActor in self?.guestBusy() }
        }
        let guest = PairingGuest(code: code, radio: radio)
        guestRadio = radio
        pairingGuest = guest
        joinPhase = .searching
        Task { [weak self] in
            for await event in guest.events {
                guard let self, self.pairingGuest === guest else { return }
                self.guestEvent(event)
            }
        }
        Task { await guest.run() }
        radio.start()
        armJoinDeadline(Self.searchTimeout, "NOT FOUND NEARBY · IS THE CODE STILL SHOWING?")
    }

    private func guestBusy() {
        guard pairingGuest != nil, joinPhase == .found else { return }
        joinPhase = .busy
    }

    private func guestEvent(_ event: PairingGuest.Event) {
        switch event {
        case .found:
            joinPhase = .found
            armJoinDeadline(Self.handshakeTimeout, "NO ANSWER · TRY AGAIN")
        case .invite(let loop):
            joinDeadline?.cancel()
            offer(loop, viaCode: true)
        case .failed(let error):
            stopGuest()
            joinPhase = .failed(Self.message(for: error))
        case .joined:
            break
        }
    }

    private func armJoinDeadline(_ timeout: Duration, _ message: String) {
        joinDeadline?.cancel()
        joinDeadline = Task { [weak self] in
            try? await Task.sleep(for: timeout)
            guard !Task.isCancelled, let self, [.searching, .found, .busy].contains(self.joinPhase) else { return }
            self.stopGuest()
            self.joinPhase = .failed(message)
        }
    }

    static func message(for error: PairingError) -> String {
        switch error {
        case .authFailed: "WRONG CODE · CHECK AND TRY AGAIN"
        case .expired: "CODE EXPIRED · ASK FOR A NEW ONE"
        case .locked: "CODE LOCKED · ASK FOR A NEW ONE"
        case .used: "CODE ALREADY USED · ASK FOR A NEW ONE"
        case .busy: "INVITER BUSY · TRY AGAIN"
        case .malformed: "PAIRING FAILED · TRY AGAIN"
        }
    }

    private func offer(_ loop: Loop, viaCode: Bool) {
        pendingJoin = (loop, viaCode)
        joinPhase = .confirm(loop.preview)
    }

    /// Confirm → JOIN: save first, then (code joins) PAIR3, then the loop's
    /// own radios. A failed save sends nothing; the inviter's session times out.
    func confirmJoin() async {
        guard let pending = pendingJoin else { return }
        joinPhase = .saving
        do {
            try store.save(pending.loop)
        } catch {
            cancelJoin()
            joinPhase = .failed("COULDN'T SAVE THE LOOP · \(Self.describe(error))")
            return
        }
        if pending.viaCode, let guest = pairingGuest { _ = try? await guest.confirm() }
        // Give PAIR3 a moment on the air before the pairing radio goes.
        let radio = guestRadio
        guestRadio = nil
        pairingGuest = nil
        joinDeadline?.cancel()
        Task {
            try? await Task.sleep(for: .seconds(2))
            radio?.stop()
        }
        pendingJoin = nil
        joinPhase = .idle
        activate(pending.loop, route: .talk)
        log("JOINED \(pending.loop.name)")
    }

    /// Confirm → CANCEL, BACK, or a new attempt: nothing saved, no PAIR3.
    func cancelJoin() {
        if let guest = pairingGuest { Task { await guest.cancel() } }
        stopGuest()
        pendingJoin = nil
        joinPhase = .idle
    }

    private func stopGuest() {
        joinDeadline?.cancel()
        joinDeadline = nil
        guestRadio?.stop()
        guestRadio = nil
        pairingGuest = nil
    }
}
