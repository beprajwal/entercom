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
/// - Updated from the reducer, at most twice a second; alert expansions for
///   going on air, an urgent key received, and the end.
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
    private var throttle = UpdateThrottle()
    private var pending: Task<Void, Never>?
    private var renewTimer: Task<Void, Never>?
    /// The rider swiped the card away: not requested again until the next
    /// loop goes on air.
    private var dismissed = false
    /// `LOCK SCREEN CARD OFF IN SETTINGS`, once per loop activation.
    private var notedOff = false
    /// A request failed (iOS starts cards only from the foreground): not
    /// retried on every content change, only by `renewIfNeeded`.
    private var requestFailed = false

    private static let startsKey = "lockedActivityStarted"
    private static let silence = "OnAirSilence.caf"

    // MARK: - From the app

    /// A loop went on air (or its radios were rebuilt).
    func onAir(_ info: OnAirInfo, enabled: Bool) {
        self.enabled = enabled
        if info.activityKey == self.info?.activityKey, activity != nil { return }
        self.info = info
        dismissed = false
        notedOff = false
        requestFailed = false
        latest = nil
        shown = nil
        throttle = UpdateThrottle()
        pending?.cancel()
        activity = nil
        // A relaunch: adopt the running activity for this key; anything
        // else (another loop's, a stale one) goes now.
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
        guard let activity else {
            if enabled, !dismissed, !requestFailed { request(content) }
            return
        }
        let delay = throttle.delay(now: Date())
        guard delay > 0 else { return push(content, to: activity) }
        guard pending == nil else { return } // the pending push sends `latest`
        pending = Task { [weak self] in
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, let self else { return }
            self.pending = nil
            if let latest = self.latest, let activity = self.activity, latest.mode != .ended {
                self.push(latest, to: activity)
            }
        }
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
        }
    }

    /// No loop on air after a launch: no card.
    func endAll() {
        info = nil
        activity = nil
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
            throttle.sent(at: now)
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

    private func push(_ content: OnAirContent, to activity: OnAirActivity, alert forced: LockedAlert? = nil) {
        var alert = forced ?? LockedAlert.between(shown, content)
        if case .onAir? = alert, forced == nil {
            // Already announced for this loop (a radio rebuild re-announces).
            if announcedKey == info?.activityKey { alert = nil } else { announcedKey = info?.activityKey }
        }
        shown = content
        throttle.sent(at: Date())
        let state = ActivityContent(
            state: content, staleDate: ActivityRenewal.staleDate(startedAt: startedAt ?? Date())
        )
        let config = alert.map { Self.configuration($0, loopName: info?.loopName ?? "") }
        let handle = Handle(activity)
        Task { await Self.update(handle, state, alert: config) }
    }

    /// LA-11: the final state with its alert, cleared in 10 min.
    private func finish(_ content: OnAirContent) {
        pending?.cancel()
        pending = nil
        renewTimer?.cancel()
        defer {
            info = nil
            startedAt = nil
        }
        guard let activity else { return }
        self.activity = nil
        let loopName = info?.loopName ?? ""
        let state = ActivityContent(state: content, staleDate: nil)
        let config = Self.configuration(.ended(by: content.endedBy), loopName: loopName)
        let until = Date().addingTimeInterval(LockedCardText.endedDismissal)
        let handle = Handle(activity)
        Task {
            await Self.update(handle, state, alert: config)
            await Self.end(handle, state, policy: .after(until))
        }
    }

    private func end(_ activity: OnAirActivity, content: OnAirContent?, policy: ActivityUIDismissalPolicy) {
        let state = content.map { ActivityContent(state: $0, staleDate: nil) }
        let handle = Handle(activity)
        Task { await Self.end(handle, state, policy: policy) }
    }

    /// ActivityKit's `Activity` is safe to call from any thread but isn't
    /// marked `Sendable`; its async `update` / `end` run off the main actor
    /// from these nonisolated functions, which get it in this box.
    private struct Handle: @unchecked Sendable {
        let activity: OnAirActivity
        init(_ activity: OnAirActivity) { self.activity = activity }
    }

    private nonisolated static func update(
        _ handle: Handle, _ state: ActivityContent<OnAirContent>, alert: AlertConfiguration?
    ) async {
        await handle.activity.update(state, alertConfiguration: alert)
    }

    private nonisolated static func end(
        _ handle: Handle, _ state: ActivityContent<OnAirContent>?, policy: ActivityUIDismissalPolicy
    ) async {
        await handle.activity.end(state, dismissalPolicy: policy)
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
