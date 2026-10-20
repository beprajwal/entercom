import Foundation
import Testing
@testable import EntercomLocked

/// M4 locked spec §7.1 / §9: every card state from events.
@Suite struct LockedTalkStateTests {
    static let t0 = Date(timeIntervalSince1970: 1_800_000_000)
    static func at(_ s: TimeInterval) -> Date { t0.addingTimeInterval(s) }

    static let keys = [
        LockedKey(index: 0, label: "STOPPING", urgent: false),
        LockedKey(index: 1, label: "REGROUP", urgent: false),
        LockedKey(index: 2, label: "HAZARD", urgent: true),
        LockedKey(index: 3, label: "FUEL", urgent: false),
        LockedKey(index: 4, label: "POLICE", urgent: true),
        LockedKey(index: 5, label: "OK", urgent: false),
    ]

    /// On air over AUTO with two riders, one linked, 4 bars.
    static func onAir() -> LockedTalkState {
        var s = LockedTalkState()
        s.apply(.onAir(radio: "AUTO", keys: keys, at: t0))
        s.apply(.link(peers: 1, riders: 2, bars: 4))
        return s
    }

    @Test func cardKeysAreTheUrgentOneThenOneMore() {
        #expect(LockedTalkState.cardKeys(Self.keys).map(\.label) == ["HAZARD", "STOPPING"])
        // No urgent key: the first two.
        let calm = Self.keys.map { LockedKey(index: $0.index, label: $0.label, urgent: false) }
        #expect(LockedTalkState.cardKeys(calm).map(\.label) == ["STOPPING", "REGROUP"])
        // Only one key, and it is urgent.
        #expect(LockedTalkState.cardKeys([Self.keys[2]]).map(\.label) == ["HAZARD"])
        #expect(LockedTalkState.cardKeys([]).isEmpty)
    }

    @Test func la1IdleOnAir() {
        let c = Self.onAir().content
        #expect(c.mode == .idle)
        #expect(c.controls == .all)
        #expect(c.riders == 2 && c.bars == 4 && c.radio == "AUTO")
        #expect(c.mic == .off)
        #expect(c.keys.map(\.index) == [2, 0])
        #expect(c.line == nil)
    }

    @Test func la7NoPeersBeforeAnyLinkAndWhenLinksGo() {
        var s = LockedTalkState()
        s.apply(.onAir(radio: "BLE", keys: Self.keys, at: Self.t0))
        #expect(s.content.mode == .noPeers)
        #expect(s.content.controls == .dimmed)
        s.apply(.link(peers: 1, riders: 1, bars: 3))
        #expect(s.content.mode == .idle)
        s.apply(.link(peers: 0, riders: 1, bars: 1)) // roster still lists the rider
        #expect(s.content.mode == .noPeers)
        #expect(s.content.riders == 1)
    }

    @Test func barsAndCountsAreClamped() {
        var s = Self.onAir()
        s.apply(.link(peers: 2, riders: -1, bars: 9))
        #expect(s.content.bars == 4 && s.content.riders == 0)
        s.apply(.link(peers: 2, riders: 1, bars: -3))
        #expect(s.content.bars == 0)
    }

    @Test func la2TalkingThenLa3SendingThenTheClipLine() {
        var s = Self.onAir()
        s.apply(.mic(.standby))
        s.apply(.talkBegan(at: Self.at(1)))
        var c = s.content
        #expect(c.mode == .talking)
        #expect(c.controls == .stopOnly)
        #expect(c.talkSince == Self.at(1))
        #expect(c.talkUntil == Self.at(11)) // the 10 s cap
        s.apply(.talkEnded(at: Self.at(5.2)))
        c = s.content
        #expect(c.mode == .sending)
        #expect(c.controls == .dimmed)
        #expect(abs((c.sendingSeconds ?? 0) - 4.2) < 0.001)
        #expect(c.talkSince == nil)
        s.apply(.clipSent(seconds: 4.2, delivered: 2, attempted: 2, at: Self.at(6)))
        c = s.content
        #expect(c.mode == .idle)
        #expect(c.line == LockedLine("YOU · 4.2 S CLIP", at: Self.at(6)))
    }

    @Test func sendingSecondsAreCappedAndAStrayEndIsIgnored() {
        var s = Self.onAir()
        s.apply(.talkEnded(at: Self.at(3))) // not talking
        #expect(s.content.mode == .idle)
        s.apply(.talkBegan(at: Self.at(0)))
        s.apply(.talkEnded(at: Self.at(12)))
        #expect(s.content.sendingSeconds == 10)
    }

