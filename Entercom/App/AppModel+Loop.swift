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

/// LP1 after END LOOP: how the signed end is spreading. Honest about reach:
/// only phones in range while this one stays on air (`AppModel.endGrace`)
/// can get it; `heard` counts the riders that confirmed it (ACKs, across
/// the mesh).
struct EndReport: Equatable {
    let loopName: String
    /// The end's msgId once `broadcast` returned.
    var msgId: UInt64?
    var heard = 0
    /// When this phone goes quiet.
    let until: Date

    func lines(at now: Date) -> [String] {
        let left = max(0, Int(until.timeIntervalSince(now).rounded(.up)))
        let phones = "\(heard) \(heard == 1 ? "PHONE" : "PHONES") HEARD IT"
        switch (left > 0, heard > 0) {
        case (true, true): return ["\(loopName) ENDED · \(phones)", "ON AIR \(left) S MORE FOR PHONES COMING IN RANGE"]
        case (true, false): return ["NOBODY HEARD THE END YET", "PHONES IN RANGE IN THE NEXT \(left) S GET IT"]
        case (false, true): return ["ENDED · \(phones)", "PHONES OUT OF RANGE STILL HAVE THE LOOP"]
        case (false, false): return ["NOBODY HEARD THE END", "THE OTHERS STILL HAVE THE LOOP · THEY CAN LEAVE IT"]
        }
    }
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

    /// How long an ended loop stays on air after its end is sent or heard,
    /// so the end spreads (relays, ACKs, replays to a rider coming into
    /// range) before this phone goes quiet (spec §8).
    static let endGrace: Duration = .seconds(30)

    /// Reads the stored loops. A throw is "try again" (L1 is never shown for
    /// loops we merely couldn't read; nothing is deleted).
    func loadLoop() async {
        loopLoad = .loading
        let store = self.store
        do {
            let loaded = try await Task.detached { try store.load() }.value
            library = loaded
            loopLoad = .ready
            if loaded.active != nil {
                activate(route: .talk)
            } else {
                route = .noLoop
            }
        } catch {
            loopLoad = .failed(Self.describe(error))
        }
    }

    /// Saves `next` and makes it current; on failure nothing changes.
    private func commit(_ next: LoopLibrary) throws {
        try persist(next)
        library = next
    }

    /// Every save of the whole library goes here: one that succeeds also
    /// covers an earlier failed one (`unsavedLibrary`).
    private func persist(_ next: LoopLibrary) throws {
        try store.save(next)
        unsavedLibrary = false
        saveRetry?.cancel()
        saveRetry = nil
    }

    /// A save that must not be lost (a received end) failed: the library in
    /// memory is right, the store isn't. Retried after 1, 2, 4 … 32 s, then
    /// on the next scene activation.
    private func saveLater() {
        unsavedLibrary = true
        scheduleSaveRetry(attempt: 0)
    }

    private func scheduleSaveRetry(attempt: Int) {
        saveRetry?.cancel()
        guard attempt < 6 else { saveRetry = nil; return }
        saveRetry = Task { [weak self] in
            try? await Task.sleep(for: .seconds(1 << attempt))
            guard !Task.isCancelled, let self, self.unsavedLibrary else { return }
            if !self.retryUnsavedLibrary() { self.scheduleSaveRetry(attempt: attempt + 1) }
        }
    }

    /// Saves the library if an earlier save failed; true once it is stored.
    @discardableResult
    func retryUnsavedLibrary() -> Bool {
        guard unsavedLibrary else { return true }
        do {
            try persist(library)
        } catch {
            return false
        }
        if loopError?.hasPrefix("KEY NOT DELETED") == true { loopError = nil }
        return true
    }

    /// A loop started here loads without its signing key while the phone is
    /// locked (that item is when-unlocked). Once in the foreground —
    /// unlocked — read it again so END LOOP is back.
    func reloadSigningKeys() {
        guard !unsavedLibrary, loopLoad == .ready,
              library.saved.contains(where: { !$0.loop.isStarter && $0.loop.starter?.nodeId == nodeId }) else { return }
        let store = self.store
        Task {
            // Read only: a load that repairs the index could write a stale
            // one over a save running meanwhile.
            guard let fresh = try? await Task.detached(operation: { try store.peek() }).value else { return }
            var next = library
            for entry in fresh.saved {
                guard let signingKey = entry.loop.signingKey, let mine = next.saved(entry.loop.loopId)?.loop,
                      !mine.isStarter, let starter = mine.starter,
                      signingKey.publicKey.rawRepresentation == starter.publicKey else { continue }
                next.update(Loop(loopId: mine.loopId, key: mine.key, config: mine.config,
                                 starter: starter, signingKey: signingKey))
            }
            if next != library { library = next }
        }
    }

