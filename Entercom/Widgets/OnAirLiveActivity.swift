import ActivityKit
import AppIntents
import EntercomLocked
import SwiftUI
import WidgetKit

/// The loop on air as a Live Activity (M4 locked spec §4.3, §7.1–7.2):
/// the Lock Screen card (LK1, LK2) and the Dynamic Island (LK3).
struct OnAirLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: OnAirAttributes.self) { context in
            LockScreenCard(info: context.attributes.info, content: context.state, stale: context.isStale)
        } dynamicIsland: { context in
            let info = context.attributes.info
            let c = context.state
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) { IslandExpandedLeading(info: info, content: c) }
                DynamicIslandExpandedRegion(.trailing) { IslandExpandedTrailing(content: c) }
                DynamicIslandExpandedRegion(.bottom) { IslandExpandedBottom(info: info, content: c) }
            } compactLeading: {
                IslandCompactLeading(content: c)
            } compactTrailing: {
                IslandCompactTrailing(content: c)
            } minimal: {
                IslandMinimal(content: c)
            }
        }
    }
}

// MARK: - Lock Screen card (358 × 160 pt)

struct LockScreenCard: View {
    let info: OnAirInfo
    let content: OnAirContent
    /// LA-12: the app hasn't updated the card in time (not running).
    let stale: Bool
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isLuminanceReduced) private var reduced

    private var palette: LockedPalette { .current(scheme, reduced: reduced) }

    var body: some View {
        let p = palette
        VStack(alignment: .leading, spacing: 0) {
            if content.mode == .ended {
                ended(p)
            } else {
                header(p)
                Spacer(minLength: 8)
                if stale {
                    LCDStrip(text: LockedCardText.asleep, color: p.amber, palette: p)
                    Spacer(minLength: 8)
                    CardButtons(row: [.openApp(label: "OPEN ENTERCOM")], palette: p, dim: false,
                                activityKey: info.activityKey)
                } else {
                    if content.mode == .talking { TalkBand(content: content) } else { lcd(p) }
                    Spacer(minLength: 8)
                    CardButtons(row: CardButtons.row(for: content), palette: p, dim: content.controls == .dimmed,
                                activityKey: info.activityKey)
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .frame(height: 160)
        .foregroundStyle(p.ink)
        .opacity(p.opacity)
        .activityBackgroundTint(p.background)
        .activitySystemActionForegroundColor(p.ink)
    }

    /// Mark + loop name + RADIO line, riders + bars.
    private func header(_ p: LockedPalette) -> some View {
        HStack(spacing: 8) {
            EntercomMark(p.mark).frame(width: 20, height: 20)
            VStack(alignment: .leading, spacing: 1) {
                Text(info.loopName)
                    .font(Theme.operatorFont(15, bold: true))
                    .tracking(3)
                    .lineLimit(1)
                HStack(spacing: 6) {
                    let tag = LockedCardText.micTag(content)
                    Text(LockedCardText.subline(template: info.template, content: content) + (tag == nil ? "" : " ·"))
                        .foregroundStyle(p.sub)
                    if let tag {
                        HStack(spacing: 3) {
                            EntercomGlyph(kind: .mic, color: p.tag, filled: true).frame(width: 10, height: 10)
                            Text(tag).foregroundStyle(p.tag)
                        }
                    }
                }
                .font(Theme.machineFont(10))
                .tracking(1)
                .lineLimit(1)
            }
            Spacer(minLength: 4)
            HStack(spacing: 6) {
                if stale {
                    if let last = LockedCardText.last(content) { Text(last) }
                    bars(0, p)
                } else if content.mode == .noPeers {
                    Text("NO PEERS · SEARCHING")
                    bars(0, p)
                } else {
                    Text(LockedCardText.riders(content.riders))
                    bars(content.bars, p)
                }
            }
            .font(Theme.machineFont(11))
            .foregroundStyle(p.sub)
            .lineLimit(1)
            .fixedSize()
            .layoutPriority(1)
        }
    }

    private func bars(_ level: Int, _ p: LockedPalette) -> some View {
        SignalBars(level: level, on: p.barOn, weak: p.barWeak, empty: p.barEmpty)
    }

    private func lcd(_ p: LockedPalette) -> some View {
        let orange = content.line?.tone != .normal && content.line != nil && content.mode != .sending
        let receiving = content.mode == .receiving
        return LCDStrip(text: LockedCardText.lcd(content), color: orange ? p.lcdOrange : p.amber, palette: p,
                        glyph: receiving ? .speaker : nil)
    }

    /// LA-11: final, no buttons.
    private func ended(_ p: LockedPalette) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                EntercomMark(p.endedMark).frame(width: 20, height: 20)
                VStack(alignment: .leading, spacing: 1) {
                    Text(info.loopName)
                        .font(Theme.operatorFont(15, bold: true))
                        .tracking(3)
                    Text("\(info.template) · \(content.radio)")
                        .font(Theme.machineFont(10))
                        .tracking(1)
                        .foregroundStyle(p.sub)
                }
                .lineLimit(1)
                .opacity(0.6)
                Spacer(minLength: 4)
                if let at = content.endedAt {
                    Text(LockedCardText.stamp(at))
                        .font(Theme.machineFont(11))
                        .foregroundStyle(p.sub)
                }
            }
            Spacer(minLength: 8)
            Text(LockedCardText.endedTitle(loopName: info.loopName, content: content))
                .font(Theme.operatorFont(17, bold: true))
                .tracking(3)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
            Spacer(minLength: 8)
            LCDStrip(text: LockedCardText.endedLine(content), color: p.amber, palette: p)
            Spacer(minLength: 8)
            Text(LockedCardText.cardClears)
                .font(Theme.machineFont(10))
                .tracking(1)
                .foregroundStyle(p.sub)
        }
    }
}

