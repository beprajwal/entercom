import EntercomCore
import EntercomLoop
import SwiftUI

#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

// Shared pieces of the loop screens (L1–L5, key editor), in the Field Radio
// language: chamfered plates, operator voice for labels, machine voice for
// readouts, tan for the everyday verb, orange only for what is urgent.

/// Title row: an optional BACK plate and the screen's name.
struct ScreenHeader: View {
    let title: String
    var subtitle: String?
    var back: (() -> Void)?
    /// The back plate's word: BACK, or RIDE when it returns to the Talk screen.
    var backLabel = "BACK"

    var body: some View {
        HStack(spacing: 12) {
            if let back {
                Button(action: back) {
                    Text(backLabel)
                        .font(Theme.operatorFont(13, bold: true))
                        .tracking(1)
                        .foregroundStyle(Theme.ink)
                        .frame(width: 64, height: 44)
                        .background(Chamfer(cut: 8).fill(Theme.key))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(backLabel == "BACK" ? "Back" : backLabel.capitalized)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(Theme.operatorFont(20, bold: true))
                    .tracking(4)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                if let subtitle {
                    Text(subtitle)
                        .font(Theme.machineFont(12))
                        .foregroundStyle(Theme.inkMuted)
                }
            }
            Spacer(minLength: 0)
        }
        .foregroundStyle(Theme.ink)
    }
}

/// Small caps label above a section ("LOOP NAME", "WHAT'S IT FOR?").
struct SectionLabel: View {
    let text: String
    /// A plate after the label (`NEW`).
    var tag: String?
    init(_ text: String, tag: String? = nil) {
        self.text = text
        self.tag = tag
    }

    var body: some View {
        HStack(spacing: 8) {
            Text(text)
                .font(Theme.operatorFont(13))
                .tracking(3)
                .foregroundStyle(Theme.ink)
            if let tag { PlateTag(tag) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// A short fixed readout on the LCD glass (machine voice).
struct LCDReadout: View {
    let lines: [String]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                Text(line)
            }
        }
        .font(Theme.machineFont(14))
        .foregroundStyle(Theme.lcdText)
        .lineLimit(2)
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.lcdGlass)
        .overlay(Rectangle().stroke(Theme.lcdBorder, lineWidth: 3))
    }
}

/// Text entry on the LCD glass, 64 pt tall (glove target).
struct LCDField: View {
    let placeholder: String
    @Binding var text: String

    var body: some View {
        TextField("", text: $text, prompt: Text(placeholder).foregroundStyle(Theme.lcdText.opacity(0.45)))
            .font(Theme.machineFont(17))
            .foregroundStyle(Theme.lcdText)
            .textFieldStyle(.plain)
            .autocorrectionDisabled()
            #if os(iOS)
            .textInputAutocapitalization(.characters)
            #endif
            .padding(.horizontal, 12)
            .frame(maxWidth: .infinity, minHeight: 64)
            .background(Theme.lcdGlass)
            .overlay(Rectangle().stroke(Theme.lcdBorder, lineWidth: 3))
    }
}

/// The six keys as flat, non-pressable tags (preview, not controls: no
/// depth). The urgent one in orange.
struct KeyPreviewGrid: View {
    let keys: [PresetKey]

    var body: some View {
        let columns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 3)
        LazyVGrid(columns: columns, spacing: 8) {
            ForEach(Array(keys.enumerated()), id: \.offset) { _, key in
                Text(key.label)
                    .font(Theme.operatorFont(12, bold: true))
                    .tracking(1)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                    .foregroundStyle(key.urgent ? Theme.urgentInk : Theme.ink)
                    .padding(.horizontal, 6)
                    .frame(maxWidth: .infinity, minHeight: 40)
                    .background(Chamfer(cut: 6).fill(key.urgent ? Theme.urgent : Theme.panel))
            }
        }
    }
}

