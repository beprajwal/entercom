import Foundation
import Testing
@testable import EntercomLocked

/// M4 locked spec §9: intents against a fake app, the controls' shared
/// state, card renewal, update coalescing, alerts and the card's words.
@MainActor
@Suite(.serialized) struct LockedIntentRouterTests {
    static let t0 = Date(timeIntervalSince1970: 1_800_000_000)

    /// Records what the router asked of the app.
    final class FakeApp: LockedTalkActions {
        var readiness: LockedReadiness = .ready
        var activityKey: String? = "CARD-A"
        var loopKeys = [
            LockedKey(index: 0, label: "STOPPING", urgent: false),
            LockedKey(index: 1, label: "HAZARD", urgent: true),
            LockedKey(index: 2, label: "REGROUP", urgent: false),
        ]
        var talkSince: Date?
        var calls: [String] = []
        var canTalk = true
        var micLive = true
        /// The test's clock (the router reads it too).
        var time = LockedIntentRouterTests.t0

        func advance(_ seconds: TimeInterval) { time = time.addingTimeInterval(seconds) }

        func prepareForIntent() async -> LockedReadiness {
            calls.append("prepare")
            return readiness
        }

        func tapTalk() -> LockedTalkOutcome {
            calls.append("tap")
            if talkSince != nil {
                talkSince = nil
                return .sending
            }
            guard canTalk else { return .noRiders }
            guard micLive else { return .needsUnlock }
            talkSince = time
            return .talking
        }

        func sendKey(_ index: Int) async -> LockedTalkOutcome {
            calls.append("key \(index)")
            return canTalk ? .sent : .noRiders
        }

        /// What happens while the router waits for a first link (a key
        /// edit, a loop switch).
        var duringLinkWait: (() -> Void)?

        func awaitFirstLinkIfJustLaunched() async {
            calls.append("wait")
            duringLinkWait?()
        }

        func lockedIntentWillAct() { calls.append("rearm") }
        func noteLoopNotReady() { calls.append("notReady") }
    }

    /// Runs `body` with a fake app whose clock the router reads.
    func withApp(_ body: (FakeApp) async -> Void) async {
        let app = FakeApp()
        LockedIntentRouter.actions = app
        LockedIntentRouter.now = { app.time }
        LockedIntentRouter.resetForTesting()
        await body(app)
        LockedIntentRouter.actions = nil
        LockedIntentRouter.now = { Date() }
        LockedIntentRouter.resetForTesting()
    }

