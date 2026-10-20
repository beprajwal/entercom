import EntercomCore
import EntercomLocked
import Foundation
#if os(iOS)
import ActivityKit
import UIKit
import WidgetKit
#endif

#if os(iOS)
/// The lock-screen card and the Dynamic Island (M4 locked spec §4.3, LK1–LK3):
/// one Live Activity per loop on air, standby or not, while LOCK SCREEN
/// CARD is on.
///
/// - Requested by the first content of a loop going on air; one still
///   running for the same activity key (a relaunch) is adopted, any other
///   ended at once (a switch: no alert, the new loop takes over).
/// - Updated from the reducer, at most twice a second (`CoalescingFeed`);
///   alert expansions for going on air, an urgent key received, and the end.
/// - Every ActivityKit call goes through one queue (`ops`), in order: an
///   update can't land after the final end.
/// - Ended with the final state (LA-11) when the loop is left or ended,
///   cleared from the Lock Screen 10 min later.
/// - Renewed before iOS's 8 h limit: on a timer, on the next foreground and
///   on the next lock-screen intent (whichever may start one).
@MainActor
final class LockedCard {
    /// Writes a line on the Talk LCD (`LOCK SCREEN CARD …`), urgent or not.
    var log: (String, Bool) -> Void = { _, _ in }

    private typealias OnAirActivity = Activity<OnAirAttributes>

    /// The loop on air the card is for; nil: none.
    private var info: OnAirInfo?
    private var enabled = true
    private var activity: OnAirActivity?
    private var startedAt: Date?
    /// The newest content, and what the activity shows.
    private var latest: OnAirContent?
    private var shown: OnAirContent?
    /// The ON AIR alert was shown for this activity key.
    private var announcedKey: String?
    private var feed: CoalescingFeed<OnAirContent>?
    private var renewTimer: Task<Void, Never>?
    /// The rider swiped the card away: not requested again until another
    /// loop goes on air.
    private var dismissed = false
    /// `LOCK SCREEN CARD OFF IN SETTINGS`, once per loop activation.
    private var notedOff = false
    /// A request failed (iOS starts cards only from the foreground): not
    /// retried on every content change, only by `renewIfNeeded`.
    private var requestFailed = false

    /// ActivityKit calls, performed one at a time by one consumer.
    private let ops: AsyncStream<Op>.Continuation

    private static let startsKey = "lockedActivityStarted"
    private static let silence = "OnAirSilence.caf"

    init() {
        let (stream, ops) = AsyncStream.makeStream(of: Op.self)
        self.ops = ops
        Task {
            for await op in stream { await Self.perform(op) }
        }
        feed = CoalescingFeed { [weak self] content in self?.pushLatest(content) }
    }

    // MARK: - From the app

    /// A loop went on air (or its radios were rebuilt).
    func onAir(_ info: OnAirInfo, enabled: Bool) {
        self.enabled = enabled
        let sameLoop = info.activityKey == self.info?.activityKey
        if sameLoop, activity != nil { return }
        self.info = info
        if !sameLoop {
            // Only another loop clears a swipe-away: a radio rebuild of the
            // same loop doesn't bring a dismissed card back.
            dismissed = false
            notedOff = false
        }
        requestFailed = false
        latest = nil
        shown = nil
        feed?.reset()
        renewTimer?.cancel()
        renewTimer = nil
        startedAt = nil
        activity = nil
        // A relaunch: adopt the running activity for this key; anything
        // else (another loop's, a stale one, any with the card off) goes now.
        for running in OnAirActivity.activities {
            if enabled, running.attributes.info.activityKey == info.activityKey, activity == nil,
               running.activityState == .active || running.activityState == .stale {
                adopt(running)
            } else {
                end(running, content: nil, policy: .immediate)
            }
        }
    }

    /// The reducer's content changed.
    func update(_ content: OnAirContent) {
        guard info != nil else { return }
        latest = content
        if content.mode == .ended { return finish(content) }
        guard activity != nil else {
            if enabled, !dismissed, !requestFailed { request(content) }
            return
        }
        feed?.submit(content)
    }

    /// LOCK SCREEN CARD turned on or off.
    func setEnabled(_ on: Bool, content: OnAirContent) {
        enabled = on
        guard info != nil else { return }
        if on {
            dismissed = false
            notedOff = false
            requestFailed = false
            if activity == nil, content.mode != .ended { request(content) }
        } else if let activity {
            self.activity = nil
            feed?.reset()
            renewTimer?.cancel()
            end(activity, content: nil, policy: .immediate)
        }
    }