/// One LCD line on black glass (30 pt on the card, 28 in the island).
struct LCDStrip: View {
    let text: String
    let color: Color
    let palette: LockedPalette
    var glyph: EntercomGlyph.Kind?
    var height: CGFloat = 30

    var body: some View {
        HStack(spacing: 8) {
            if let glyph { EntercomGlyph(kind: glyph, color: color).frame(width: 14, height: 14) }
            Text(text)
                .font(Theme.machineFont(13))
                .foregroundStyle(color)
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                .truncationMode(.tail)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 10)
        .frame(height: height)
        .background(palette.lcd)
        .overlay { if let outline = palette.lcdOutline { Rectangle().strokeBorder(outline, lineWidth: 1) } }
    }
}

/// LA-2's band: ON AIR, the seconds left of the 10 s cap, and the bar
/// draining toward the right.
struct TalkBand: View {
    let content: OnAirContent
    var height: CGFloat = 30

    var body: some View {
        let since = content.talkSince ?? Date()
        let until = content.talkUntil ?? since.addingTimeInterval(LockedTalkState.capSeconds)
        HStack(spacing: 8) {
            EntercomGlyph(kind: .mic, color: LockedPalette.paper, filled: true).frame(width: 14, height: 14)
            HStack(spacing: 0) {
                Text("ON AIR · ")
                Text(timerInterval: since...until, countsDown: true, showsHours: false)
                    .monospacedDigit()
            }
            .font(Theme.machineFont(14))
            .fixedSize()
            ProgressView(timerInterval: since...until, countsDown: true) { EmptyView() } currentValueLabel: { EmptyView() }
                .progressViewStyle(.linear)
                .tint(LockedPalette.paper)
                .scaleEffect(x: -1, y: 1) // drains toward the right edge
                .frame(height: 6)
                .background(Color(hex: 0x181510))
        }
        .foregroundStyle(LockedPalette.paper)
        .padding(.horizontal, 10)
        .frame(height: height)
        .background(LockedPalette.orange)
    }
}

// MARK: - Buttons

/// The card's tap-only keys: TALK (or UNLOCK TO TALK), the urgent key and
/// one more; STOP alone while talking; OPEN ENTERCOM when stale.
struct CardButtons: View {
    enum Item: Hashable {
        case talk
        case unlockToTalk
        case stop
        case key(LockedKey)
        case openApp(label: String)
    }