    @Test func talkStartsAndStopStops() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(true, activityKey: "CARD-A") == .talking)
            app.advance(2)
            #expect(await LockedIntentRouter.setTalking(false, activityKey: "CARD-A") == .sending)
            #expect(app.calls.filter { $0 == "tap" }.count == 2)
        }
    }

    @Test func aStaleStopAfterTheCapStartsNothing() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(true) == .talking)
            // The cap sent the clip; the card's STOP arrives late.
            app.talkSince = nil
            app.advance(11)
            #expect(await LockedIntentRouter.setTalking(false) == .unchanged)
            #expect(app.talkSince == nil)
            #expect(app.calls.filter { $0 == "tap" }.count == 1)
        }
    }

    @Test func aDoubleTalkSendsNothing() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(true) == .talking)
            app.advance(0.1)
            #expect(await LockedIntentRouter.setTalking(true) == .unchanged)
            #expect(app.talkSince != nil)
        }
    }

    @Test func aStopWithinThreeHundredMillisecondsIsIgnored() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(true) == .talking)
            app.advance(0.2)
            #expect(await LockedIntentRouter.setTalking(false) == .unchanged)
            #expect(app.talkSince != nil)
            app.advance(0.2)
            #expect(await LockedIntentRouter.setTalking(false) == .sending)
        }
    }

    @Test func talkWithTheMicDownNeedsAnUnlock() async {
        await withApp { app in
            app.micLive = false
            #expect(await LockedIntentRouter.setTalking(true) == .needsUnlock)
            #expect(app.talkSince == nil)
        }
    }

    @Test func anotherCardsTapIsRefused() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(true, activityKey: "CARD-OLD") == .wrongLoop)
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false, activityKey: "CARD-OLD") == .wrongLoop)
            #expect(!app.calls.contains("tap") && !app.calls.contains { $0.hasPrefix("key") })
            // A control passes no key.
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: true) == .sent)
        }
    }

    @Test func keysAreSentByLabelNotIndex() async {
        await withApp { app in
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "REGROUP", urgent: false), fallback: false) == .sent)
            #expect(app.calls.last == "key 2")
            // The keys were edited: REGROUP moved to index 0.
            app.loopKeys = [LockedKey(index: 0, label: "REGROUP", urgent: false),
                            LockedKey(index: 1, label: "HAZARD", urgent: true)]
            LockedIntentRouter.resetForTesting()
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "REGROUP", urgent: false), fallback: false) == .sent)
            #expect(app.calls.last == "key 0")
        }
    }

    @Test func aGoneKeyOnTheCardIsRefusedOnTheControlFallsBack() async {
        await withApp { app in
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "PUNCTURE", urgent: false), fallback: false) == .noSuchKey)
            #expect(!app.calls.contains { $0.hasPrefix("key") })
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "PUNCTURE", urgent: false), fallback: true) == .sent)
            #expect(app.calls.last == "key 1") // the urgent key
            LockedIntentRouter.resetForTesting()
            #expect(await LockedIntentRouter.sendKey(nil, fallback: true) == .sent)
            #expect(app.calls.last == "key 1") // unconfigured: the urgent key
        }
    }

    @Test func sameLabelKeysAreToldApartByUrgency() async {
        await withApp { app in
            app.loopKeys = [LockedKey(index: 0, label: "OK", urgent: true),
                            LockedKey(index: 1, label: "OK", urgent: false)]
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "OK", urgent: false), fallback: false) == .sent)
            #expect(app.calls.last == "key 1")
            // The other OK isn't debounced by the first.
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "OK", urgent: true), fallback: false) == .sent)
            #expect(app.calls.last == "key 0")
        }
    }

    @Test func theKeyIsResolvedAfterTheLinkWait() async {
        await withApp { app in
            // The keys were edited while the router waited: REGROUP moved.
            app.duringLinkWait = {
                app.loopKeys = [LockedKey(index: 0, label: "REGROUP", urgent: false),
                                LockedKey(index: 1, label: "HAZARD", urgent: true)]
            }
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "REGROUP", urgent: false), fallback: false) == .sent)
            #expect(app.calls.suffix(2) == ["wait", "key 0"])
        }
    }

    @Test func aLoopSwitchDuringTheLinkWaitRefusesTheCardsKey() async {
        await withApp { app in
            app.duringLinkWait = { app.activityKey = "CARD-B" }
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false,
                                                     activityKey: "CARD-A") == .wrongLoop)
            #expect(!app.calls.contains { $0.hasPrefix("key") })
        }
    }

    @Test func aRepeatedKeyIsDebounced() async {
        await withApp { app in
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false) == .sent)
            app.advance(0.2)
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false) == .unchanged)
            // Another key isn't held up.
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "STOPPING", urgent: false), fallback: false) == .sent)
            app.advance(0.4)
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false) == .sent)
            #expect(app.calls.filter { $0 == "key 1" }.count == 2)
        }
    }

    @Test func noRidersComesBackFromTheApp() async {
        await withApp { app in
            app.canTalk = false
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false) == .noRiders)
        }
    }

    @Test func everythingRefusesWithNoLoop() async {
        await withApp { app in
            app.readiness = .noLoop
            #expect(await LockedIntentRouter.setTalking(true) == .noLoop)
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: true) == .noLoop)
            #expect(!app.calls.contains("tap") && !app.calls.contains("rearm"))
        }
    }

    @Test func anUnreadableLoopIsReportedOnce() async {
        await withApp { app in
            app.readiness = .notReady
            #expect(await LockedIntentRouter.sendKey(PresetKeyRef(label: "HAZARD", urgent: true), fallback: false) == .loopNotReady)
            #expect(app.calls == ["prepare", "notReady"])
        }
    }

    @Test func noAppMeansNoLoop() async {
        LockedIntentRouter.actions = nil
        #expect(await LockedIntentRouter.setTalking(true) == .noLoop)
    }
}