    @Test func aPartialAndAFailedClip() {
        var s = Self.onAir()
        s.apply(.clipSent(seconds: 2, delivered: 1, attempted: 2, at: Self.at(1)))
        #expect(s.content.line?.text == "YOU · 2.0 S CLIP · 1/2")
        #expect(s.content.line?.tone == .normal)
        // LA-6.
        s.apply(.clipSent(seconds: 2, delivered: 0, attempted: 2, at: Self.at(2)))
        #expect(s.content.line == LockedLine("YOU · CLIP NOT DELIVERED", tone: .error, at: Self.at(2)))
        #expect(s.content.mode == .idle)
    }

    @Test func aDiscardedTapGoesBackToIdleWithoutALine() {
        var s = Self.onAir()
        s.apply(.talkBegan(at: Self.at(0)))
        s.apply(.talkEnded(at: Self.at(0.1)))
        s.apply(.talkDiscarded)
        #expect(s.content.mode == .idle)
        #expect(s.content.line == nil)
    }

    @Test func la4ReceivingAClipAndPresets() {
        var s = Self.onAir()
        s.apply(.received(from: "MARA", what: .clip(seconds: 3.1), at: Self.at(1)))
        var c = s.content
        #expect(c.mode == .receiving)
        #expect(c.controls == .all) // TALK stays enabled
        #expect(c.speaker == "MARA" && !c.speakerUrgent)
        #expect(c.line?.text == "MARA · 3.1 S CLIP")
        s.apply(.received(from: "MARA", what: .preset(label: "HAZARD", urgent: true, caughtUp: false), at: Self.at(2)))
        c = s.content
        #expect(c.speakerUrgent)
        #expect(c.line == LockedLine("MARA · HAZARD", tone: .urgent, at: Self.at(2)))
        s.apply(.playbackIdle)
        #expect(s.content.mode == .idle)
        #expect(s.content.speaker == nil)
        #expect(s.content.line?.text == "MARA · HAZARD") // the line stays
    }

    @Test func la10CaughtUp() {
        var s = Self.onAir()
        s.apply(.received(from: "MARA", what: .preset(label: "REGROUP", urgent: false, caughtUp: true), at: Self.at(1)))
        #expect(s.content.line?.text == "MARA · CAUGHT UP · REGROUP")
    }

    @Test func la5PresetDeliveryTicks() {
        var s = Self.onAir()
        s.apply(.presetSent(msgId: 7, label: "HAZARD", urgent: true, delivered: 1, attempted: 1, at: Self.at(1)))
        #expect(s.content.line == LockedLine("YOU · HAZARD", tone: .urgent, at: Self.at(1)))
        s.apply(.delivery(msgId: 7, acked: 1, expected: 3))
        #expect(s.content.line?.text == "YOU · HAZARD · ✓1/3")
        s.apply(.delivery(msgId: 99, acked: 3, expected: 3)) // another message
        #expect(s.content.line?.text == "YOU · HAZARD · ✓1/3")
        s.apply(.delivery(msgId: 7, acked: 3, expected: 3))
        #expect(s.content.line?.text == "YOU · HAZARD · ✓3/3")
        #expect(s.content.line?.at == Self.at(1))
        // NO MEMBERS when nobody was expected to ACK.
        s.apply(.presetSent(msgId: 8, label: "OK", urgent: false, delivered: 1, attempted: 1, at: Self.at(2)))
        s.apply(.delivery(msgId: 8, acked: 0, expected: 0))
        #expect(s.content.line == LockedLine("YOU · OK · NO MEMBERS", at: Self.at(2)))
    }

    @Test func aDeliveryBeforeTheSendReturnedIsApplied() {
        var s = Self.onAir()
        s.apply(.delivery(msgId: 7, acked: 2, expected: 3))
        s.apply(.presetSent(msgId: 7, label: "REGROUP", urgent: false, delivered: 2, attempted: 2, at: Self.at(1)))
        #expect(s.content.line?.text == "YOU · REGROUP · ✓2/3")
    }

    @Test func aDeliveryForALineReplacedMeanwhileIsDropped() {
        var s = Self.onAir()
        s.apply(.presetSent(msgId: 7, label: "REGROUP", urgent: false, delivered: 1, attempted: 1, at: Self.at(1)))
        s.apply(.received(from: "MARA", what: .clip(seconds: 1), at: Self.at(2)))
        s.apply(.delivery(msgId: 7, acked: 1, expected: 1))
        #expect(s.content.line?.text == "MARA · 1.0 S CLIP")
    }

