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

/// The card's TALK / STOP (with MIC STANDBY or WAKE on): tap to start a
/// clip, tap again to send it; the 10 s cap sends it too.
struct TalkIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Talk"
    static let description = IntentDescription("Tap to talk to the loop on air. Tap again to send. Sends at 10 s.")
    static let isDiscoverable = false

    init() {}

    @MainActor
    func perform() async throws -> some IntentResult {
        _ = await LockedIntentRouter.talk()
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

/// A preset key: the card's two keys and C-2, by the key's index in the
/// loop's six. Returns after the broadcast, so the BLE send completes.
struct SendKeyIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Send a Key"
    static let isDiscoverable = false

    @Parameter(title: "Key")
    var keyIndex: Int

    init() {}

    init(keyIndex: Int) {
        self.keyIndex = keyIndex
    }

    @MainActor
    func perform() async throws -> some IntentResult {
        _ = await LockedIntentRouter.sendKey(keyIndex)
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

/// One of the loop's six keys, as the PRESET control's configuration
/// offers it (read from the App Group, so it follows key edits).
struct PresetKeyEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Key"
    static let defaultQuery = PresetKeyQuery()

    /// The key's index in the loop's six.
    var id: Int
    var label: String
    var urgent: Bool

    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(label)") }

    init(_ key: LockedKey) {
        id = key.index
        label = key.label
        urgent = key.urgent
    }
}

struct PresetKeyQuery: EntityQuery {
    init() {}

    func entities(for identifiers: [Int]) async throws -> [PresetKeyEntity] {
        ControlStateStore().load().keys.filter { identifiers.contains($0.index) }.map(PresetKeyEntity.init)
    }

    func suggestedEntities() async throws -> [PresetKeyEntity] {
        ControlStateStore().load().keys.map(PresetKeyEntity.init)
    }

    /// The urgent key by default (LK4).
    func defaultResult() async -> PresetKeyEntity? {
        ControlState.defaultKey(ControlStateStore().load().keys).map(PresetKeyEntity.init)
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