@Suite struct ControlStateTests {
    static let keys = [
        LockedKey(index: 0, label: "STOPPING", urgent: false),
        LockedKey(index: 1, label: "HAZARD", urgent: true),
        LockedKey(index: 2, label: "REGROUP", urgent: false),
    ]

    @Test func roundTripsThroughAnAppGroupSuite() {
        let suite = "com.beprajwal.entercom.tests.\(UUID().uuidString)"
        defer { UserDefaults().removePersistentDomain(forName: suite) }
        let store = ControlStateStore(suiteName: suite)
        #expect(store.load() == .noLoop)
        let until = Date(timeIntervalSince1970: 1_800_000_010)
        let state = ControlState(loopName: "SUNDAY RIDE", talking: true, talkUntil: until, keys: Self.keys,
                                 pressed: .init(index: 1, value: "SENT ✓1/3", until: until))
        store.save(state)
        #expect(store.load() == state)
    }

    @Test func talkValues() {
        #expect(ControlState.noLoop.talkValue == "NO LOOP")
        #expect(ControlState(loopName: "SUNDAY RIDE").talkValue == "SUNDAY RIDE")
    }

    @Test func thePresetControlResolvesByLabel() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let state = ControlState(loopName: "SUNDAY RIDE", keys: Self.keys)
        // Unconfigured: the urgent key, as designed.
        var d = state.presetDisplay(nil, now: now)
        #expect(d.label == "HAZARD" && d.value == "SUNDAY RIDE" && d.sends?.index == 1)
        d = state.presetDisplay(PresetKeyRef(label: "REGROUP", urgent: false), now: now)
        #expect(d.label == "REGROUP" && d.sends?.index == 2 && !d.urgent)
        // Its key was edited away: the urgent key stands in, and says so.
        d = state.presetDisplay(PresetKeyRef(label: "PUNCTURE", urgent: false), now: now)
        #expect(d.label == "HAZARD" && d.value == "PUNCTURE GONE" && d.sends?.index == 1)
        // No loop: nothing to send.
        d = ControlState.noLoop.presetDisplay(PresetKeyRef(label: "REGROUP", urgent: false), now: now)
        #expect(d.label == "REGROUP" && d.value == "NO LOOP" && d.sends == nil)
        let calm = Self.keys.map { LockedKey(index: $0.index, label: $0.label, urgent: false) }
        #expect(ControlState.defaultKey(calm)?.label == "STOPPING")
    }

    @Test func aPressedKeyShowsItsResultBriefly() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        var state = ControlState(loopName: "SUNDAY RIDE", keys: Self.keys)
        state.pressed = .init(index: 2, value: "SENT ✓1/3", until: now.addingTimeInterval(ControlState.pressedFor))
        let regroup = PresetKeyRef(label: "REGROUP", urgent: false)
        #expect(state.presetDisplay(regroup, now: now).value == "SENT ✓1/3")
        #expect(state.presetDisplay(regroup, now: now).pressed)
        #expect(state.presetDisplay(nil, now: now).value == "SUNDAY RIDE")
        #expect(state.presetDisplay(regroup, now: now.addingTimeInterval(4)).value == "SUNDAY RIDE")
    }

    @Test func keyChoices() {
        func ref(_ label: String, _ urgent: Bool = false) -> PresetKeyRef { PresetKeyRef(label: label, urgent: urgent) }
        #expect(LockedKeyChoice.resolve(ref("REGROUP"), in: Self.keys, fallback: false) == .exact(Self.keys[2]))
        #expect(LockedKeyChoice.resolve(ref("GONE"), in: Self.keys, fallback: false) == .none)
        #expect(LockedKeyChoice.resolve(ref("GONE"), in: Self.keys, fallback: true) == .fellBack(from: "GONE", to: Self.keys[1]))
        #expect(LockedKeyChoice.resolve(ref(""), in: Self.keys, fallback: false) == .exact(Self.keys[1]))
        #expect(LockedKeyChoice.resolve(nil, in: Self.keys, fallback: false) == .exact(Self.keys[1]))
        #expect(LockedKeyChoice.resolve(ref("GONE"), in: [], fallback: true) == .none)
        // Label and urgency must both match.
        #expect(LockedKeyChoice.resolve(ref("HAZARD", false), in: Self.keys, fallback: false) == .none)
        let twins = [LockedKey(index: 0, label: "OK", urgent: true), LockedKey(index: 1, label: "OK", urgent: false)]
        #expect(LockedKeyChoice.resolve(ref("OK", false), in: twins, fallback: false) == .exact(twins[1]))
        #expect(LockedKeyChoice.resolve(ref("OK", true), in: twins, fallback: false) == .exact(twins[0]))
    }

    @Test func keyRefsKeepLabelAndUrgencyInTheirID() {
        let ref = PresetKeyRef(label: "HAZARD · 2", urgent: true)
        #expect(ref.id == "U:HAZARD · 2")
        #expect(PresetKeyRef(id: ref.id) == ref)
        #expect(PresetKeyRef(id: "N:OK") == PresetKeyRef(label: "OK", urgent: false))
        #expect(PresetKeyRef(id: "3") == nil && PresetKeyRef(id: "X:OK") == nil && PresetKeyRef(id: "U:") == nil)
    }

    @Test func sentValuesFromTheCardLine() {
        let at = Date()
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD · ✓1/3", at: at), label: "HAZARD") == "SENT ✓1/3")
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD", at: at), label: "HAZARD") == "SENT")
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD · NOT DELIVERED", at: at), label: "HAZARD")
            == "NOT DELIVERED")
        #expect(ControlState.sentValue(line: LockedLine("YOU · OK · NO MEMBERS", at: at), label: "OK") == "NO MEMBERS")
        // Another key's line, or none.
        #expect(ControlState.sentValue(line: LockedLine("MARA · HAZARD", at: at), label: "HAZARD") == "SENT")
        #expect(ControlState.sentValue(line: nil, label: "HAZARD") == "SENT")
    }
}

