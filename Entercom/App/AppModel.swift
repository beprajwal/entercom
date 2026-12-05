import CoreBluetooth
import CoreGraphics
import EntercomBLE
import EntercomCore
import EntercomListen
import EntercomLocked
import EntercomLoop
import EntercomMPC
import EntercomVoice
import Foundation
import Observation
#if os(iOS)
import AVFoundation
#endif

/// One line on the traffic LCD.
struct TrafficLine: Identifiable, Equatable {
    let id = UUID()
    var text: String
    let urgent: Bool
}

/// Where the app is. Without a loop on air only the screens that don't
/// need one exist (L1, L2, L4, My loops, a past loop, "has ended"); with
/// one, also Talk and the screens hanging off it (L5/LP2, key editor, L3,
/// end confirm).
enum Route: Equatable {
    /// L1: no loop on air.
    case noLoop
    /// L2: name + template.
    case startLoop
    /// L4: scan the QR or type the code.
    case join
    /// L3: the loop's QR and a one-use code.
    case showCode
    /// The Talk screen.
    case talk
    /// L5 / LP2: the loop, its riders, invite, leave and end.
    case loop
    /// EDIT KEYS.
    case editKeys
    /// LP1: the loop on air, the saved ones and PAST.
    case myLoops
    /// LP3: "END <NAME> FOR EVERYONE?" (starter only).
    case endConfirm
    /// LP4: the starter ended the loop that was on air.
    case loopEnded(LoopID)
    /// LP5: a loop in PAST, read-only.
    case pastLoop(LoopID)
    /// S1: Settings (full screen), with or without a loop.
    case settings

    var needsLoop: Bool {
        switch self {
        case .noLoop, .startLoop, .join, .myLoops, .loopEnded, .pastLoop, .settings: false
        case .showCode, .talk, .loop, .editKeys, .endConfirm: true
        }
    }
}

/// Whether the stored loop has been read.
enum LoopLoad: Equatable {
    case loading
    /// Reading the store threw (keychain not readable yet, unreadable file):
    /// *not* "no loop" — nothing was deleted, try again.
    case failed(String)
    case ready
}

/// App state and wiring: loop → cipher/tags → transport → Messenger →
/// playback, and PTT/presets → Messenger. Everything UI-facing lives on the
/// main actor. Loop screens and pairing are in `AppModel+Loop.swift`.
@MainActor
@Observable
final class AppModel {
    enum PTT: Equatable {
        case idle
        case recording(since: Date)
    }

    /// Direct links only; transport status, not the rider list.
    private(set) var peers: [Peer] = []
    /// Every rider reachable across the mesh, with hop count and signal age.
    private(set) var roster: [RosterEntry] = []
    private(set) var traffic: [TrafficLine] = []
    private(set) var ptt: PTT = .idle
    private(set) var transportKind = Settings.transportKind
    private(set) var displayName = Settings.displayName
    private(set) var appearance = Settings.appearance
    /// VOICE & SOUND toggles (S1).
    private(set) var earbudVoice = Settings.earbudVoice
    private(set) var earconsOn = Settings.earcons
    private(set) var wakeWord = Settings.wakeWord
    /// MIC STANDBY (M4 locked, beta, default off).
    private(set) var micStandby = Settings.micStandby
    /// LOCK SCREEN CARD (M4 locked, default on).
    private(set) var lockScreenCard = Settings.lockScreenCard
    /// The mic tag the card shows (Talk's `· STANDBY` follows it).
    var lockedMicShown: LockedMic = .off
    private(set) var microphoneDenied = false
    /// Stored, not computed: `CBManager.authorization` isn't observable, so
    /// the view would never notice a change. `refreshPermissions()` updates it.
    private(set) var bluetoothDenied = false

    let nodeId = Settings.nodeId

    // MARK: Loop state (driven from AppModel+Loop.swift)

    /// The production store: keys in the Keychain, the rest in Application Support.
    let store: any LoopStore = KeychainLoopStore()
    /// Every loop on this device: saved ones, the one on air, PAST.
    /// Hands-free follows it: a new engine per loop on air, labels per edit.
    var library = LoopLibrary() {
        didSet {
            syncHandsFree()
            // Key edits reach the lock-screen card.
            if loop != nil { lockedApply(.keys(lockedKeys)) }
        }
    }
    /// The loop on air, nil when none is. Every payload is sealed with its
    /// key and the radios only link to its members; with no loop on air no
    /// transport runs (except an ended loop's grace, see `endGrace`).
    var loop: Loop? { library.active?.loop }
    /// L2's starting point from LP5 "START A NEW LOOP LIKE THIS".
    var startDraft: (name: String, template: LoopTemplate)?
    /// Where L2's and L4's BACK return.
    var subOrigin: Route = .noLoop
    /// Where S1's BACK / RIDE returns.
    var settingsOrigin: Route = .noLoop
    /// Until when an ended loop stays on air so its end spreads (spec §8).
    var endingUntil: Date?
    /// Loop end messages dropped because the starter didn't sign them.
    var rejectedEnds = 0
    var loopLoad: LoopLoad = .loading
    /// Requested screen; `screen` keeps it consistent with `loop`.
    var route: Route = .noLoop
    /// L3: the code on screen and how its pairing is going.
    var codeSession: CodeSession?
    /// L3: the loop's QR (the whole invite), rendered once per visit.
    var inviteModules: QRModules?
    /// Where L3's BACK returns: Talk after creating a loop, L5 after INVITE.
    var codeOrigin: Route = .loop
    /// L3: devices admitted by code handshake since L3 opened, across NEW CODEs.
    var joinedThisVisit = 0
    /// L3: riders who appeared on the loop while L3 showed (a QR join never
    /// handshakes with us; it just turns up), in arrival order, by node.
    var visitJoiners: [(node: NodeID, name: String)] = []
    /// Who was already on the loop when L3 opened — in the roster, linked,
    /// or ever heard on it (`nodesSeen`): not "joined".
    @ObservationIgnored var rosterAtCodeOpen: Set<NodeID> = []