    @Test func earlyDeliveriesAreBounded() {
        var s = Self.onAir()
        for id in UInt64(0)..<40 { s.apply(.delivery(msgId: id, acked: 1, expected: 1)) }
        // The oldest were dropped: its send shows no ticks.
        s.apply(.presetSent(msgId: 0, label: "OK", urgent: false, delivered: 1, attempted: 1, at: Self.at(1)))
        #expect(s.content.line?.text == "YOU · OK")
        s.apply(.presetSent(msgId: 39, label: "OK", urgent: false, delivered: 1, attempted: 1, at: Self.at(2)))
        #expect(s.content.line?.text == "YOU · OK · ✓1/1")
    }

    @Test func aPresetNotDelivered() {
        var s = Self.onAir()
        s.apply(.presetSent(msgId: 7, label: "HAZARD", urgent: true, delivered: 0, attempted: 2, at: Self.at(1)))
        #expect(s.content.line == LockedLine("YOU · HAZARD · NOT DELIVERED", tone: .error, at: Self.at(1)))
        s.apply(.delivery(msgId: 7, acked: 1, expected: 1))
        #expect(s.content.line?.text == "YOU · HAZARD · NOT DELIVERED")
        s.apply(.presetSent(msgId: 8, label: "OK", urgent: false, delivered: 1, attempted: 2, at: Self.at(2)))
        #expect(s.content.line?.text == "YOU · OK · 1/2")
    }

    @Test func la8MicTags() {
        var s = Self.onAir()
        s.apply(.mic(.standby))
        #expect(s.content.mic == .standby)
        s.apply(.mic(.wake))
        #expect(s.content.mic == .wake)
    }

    @Test func la9NeedsUnlockUntilTheAppOpensOrAMicIsUp() {
        var s = Self.onAir()
        s.apply(.needsUnlock(at: Self.at(1)))
        var c = s.content
        #expect(c.mode == .needsUnlock)
        #expect(c.controls == .talkOpensApp)
        // LA-9: amber, no time stamp (an instruction, not traffic).
        #expect(c.line == LockedLine("UNLOCK TO TALK · FACE ID OPENS THE APP", at: Self.at(1), stamped: false))
        s.apply(.unlocked)
        #expect(s.content.mode == .idle)
        s.apply(.needsUnlock(at: Self.at(2)))
        s.apply(.mic(.standby))
        #expect(s.content.mode == .idle)
        s.apply(.needsUnlock(at: Self.at(3)))
        s.apply(.talkBegan(at: Self.at(4)))
        c = s.content
        #expect(c.mode == .talking)
    }

    @Test func needsUnlockWinsOverNoPeersAndReceiving() {
        var s = Self.onAir()
        s.apply(.received(from: "MARA", what: .clip(seconds: 1), at: Self.at(1)))
        s.apply(.needsUnlock(at: Self.at(2)))
        #expect(s.content.mode == .needsUnlock)
        s.apply(.link(peers: 0, riders: 0, bars: 0))
        #expect(s.content.mode == .needsUnlock)
        s.apply(.unlocked)
        #expect(s.content.mode == .noPeers) // no peers wins over receiving
    }

    @Test func talkingWinsOverReceivingAndNoPeers() {
        var s = Self.onAir()
        s.apply(.received(from: "MARA", what: .clip(seconds: 1), at: Self.at(1)))
        s.apply(.talkBegan(at: Self.at(2)))
        #expect(s.content.mode == .talking)
        s.apply(.link(peers: 0, riders: 0, bars: 0))
        #expect(s.content.mode == .talking)
    }

    @Test func refusals() {
        var s = Self.onAir()
        s.apply(.refused(.noRiders, at: Self.at(1)))
        #expect(s.content.line == LockedLine("NO MEMBERS", tone: .error, at: Self.at(1)))
        s.apply(.refused(.micError, at: Self.at(2)))
        #expect(s.content.line?.text == "MIC ERROR")
        s.apply(.refused(.loopNotReady, at: Self.at(3)))
        #expect(s.content.line?.text == "LOOP NOT READY · OPEN ENTERCOM")
        #expect(s.content.mode == .idle)
    }

    @Test func keysAndRadioFollowEdits() {
        var s = Self.onAir()
        s.apply(.keys([LockedKey(index: 0, label: "WAIT", urgent: false), LockedKey(index: 1, label: "SOS", urgent: true)]))
        #expect(s.content.keys.map(\.label) == ["SOS", "WAIT"])
        s.apply(.radio("BLE"))
        #expect(s.content.radio == "BLE")
    }