@Suite struct LockedCardRulesTests {
    static let t0 = Date(timeIntervalSince1970: 1_800_000_000)

    @Test func renewalComesBeforeTheEightHourLimitAndTheStaleDate() {
        let start = Self.t0
        #expect(!ActivityRenewal.isDue(startedAt: start, now: start.addingTimeInterval(7 * 3600)))
        #expect(ActivityRenewal.isDue(startedAt: start, now: start.addingTimeInterval(7.5 * 3600)))
        #expect(ActivityRenewal.delay(startedAt: start, now: start) == 7.5 * 3600)
        #expect(ActivityRenewal.delay(startedAt: start, now: start.addingTimeInterval(9 * 3600)) == 0)
        let stale = ActivityRenewal.staleDate(startedAt: start)
        #expect(stale > start.addingTimeInterval(ActivityRenewal.renewAfter))
        #expect(stale < start.addingTimeInterval(ActivityRenewal.systemLimit))
    }

    @Test func endedEarlyIsADismissalLateIsExpiry() {
        let start = Self.t0
        #expect(!ActivityRenewal.ranOut(startedAt: start, endedAt: start.addingTimeInterval(600)))
        #expect(ActivityRenewal.ranOut(startedAt: start, endedAt: start.addingTimeInterval(8 * 3600)))
    }