    /// L3's "N JOINED": code joins and riders turning up are mostly the
    /// same phones (a code joiner then appears too), so the larger count.
    var joinedCount: Int { max(joinedThisVisit, visitJoiners.count) }
    var pairingHost: PairingHost?
    var hostRadio: CompositePairingRadio?
    /// L4: progress of a scan / code join.
    var joinPhase: JoinPhase = .idle
    var pairingGuest: PairingGuest?
    var guestRadio: CompositePairingRadio?
    /// The invite awaiting the L4 confirm, and whether it came by code
    /// (then `confirm()` sends PAIR3) or by QR / pasted invite.
    var pendingJoin: (loop: Loop, viaCode: Bool)?
    var joinDeadline: Task<Void, Never>?
    /// Why the last create / join / leave / save failed, for the screen
    /// that asked (cleared when a screen opens).
    var loopError: String?

    /// The screen to show: the route, unless it needs a loop we don't have
    /// (or we have one and the route is a no-loop screen).
    var screen: Route {
        if loop == nil { return route.needsLoop ? .noLoop : route }
        return route == .noLoop ? .talk : route
    }

    /// Whether My loops has anything beyond what L1 offers.
    var hasOtherLoops: Bool { !library.saved.isEmpty || !library.past.isEmpty }

    /// The Talk screen's keys: the active loop's template.
    var presetKeys: [PresetKey] { loop?.config.template.keys ?? [] }

    private var transport: Transport?
    /// AUTO's composite (MPC is member `mpcMember`), for pausing MPC while
    /// the app is in the background.
    @ObservationIgnored var composite: CompositeTransport?
    static let mpcMember = 0
    /// The scene is in the background (locked, or another app in front).
    @ObservationIgnored var inBackground = false
    /// The lock-screen card's state for the loop on air (`LockedTalk.swift`).
    @ObservationIgnored var locked = LockedTalkState()
    /// The lock-screen card and the Dynamic Island (a no-op on the Mac).
    @ObservationIgnored let lockedCard = LockedCard()
    /// What the controls show, as last written to the App Group.
    @ObservationIgnored var controlState: ControlState?
    @ObservationIgnored var controlPressed: ControlState.Pressed?
    @ObservationIgnored let controlStore = ControlStateStore()
    /// When a launch began in the background (a lock-screen intent or BLE
    /// restoration): a key sent soon after waits briefly for a first link.
    @ObservationIgnored var headlessLaunchAt: Date?
    /// The BLE radio of `transport` (BLE or AUTO), for `rescan()`.
    private(set) var bleRadio: BLETransport?
    private(set) var messenger: Messenger?
    private var eventTask: Task<Void, Never>?
    private var capTask: Task<Void, Never>?
    /// Tail of the receive pipeline. Each incoming clip/preset awaits the
    /// previous one, so a short clip decoded faster than a long one still
    /// plays after it — playback follows arrival order.
    private var decodeChain: Task<Void, Never>?
    private var launched = false
    /// Sent presets: msgId → the LCD line to update as ACKs arrive.
    private var sentLines: [UInt64: SentPreset] = [:]
    /// Latest delivery count per msgId seen before its line exists (the
    /// actor emits `.delivery` on send, possibly before `broadcast` returns).
    private var pendingDeliveries: [UInt64: (acked: Int, expected: Int)] = [:]
    /// A received preset older than this is a store-and-forward replay.
    private static let catchUpAge: TimeInterval = 30

    private struct SentPreset {
        let lineId: TrafficLine.ID
        let stamp: String
        let label: String
        let urgent: Bool
    }
    /// Riders whose JOINED line has been logged.
    private var announced: Set<NodeID> = []
    /// Last name each rider in the roster was known by, for its LOST line.
    private var lastNames: [NodeID: String] = [:]
    /// Unnamed newcomers waiting for a name before their JOINED line.
    private var pendingJoins: [NodeID: Task<Void, Never>] = [:]
    /// How long an unnamed newcomer waits for its name before "<CALL SIGN> JOINED".
    private static let unnamedJoinDelay: Duration = .seconds(5)
    private let recorder = VoiceRecorder()
    /// MIC STANDBY's input (M4 locked): runs while a loop is on air with the
    /// setting on and WAKE off; PTT and lock-screen TALK cut clips from it.
    let standby = StandbyMic()
    /// This press is cut from the standby mic, not recorded.
    @ObservationIgnored private var standbyPress = false
    /// This press began with the app in front (the plate), not from the
    /// Lock Screen: see `sceneEnteredBackground()`.
    @ObservationIgnored private var pttFromForeground = false
    let playback: PlaybackQueue
    /// The short UI sounds (Earcons board), muted by the Earcons toggle.
    let earcons = EarconPlayer()
    /// Earbud button + wake word for the loop on air.
    let handsFree = HandsFree.live()
    /// The loop the hands-free engine was built for; `nil` before launch.
    @ObservationIgnored private var handsFreeLoop: LoopID??
    /// The audio session category is set (launch done).
    @ObservationIgnored private var sessionReady = false
    /// Bumped per PTT press, so a press whose recorder starts late (after
    /// hands-free let go of the mic) is dropped if it was released meanwhile.
    @ObservationIgnored private var pttPress = 0
    /// When this press's listen-open beep started (`systemUptime`); nil
    /// with earcons off.
    @ObservationIgnored private var pttBeepAt: TimeInterval?
    /// Leading samples of this press's recording that carry the beep.
    @ObservationIgnored private var pttTrim = 0
    /// The last library save failed (a received end): retried with backoff
    /// and on scene activation, so an ended loop can't come back on relaunch.
    @ObservationIgnored var unsavedLibrary = false
    @ObservationIgnored var saveRetry: Task<Void, Never>?
    /// END LOOP's broadcast, for My loops (cleared when a loop goes on air).
    var endReport: EndReport?
    @ObservationIgnored private var mediaResetObserver: (any NSObjectProtocol)?
    /// Serializes every session category change: `reapplySession` runs
    /// and the duck cycle's switches and restores.
    @ObservationIgnored let sessionChain: SerialChain
    /// Ducks the music under received clips in mix mode (WAKE or STANDBY):
    /// mics paused, `.duckOthers` while the queue plays, then restored.
    @ObservationIgnored let duck: DuckCycle
    /// Keeps the process running while a duck cycle has the mics paused
    /// (the phone may lock mid-cycle).
    @ObservationIgnored private var duckWork: BackgroundWork?

