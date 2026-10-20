import AppIntents
import EntercomLocked
import SwiftUI
import WidgetKit

// The Controls (M4 locked spec §4.4, LK4 C-1…C-3): Lock Screen corners,
// Control Center and the Action Button. They run without unlocking — the
// pocket path. Their values come from `ControlState` in the App Group; the
// intents run in the app's process (`LiveActivityIntent`). System shape and
// glass: we set the title, value, SF Symbol and the orange tint when on.

/// C-1: TALK. Off: `mic`, TALK, the loop's name; on: `mic.fill` orange,
/// ON AIR, the seconds left; no loop: TALK, NO LOOP.
@available(iOS 18, *)
struct TalkControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: LockedControls.talkKind, provider: TalkControlProvider()) { state in
            ControlWidgetToggle(isOn: state.talking, action: TalkToggleIntent()) {
                Text(state.talking ? "ON AIR" : "TALK")
            } valueLabel: { isOn in
                if isOn, let until = state.talkUntil, until > Date() {
                    Label {
                        Text(timerInterval: Date()...until, countsDown: true, showsHours: false)
                    } icon: {
                        Image(systemName: "mic.fill")
                    }
                } else {
                    Label(state.talkValue, systemImage: isOn ? "mic.fill" : "mic")
                }
            }
            .tint(LockedPalette.orange)
        }
        .displayName("TALK")
        .description("Tap to talk to the loop on air. Tap again to send. Sends at 10 s.")
    }
}

@available(iOS 18, *)
struct TalkControlProvider: ControlValueProvider {
    /// C-3's gallery preview: off, SUNDAY RIDE.
    var previewValue: ControlState { ControlState(loopName: "SUNDAY RIDE") }

    func currentValue() async throws -> ControlState { ControlStateStore().load() }
}

/// C-2: one of the loop's keys (the urgent one unless the rider picks
/// another): `exclamationmark.triangle` for an urgent key, `text.bubble`
/// otherwise; its label; the loop's name, `SENT ✓1/3` briefly, NO LOOP.
@available(iOS 18, *)
struct PresetControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        AppIntentControlConfiguration(kind: LockedControls.keyKind, provider: PresetControlProvider()) { value in
            ControlWidgetButton(action: SendKeyIntent(keyIndex: value.index ?? 0)) {
                Label {
                    Text(value.label)
                    Text(value.value)
                } icon: {
                    Image(systemName: value.urgent ? "exclamationmark.triangle" : "text.bubble")
                }
            } actionLabel: { _ in
                Label(value.label, systemImage: value.urgent ? "exclamationmark.triangle.fill" : "text.bubble.fill")
            }
            .tint(LockedPalette.orange)
        }
        .displayName("SEND A KEY")
        .description("Sends one of the loop's keys. Pick which; the urgent key by default.")
    }
}

@available(iOS 18, *)
struct PresetControlValue: Sendable {
    /// The key's index in the loop's six; nil with no loop.
    var index: Int?
    var label: String
    var urgent: Bool
    var value: String
}

@available(iOS 18, *)
struct PresetControlProvider: AppIntentControlValueProvider {
    /// C-3's gallery preview: HAZARD, SUNDAY RIDE.
    func previewValue(configuration: PresetControlConfiguration) -> PresetControlValue {
        PresetControlValue(index: configuration.key?.id, label: configuration.key?.label ?? "HAZARD",
                           urgent: configuration.key?.urgent ?? true, value: "SUNDAY RIDE")
    }

    func currentValue(configuration: PresetControlConfiguration) async throws -> PresetControlValue {
        let state = ControlStateStore().load()
        guard let key = state.key(at: configuration.key?.id) else {
            // NO LOOP: the configured key's label if we know it.
            return PresetControlValue(index: configuration.key?.id, label: configuration.key?.label ?? "KEY",
                                      urgent: configuration.key?.urgent ?? true, value: ControlState.noLoopValue)
        }
        let shown = state.keyValue(index: key.index, now: Date())
        return PresetControlValue(index: key.index, label: key.label, urgent: key.urgent, value: shown.text)
    }
}