    let row: [Item]
    let palette: LockedPalette
    let dim: Bool
    /// The card's activity key, sent with every tap (a tap from an older
    /// card or another loop's is refused).
    let activityKey: String
    var height: CGFloat = 44
    var fontSize: CGFloat = 13

    /// LA-1…LA-9: what the row holds for `content`.
    static func row(for content: OnAirContent) -> [Item] {
        switch content.controls {
        case .none: return []
        case .stopOnly: return [.stop]
        case .talkOpensApp: return [.unlockToTalk] + content.keys.map(Item.key)
        case .all, .dimmed:
            // Standby (or WAKE) off: TALK can't start a mic from the Lock
            // Screen, so it reads UNLOCK TO TALK and opens the app.
            let talk: Item = content.mic == .off ? .unlockToTalk : .talk
            return [talk] + content.keys.map(Item.key)
        }
    }

    var body: some View {
        GeometryReader { geo in
            let gaps = CGFloat(max(0, row.count - 1)) * 6
            let weights = row.map { item -> CGFloat in
                switch item {
                case .talk, .unlockToTalk: row.count == 3 ? 1.7 : 1
                default: 1
                }
            }
            let unit = (geo.size.width - gaps) / max(1, weights.reduce(0, +))
            HStack(spacing: 6) {
                ForEach(Array(row.enumerated()), id: \.offset) { i, item in
                    button(item).frame(width: unit * weights[i])
                }
            }
        }
        .frame(height: height)
    }

    @ViewBuilder
    private func button(_ item: Item) -> some View {
        // LA-3 / LA-7: the keys show at 45 % and are not tappable at all
        // (plain plates, so the system adds no dimming of its own).
        if dim, item != .stop {
            switch item {
            case .talk: plate("TALK", palette.talk, glyph: .mic)
            case .unlockToTalk: plate("UNLOCK TO TALK", palette.talk, glyph: .lock)
            case .key(let key): plate(key.label, key.urgent ? palette.urgent : palette.key)
            case .openApp(let label): plate(label, palette.talk)
            case .stop: EmptyView()
            }
        } else {
            live(item)
        }
    }

    @ViewBuilder
    private func live(_ item: Item) -> some View {
        switch item {
        case .talk:
            Button(intent: TalkIntent(start: true, activityKey: activityKey)) { plate("TALK", palette.talk, glyph: .mic) }
                .buttonStyle(.plain)
        case .unlockToTalk:
            Button(intent: OpenEntercomIntent()) { plate("UNLOCK TO TALK", palette.talk, glyph: .lock) }
                .buttonStyle(.plain)
        case .stop:
            Button(intent: TalkIntent(start: false, activityKey: activityKey)) {
                plate("STOP", palette.stop, glyph: .mic, filled: true)
            }
                .buttonStyle(.plain)
        case .key(let key):
            Button(intent: SendKeyIntent(label: key.label, urgent: key.urgent, fallback: false, activityKey: activityKey)) {
                plate(key.label, key.urgent ? palette.urgent : palette.key)
            }
            .buttonStyle(.plain)
        case .openApp(let label):
            Button(intent: OpenEntercomIntent()) { plate(label, palette.talk) }
                .buttonStyle(.plain)
        }
    }

    private func plate(_ label: String, _ plate: LockedPalette.Plate, glyph: EntercomGlyph.Kind? = nil,
                       filled: Bool = false) -> some View {
        let small = glyph == .lock // UNLOCK TO TALK is a size smaller to fit
        return HStack(spacing: 5) {
            if let glyph {
                EntercomGlyph(kind: glyph, color: plate.ink, filled: filled)
                    .frame(width: small ? 11 : 14, height: small ? 11 : 14)
            }
            Text(label)
                .font(Theme.operatorFont(small ? fontSize - 1 : fontSize, bold: true))
                .tracking(small ? 0.5 : 1)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
        }
        .foregroundStyle(plate.ink)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Chamfer(cut: 6).fill(plate.fill))
        .overlay { if let outline = plate.outline { Chamfer(cut: 6).stroke(outline, lineWidth: 1) } }
        .opacity(dim ? 0.45 : 1)
        .contentShape(Rectangle())
    }
}

