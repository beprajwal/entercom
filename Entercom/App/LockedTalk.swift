import EntercomCore
import EntercomLocked
import EntercomLoop
import EntercomVoice
import Foundation

/// The seam every locked-phone surface calls into (M4 locked spec §4.1):
/// the lock-screen card's buttons and the Controls run App Intents in the
/// app's process (`Shared/LockedIntents.swift`), which reach the app
/// through `LockedIntentRouter.actions`. Phase B (PushToTalk) replaces the
/// mic path behind it without touching the surfaces.
///
/// The reducer (`LockedTalkState`) is the one source for the card, the
/// Dynamic Island (`LockedCard`) and the Controls (`ControlState`).
extension AppModel: LockedTalkActions {
    /// The loop on air, for the Live Activity's static attributes.
    var onAirInfo: OnAirInfo? {
        guard let loop else { return nil }
        return OnAirInfo(activityKey: lockedActivityKey(for: loop), loopName: loop.name,
                         template: loop.template.id.displayName)
    }

    /// The activity key for `loop`: random, made once per loop on air, so
    /// the loop ID never leaves the app in the activity's data.
    func lockedActivityKey(for loop: Loop) -> String {
        if let stored = Settings.lockedActivity, stored.loopHex == loop.loopId.hex { return stored.key }
        let key = UUID().uuidString
        Settings.lockedActivity = (key, loop.loopId.hex)
        return key
    }

    /// The saved loop a running activity's key stands for (relaunch adoption).
    func loopId(forActivityKey key: String) -> LoopID? {
        guard let stored = Settings.lockedActivity, stored.key == key else { return nil }
        return library.saved.first { $0.loop.loopId.hex == stored.loopHex }?.loop.loopId
    }

    /// What the card shows now.
    var lockedContent: OnAirContent { locked.content }

    // MARK: - LockedTalkActions (the intents)

    /// An intent may be what launched the app (in the background, with no
    /// scene to run `.task`): launch now, and wait out a launch already
    /// reading the store.
    func prepareForIntent() async -> LockedReadiness {
        await launch()
        var waited = 0
        while loopLoad == .loading, waited < 50 {
            try? await Task.sleep(for: .milliseconds(100))
            waited += 1
        }
        switch loopLoad {
        case .loading, .failed: return .notReady
        case .ready: return loop == nil ? .noLoop : .ready
        }
    }

    var isTalking: Bool { talkSince != nil }

    var talkSince: Date? {
        if case .recording(let since) = ptt { return since }
        return nil
    }

    /// The loop on air's card key.
    var activityKey: String? { loop.map(lockedActivityKey(for:)) }

    var loopKeys: [LockedKey] { lockedKeys }

    func tapTalk() -> LockedTalkOutcome {
        guard loop != nil else { return .noLoop }
        if isTalking {
            stopTalk()
            return .sending
        }
        guard canTalk else {
            earcons.play(.error)
            lockedApply(.refused(.noRiders, at: Date()))
            log("NO MEMBERS")
            return .noRiders
        }
        // iOS won't start a recording from the background: only a mic that
        // is already running can be cut from (standby), or restarted on a
        // session that is still active (WAKE holds it). A clip playing
        // ducked has standby paused: the press ends the duck early and
        // standby comes back first (`pttDown`).
        if !appIsActive, !standby.isLive, !standbyDuckedForClip, !(wakeMode && AudioSetup.isHeld) {
            earcons.play(.error)
            lockedApply(.needsUnlock(at: Date()))
            log("UNLOCK TO TALK", urgent: true)
            return .needsUnlock
        }
        pttDown()
        return isTalking ? .talking : .micUnavailable
    }

    /// Stop and send the clip being cut (the card's STOP).
    func stopTalk() { pttUp() }

    func sendKey(_ index: Int) async -> LockedTalkOutcome {
        guard loop != nil else { return .noLoop }
        guard presetKeys.indices.contains(index) else { return .noSuchKey }
        let key = presetKeys[index]
        let reachable = canTalk
        // Error earcon and NO RIDERS on the LCD and the card when nobody is linked.
        await send(key)?.value
        notePressed(index: index, label: key.label)
        return reachable ? .sent : .noRiders
    }