    @Test func updatesAreCoalescedToTwoASecond() {
        var throttle = UpdateThrottle()
        #expect(throttle.delay(now: Self.t0) == 0)
        throttle.sent(at: Self.t0)
        #expect(abs(throttle.delay(now: Self.t0.addingTimeInterval(0.1)) - 0.4) < 1e-6)
        #expect(throttle.delay(now: Self.t0.addingTimeInterval(0.6)) == 0)
    }

    static func onAir() -> LockedTalkState {
        var s = LockedTalkState()
        s.apply(.onAir(radio: "BLE", keys: [LockedKey(index: 0, label: "HAZARD", urgent: true)], at: t0))
        s.apply(.link(peers: 1, riders: 3, bars: 4))
        return s
    }

    @Test func alertsForOnAirUrgentAndEndOnly() {
        var s = Self.onAir()
        let first = s.content
        #expect(LockedAlert.between(nil, first) == .onAir)
        s.apply(.announced)
        let settled = s.content
        #expect(LockedAlert.between(first, settled) == nil)
        s.apply(.received(from: "MARA", what: .clip(seconds: 2), at: Self.t0))
        #expect(LockedAlert.between(settled, s.content) == nil) // normal clips stay compact
        let clip = s.content
        s.apply(.received(from: "DAWA", what: .preset(label: "HAZARD", urgent: true, caughtUp: false), at: Self.t0))
        let urgent = s.content
        #expect(LockedAlert.between(clip, urgent) == .urgent(from: "DAWA", key: "HAZARD"))
        s.apply(.link(peers: 1, riders: 3, bars: 3))
        #expect(LockedAlert.between(urgent, s.content) == nil) // same urgent, no second alert
        let before = s.content
        s.apply(.ended(by: "DAWA", at: Self.t0))
        #expect(LockedAlert.between(before, s.content) == .ended(by: "DAWA"))
        #expect(LockedAlert.between(s.content, s.content) == nil)
    }

    @Test func cardWords() {
        var s = Self.onAir()
        var c = s.content
        #expect(LockedCardText.riders(3) == "3 MEMBERS" && LockedCardText.riders(1) == "1 MEMBER")
        #expect(LockedCardText.subline(template: "RIDE", content: c) == "RIDE · BLE")
        #expect(LockedCardText.lcd(c) == "ON AIR")
        #expect(LockedCardText.micTag(c) == nil)
        s.apply(.mic(.standby))
        #expect(LockedCardText.micTag(s.content) == "MIC STANDBY")
        #expect(LockedCardText.islandMicTag(s.content) == "STBY")
        s.apply(.mic(.wake))
        #expect(LockedCardText.micTag(s.content) == "WAKE ON")
        s.apply(.received(from: "MARA", what: .clip(seconds: 2.1), at: Self.t0))
        c = s.content
        #expect(LockedCardText.lcd(c) == LockedCardText.stamp(Self.t0) + " MARA · 2.1 S CLIP")
        s.apply(.talkBegan(at: Self.t0))
        #expect(LockedCardText.subline(template: "RIDE", content: s.content) == "TAP TO STOP · SENDS AT 10 S")
        #expect(LockedCardText.micTag(s.content) == nil)
        s.apply(.talkEnded(at: Self.t0.addingTimeInterval(4.2)))
        #expect(LockedCardText.lcd(s.content) == "SENDING · 4.2 S CLIP")
        s.apply(.clipSent(seconds: 4.2, delivered: 1, attempted: 1, at: Self.t0))
        s.apply(.needsUnlock(at: Self.t0))
        #expect(LockedCardText.lcd(s.content) == "UNLOCK TO TALK · FACE ID OPENS THE APP")
        s.apply(.link(peers: 0, riders: 0, bars: 0))
        s.apply(.unlocked)
        #expect(LockedCardText.subline(template: "RIDE", content: s.content) == "RADIO BLE")
    }