    init() {
        let chain = SerialChain()
        sessionChain = chain
        duck = DuckCycle(inner: SystemAudioOutput(), session: SystemDuckSession(), chain: chain)
        let output = RogerAfterClips(inner: duck, earcons: earcons)
        playback = PlaybackQueue(output: output)
        earcons.isEnabled = earconsOn
        handsFree.onWindowOpened = { [weak self] in self?.earcons.play(.listenOpen) }
        handsFree.onResult = { [weak self] in self?.handleVoice($0) }
        // An earbud press during a ducked run: restore the session now (the
        // clip resumes unducked); `resumeMics()` then lets the press open its window.
        handsFree.onPressWhileSuspended = { [weak self] in
            Task { await self?.duck.yieldMic() }
        }
        // Echo: a clip or preset playing, or a beep — but not our own
        // listen-open cue, which is no word and sounds right as a window
        // opens ("entercom hazard" in one breath must still match).
        handsFree.isOwnAudioPlaying = { [weak self] in
            guard let self else { return false }
            if !self.playback.isIdle { return true }
            guard let beep = self.earcons.playing else { return false }
            return beep != .listenOpen
        }
        #if os(iOS)
        mediaResetObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.mediaServicesWereReset() }
        }
        #endif
        handsFree.shouldOpenWindow = { [weak self] in
            guard let self else { return false }
            guard self.canTalk else {
                self.earcons.play(.error)
                self.log("NO MEMBERS")
                return false
            }
            // One input engine: the window's, not standby's, while it is open.
            self.pauseStandbyForWindow()
            return true
        }
        output.onIdle = { [weak self] in self?.lockedApply(.playbackIdle) }
        // The session is back after an interruption: standby can run again.
        AudioSetup.onActivated = { [weak self] in
            guard let self else { return }
            // An interruption is over, or the rider is here: retry. Not a
            // failed background start on every earcon or clip.
            guard self.appIsActive || self.standby.state == .interrupted else { return }
            self.standby.recover()
            self.lockedApply(.mic(self.lockedMic))
        }
        // Our own clips and presets are cut out of standby clips.
        standby.isOwnAudioPlaying = handsFree.isOwnAudioPlaying
        LockedIntentRouter.actions = self
        lockedCard.log = { [weak self] text, urgent in self?.log(text, urgent: urgent) }
        watchHandsFreePhase()
        duck.engines = self
        duck.isEnabled = { [weak self] in self?.duckUnderClips ?? false }
    }

    /// No direct link means nothing can be sent, even while the roster still
    /// lists riders (they age out over up to 5 minutes).
    var canTalk: Bool { !peers.isEmpty }

    /// Runs once; `.task` can fire again when the window reappears.
    ///
    /// The loop (and its radios, with the BLE managers that adopt restored
    /// state) comes first: a headless relaunch by CoreBluetooth must not
    /// wait on anything else. The mic permission is asked only in the
    /// foreground; a background launch reads it without prompting, and the
    /// next activation asks if it never was.
    func launch() async {
        guard !launched else { return }
        launched = true
        let headless = appIsInBackground
        if headless {
            EntercomLog.lifecycle.notice("launch: headless (background)")
            headlessLaunchAt = Date()
        }
        microphoneDenied = AudioSetup.microphonePermission == false
        do {
            try AudioSetup.configureSession(mixWithOthers: mixMode)
        } catch {
            log("AUDIO SESSION ERROR")
        }
        sessionReady = true
        syncHandsFree()
        await loadLoop()
        // Relaunched with no loop on air: a card left from before goes.
        if loopLoad == .ready, loop == nil { lockedCard.endAll() }
        if !headless { await askMicrophoneIfNeeded() }
    }

    /// Asks for the mic once, in the foreground, if it never was.
    func askMicrophoneIfNeeded() async {
        guard AudioSetup.microphonePermission == nil, !appIsInBackground else {
            microphoneDenied = AudioSetup.microphonePermission == false
            return
        }
        microphoneDenied = !(await AudioSetup.requestMicrophone())
        syncHandsFree() // wake and standby, now that the mic may be granted
    }

    /// Re-reads permissions the user may have changed in Settings meanwhile.
    func refreshPermissions() {
        // Only BLE alone needs Bluetooth: AUTO carries on over MPC without it.
        bluetoothDenied = transportKind == .ble && [.denied, .restricted].contains(CBManager.authorization)
    }

    /// Applies the settings sheet; restarts the transport when anything changed.
    func apply(name: String, kind: TransportKind) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let newName = trimmed.isEmpty ? displayName : trimmed
        guard newName != displayName || kind != transportKind else { return }
        displayName = newName
        transportKind = kind
        Settings.displayName = newName
        Settings.transportKind = kind
        if loop != nil { startTransport() }
        refreshPermissions()
    }

    /// An AirPods press opens a voice command window. Turning it on is the
    /// user action that may show the mic / speech prompts.
    func setEarbudVoice(_ on: Bool) {
        guard on != earbudVoice else { return }
        earbudVoice = on
        Settings.earbudVoice = on
        if on { handsFree.requestPermissions() }
        syncHandsFree()
    }

    func setEarcons(_ on: Bool) {
        guard on != earconsOn else { return }
        earconsOn = on
        Settings.earcons = on
        earcons.isEnabled = on
    }

    /// The wake word decides the session category (rule: set it only with
    /// every engine stopped): ON mixes without ducking — the mic is live the
    /// whole ride, so ducking would dip the music all ride — OFF ducks while
    /// something sounds. So: stop all audio, re-apply, restart.
    func setWakeWord(_ on: Bool) {
        guard on != wakeWord else { return }
        wakeWord = on
        Settings.wakeWord = on
        if on { handsFree.requestPermissions() }
        queueSessionReapply()
    }

    /// Runs `reapplySession` after any still in progress: two overlapping
    /// runs (wake toggled twice, a media reset meanwhile) would interleave
    /// stopAll / resume and could set the category with listening resumed.
    private func queueSessionReapply() {
        sessionChain.enqueue { [weak self] in await self?.reapplySession() }
    }

    /// Wake listening can actually run (toggle on, OS has the engine).
    var wakeMode: Bool { wakeWord && HandsFree.isAvailable }

    /// EARBUD is on but no mic is configured to catch the press (it is the
    /// press-to-mute gesture): Settings says WAKE or MIC STANDBY is needed.
    /// Mic not granted counts as none (neither may start then).
    var earbudNeedsLiveMic: Bool {
        earbudVoice && !((wakeMode || standbyMode) && AudioSetup.microphonePermission == true)
    }

    /// MIC STANDBY can run: iOS (the Mac has no lock screen to talk from),
    /// setting on, and WAKE off — with WAKE on the wake pipeline *is* the
    /// standby mic (one input engine).
    var standbyMode: Bool {
        #if os(iOS)
        micStandby && !wakeMode
        #else
        false
        #endif
    }

    /// The category's mixing: a mic live all ride (WAKE or STANDBY) must
    /// not duck the rider's music all ride.
    private var mixMode: Bool { wakeMode || standbyMode }

    /// Mix mode on a phone: received clips play ducked (`DuckCycle`). The
    /// Mac has no session to duck with.
    var duckUnderClips: Bool {
        #if os(iOS)
        mixMode
        #else
        false
        #endif
    }

    /// Standby is paused only for a ducked clip: a TALK press brings it
    /// back (`DuckCycle.yieldMic`), so it counts as live for the card.
    var standbyDuckedForClip: Bool {
        standbyMode && duck.isActive && standby.isPaused(.duck)
    }

    /// MIC STANDBY (Settings › VOICE & SOUND, beta). Like
    /// WAKE it decides the category's mixing, so it goes through a full
    /// session re-apply with every engine stopped.
    func setMicStandby(_ on: Bool) {
        guard on != micStandby else { return }
        micStandby = on
        Settings.micStandby = on
        queueSessionReapply()
        // The rocker is the only place standby asks for the mic (never an
        // engine start, which can't prompt from the background).
        if on { Task { await askMicrophoneIfNeeded() } }
    }

    /// LOCK SCREEN CARD (Settings › LOCKED PHONE): starts or ends the card now.
    func setLockScreenCard(_ on: Bool) {
        guard on != lockScreenCard else { return }
        lockScreenCard = on
        Settings.lockScreenCard = on
        lockedCard.setEnabled(on, content: locked.content)
    }

    /// Every engine stopped first — PTT, playback (flushed: a clip cut by
    /// the category change wouldn't resume anyway), speech, earcons, and
    /// hands-free, which stays stopped until `resume()` so a wake start in
    /// flight can't bring the mic back before the category is set.
    private func reapplySession() async {
        pttUp()
        playback.flush()
        earcons.stop()
        standby.pause(.sessionChange)
        // A duck cycle under way: this re-apply sets the category and
        // resumes the mics (its `.duck` pause included) itself.
        duck.abandon()
        await handsFree.stopAll()
        do {
            try AudioSetup.configureSession(mixWithOthers: mixMode)
        } catch {
            log("AUDIO SESSION ERROR")
        }
        handsFree.resume()
        syncHandsFree()
        standby.resume(.sessionChange)
        standby.resume(.mediaReset)
        standby.resume(.duck)
        syncStandby()
    }

    /// iOS rebuilt its media services: the session and every hold are new.
    private func mediaServicesWereReset() {
        AudioSetup.resetHolds()
        handsFree.sessionHoldsWereReset()
        standby.sessionHoldsWereReset()
        log("AUDIO RESET")
        queueSessionReapply()
    }

    /// The scene came to the foreground (or the Mac app became active).
    func sceneBecameActive() {
        refreshPermissions()
        retryUnsavedLibrary()
        reloadSigningKeys()
        // Launched headless, never asked: ask now that the rider is here.
        if launched, AudioSetup.microphonePermission == nil { Task { await askMicrophoneIfNeeded() } }
        // A standby stopped by a call whose `.ended` never came, or a
        // start that failed: try again now.
        syncStandby()
        // A card that ran out (8 h) or couldn't start in the background.
        lockedCard.renewIfNeeded()
    }

    /// One engine per loop on air (rebuilt when the loop changes), labels =
    /// its six keys (live on edits), armed per the toggles.
    func syncHandsFree() {
        guard sessionReady else { return }
        let id = loop?.loopId
        let labels = presetKeys.map(\.label)
        if handsFreeLoop != .some(id) {
            handsFreeLoop = .some(id)
            handsFree.rebuild(labels: labels)
        } else {
            handsFree.setLabels(labels)
        }
        // Wake listening only with the mic granted: starting it must never
        // be what prompts (the foreground prompt comes first).
        let micGranted = AudioSetup.microphonePermission == true
        handsFree.configure(active: id != nil, earbud: earbudVoice && MuteGestureTrigger.isSupported,
                            wake: wakeWord && micGranted, standby: standbyMode && micGranted)
        syncStandby()
    }

    /// MIC STANDBY runs while a loop is on air and `standbyMode` holds (not
    /// before launch has set the category, nor with the mic denied).
    ///
    /// In the foreground a wanted standby that is stopped (failed start,
    /// interruption without `.ended`) is retried.
    func syncStandby() {
        // Granted, not merely "not denied": an engine start must never be
        // what prompts for the mic (it can't, from the background).
        let wanted = sessionReady && loop != nil && standbyMode && AudioSetup.microphonePermission == true
        standby.setWanted(wanted, retry: appIsActive)
        lockedApply(.mic(lockedMic))
    }

    /// S1 from Talk or L1; BACK returns there.
    func openSettings() {
        settingsOrigin = screen == .settings ? .noLoop : screen
        route = .settings
    }

    func closeSettings() {
        route = settingsOrigin
    }

    /// Takes effect immediately; the transport is left alone.
    func setAppearance(_ mode: AppearanceMode) {
        guard mode != appearance else { return }
        appearance = mode
        Settings.appearance = mode
    }

    // MARK: - Transport lifecycle

    /// Stops the radios and forgets everything learnt over them.
    func stopTransport() {
        endingUntil = nil
        transport?.stop()
        eventTask?.cancel()
        transport = nil
        composite = nil
        bleRadio = nil
        messenger = nil
        peers = []
        roster = []
        for task in pendingJoins.values { task.cancel() }
        pendingJoins = [:]
        announced = []
        lastNames = [:]
        sentLines = [:]
        pendingDeliveries = [:]
    }

    /// (Re)builds cipher, loop tags, transports and Messenger for the
    /// current loop. No loop, no radios.
    func startTransport() {
        stopTransport()
        guard let loop else { return }

        let cipher = LoopCipher(loop: loop)
        let tags = LoopTags(sealer: cipher)
        let transport: Transport
        let ble: BLETransport?
        /// Links to a node through radios other than BLE (AUTO only).
        let otherRadios: @Sendable (NodeID) -> Int
        switch transportKind {
        case .auto:
            let radio = BLETransport(nodeId: nodeId, loopTags: tags, restoresState: Self.bleRestoresState)
            let composite = CompositeTransport([
                (MPCTransport(nodeId: nodeId, loopTags: tags), priority: 2), (radio, priority: 1),
            ])
            (transport, ble) = (composite, radio)
            otherRadios = { [weak composite] node in composite?.linkCount(to: node, excludingMember: 1) ?? 0 }
            self.composite = composite
        case .ble:
            let radio = BLETransport(nodeId: nodeId, loopTags: tags, restoresState: Self.bleRestoresState)
            (transport, ble, otherRadios) = (radio, radio, { _ in 0 })
        case .mpc:
            (transport, ble, otherRadios) = (MPCTransport(nodeId: nodeId, loopTags: tags), nil, { _ in 0 })
        }
        let messenger = Messenger(nodeId: nodeId, displayName: displayName, transport: transport, sealer: cipher)
        // BLE's connection manager may drop a weak link for a stronger one,
        // but never one whose node nothing else reaches: no other radio
        // links to it, and no other neighbour's presence lists it.
        ble?.setSolePathCheck { [weak messenger] node in
            otherRadios(node) == 0 && (messenger?.isSolePath(node) ?? true)
        }
        // A BLE link only counts toward "already linked to that node" once the
        // node's sealed hello has proven who it is, so a stranger copying a
        // member's node ID and the loop tag can't block the real member.
        ble?.setVerifiedCheck { [weak messenger] node in messenger?.isVerified(node) ?? false }
        self.transport = transport
        self.messenger = messenger
        bleRadio = ble

        Task { await messenger.run() }
        eventTask = Task { [weak self] in
            for await event in messenger.events {
                // `eventTask?.cancel()` doesn't stop delivery of events a
                // replaced Messenger already buffered; drop them here.
                guard let self, self.messenger === messenger else { return }
                self.handle(event, from: messenger)
            }
        }
        // Built in the background (a headless relaunch, a switch from the
        // Lock Screen): MPC starts asleep, as if the scene had just left.
        if appIsInBackground {
            inBackground = true
            composite?.suspend(member: Self.mpcMember)
        }
        transport.start()
        log("\(transportKind.label) UP · \(displayName)")
        refreshPermissions()
        startLockedState(for: loop)
    }

    /// Appends `work` to `decodeChain`: it runs after everything received
    /// before it. Each `work` checks its Messenger is still current.
    private func inArrivalOrder(_ work: @escaping @MainActor @Sendable () async -> Void) {
        let previous = decodeChain
        decodeChain = Task {
            await previous?.value
            await work()
        }
    }

    private func handle(_ event: MessengerEvent, from messenger: Messenger) {
        switch event {
        case .peersChanged(let peers):
            self.peers = peers
            lockedLink()
        case .received(let envelope, let from):
            let who = Self.callSign(for: envelope.senderId, relayedBy: from, roster: roster)
            switch envelope.type {
            case .preset:
                // An ended loop's grace: still relaying, no longer listening.
                guard let loopId = loop?.loopId, let preset = try? TextPreset.decode(envelope.payload) else { return }
                inArrivalOrder { [weak self] in
                    // Same Messenger isn't enough: it lives on through an
                    // ended loop's grace, after END flushed playback.
                    guard let self, self.messenger === messenger, self.loop?.loopId == loopId else { return }
                    // The urgent flag travels with the label: it preempts clips.
                    self.playback.enqueueSpeech(preset.spokenText, urgent: preset.urgent)
                    let ageMs = Date().timeIntervalSince1970 * 1000 - Double(envelope.timestampMillis)
                    let caughtUp = ageMs > Self.catchUpAge * 1000
                    self.log("\(who)" + (caughtUp ? " · CAUGHT UP" : "") + " · \(preset.label)", urgent: preset.urgent)
                    self.lockedApply(.received(
                        from: who, what: .preset(label: preset.label, urgent: preset.urgent, caughtUp: caughtUp), at: Date()
                    ))
                }
            case .loopConfig:
                // Last-writer-wins; the editor must be the authenticated sender.
                // A replay from store-and-forward keeps its senderId.
                guard let incoming = try? LoopConfigMessage.decode(envelope.payload) else { return }
                applyReceivedConfig(incoming, sentBy: envelope.senderId, who: who)
            case .voiceClip:
                guard let loopId = loop?.loopId, let clip = try? VoiceClip.decode(envelope.payload),
                      clip.codec == VoiceClip.codecOpus16kMono else { return }
                let seconds = String(format: "%.1f", clip.durationSeconds)
                inArrivalOrder { [weak self] in
                    let samples = try? await Task.detached { try OpusCodec.decode(clip.packets) }.value
                    // Transport switched, or the loop ended, while decoding:
                    // this clip is stale.
                    guard let self, self.messenger === messenger, self.loop?.loopId == loopId else { return }
                    guard let samples else { return self.log("\(who) · CLIP UNREADABLE") }
                    self.playback.enqueueClip(samples)
                    self.log("\(who) · \(seconds) S CLIP")
                    self.lockedApply(.received(from: who, what: .clip(seconds: clip.durationSeconds), at: Date()))
                }
            case .loopEnd:
                receivedEnd(envelope.payload, on: messenger)
            case .hello, .presence, .ack:
                break
            }
        case .rosterChanged(let entries):
            let previous = roster
            roster = entries
            lockedLink()
            announceRosterChanges(from: previous, to: entries, messenger: messenger)
            noteMembers(entries)
        case .delivery(let msgId, let acked, let expected):
            lockedApply(.delivery(msgId: msgId, acked: acked, expected: expected))
            if endReport?.msgId == msgId {
                endReport?.heard = acked
            } else if let sent = sentLines[msgId] {
                update(sent, acked: acked, expected: expected)
            } else {
                pendingDeliveries[msgId] = (acked, expected)
            }
        }
    }

    /// `from` is the relaying neighbour, not the originator: name the sender
    /// from the roster, and trust `from.name` only when it is the sender.
    private static func callSign(for sender: NodeID, relayedBy from: Peer, roster: [RosterEntry]) -> String {
        let name = roster.first { $0.nodeId == sender }?.name
            ?? (from.nodeId == sender ? from.name : nil)
        return (name ?? CallSign.generated(for: sender)).uppercased()
    }

    /// JOINED waits for a name: a relayed clip can put a rider in the roster
    /// before its presence names it, and an early "<CALL SIGN> JOINED" would never
    /// be corrected. A rider still unnamed 5 s after appearing is announced
    /// as RIDER. LOST uses the last name known; a rider that leaves before
    /// its JOINED line is dropped silently.
    private func announceRosterChanges(from old: [RosterEntry], to new: [RosterEntry], messenger: Messenger) {
        let newIds = Set(new.map(\.nodeId))
        for entry in new {
            let id = entry.nodeId
            if let name = entry.name {
                lastNames[id] = name
                // An unnamed joiner on L3 got its name.
                if let i = visitJoiners.firstIndex(where: { $0.node == id }) { visitJoiners[i].name = name.uppercased() }
            }
            guard !announced.contains(id) else { continue }
            if let name = entry.name {
                pendingJoins.removeValue(forKey: id)?.cancel()
                announced.insert(id)
                log("\(name.uppercased()) JOINED")
                noteVisitJoin(id, name: name)
                if loop != nil { earcons.play(.riderJoin) }
            } else if pendingJoins[id] == nil {
                pendingJoins[id] = Task { [weak self] in
                    try? await Task.sleep(for: Self.unnamedJoinDelay)
                    guard !Task.isCancelled, let self, self.messenger === messenger else { return }
                    self.announceUnnamedJoin(id)
                }
            }
        }
        for entry in old where !newIds.contains(entry.nodeId) {
            let id = entry.nodeId
            pendingJoins.removeValue(forKey: id)?.cancel()
            let name = lastNames.removeValue(forKey: id) ?? entry.name
            if announced.remove(id) != nil {
                log("\((name ?? CallSign.generated(for: id)).uppercased()) LOST")
                if loop != nil { earcons.play(.riderLost) }
            }
        }
    }

    /// L3 is up and `id` wasn't on the loop when it opened: one more joined.
    private func noteVisitJoin(_ id: NodeID, name: String) {
        guard route == .showCode, !rosterAtCodeOpen.contains(id),
              !visitJoiners.contains(where: { $0.node == id }) else { return }
        visitJoiners.append((id, name.uppercased()))
    }

    private func announceUnnamedJoin(_ id: NodeID) {
        pendingJoins[id] = nil
        guard roster.contains(where: { $0.nodeId == id }), !announced.contains(id) else { return }
        announced.insert(id)
        let name = lastNames[id] ?? CallSign.generated(for: id)
        log("\(name.uppercased()) JOINED")
        noteVisitJoin(id, name: name)
        if loop != nil { earcons.play(.riderJoin) }
    }

    // MARK: - Talk

    /// PTT pressed: listen-open, then the mic — after hands-free has let go
    /// of it (wake listening or an open window would be a second engine on
    /// the same input). Released before the mic started: nothing is sent.
    ///
    /// The recorder starts as soon as it may (PTT feels instant) and the
    /// beep, if it was still sounding then, is cut from the clip's start.
    ///
    /// With MIC STANDBY running there is no recorder: the clip is cut from
    /// the standby input (300 ms pre-roll), which also works from the
    /// Lock Screen, where a recorder can't start.
    func pttDown() {
        // No loop on air (an ended loop's grace): nothing to send to.
        guard loop != nil, canTalk, ptt == .idle else { return }
        pttPress += 1
        let press = pttPress
        ptt = .recording(since: Date())
        lockedApply(.talkBegan(at: Date()))
        pttTrim = 0
        pttFromForeground = appIsActive
        // A received clip plays ducked with standby paused: end the duck
        // early (the clip resumes unducked) so the press is cut from standby,
        // the one input that starts from the Lock Screen. The beep comes
        // after the yield, so it marks a live mic (and is still skipped).
        if standbyMode, duck.isActive {
            pttBeepAt = nil
            Task {
                await duck.yieldMic(stillHeld: { press == pttPress && ptt != .idle }) {
                    playListenOpen()
                    beginTalk(press)
                }
            }
            return
        }
        playListenOpen()
        beginTalk(press)
    }

    /// The press's listen-open beep, timed for trimming it from the clip.
    private func playListenOpen() {
        let beepAt = ProcessInfo.processInfo.systemUptime
        earcons.play(.listenOpen)
        pttBeepAt = earcons.isPlaying ? beepAt : nil
    }

    /// The input side of `pttDown`: cut from standby if it is live, else
    /// start the recorder once hands-free let go of the mic.
    private func beginTalk(_ press: Int) {
        if standby.beginClip() {
            standbyPress = true
            armCap()
            return
        }
        standbyPress = false
        // The recorder has the input: no standby retry may start a second
        // engine under it until `pttUp`.
        standby.pause(.ptt)
        Task {
            await handsFree.pauseForPTT()
            guard press == pttPress, case .recording = ptt else { return }
            do {
                try recorder.start()
                pttTrim = pttBeepAt.map {
                    VoiceRecorder.earconSamples(.listenOpen, playedAt: $0,
                                                recordingStartedAt: ProcessInfo.processInfo.systemUptime)
                } ?? 0
            } catch {
                ptt = .idle
                handsFree.resumeAfterPTT()
                standby.resume(.ptt)
                earcons.play(.error)
                lockedApply(.talkDiscarded)
                lockedApply(.refused(.micError, at: Date()))
                return log("MIC ERROR")
            }
            armCap()
        }
    }

    /// The 10 s cap: sends what was said so far.
    private func armCap() {
        capTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(VoiceRecorder.maxSeconds))
            guard !Task.isCancelled else { return }
            self?.pttUp()
        }
    }

    /// The scene went to the background. A press from the plate is ended:
    /// leaving the foreground swallows the touch-up, and nobody holds the
    /// plate any more. A clip started from the Lock Screen (the app was
    /// already in the background, standby cutting it) is left alone: it
    /// ends with its own STOP tap or the 10 s cap.
    func sceneEnteredBackground() {
        guard case .recording = ptt, pttFromForeground else { return }
        pttUp()
    }

    func pttUp() {
        guard case .recording = ptt else { return }
        capTask?.cancel()
        ptt = .idle
        pttPress += 1
        let samples: [Float]
        if standbyPress {
            standbyPress = false
            // The whole listen-open beep (and its ring-out) after the tap.
            let beep = pttBeepAt.map {
                VoiceRecorder.earconSamples(.listenOpen, playedAt: $0, recordingStartedAt: $0)
            } ?? 0
            samples = standby.endClip(skipAfterTap: beep) ?? []
        } else {
            let recorded = recorder.isRecording ? recorder.stop() : []
            samples = Array(recorded.dropFirst(pttTrim))
        }
        pttTrim = 0
        handsFree.resumeAfterPTT()
        standby.resume(.ptt) // after the recorder stopped
        let seconds = Double(samples.count) / OpusCodec.sampleRate
        // No loop on air (it just ended): stop recording, send nothing.
        guard seconds >= VoiceRecorder.minSeconds, loop != nil else { return lockedApply(.talkDiscarded) }
        lockedApply(.talkEnded(at: Date()))
        earcons.play(.roger)
        sendClip(samples)
    }

    /// The clip path shared by PTT and a hands-free `.clip`: Opus, broadcast,
    /// one LCD line with the delivery note.
    private func sendClip(_ samples: [Float]) {
        let seconds = Double(samples.count) / OpusCodec.sampleRate
        guard let messenger else { return lockedApply(.talkDiscarded) }
        // Locked, the app may be suspended mid-send without this.
        let work = BackgroundWork("send clip")
        Task {
            defer { work.end() }
            do {
                let packets = try await Task.detached { try OpusCodec.encode(samples) }.value
                let payload = try VoiceClip(packets: packets).encoded()
                let result = try await messenger.broadcast(.voiceClip, payload: payload)
                // Transport switched meanwhile: this send's bookkeeping is stale.
                guard self.messenger === messenger else { return }
                let label = String(format: "YOU · %.1f S CLIP", seconds)
                log(label + Self.deliveryNote(result))
                if result.delivered == 0 { earcons.play(.error) }
                lockedApply(.clipSent(seconds: seconds, delivered: result.delivered, attempted: result.attempted, at: Date()))
            } catch {
                guard self.messenger === messenger else { return }
                log("YOU · CLIP NOT DELIVERED")
                earcons.play(.error)
                lockedApply(.clipSent(seconds: seconds, delivered: 0, attempted: 0, at: Date()))
            }
        }
    }

    /// A hands-free command window closed (earbud button or wake word).
    private func handleVoice(_ result: CommandResult) {
        switch result {
        case .preset(let label):
            guard let key = presetKeys.first(where: { $0.label == label }) else { return earcons.play(.error) }
            send(key)
        case .clip(let samples):
            guard loop != nil, canTalk else {
                earcons.play(.error)
                return log("NO MEMBERS")
            }
            guard Double(samples.count) / OpusCodec.sampleRate >= VoiceRecorder.minSeconds else {
                return earcons.play(.error)
            }
            earcons.play(.roger)
            sendClip(samples)
        case .silence:
            earcons.play(.error)
            log("VOICE · NOTHING HEARD")
        case .cancelled:
            break
        }
    }

    /// Sends a preset; the task (nil when nothing was sent) ends once the
    /// broadcast and its bookkeeping are done (a lock-screen intent awaits it).
    @discardableResult
    func send(_ key: PresetKey) -> Task<Void, Never>? {
        let preset = TextPreset(key)
        // An ended loop's grace keeps the radios up, not the loop: no sends.
        guard loop != nil else {
            earcons.play(.error)
            return nil
        }
        guard canTalk, let messenger else {
            earcons.play(.error)
            lockedApply(.refused(.noRiders, at: Date()))
            log("NO MEMBERS")
            return nil
        }
        let work = BackgroundWork("send preset")
        return Task {
            defer { work.end() }
            let result = try? await messenger.broadcast(.preset, payload: preset.payload)
            // Transport switched meanwhile: this send's bookkeeping is stale.
            guard self.messenger === messenger else { return }
            lockedApply(.presetSent(
                msgId: result?.msgId ?? 0, label: preset.label, urgent: preset.urgent,
                delivered: result?.delivered ?? 0, attempted: result?.attempted ?? 0, at: Date()
            ))
            guard let result, result.delivered > 0 else {
                if let result { pendingDeliveries[result.msgId] = nil }
                earcons.play(.error)
                return log("YOU · \(preset.label) · NOT DELIVERED", urgent: preset.urgent)
            }
            earcons.play(.sent)
            let stamp = Self.stamp()
            let partial = result.delivered < result.attempted ? " · \(result.delivered)/\(result.attempted)" : ""
            let id = appendLine("\(stamp) YOU · \(preset.label)" + partial, urgent: preset.urgent)
            let sent = SentPreset(lineId: id, stamp: stamp, label: preset.label, urgent: preset.urgent)
            sentLines[result.msgId] = sent
            // Drop mappings for lines that scrolled out of the buffer.
            let live = Set(traffic.map(\.id))
            sentLines = sentLines.filter { live.contains($0.value.lineId) }
            if let pending = pendingDeliveries.removeValue(forKey: result.msgId) {
                update(sent, acked: pending.acked, expected: pending.expected)
            }
        }
    }

    /// "" when every peer got it, " · 1/2" when only some did, so a partial
    /// send isn't mistaken for a full one.
    private static func deliveryNote(_ result: BroadcastResult?) -> String {
        guard let result, result.delivered > 0 else { return " · NOT DELIVERED" }
        return result.delivered < result.attempted ? " · \(result.delivered)/\(result.attempted)" : ""
    }

    // MARK: - LCD

    private static func stamp() -> String {
        Date().formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
    }

    /// The ACK count `.delivery` reported for `msgId` before its sender
    /// knew the msgId.
    func takePendingDelivery(_ msgId: UInt64) -> Int? {
        pendingDeliveries.removeValue(forKey: msgId)?.acked
    }

    /// Rewrites a sent preset's line in place; a no-op once it has scrolled off.
    private func update(_ sent: SentPreset, acked: Int, expected: Int) {
        guard let i = traffic.firstIndex(where: { $0.id == sent.lineId }) else { return }
        let tail = expected == 0 ? "NO MEMBERS" : "✓\(acked)/\(expected)"
        traffic[i].text = "\(sent.stamp) YOU · \(sent.label) · \(tail)"
    }

    func log(_ text: String, urgent: Bool = false) {
        appendLine("\(Self.stamp()) \(text)", urgent: urgent)
    }

    func clearTraffic() { traffic = [] }

    @discardableResult
    func appendLine(_ text: String, urgent: Bool) -> TrafficLine.ID {
        let line = TrafficLine(text: text, urgent: urgent)
        traffic.append(line)
        // The LCD clips whatever doesn't fit; keep a few more than a tall screen shows.
        if traffic.count > 16 { traffic.removeFirst(traffic.count - 16) }
        return line.id
    }
}