// MARK: - Dynamic Island (LK3)

private let islandDark = LockedPalette.dark

/// DI-1…DI-4, leading.
struct IslandCompactLeading: View {
    let content: OnAirContent

    var body: some View {
        HStack(spacing: 4) {
            switch content.mode {
            case .talking:
                EntercomGlyph(kind: .mic, color: LockedPalette.orange, filled: true).frame(width: 18, height: 18)
            case .receiving:
                EntercomGlyph(kind: .speaker, color: content.speakerUrgent ? LockedPalette.orange : Color(hex: 0xE2A83D))
                    .frame(width: 18, height: 18)
            case .noPeers:
                EntercomMark(LockedPalette.islandGrey).frame(width: 18, height: 18)
                Text("0").font(Theme.machineFont(13)).foregroundStyle(LockedPalette.islandMuted)
            case .ended:
                EntercomMark(LockedPalette.islandGrey).frame(width: 18, height: 18)
            default:
                EntercomMark(LockedPalette.islandMark).frame(width: 18, height: 18)
                Text("\(content.riders)").font(Theme.operatorFont(13, bold: true)).foregroundStyle(LockedPalette.paper)
            }
        }
        .padding(.leading, 2)
    }
}

/// DI-1…DI-4, trailing.
struct IslandCompactTrailing: View {
    let content: OnAirContent

    var body: some View {
        switch content.mode {
        case .talking:
            let since = content.talkSince ?? Date()
            Text(timerInterval: since...(content.talkUntil ?? since.addingTimeInterval(LockedTalkState.capSeconds)),
                 countsDown: true, showsHours: false)
                .font(Theme.operatorFont(15, bold: true))
                .tracking(1)
                .monospacedDigit()
                .foregroundStyle(LockedPalette.orange)
                .frame(maxWidth: 44)
        case .receiving:
            if content.speakerUrgent, let key = content.speakerKey {
                Text(LockedCardText.islandUrgentKey(key))
                    .font(Theme.operatorFont(14, bold: true)).tracking(2).foregroundStyle(LockedPalette.orange)
            } else {
                let name = LockedCardText.islandCallSign(content.speaker ?? "")
                Text(name)
                    .font(Theme.operatorFont(name == "RX" ? 14 : 13, bold: true))
                    .tracking(name == "RX" ? 2 : 0.5)
                    .foregroundStyle(LockedPalette.paper)
            }
        case .noPeers:
            Text("SRCH").font(Theme.machineFont(11)).foregroundStyle(LockedPalette.islandMuted)
        case .ended:
            EmptyView()
        default:
            SignalBars(level: content.bars, height: 11, on: Color(hex: 0x7BB069), weak: LockedPalette.tan,
                       empty: LockedPalette.islandBarEmpty)
                .padding(.trailing, 2)
        }
    }
}

/// DI-5: the mark; an orange mic while talking; an orange dot while
/// talking or an urgent key plays.
struct IslandMinimal: View {
    let content: OnAirContent