    @Test func onAirAndEndedWords() {
        var s = Self.onAir()
        s.apply(.riderNames(["MARA", "JO", "DAWA"]))
        #expect(LockedCardText.onAirLine(template: "RIDE", content: s.content)
            == LockedCardText.stamp(Self.t0) + " ON AIR · RIDE · BLE · MARA JO DAWA")
        var left = s
        s.apply(.ended(by: "DAWA", at: Self.t0))
        let at = LockedCardText.stamp(Self.t0)
        #expect(LockedCardText.endedTitle(loopName: "SUNDAY RIDE", content: s.content) == "SUNDAY RIDE HAS ENDED")
        #expect(LockedCardText.endedLine(s.content) == "ENDED BY DAWA · \(at)")
        #expect(LockedCardText.endedLine(s.content, island: true) == "ENDED BY DAWA · \(at) · KEY DELETED")
        left.apply(.ended(by: nil, at: Self.t0))
        #expect(LockedCardText.endedTitle(loopName: "SUNDAY RIDE", content: left.content) == "YOU LEFT SUNDAY RIDE")
        #expect(LockedCardText.endedLine(left.content) == "YOU LEFT · \(at) · IN PAST LOOPS")
        #expect(LockedCardText.endedLine(left.content, island: true) == "YOU LEFT · \(at) · IN PAST LOOPS")
    }

    @Test func islandShortWords() {
        #expect(LockedCardText.islandCallSign("MARA") == "MARA")
        #expect(LockedCardText.islandCallSign("PRAJWAL") == "RX")
        #expect(LockedCardText.islandUrgentKey("HAZARD") == "HAZ")
    }
}

@MainActor
@Suite struct CoalescingFeedTests {
    /// A feed on a clock the test moves; its sleeps only yield.
    @MainActor
    final class Rig {
        var now = Date(timeIntervalSince1970: 1_800_000_000)
        var delivered: [String] = []
        lazy var feed = CoalescingFeed<String>(now: { [unowned self] in self.now }, sleep: { _ in await Task.yield() }) {
            [unowned self] in self.delivered.append($0)
        }

        func settle() async { for _ in 0..<20 { await Task.yield() } }
    }

    @Test func aBurstBecomesOneDeliveryOfTheLatest() async {
        let rig = Rig()
        rig.feed.submit("A")
        rig.feed.submit("B")
        rig.feed.submit("C")
        #expect(rig.delivered == ["A"] && rig.feed.isPending)
        await rig.settle()
        #expect(rig.delivered == ["A", "C"] && !rig.feed.isPending)
    }

    @Test func aResetNeverLeavesTheNextLoopStuck() async {
        let rig = Rig()
        rig.feed.submit("old 1")
        rig.feed.submit("old 2") // pending
        rig.feed.reset() // a new loop goes on air
        #expect(!rig.feed.isPending)
        rig.feed.submit("new 1")
        rig.feed.submit("new 2")
        await rig.settle()
        // The old pending value never shows; the new loop's updates flow.
        #expect(rig.delivered == ["old 1", "new 1", "new 2"])
        rig.now = rig.now.addingTimeInterval(1)
        rig.feed.submit("new 3")
        #expect(rig.delivered.last == "new 3")
    }

    @Test func aSeededThrottleHoldsTheNextUpdate() async {
        let rig = Rig()
        rig.feed.submit("A")
        rig.feed.submit("B") // pending
        rig.now = rig.now.addingTimeInterval(1)
        rig.feed.markSent() // the activity was just requested with its content
        #expect(!rig.feed.isPending)
        rig.feed.submit("C")
        #expect(rig.delivered == ["A"] && rig.feed.isPending) // not back to back
        await rig.settle()
        #expect(rig.delivered == ["A", "C"])
    }

    @Test func anImmediateSendDropsAnOlderPendingOneCleanly() async {
        let rig = Rig()
        rig.feed.submit("A")
        rig.feed.submit("B") // pending
        rig.now = rig.now.addingTimeInterval(1)
        rig.feed.submit("C") // interval passed: sent now
        rig.feed.submit("D") // pending again
        await rig.settle()
        #expect(rig.delivered == ["A", "C", "D"])
        #expect(!rig.feed.isPending)
    }
}
