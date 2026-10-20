#if os(iOS)
import AppIntents
import EntercomLocked
import Foundation
import WidgetKit

// The lock-screen surfaces' intents (M4 locked spec §4.1, §4.4). This file
// is in both the app and the widget extension: the extension's buttons and
// controls name the types, and the `LiveActivityIntent` ones are performed
// in the app's process (launched in the background if needed), where
// `LockedIntentRouter.actions` is the app. `perform()` is main-actor
// isolated, so the hop to the main actor is the system's, not a closure's.

/// The card's TALK (`start`) and STOP (`!start`), with MIC STANDBY or
/// WAKE on: never a blind toggle, so a STOP that arrives after the 10 s cap
/// already sent the clip, or a second TALK, does nothing. `activityKey` is
/// the card's: a tap from an older card or another loop's is refused.
struct TalkIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Talk"
    static let description = IntentDescription("Tap to talk to the loop on air. Tap again to send. Sends at 10 s.")
    static let isDiscoverable = false

    @Parameter(title: "Start")
    var start: Bool

    @Parameter(title: "Card")
    var activityKey: String

    init() {}

    init(start: Bool, activityKey: String) {
        self.start = start
        self.activityKey = activityKey
    }

    @MainActor
    func perform() async throws -> some IntentResult {
        _ = await LockedIntentRouter.setTalking(start, activityKey: activityKey)
        LockedControls.reload()
        return .result()
    }
}

/// C-1, the TALK control: on = a clip is being cut.
struct TalkToggleIntent: SetValueIntent, LiveActivityIntent {
    static let title: LocalizedStringResource = "Talk"
    static let isDiscoverable = false

    @Parameter(title: "Talking")
    var value: Bool

    init() {}

    @MainActor
    func perform() async throws -> some IntentResult {
        // NO LOOP: nothing to do but show the state again.
        _ = await LockedIntentRouter.setTalking(value)
        LockedControls.reload()
        return .result()
    }
}

/// A preset key, by its label and urgency: the card's two keys (`fallback`
/// off: a key that was edited away is a stale tap) and C-2 (`fallback` on:
/// the loop's urgent key stands in, and the control says so). An empty
/// label is the loop's urgent key. Returns after the broadcast, so the BLE
/// send completes.
struct SendKeyIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Send a Key"
    static let isDiscoverable = false

    @Parameter(title: "Key")
    var label: String

    @Parameter(title: "Urgent")
    var urgent: Bool

    @Parameter(title: "Fall back to the urgent key")
    var fallback: Bool

    @Parameter(title: "Card")
    var activityKey: String

    init() {}

    init(label: String, urgent: Bool, fallback: Bool, activityKey: String) {
        self.label = label
        self.urgent = urgent
        self.fallback = fallback
        self.activityKey = activityKey
    }

    @MainActor
    func perform() async throws -> some IntentResult {
        let ref = label.isEmpty ? nil : PresetKeyRef(label: label, urgent: urgent)
        _ = await LockedIntentRouter.sendKey(ref, fallback: fallback, activityKey: activityKey)
        LockedControls.reload()
        return .result()
    }
}

/// UNLOCK TO TALK (standby off) and OPEN ENTERCOM (LA-12): opens the app
/// after Face ID and does nothing else — no clip, no sound.
struct OpenEntercomIntent: AppIntent {
    static let title: LocalizedStringResource = "Open Entercom"
    static let isDiscoverable = false
    static let openAppWhenRun = true

    init() {}

    @MainActor
    func perform() async throws -> some IntentResult { .result() }
}

enum LockedControls {
    static let talkKind = "com.beprajwal.entercom.talk"
    static let keyKind = "com.beprajwal.entercom.key"

    /// The controls read `ControlState` again.
    static func reload() {
        if #available(iOS 18, *) { ControlCenter.shared.reloadAllControls() }
    }
}

// MARK: - C-2's key picker

/// One of the loop's keys, as the SEND A KEY control's configuration holds
/// it: its label and urgency live in the ID (`PresetKeyRef`), so the
/// control still knows which key it meant after a key edit or a loop
/// switch, and never sends a key by its position.
struct PresetKeyEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Key"
    static let defaultQuery = PresetKeyQuery()

    var id: String
    var ref: PresetKeyRef

    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(ref.label)") }

    init(_ ref: PresetKeyRef) {
        id = ref.id
        self.ref = ref
    }
}

struct PresetKeyQuery: EntityQuery {
    init() {}

    /// Whatever was configured, even a key the loop no longer has.
    func entities(for identifiers: [String]) async throws -> [PresetKeyEntity] {
        identifiers.compactMap(PresetKeyRef.init(id:)).map(PresetKeyEntity.init)
    }

    /// The loop on air's keys; with none, a section that says why.
    func suggestedEntities() async throws -> IntentItemCollection<PresetKeyEntity> {
        let state = ControlStateStore().load()
        guard let loopName = state.loopName, !state.keys.isEmpty else {
            return IntentItemCollection(sections: [
                IntentItemSection("NO LOOP ON AIR · PUT A LOOP ON AIR IN ENTERCOM TO PICK ONE OF ITS KEYS",
                                  items: [PresetKeyEntity]()),
            ])
        }
        return IntentItemCollection(promptLabel: "KEY", sections: [
            IntentItemSection("\(loopName)", items: state.keys.map { PresetKeyEntity(PresetKeyRef($0)) }),
        ])
    }

    /// The urgent key by default (LK4).
    func defaultResult() async -> PresetKeyEntity? {
        ControlState.defaultKey(ControlStateStore().load().keys).map { PresetKeyEntity(PresetKeyRef($0)) }
    }
}

@available(iOS 18, *)
struct PresetControlConfiguration: ControlConfigurationIntent {
    static let title: LocalizedStringResource = "Send a Key"
    static let isDiscoverable = false

    @Parameter(title: "Key")
    var key: PresetKeyEntity?

    init() {}
}
#endif
