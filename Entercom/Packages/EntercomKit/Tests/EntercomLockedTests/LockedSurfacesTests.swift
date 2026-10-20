import Foundation
import Testing
@testable import EntercomLocked

/// M4 locked spec §9: intents against a fake app, the controls' shared
/// state, card renewal, update coalescing, alerts and the card's words.
@MainActor
@Suite(.serialized) struct LockedIntentRouterTests {
    /// Records what the router asked of the app.
    final class FakeApp: LockedTalkActions {
        var readiness: LockedReadiness = .ready
        var isTalking = false
        var keys = ["STOPPING", "HAZARD"]
        var calls: [String] = []
        var canTalk = true
        var micLive = true

        func prepareForIntent() async -> LockedReadiness {
            calls.append("prepare")
            return readiness
        }

        func tapTalk() -> LockedTalkOutcome {
            calls.append("tap")
            if isTalking {
                isTalking = false
                return .sending
            }
            guard canTalk else { return .noRiders }
            guard micLive else { return .needsUnlock }
            isTalking = true
            return .talking
        }

        func sendKey(_ index: Int) async -> LockedTalkOutcome {
            calls.append("key \(index)")
            guard keys.indices.contains(index) else { return .noSuchKey }
            return canTalk ? .sent : .noRiders
        }

        func lockedIntentWillAct() { calls.append("rearm") }
        func noteLoopNotReady() { calls.append("notReady") }
    }

    func withApp(_ body: (FakeApp) async -> Void) async {
        let app = FakeApp()
        LockedIntentRouter.actions = app
        await body(app)
        LockedIntentRouter.actions = nil
    }

    @Test func talkTogglesThroughTheApp() async {
        await withApp { app in
            #expect(await LockedIntentRouter.talk() == .talking)
            #expect(await LockedIntentRouter.talk() == .sending)
            #expect(app.calls == ["prepare", "rearm", "tap", "prepare", "rearm", "tap"])
        }
    }

    @Test func theToggleOnlyActsWhenTheValueChanges() async {
        await withApp { app in
            #expect(await LockedIntentRouter.setTalking(false) == .unchanged)
            #expect(await LockedIntentRouter.setTalking(true) == .talking)
            #expect(await LockedIntentRouter.setTalking(true) == .unchanged)
            #expect(await LockedIntentRouter.setTalking(false) == .sending)
            #expect(app.calls.filter { $0 == "tap" }.count == 2)
        }
    }

    @Test func talkWithTheMicDownNeedsAnUnlock() async {
        await withApp { app in
            app.micLive = false
            #expect(await LockedIntentRouter.talk() == .needsUnlock)
            #expect(!app.isTalking)
        }
    }

    @Test func keysMapByIndexAndRefuseUnknownOnes() async {
        await withApp { app in
            #expect(await LockedIntentRouter.sendKey(1) == .sent)
            #expect(await LockedIntentRouter.sendKey(7) == .noSuchKey)
            app.canTalk = false
            #expect(await LockedIntentRouter.sendKey(0) == .noRiders)
            #expect(app.calls.contains("key 1") && app.calls.contains("key 7"))
        }
    }

    @Test func everythingRefusesWithNoLoop() async {
        await withApp { app in
            app.readiness = .noLoop
            #expect(await LockedIntentRouter.talk() == .noLoop)
            #expect(await LockedIntentRouter.setTalking(true) == .noLoop)
            #expect(await LockedIntentRouter.sendKey(0) == .noLoop)
            #expect(!app.calls.contains("tap") && !app.calls.contains("rearm"))
        }
    }

    @Test func anUnreadableLoopIsReportedOnce() async {
        await withApp { app in
            app.readiness = .notReady
            #expect(await LockedIntentRouter.sendKey(0) == .loopNotReady)
            #expect(app.calls == ["prepare", "notReady"])
        }
    }

    @Test func noAppMeansNoLoop() async {
        LockedIntentRouter.actions = nil
        #expect(await LockedIntentRouter.talk() == .noLoop)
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

    @Test func thePresetControlDefaultsToTheUrgentKey() {
        let state = ControlState(loopName: "SUNDAY RIDE", keys: Self.keys)
        #expect(state.key(at: nil)?.label == "HAZARD")
        #expect(state.key(at: 2)?.label == "REGROUP")
        // A configured index the loop doesn't have: the default.
        #expect(state.key(at: 9)?.label == "HAZARD")
        let calm = Self.keys.map { LockedKey(index: $0.index, label: $0.label, urgent: false) }
        #expect(ControlState.defaultKey(calm)?.label == "STOPPING")
        #expect(ControlState.noLoop.key(at: nil) == nil)
    }

    @Test func aPressedKeyShowsItsResultBriefly() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        var state = ControlState(loopName: "SUNDAY RIDE", keys: Self.keys)
        state.pressed = .init(index: 2, value: "SENT ✓1/3", until: now.addingTimeInterval(ControlState.pressedFor))
        #expect(state.keyValue(index: 2, now: now) == ("SENT ✓1/3", true))
        #expect(state.keyValue(index: 1, now: now) == ("SUNDAY RIDE", false))
        #expect(state.keyValue(index: 2, now: now.addingTimeInterval(4)) == ("SUNDAY RIDE", false))
        #expect(ControlState.noLoop.keyValue(index: 0, now: now) == ("NO LOOP", false))
    }

    @Test func sentValuesFromTheCardLine() {
        let at = Date()
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD · ✓1/3", at: at), label: "HAZARD") == "SENT ✓1/3")
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD", at: at), label: "HAZARD") == "SENT")
        #expect(ControlState.sentValue(line: LockedLine("YOU · HAZARD · NOT DELIVERED", at: at), label: "HAZARD")
            == "NOT DELIVERED")
        #expect(ControlState.sentValue(line: LockedLine("YOU · OK · NO RIDERS", at: at), label: "OK") == "NO RIDERS")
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
        #expect(LockedCardText.riders(3) == "3 RIDERS" && LockedCardText.riders(1) == "1 RIDER")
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
        #expect(LockedCardText.endedLine(left.content) == "YOU LEFT · \(at)")
        #expect(LockedCardText.endedLine(left.content, island: true) == "YOU LEFT · \(at) · LOOP SAVED")
    }

    @Test func islandShortWords() {
        #expect(LockedCardText.islandCallSign("MARA") == "MARA")
        #expect(LockedCardText.islandCallSign("PRAJWAL") == "RX")
        #expect(LockedCardText.islandUrgentKey("HAZARD") == "HAZ")
    }
}