    var body: some View {
        let talking = content.mode == .talking
        let dot = talking || (content.mode == .receiving && content.speakerUrgent)
        ZStack(alignment: .topTrailing) {
            Group {
                if talking {
                    EntercomGlyph(kind: .mic, color: LockedPalette.orange, filled: true).frame(width: 18, height: 18)
                } else {
                    EntercomMark(content.mode == .noPeers || content.mode == .ended
                                 ? LockedPalette.islandGrey : LockedPalette.islandMark)
                        .frame(width: 20, height: 20)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            if dot {
                Circle().fill(LockedPalette.orange).frame(width: 7, height: 7).padding(4)
            }
        }
    }
}

/// DI-6: mark + loop name (ON AIR at the start; grey without peers or at the end).
struct IslandExpandedLeading: View {
    let info: OnAirInfo
    let content: OnAirContent

    var body: some View {
        HStack(spacing: 6) {
            let grey = content.mode == .noPeers || content.mode == .ended
            EntercomMark(grey ? LockedPalette.islandGrey : LockedPalette.islandMark).frame(width: 22, height: 22)
            if content.announce {
                Text("ON AIR").font(Theme.operatorFont(14, bold: true)).tracking(3).foregroundStyle(LockedPalette.tan)
            } else {
                Text(info.loopName).font(Theme.operatorFont(13, bold: true)).tracking(2)
                    .foregroundStyle(LockedPalette.paper).lineLimit(1)
            }
        }
        .frame(height: 37)
        .padding(.leading, 6)
    }
}

/// DI-6: riders + bars; STBY tag; TAP TO STOP; NO PEERS · SRCH; the end time.
struct IslandExpandedTrailing: View {
    let content: OnAirContent

    var body: some View {
        HStack(spacing: 6) {
            switch content.mode {
            case .talking:
                Text("TAP TO STOP").font(Theme.machineFont(11)).foregroundStyle(LockedPalette.orange)
            case .noPeers:
                Text("NO PEERS · SRCH").font(Theme.machineFont(10)).foregroundStyle(Color(hex: 0xE2A83D))
            case .ended:
                if let at = content.endedAt {
                    Text(LockedCardText.stamp(at)).font(Theme.machineFont(11)).foregroundStyle(Color(hex: 0xE2A83D))
                }
            default:
                if let tag = LockedCardText.islandMicTag(content), !content.announce {
                    HStack(spacing: 3) {
                        EntercomGlyph(kind: .mic, color: LockedPalette.orange, filled: true).frame(width: 11, height: 11)
                        Text(tag).font(Theme.machineFont(10)).foregroundStyle(LockedPalette.orange)
                    }
                    Text("\(content.riders)").font(Theme.machineFont(11)).foregroundStyle(Color(hex: 0xE2A83D))
                } else {
                    Text(LockedCardText.riders(content.riders))
                        .font(Theme.machineFont(11)).foregroundStyle(Color(hex: 0xE2A83D))
                }
                SignalBars(level: content.bars, height: 11, on: Color(hex: 0x7BB069), weak: LockedPalette.tan,
                           empty: LockedPalette.islandBarEmpty)
            }
        }
        .lineLimit(1)
        .frame(height: 37)
        .padding(.trailing, 6)
    }
}

/// DI-6: the LCD line (or LA-2's band, or the ON AIR / ended headline) and
/// the keys at 40 pt.
struct IslandExpandedBottom: View {
    let info: OnAirInfo
    let content: OnAirContent

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if content.mode == .ended {
                Text(LockedCardText.endedTitle(loopName: info.loopName, content: content))
                    .font(Theme.operatorFont(20, bold: true)).tracking(3).lineLimit(1).minimumScaleFactor(0.7)
                    .foregroundStyle(LockedPalette.paper)
                LCDStrip(text: LockedCardText.endedLine(content, island: true), color: Color(hex: 0xE2A83D),
                         palette: islandDark, height: 28)
            } else if content.announce {
                Text(info.loopName)
                    .font(Theme.operatorFont(24, bold: true)).tracking(4).lineLimit(1).minimumScaleFactor(0.7)
                    .foregroundStyle(LockedPalette.paper)
                LCDStrip(text: LockedCardText.onAirLine(template: info.template, content: content),
                         color: Color(hex: 0xE2A83D), palette: islandDark, height: 28)
            } else {
                if content.mode == .talking {
                    TalkBand(content: content, height: 28)
                } else {
                    let orange = content.line != nil && content.line?.tone != .normal && content.mode != .sending
                    LCDStrip(text: LockedCardText.lcd(content), color: orange ? LockedPalette.orange : Color(hex: 0xE2A83D),
                             palette: islandDark, glyph: content.mode == .receiving ? .speaker : nil, height: 28)
                }
                CardButtons(row: CardButtons.row(for: content), palette: islandDark,
                            dim: content.controls == .dimmed, activityKey: info.activityKey, height: 40, fontSize: 12)
            }
        }
        .padding(.horizontal, 6)
        .padding(.bottom, 6)
    }
}