    /// Puts the active loop on air: new cipher, tags, Messenger, radios.
    /// Nothing from the previous loop plays on.
    private func activate(route: Route) {
        playback.flush()
        endReport = nil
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

    /// L2 from L1 or My loops (optionally prefilled from a past loop).
    func openStart(like past: PastLoop? = nil) {
        loopError = nil
        startDraft = past.flatMap { p in p.template.map { (p.name, $0) } }
        if !route.isSubScreen { subOrigin = route }
        route = .startLoop
    }

    /// L2 CREATE: a new loop with a fresh key and signing key (this phone
    /// is its starter), saved and put on air, then its code (L3). Any loop
    /// that was on air stays saved.
    func createLoop(name: String, template: LoopTemplate) {
        let fitted = LoopConfig.fittingName(name.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        let loop = Loop.create(name: fitted, template: template, editor: nodeId, starterName: displayName.uppercased())
        var next = library
        do {
            try next.add(loop, at: Date())
            try commit(next)
        } catch {
            loopError = "COULDN'T SAVE THE LOOP · \(Self.describe(error))"
            return
        }
        loopError = nil
        startDraft = nil
        activate(route: .talk)
        log("LOOP \(loop.name) STARTED")
        openCode(from: .talk)
    }

    /// LP1 SWITCH: another saved loop goes on air (the current one stays
    /// saved); cipher, tags, Messenger and radios are rebuilt for it.
    func switchTo(_ id: LoopID) {
        guard id != library.activeId else { route = .talk; return }
        var next = library
        guard next.activate(id, at: Date()) else { return }
        do {
            try commit(next)
        } catch {
            loopError = "COULDN'T SWITCH · \(Self.describe(error))"
            return
        }
        loopError = nil
        closeCode(to: .talk)
        activate(route: .talk)
        log("ON AIR · \(loop?.name ?? "")")
    }

    /// LP2 LEAVE LOOP: local only — the key is deleted, the loop moves to
    /// PAST (YOU LEFT), the radios stop. No message: the others carry on.
    func leaveLoop() {
        guard let id = library.activeId else { return }
        var next = library
        next.retire(id, reason: .left, at: Date())
        do {
            try commit(next)
        } catch {
            loopError = "COULDN'T LEAVE · \(Self.describe(error))"
            return
        }
        closeCode(to: .loop)
        lockedApply(.ended(by: nil, at: Date()))
        stopTransport()
        playback.flush()
        loopError = nil
        clearTraffic()
        route = hasOtherLoops ? .myLoops : .noLoop
    }

    /// LP3 END LOOP (starter only): the loop moves to PAST and its key is
    /// deleted here first, then the signed end goes out on the loop's
    /// radios, which stay up for `endGrace` so it spreads.
    func endLoop() {
        guard let loop, let messenger, loop.isStarter,
              let payload = try? LoopEndMessage.payload(ending: loop, at: Date()) else { return }
        var next = library
        next.retire(loop.loopId, reason: .endedBy(loop.starter?.name ?? displayName.uppercased()), at: Date())
        do {
            try commit(next)
        } catch {
            loopError = "COULDN'T END THE LOOP · \(Self.describe(error))"
            return
        }
        loopError = nil
        closeCode(to: .myLoops)
        lockedApply(.ended(by: loop.starter?.name ?? displayName.uppercased(), at: Date()))
        pttUp()
        playback.flush()
        clearTraffic()
        holdOnAir(messenger)
        let report = EndReport(loopName: loop.name, until: endingUntil ?? Date())
        endReport = report
        Task {
            guard let result = try? await messenger.broadcast(.loopEnd, payload: payload),
                  endReport?.until == report.until else { return }
            endReport?.msgId = result.msgId
            // ACK counts that arrived before `broadcast` returned.
            if let early = takePendingDelivery(result.msgId) { endReport?.heard = early }
        }
        route = .myLoops
    }

    /// A loop end message on the loop on air: verified against the
    /// starter's key from the invite. A valid one ends the loop here (key
    /// deleted, PAST, LP4) and keeps the radios up for `endGrace` so this
    /// phone relays it too; anything else is dropped and counted.
    func receivedEnd(_ payload: Data, on messenger: Messenger) {
        guard let id = library.activeId else { return }
        let starter = loop?.starter?.name
        var next = library
        let past: PastLoop?
        do {
            past = try next.applyEnd(payload, to: id)
        } catch {
            rejectedEnds += 1
            log("END IGNORED · NOT FROM THE STARTER")
            return
        }
        guard past != nil else { return }
        // Ended either way; a failed save is retried until it sticks.
        library = next
        do {
            try persist(next)
        } catch {
            loopError = "KEY NOT DELETED YET · \(Self.describe(error))"
            saveLater()
        }
        closeCode(to: .loopEnded(id))
        lockedApply(.ended(by: starter ?? "THE STARTER", at: Date()))
        pttUp()
        playback.flush()
        clearTraffic()
        holdOnAir(messenger)
        route = .loopEnded(id)
    }

    /// Keeps an ended loop's radios up for `endGrace`, then stops them —
    /// unless another loop went on air meanwhile (that rebuilt them).
    private func holdOnAir(_ messenger: Messenger) {
        let until = Date().addingTimeInterval(TimeInterval(Self.endGrace.components.seconds))
        endingUntil = until
        Task { [weak self] in
            try? await Task.sleep(for: Self.endGrace)
            guard let self, self.messenger === messenger, self.loop == nil else { return }
            self.stopTransport()
        }
    }

    /// Riders heard while a loop is on air become its WHO WAS IN.
    func noteMembers(_ entries: [RosterEntry]) {
        guard let id = library.activeId else { return }
        var next = library
        let names = next.noteMembers(entries.compactMap(\.name).map { $0.uppercased() }, in: id)
        let nodes = next.noteNodes(entries.map(\.nodeId), in: id)
        guard names || nodes else { return }
        library = next
        try? persist(next)
    }

    /// LP5 REMOVE FROM HISTORY.
    func removeFromHistory(_ id: LoopID) {
        var next = library
        next.removePast(id)
        do {
            try commit(next)
        } catch {
            loopError = "COULDN'T REMOVE · \(Self.describe(error))"
            return
        }
        route = hasOtherLoops ? .myLoops : .noLoop
    }

    /// LP1 BACK: Talk, or L1 when no loop is on air.
    func closeMyLoops() {
        route = loop == nil ? .noLoop : .talk
    }

    // MARK: - Config edits

    /// EDIT KEYS → SAVE: next version stamped with us, persisted, flooded
    /// as a loop config message, applied here at once.
    @discardableResult
    func saveKeys(_ template: LoopTemplate) -> Bool {
        guard var loop, template != loop.config.template else { return true }
        guard let edited = try? loop.config.edited(by: nodeId, template: template) else { return false }
        loop.config = edited
        var next = library
        next.update(loop)
        do {
            try commit(next)
        } catch {
            loopError = "COULDN'T SAVE THE KEYS · \(Self.describe(error))"
            return false
        }
        loopError = nil
        log("YOU · KEYS UPDATED")
        if let messenger {
            Task { _ = try? await messenger.broadcast(.loopConfig, payload: LoopConfigMessage.payload(edited)) }
        }
        return true
    }

    /// A loop config message: last-writer-wins, editor must be the sender.
    func applyReceivedConfig(_ incoming: LoopConfig, sentBy sender: NodeID, who: String) {
        guard var loop, let config = try? loop.config.applying(incoming, sentBy: sender) else { return }
        loop.config = config
        var next = library
        next.update(loop)
        library = next
        do {
            try persist(next)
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
        visitJoiners = []
        rosterAtCodeOpen = Set(roster.map(\.nodeId)).union(peers.compactMap(\.nodeId))
            .union(library.active?.nodesSeen ?? [])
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
        if !route.isSubScreen { subOrigin = route }
        route = .join
    }

    func closeJoin() {
        cancelJoin()
        route = subOrigin
    }

    /// L2 BACK.
    func closeStart() {
        startDraft = nil
        route = subOrigin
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
        // Its starter ended it: an old QR or code can't bring it back (also
        // after REMOVE FROM HISTORY).
        if library.hasEnded(loop.loopId) {
            cancelJoin()
            joinPhase = .failed("\(loop.name) HAS ENDED · START A NEW LOOP")
            return
        }
        pendingJoin = (loop, viaCode)
        joinPhase = .confirm(loop.preview)
    }

    /// Confirm → JOIN: save first, then (code joins) PAIR3, then the loop's
    /// own radios. A failed save sends nothing; the inviter's session times out.
    func confirmJoin() async {
        guard let pending = pendingJoin else { return }
        joinPhase = .saving
        var next = library
        do {
            try next.add(pending.loop, at: Date())
            try commit(next)
        } catch LoopLibraryError.ended {
            cancelJoin()
            joinPhase = .failed("\(pending.loop.name) HAS ENDED · START A NEW LOOP")
            return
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
        pendingJoin = nil
        joinPhase = .idle
        activate(route: .talk)
        log("JOINED \(pending.loop.name)")
        // Look for the riders now, not at the next scan restart, and again
        // once the pairing radio's scan has stopped.
        bleRadio?.rescan()
        let ble = bleRadio
        Task {
            try? await Task.sleep(for: .seconds(2))
            radio?.stop()
            ble?.rescan()
        }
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

extension Route {
    /// L2 and L4: screens opened from L1 or My loops that return there.
    var isSubScreen: Bool { self == .startLoop || self == .join }
}