/// LEAVE LOOP: an orange outline plate, the one destructive verb. Ink text
/// on the outline (orange text alone fails contrast on the olive night
/// surface); presses like every plate.
struct OutlinePlateStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(Theme.operatorFont(17, bold: true))
            .tracking(3)
            .foregroundStyle(Theme.ink)
            .frame(maxWidth: .infinity, minHeight: 64)
            .background(Chamfer().fill(Theme.surface))
            .overlay(Chamfer().stroke(Theme.urgent, lineWidth: 3))
            .offset(y: pressed ? 4 : 0)
            .padding(.bottom, 4)
    }
}

/// A plain text control ("SETTINGS" on L1): still a 64 pt target.
struct LinkButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(Theme.operatorFont(15))
            .tracking(3)
            .underline()
            .foregroundStyle(Theme.ink.opacity(configuration.isPressed ? 0.6 : 1))
            .frame(minWidth: 160, minHeight: 64)
            .contentShape(Rectangle())
    }
}

/// Puts text on the system clipboard (L3 COPY).
enum Clipboard {
    static func copy(_ text: String) {
        #if os(iOS)
        UIPasteboard.general.string = text
        #elseif os(macOS)
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        #endif
    }
}

// MARK: - Key drafts

/// Editable six keys for L2 (CUSTOM) and the key editor. Labels are kept
/// upper case and within 16 UTF-8 bytes as they are typed.
struct KeyDraft: Equatable {
    var labels: [String]
    var urgent: Int

    init(_ template: LoopTemplate) {
        labels = template.keys.map(\.label)
        urgent = template.keys.firstIndex(where: \.urgent) ?? 0
    }

    /// CUSTOM's starting six on L2.
    static let customStart = KeyDraft(
        labels: ["OK", "HELP", "WAIT", "ON MY WAY", "WHERE ARE YOU?", "DONE"], urgent: 1
    )

    private init(labels: [String], urgent: Int) {
        self.labels = labels
        self.urgent = urgent
    }

    static func fit(_ text: String) -> String {
        var trimmed = Substring(text.uppercased())
        while trimmed.utf8.count > PresetKey.maxLabelBytes { trimmed = trimmed.dropLast() }
        return String(trimmed)
    }

    private var keys: [PresetKey] {
        labels.enumerated().map { i, label in
            PresetKey(label: label.trimmingCharacters(in: .whitespaces), urgent: i == urgent)
        }
    }

    /// The first key whose label repeats an earlier one (ignoring case).
    var duplicateIndex: Int? {
        LoopTemplate.firstDuplicate(labels.map { $0.trimmingCharacters(in: .whitespaces) })
    }

    /// The template these keys make, nil while a label is empty or two
    /// labels match (a lock-screen tap names its key by label). A draft
    /// identical to a built-in keeps its name; anything else is CUSTOM.
    var template: LoopTemplate? {
        let keys = keys
        if let builtIn = LoopTemplate.builtIns.first(where: { $0.keys == keys }) { return builtIn }
        return try? LoopTemplate(id: .custom, keys: keys)
    }
}

/// Six editable labels with a live byte count, and the one urgent key.
struct KeyEditorFields: View {
    @Binding var draft: KeyDraft