    /// The foreground or a lock-screen intent: start a card that ran out or
    /// couldn't start in the background, or renew one near the 8 h limit.
    func renewIfNeeded() {
        guard info != nil, enabled, !dismissed, let latest, latest.mode != .ended else { return }
        requestFailed = false
        guard let activity, let startedAt else { return request(latest) }
        guard ActivityRenewal.isDue(startedAt: startedAt, now: Date()) else { return }
        EntercomLog.lifecycle.notice("lock screen card: renewing before the 8 h limit")
        self.activity = nil
        request(latest)
        if self.activity != nil {
            end(activity, content: nil, policy: .immediate)
        } else {
            // Couldn't start one from here: keep the old card until it runs out.
            self.activity = activity
            self.startedAt = startedAt
        }
    }

    /// No loop on air after a launch: no card.
    func endAll() {
        info = nil
        activity = nil
        feed?.reset()
        renewTimer?.cancel()
        for running in OnAirActivity.activities { end(running, content: nil, policy: .immediate) }
    }

    // MARK: -

    private func request(_ content: OnAirContent) {
        guard let info else { return }
        guard ActivityAuthorizationInfo().areActivitiesEnabled else {
            if !notedOff {
                notedOff = true
                log("LOCK SCREEN CARD OFF IN SETTINGS", false)
            }
            return
        }
        let now = Date()
        do {
            let started = try OnAirActivity.request(
                attributes: OnAirAttributes(info: info),
                content: ActivityContent(state: content, staleDate: ActivityRenewal.staleDate(startedAt: now)),
                pushType: nil
            )
            activity = started
            requestFailed = false
            startedAt = now
            Self.noteStart(now, key: info.activityKey)
            shown = content
            // The request was this content's update: the next one waits
            // out the interval rather than firing right behind it.
            feed?.markSent()
            watch(started)
            armRenewal()
            EntercomLog.lifecycle.notice("lock screen card: started")
            // The ON AIR moment, once per loop on air.
            if content.announce, announcedKey != info.activityKey {
                announcedKey = info.activityKey
                push(content, to: started, alert: .onAir)
            }
        } catch {
            requestFailed = true
            EntercomLog.lifecycle.error("lock screen card: request failed: \(error.localizedDescription, privacy: .public)")
            // From the background this is expected (iOS starts cards only
            // from the foreground); the next foreground retries quietly.
            if UIApplication.shared.applicationState == .active { log("LOCK SCREEN CARD UNAVAILABLE", false) }
        }
    }

    private func adopt(_ running: OnAirActivity) {
        activity = running
        startedAt = Self.start(forKey: running.attributes.info.activityKey) ?? Date()
        announcedKey = running.attributes.info.activityKey
        watch(running)
        armRenewal()
        EntercomLog.lifecycle.notice("lock screen card: adopted after relaunch")
    }

    /// The feed's delivery: the newest content to the current activity.
    private func pushLatest(_ content: OnAirContent) {
        guard let activity, content.mode != .ended else { return }
        push(content, to: activity)
    }

    private func push(_ content: OnAirContent, to activity: OnAirActivity, alert forced: LockedAlert? = nil) {
        var alert = forced ?? LockedAlert.between(shown, content)
        if case .onAir? = alert, forced == nil {
            // Already announced for this loop (a radio rebuild re-announces).
            if announcedKey == info?.activityKey { alert = nil } else { announcedKey = info?.activityKey }
        }
        shown = content
        let state = ActivityContent(
            state: content, staleDate: ActivityRenewal.staleDate(startedAt: startedAt ?? Date())
        )
        let config = alert.map { Self.configuration($0, loopName: info?.loopName ?? "") }
        ops.yield(.update(Handle(activity), state, config))
    }

    /// LA-11: the final state with its alert, cleared in 10 min.
    private func finish(_ content: OnAirContent) {
        feed?.reset()
        renewTimer?.cancel()
        defer {
            info = nil
            startedAt = nil
        }
        guard let activity else { return }
        self.activity = nil
        let state = ActivityContent(state: content, staleDate: nil)
        let config = Self.configuration(.ended(by: content.endedBy), loopName: info?.loopName ?? "")
        let until = Date().addingTimeInterval(LockedCardText.endedDismissal)
        ops.yield(.update(Handle(activity), state, config))
        ops.yield(.end(Handle(activity), state, .after(until)))
    }