    /// The intent launched the app in the background: its radios have only
    /// just started, so give the first link up to 2 s before a key goes out
    /// to nobody. The router resolves the key only after this.
    func awaitFirstLinkIfJustLaunched() async {
        guard !canTalk, let launched = headlessLaunchAt,
              Date().timeIntervalSince(launched) < Self.headlessLinkWindow else { return }
        var waited: TimeInterval = 0
        while !canTalk, waited < 2 {
            try? await Task.sleep(for: .milliseconds(100))
            waited += 0.1
        }
        EntercomLog.lifecycle.notice("locked key after a headless launch: link \(self.canTalk ? "up" : "still down", privacy: .public) after \(waited, privacy: .public) s")
    }

    /// How long after a headless launch a key waits for the first link.
    static var headlessLinkWindow: TimeInterval { 15 }

    func lockedIntentWillAct() {
        lockedCard.renewIfNeeded()
    }

    func noteLoopNotReady() {
        log("LOOP NOT READY", urgent: true)
        lockedApply(.refused(.loopNotReady, at: Date()))
    }

    // MARK: - Feeding the reducer

    /// Applies `event`; the card and the controls follow when it changed.
    func lockedApply(_ event: LockedTalkEvent) {
        let before = locked.content
        locked.apply(event)
        let after = locked.content
        if after != before {
            if after.mic != lockedMicShown { lockedMicShown = after.mic }
            lockedCard.update(after)
        }
        publishControls()
    }

    /// The loop's six keys (the card keeps the urgent one and one more).
    var lockedKeys: [LockedKey] {
        presetKeys.enumerated().map { LockedKey(index: $0, label: $1.label, urgent: $1.urgent) }
    }

    var lockedMic: LockedMic {
        if wakeMode, loop != nil { return .wake }
        return standby.isLive || standbyDuckedForClip ? .standby : .off
    }

    /// The radio word on the card: AUTO's traffic is on BLE while the app
    /// is in the background (MPC sleeps), so the card says BLE.
    var lockedRadio: String {
        inBackground && composite != nil ? TransportKind.ble.label : transportKind.label
    }

    /// Direct links, riders, the freshest rider's bars and who is in range.
    func lockedLink() {
        let now = ProcessInfo.processInfo.systemUptime
        let bars = roster.map { $0.segments(now: now) }.max() ?? 0
        lockedApply(.link(peers: peers.count, riders: roster.count, bars: bars))
        let freshest = roster.sorted { $0.segments(now: now) > $1.segments(now: now) }
        lockedApply(.riderNames(freshest.compactMap { $0.name?.uppercased() }))
    }

    /// A loop went on air (or was rebuilt for a new radio): a fresh card.
    func startLockedState(for loop: Loop) {
        locked = LockedTalkState()
        // One key per loop, kept across relaunches (adoption); a new one
        // when another loop goes on air.
        _ = lockedActivityKey(for: loop)
        let at = Date()
        // The card switches to this loop's activity (adopting one still
        // running after a relaunch) before any of its content reaches it.
        if let info = onAirInfo { lockedCard.onAir(info, enabled: lockScreenCard) }
        lockedApply(.onAir(radio: lockedRadio, keys: lockedKeys, at: at))
        lockedApply(.mic(lockedMic))
        lockedLink()
        // The island's ON AIR moment lasts about 4 s, then compact.
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(4))
            guard let self, self.locked.content.announceAt == at else { return }
            self.lockedApply(.announced)
        }
        EntercomLog.lifecycle.notice(
            "locked card state: loop on air, card \(self.lockScreenCard ? "on" : "off", privacy: .public), mic \(self.lockedMic.rawValue, privacy: .public)"
        )
    }

    // MARK: - Controls

    /// Writes what the controls show to the App Group when it changed, and
    /// asks iOS to reload them.
    func publishControls() {
        #if os(iOS)
        let content = locked.content
        var state = ControlState.noLoop
        if let loop, content.mode != .ended {
            state = ControlState(
                loopName: loop.name, talking: content.mode == .talking, talkUntil: content.talkUntil,
                keys: lockedKeys, pressed: controlPressed.flatMap { $0.until > Date() ? $0 : nil }
            )
        }
        guard state != controlState else { return }
        controlState = state
        controlStore.save(state)
        reloadControls()
        #endif
    }

    /// C-2's brief pressed state after a key went out (LK4).
    private func notePressed(index: Int, label: String) {
        let pressed = ControlState.Pressed(
            index: index, value: ControlState.sentValue(line: locked.content.line, label: label),
            until: Date().addingTimeInterval(ControlState.pressedFor)
        )
        controlPressed = pressed
        publishControls()
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(ControlState.pressedFor))
            guard let self, self.controlPressed == pressed else { return }
            self.controlPressed = nil
            self.publishControls()
        }
    }
}