    @Test func la11EndedIsFinal() {
        var s = Self.onAir()
        s.apply(.talkBegan(at: Self.at(1)))
        s.apply(.ended(by: "ANA", at: Self.at(2)))
        var c = s.content
        #expect(c.mode == .ended)
        #expect(c.controls == .none)
        #expect(c.keys.isEmpty && c.speaker == nil && c.talkSince == nil)
        #expect(c.endedBy == "ANA" && c.endedAt == Self.at(2))
        #expect(c.line?.text == "ENDED BY ANA")
        #expect(s.isEnded)
        // Nothing moves it any more — not even a new on-air (that's a new activity).
        s.apply(.received(from: "MARA", what: .clip(seconds: 1), at: Self.at(3)))
        s.apply(.onAir(radio: "BLE", keys: Self.keys, at: Self.at(4)))
        #expect(s.content == c)

        var left = Self.onAir()
        left.apply(.ended(by: nil, at: Self.at(5)))
        c = left.content
        #expect(c.endedBy == nil)
        #expect(c.line?.text == "YOU LEFT")
    }

    @Test func goingOnAirAgainStartsClean() {
        var s = Self.onAir()
        s.apply(.received(from: "MARA", what: .clip(seconds: 1), at: Self.at(1)))
        s.apply(.mic(.wake))
        s.apply(.onAir(radio: "MPC", keys: Self.keys, at: Self.at(2)))
        let c = s.content
        #expect(c.mode == .noPeers && c.line == nil && c.mic == .off && c.radio == "MPC")
    }

    @Test func contentAndInfoFitInFourKilobytes() throws {
        // The longest loop name (32 bytes), six 16-byte labels (the card
        // carries two), long call signs, every optional set.
        let info = OnAirInfo(activityKey: UUID().uuidString, loopName: String(repeating: "W", count: 32),
                             template: "RIDE")
        let label = String(repeating: "M", count: 16)
        var s = LockedTalkState()
        s.apply(.onAir(radio: "AUTO", keys: (0..<6).map { LockedKey(index: $0, label: label, urgent: $0 == 5) }, at: Self.t0))
        s.apply(.link(peers: 8, riders: 32, bars: 4))
        s.apply(.mic(.standby))
        s.apply(.riderNames((0..<32).map { _ in String(repeating: "N", count: 32) }))
        s.apply(.received(from: String(repeating: "Q", count: 32),
                          what: .preset(label: label, urgent: true, caughtUp: true), at: Self.t0))
        s.apply(.talkBegan(at: Self.t0))
        s.apply(.talkEnded(at: Self.at(9.99)))
        let encoder = JSONEncoder()
        let bytes = try encoder.encode(info).count + encoder.encode(s.content).count
        #expect(bytes < 4_096)
        // And with headroom: the payload is a few hundred bytes.
        #expect(bytes < 1_024)
        // Round trip.
        let back = try JSONDecoder().decode(OnAirContent.self, from: encoder.encode(s.content))
        #expect(back == s.content)
    }

    @Test func goingOnAirAnnouncesOnceUntilAnnounced() {
        var s = Self.onAir()
        #expect(s.content.announceAt == Self.t0 && s.content.announce)
        s.apply(.announced)
        #expect(!s.content.announce)
        s.apply(.ended(by: nil, at: Self.at(1)))
        #expect(!s.content.announce)
    }

    @Test func riderNamesAreFewAndShort() {
        var s = Self.onAir()
        s.apply(.riderNames(["MARA", "JO", "DAWA", "PRAJWALRAJBASNET", "EXTRA"]))
        #expect(s.content.names == ["MARA", "JO", "DAWA", "PRAJWALRAJ"])
        s.apply(.ended(by: nil, at: Self.at(1)))
        #expect(s.content.names.isEmpty)
    }

    @Test func aReceivedPresetCarriesItsKey() {
        var s = Self.onAir()
        s.apply(.received(from: "DAWA", what: .preset(label: "HAZARD", urgent: true, caughtUp: false), at: Self.at(1)))
        #expect(s.content.speakerKey == "HAZARD" && s.content.speakerUrgent)
        s.apply(.received(from: "MARA", what: .clip(seconds: 2), at: Self.at(2)))
        #expect(s.content.speakerKey == nil && !s.content.speakerUrgent)
    }

    @Test func theActivityGoesStaleBeforeEightHours() {
        #expect(LockedTalkState.activityLifetime < 8 * 3600)
        #expect(LockedTalkState.activityLifetime > 7.5 * 3600)
    }
}