    var body: some View {
        VStack(spacing: 10) {
            ForEach(0..<LoopTemplate.keyCount, id: \.self) { i in
                HStack(spacing: 8) {
                    Button { draft.urgent = i } label: {
                        Text(draft.urgent == i ? "URGENT" : "KEY \(i + 1)")
                            .font(Theme.operatorFont(11, bold: true))
                            .tracking(1)
                    }
                    .buttonStyle(PlateButtonStyle(
                        fill: draft.urgent == i ? Theme.urgent : Theme.key,
                        ink: draft.urgent == i ? Theme.urgentInk : Theme.ink
                    ))
                    .frame(width: 84)
                    .accessibilityLabel(draft.urgent == i ? "Key \(i + 1), urgent" : "Make key \(i + 1) urgent")

                    LCDField(placeholder: "LABEL", text: Binding(
                        get: { draft.labels[i] },
                        set: { draft.labels[i] = KeyDraft.fit($0) }
                    ))

                    Text("\(draft.labels[i].utf8.count)/\(PresetKey.maxLabelBytes)")
                        .font(Theme.machineFont(12))
                        .foregroundStyle(Theme.inkMuted)
                        .frame(width: 44, alignment: .trailing)
                }
            }
            if let i = draft.duplicateIndex {
                let first = draft.labels.firstIndex {
                    $0.trimmingCharacters(in: .whitespaces).uppercased()
                        == draft.labels[i].trimmingCharacters(in: .whitespaces).uppercased()
                } ?? i
                LCDReadout(lines: ["KEY \(i + 1) REPEATS KEY \(first + 1) · EACH KEY NEEDS ITS OWN LABEL"])
            }
        }
    }
}

/// One option of "WHAT'S IT FOR?" / the editor's template picker: the
/// template's name and a taste of its keys.
struct TemplateOption: View {
    let id: TemplateID
    let selected: Bool
    let pick: () -> Void

    private var sample: String {
        switch id {
        case .ride: "STOPPING · HAZARD · LEFT"
        case .trek: "WAIT UP · HELP · WATER"
        case .home: "DINNER · HELP · DOOR"
        case .custom: "YOUR OWN SIX KEYS"
        }
    }

    var body: some View {
        Button(action: pick) {
            VStack(spacing: 4) {
                Text(id.displayName)
                Text(sample)
                    .font(Theme.machineFont(10))
                    .tracking(0)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .padding(.horizontal, 6)
            .frame(minHeight: 72)
        }
        .buttonStyle(OptionPlateStyle(selected: selected))
    }
}

/// 2 × 2 template picker.
struct TemplatePicker: View {
    let selected: TemplateID
    let pick: (TemplateID) -> Void

    var body: some View {
        let columns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 2)
        LazyVGrid(columns: columns, spacing: 10) {
            ForEach(TemplateID.allCases, id: \.self) { id in
                TemplateOption(id: id, selected: id == selected) { pick(id) }
            }
        }
    }
}

extension LoopTemplate {
    /// The built-in for `id`; nil for CUSTOM.
    static func builtIn(_ id: TemplateID) -> LoopTemplate? { builtIns.first { $0.id == id } }
}

/// Four signal-age bars, as on the Talk screen's roster plates.
struct SignalBars: View {
    let segments: Int

    private var fill: Color {
        switch segments {
        case 4...: Theme.signalFresh
        case 2...: Theme.signalStale
        default: Theme.signalLost
        }
    }

    var body: some View {
        HStack(spacing: 2) {
            ForEach(0..<4, id: \.self) { i in
                Rectangle()
                    .fill(i < segments ? fill : Theme.signalUnfilled)
                    .frame(width: 4, height: 20)
            }
        }
        .accessibilityLabel("Signal \(segments) of 4")
    }
}

/// A small flat tag on a row ("STARTER", "ON AIR"): not pressable.
struct PlateTag: View {
    let text: String
    var fill: Color = Theme.primary
    var ink: Color = Theme.primaryInk
    init(_ text: String, fill: Color = Theme.primary, ink: Color = Theme.primaryInk) {
        self.text = text
        self.fill = fill
        self.ink = ink
    }

    var body: some View {
        Text(text)
            .font(Theme.operatorFont(10, bold: true))
            .tracking(1)
            .foregroundStyle(ink)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(Chamfer(cut: 3).fill(fill))
    }
}

/// Dates on the loop screens, in the machine voice's caps.
enum LoopDates {
    /// "19 OCT"
    static func day(_ date: Date) -> String {
        date.formatted(.dateTime.day().month(.abbreviated)).uppercased()
    }

    /// "08:05"
    static func time(_ date: Date) -> String {
        date.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
    }
}