/// What the duck cycle needs of the app's engines (see `DuckCycle`).
extension AppModel: DuckEngines {
    /// Only in front and unlocked: a background mic restart relies on the
    /// session staying active, which a restore breaks for a moment. Off in
    /// the background until a device test shows a background restart
    /// survives deactivate + activate 10x (see `DuckCycle`).
    var mayDuck: Bool { appIsActive }

    /// A PTT press (recorder or standby clip), or hands-free starting or
    /// listening in a command window, or any of its mic starts in flight.
    /// Wake listening alone (`.wake`) is what a cycle pauses, so it doesn't
    /// count.
    var micBusy: Bool {
        if ptt != .idle || handsFree.hasMicStartInFlight { return true }
        switch handsFree.phase {
        case .starting, .listening: return true
        case .idle, .wake, .failed: return false
        }
    }

    var otherOutputBusy: Bool { earcons.isPlaying }

    func stopOtherOutput() { earcons.stop() }

    func pauseMics() async {
        standby.pause(.duck)
        // The earbud trigger stays armed: a press meanwhile ends the run early
        // (`onPressWhileSuspended`) and opens its window after the restore.
        await handsFree.stopAll(keepingTrigger: true)
    }

    func resumeMics() {
        handsFree.resume()
        standby.resume(.duck)
        lockedApply(.mic(lockedMic))
        // Locked mid-cycle: the restart came after deactivate / activate.
        if !appIsActive, case .failed(let reason) = standby.state {
            EntercomLog.audio.error("duck: standby failed to restart in the background: \(reason, privacy: .public)")
            log("MIC ERROR", urgent: true)
            lockedApply(.refused(.micError, at: Date()))
        }
    }

    func cycleStarted() {
        duckWork?.end()
        duckWork = BackgroundWork("duck cycle")
    }

    func cycleEnded() {
        duckWork?.end()
        duckWork = nil
    }

    func restoreFailed() {
        // The re-apply flushes playback and ends a PTT press (`pttUp`):
        // note what it is about to cut short.
        let cut = [ptt != .idle ? "a PTT press" : nil, playback.isIdle ? nil : "a playing clip"].compactMap { $0 }
        if !cut.isEmpty {
            EntercomLog.audio.error(
                "duck: re-apply after a failed restore will end \(cut.joined(separator: " and "), privacy: .public)"
            )
        }
        queueSessionReapply()
    }
}
