import Foundation
import Testing
@testable import EntercomCore

/// M4 locked spec §6: while the phone sleeps between Bluetooth wakes the
/// presence timer sleeps too; `tickPresenceIfDue` (and every transport
/// event, with the timer on) keeps our presence on the neighbours' cadence,
/// at most once per interval however many wakes.
@Suite struct PresenceWakeTests {
    static let link = LinkID("L1")

    static func rig(clock: ManualClock, timer: Bool) async -> (ScriptedTransport, Messenger) {
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: { clock.now }, wallClockMillis: { clock.wallMillis },
            relayDelay: { .zero }, linkUpPresenceDelay: .zero, runsPresenceTimer: timer, helloRetry: nil
        )
        _ = EventRecorder(m.events)
        Task { await m.run() }
        t.emit(.linkUp(LinkInfo(id: link, capabilities: MessengerTests.caps, peer: NodeID(2))))
        _ = await idle(m) { t.emittedFrames }
        return (t, m)
    }

    static func presences(_ t: ScriptedTransport) -> Int {
        t.sent.filter { (try? Envelope.decode($0.frame))?.type == .presence }.count
    }

    /// Waits until `t` has sent `count` presences (2 s at most).
    static func waitForPresences(_ t: ScriptedTransport, _ count: Int) async -> Bool {
        for _ in 0..<200 {
            if presences(t) >= count { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return presences(t) >= count
    }

    @Test func atMostOnePresencePerIntervalHoweverManyWakes() async {
        let clock = ManualClock()
        let (t, m) = await Self.rig(clock: clock, timer: false)
        let before = Self.presences(t)
        // The interval started when the messenger did: not due yet.
        #expect(await !m.tickPresenceIfDue())
        clock.advance(by: 3)
        for _ in 0..<5 { #expect(await !m.tickPresenceIfDue()) }
        clock.advance(by: 7)
        #expect(await m.tickPresenceIfDue())
        for _ in 0..<5 { #expect(await !m.tickPresenceIfDue()) }
        #expect(Self.presences(t) == before + 1)
        // A long sleep (phone locked, no wakes): one presence on the next wake.
        clock.advance(by: 300)
        #expect(await m.tickPresenceIfDue())
        #expect(await !m.tickPresenceIfDue())
        #expect(Self.presences(t) == before + 2)
    }

    @Test func aRegularTickResetsTheInterval() async {
        let clock = ManualClock()
        let (t, m) = await Self.rig(clock: clock, timer: false)
        clock.advance(by: 9)
        await m.tickPresence()
        clock.advance(by: 9)
        #expect(await !m.tickPresenceIfDue())
        clock.advance(by: 1)
        #expect(await m.tickPresenceIfDue())
        _ = t
    }

    @Test func aWallClockGoingBackIsDue() async {
        let clock = ManualClock()
        let (_, m) = await Self.rig(clock: clock, timer: false)
        clock.advance(by: 20)
        await m.tickPresence()
        clock.advance(by: -15)
        #expect(await m.tickPresenceIfDue())
    }

    /// With the timer on (the app), any inbound frame is a wake: the first
    /// one after the interval sends a presence, the rest don't.
    @Test func inboundFramesAreWakesWhenTheTimerRuns() async throws {
        let clock = ManualClock()
        let (t, m) = await Self.rig(clock: clock, timer: true)
        let before = Self.presences(t)
        t.emit(.frame(Self.link, try MessengerTests.frame(msgId: 900, sender: 2)))
        _ = await idle(m) { t.emittedFrames }
        #expect(Self.presences(t) == before)
        clock.advance(by: 11)
        for id in UInt64(901)...905 {
            t.emit(.frame(Self.link, try MessengerTests.frame(msgId: id, sender: 2)))
        }
        _ = await idle(m) { t.emittedFrames }
        #expect(await Self.waitForPresences(t, before + 1))
        try? await Task.sleep(for: .milliseconds(50))
        #expect(Self.presences(t) == before + 1)
    }
}