    private func end(_ activity: OnAirActivity, content: OnAirContent?, policy: ActivityUIDismissalPolicy) {
        ops.yield(.end(Handle(activity), content.map { ActivityContent(state: $0, staleDate: nil) }, policy))
    }

    /// Notices the card going away under us: run out (8 h) or swiped off.
    private func watch(_ watched: OnAirActivity) {
        let id = watched.id
        Task { [weak self] in
            for await state in watched.activityStateUpdates {
                guard state == .ended || state == .dismissed else { continue }
                self?.gone(id: id)
                return
            }
        }
    }

    private func gone(id: String) {
        guard let activity, activity.id == id else { return }
        self.activity = nil
        feed?.reset()
        guard info != nil, let startedAt else { return }
        if ActivityRenewal.ranOut(startedAt: startedAt, endedAt: Date()) {
            log("LOCK SCREEN CARD EXPIRED · OPEN ONCE", false)
        } else {
            dismissed = true
            EntercomLog.lifecycle.notice("lock screen card: dismissed by the rider")
        }
    }

    /// Tries to renew in the background when it is due (may fail there;
    /// then the next foreground or intent does it).
    private func armRenewal() {
        renewTimer?.cancel()
        guard let startedAt else { return }
        let delay = ActivityRenewal.delay(startedAt: startedAt, now: Date())
        renewTimer = Task { [weak self] in
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled else { return }
            self?.renewIfNeeded()
        }
    }

    private static func configuration(_ alert: LockedAlert, loopName: String) -> AlertConfiguration {
        // No sound of its own: the app plays its earcon (LK3).
        let sound = AlertConfiguration.AlertSound.named(silence)
        return switch alert {
        case .onAir: AlertConfiguration(title: "ON AIR", body: "\(loopName)", sound: sound)
        case .urgent(let who, let key): AlertConfiguration(title: "\(who) · \(key)", body: "\(loopName)", sound: sound)
        case .ended(let by):
            AlertConfiguration(title: by == nil ? "YOU LEFT \(loopName)" : "\(loopName) HAS ENDED",
                               body: by.map { "ENDED BY \($0)" } ?? "YOU LEFT", sound: sound)
        }
    }

    // MARK: - The ActivityKit queue

    /// ActivityKit's `Activity` is safe to call from any thread but isn't
    /// marked `Sendable`; the queue carries it in this box to `perform`,
    /// which runs off the main actor.
    private struct Handle: @unchecked Sendable {
        let activity: OnAirActivity
        init(_ activity: OnAirActivity) { self.activity = activity }
    }

    private enum Op: @unchecked Sendable {
        case update(Handle, ActivityContent<OnAirContent>, AlertConfiguration?)
        case end(Handle, ActivityContent<OnAirContent>?, ActivityUIDismissalPolicy)
    }

    private nonisolated static func perform(_ op: Op) async {
        switch op {
        case .update(let handle, let state, let alert):
            await handle.activity.update(state, alertConfiguration: alert)
        case .end(let handle, let state, let policy):
            await handle.activity.end(state, dismissalPolicy: policy)
        }
    }

    // The start time per activity key, for renewing an adopted card.
    private static func noteStart(_ date: Date, key: String) {
        UserDefaults.standard.set([key: date.timeIntervalSince1970], forKey: startsKey)
    }

    private static func start(forKey key: String) -> Date? {
        guard let stored = UserDefaults.standard.dictionary(forKey: startsKey)?[key] as? Double else { return nil }
        return Date(timeIntervalSince1970: stored)
    }
}

extension AppModel {
    /// The controls read `ControlState` again (iOS 18).
    func reloadControls() {
        if #available(iOS 18, *) { ControlCenter.shared.reloadAllControls() }
    }
}
#else
/// The Mac has no Lock Screen: no card, no controls.
@MainActor
final class LockedCard {
    var log: (String, Bool) -> Void = { _, _ in }
    func onAir(_ info: OnAirInfo, enabled: Bool) {}
    func update(_ content: OnAirContent) {}
    func setEnabled(_ on: Bool, content: OnAirContent) {}
    func renewIfNeeded() {}
    func endAll() {}
}

extension AppModel {
    func reloadControls() {}
}
#endif
