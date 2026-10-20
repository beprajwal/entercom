import SwiftUI

/// The lock-screen card's colours per appearance (LK2): dark (default),
/// light (system light) and Always-On (reduced luminance). The LCD stays
/// amber on black in every mode, as on the Ride screen. The island is
/// always the dark set inside a black pill (LK3).
struct LockedPalette {
    struct Plate {
        var fill: Color
        var ink: Color
        /// Always-On: keys are outlines.
        var outline: Color?
    }

    var background: Color
    var ink: Color
    /// The line under the loop name, riders, the small notes.
    var sub: Color
    var talk: Plate
    var key: Plate
    var urgent: Plate
    var stop: Plate
    var lcd: Color
    /// Always-On: the LCD glass is outlined.
    var lcdOutline: Color?
    var amber: Color
    var lcdOrange: Color
    var barOn: Color
    var barWeak: Color
    var barEmpty: Color
    /// The mark's track, nodes and core.
    var mark: (Color, Color, Color)
    var endedMark: (Color, Color, Color)
    /// `MIC STANDBY` / `WAKE ON`.
    var tag: Color
    /// Always-On dims the whole card.
    var opacity: Double

    static let dark = LockedPalette(
        background: Color(hex: 0x272E21), ink: Color(hex: 0xE6DFC8), sub: Color(hex: 0xE2A83D),
        talk: Plate(fill: Color(hex: 0xCF9B3A), ink: Color(hex: 0x272E21)),
        key: Plate(fill: Color(hex: 0x4C5740), ink: Color(hex: 0xE6DFC8)),
        urgent: Plate(fill: Color(hex: 0xBF4F24), ink: Color(hex: 0xE6DFC8)),
        stop: Plate(fill: Color(hex: 0xBF4F24), ink: Color(hex: 0xE6DFC8)),
        lcd: Color(hex: 0x181510), amber: Color(hex: 0xE2A83D), lcdOrange: Color(hex: 0xBF4F24),
        barOn: Color(hex: 0x7BB069), barWeak: Color(hex: 0xCF9B3A), barEmpty: Color(hex: 0x4C5740),
        mark: (Color(hex: 0x4C5740), Color(hex: 0xCF9B3A), Color(hex: 0xBF4F24)),
        endedMark: (Color(hex: 0x3A332A), Color(hex: 0x4C5740), Color(hex: 0x4C5740)),
        tag: Color(hex: 0xBF4F24), opacity: 1
    )

    static let light = LockedPalette(
        background: Color(hex: 0xE6DFC8), ink: Color(hex: 0x272E21), sub: Color(hex: 0x7A5A1C),
        talk: Plate(fill: Color(hex: 0x39422F), ink: Color(hex: 0xE6DFC8)),
        key: Plate(fill: Color(hex: 0xC9C1A6), ink: Color(hex: 0x272E21)),
        urgent: Plate(fill: Color(hex: 0xBF4F24), ink: Color(hex: 0xF4EEDC)),
        stop: Plate(fill: Color(hex: 0xBF4F24), ink: Color(hex: 0xF4EEDC)),
        lcd: Color(hex: 0x181510), amber: Color(hex: 0xE2A83D), lcdOrange: Color(hex: 0xE0683A),
        barOn: Color(hex: 0x3F6B30), barWeak: Color(hex: 0x9A6F1E), barEmpty: Color(hex: 0xBDB59A),
        mark: (Color(hex: 0xC9C1A6), Color(hex: 0x9A6F1E), Color(hex: 0xBF4F24)),
        endedMark: (Color(hex: 0xC9C1A6), Color(hex: 0x9A6F1E), Color(hex: 0xBF4F24)),
        tag: Color(hex: 0xBF4F24), opacity: 1
    )

    static let alwaysOn = LockedPalette(
        background: Color(hex: 0x181510), ink: Color(hex: 0xE6DFC8), sub: Color(hex: 0xE2A83D),
        talk: Plate(fill: .clear, ink: Color(hex: 0xE6DFC8), outline: Color(hex: 0x4C5740)),
        key: Plate(fill: .clear, ink: Color(hex: 0xE6DFC8), outline: Color(hex: 0x4C5740)),
        urgent: Plate(fill: .clear, ink: Color(hex: 0xE6DFC8), outline: Color(hex: 0xBF4F24)),
        stop: Plate(fill: Color(hex: 0xBF4F24), ink: Color(hex: 0xE6DFC8), outline: Color(hex: 0xBF4F24)),
        lcd: Color(hex: 0x000000), lcdOutline: Color(hex: 0x272E21), amber: Color(hex: 0xE2A83D),
        lcdOrange: Color(hex: 0xBF4F24),
        barOn: Color(hex: 0xE6DFC8), barWeak: Color(hex: 0xE6DFC8), barEmpty: Color(hex: 0x272E21),
        mark: (Color(hex: 0x272E21), Color(hex: 0xE6DFC8), Color(hex: 0xE6DFC8)),
        endedMark: (Color(hex: 0x3A332A), Color(hex: 0x4C5740), Color(hex: 0x4C5740)),
        tag: Color(hex: 0xE2A83D), opacity: 0.62
    )

    static func current(_ scheme: ColorScheme, reduced: Bool) -> LockedPalette {
        if reduced { return .alwaysOn }
        return scheme == .light ? .light : .dark
    }

    // MARK: Island (LK3)

    static let islandMark = (Color(hex: 0x3A332A), Color(hex: 0xE2A83D), Color(hex: 0xBF4F24))
    static let islandGrey = (Color(hex: 0x3A332A), Color(hex: 0x4C5740), Color(hex: 0x4C5740))
    static let islandBarEmpty = Color(hex: 0x3A332A)
    static let islandMuted = Color(hex: 0x4C5740)
    static let orange = Color(hex: 0xBF4F24)
    static let tan = Color(hex: 0xCF9B3A)
    static let paper = Color(hex: 0xE6DFC8)
}

extension EntercomMark {
    init(_ colors: (Color, Color, Color)) {
        self.init(track: colors.0, nodes: colors.1, core: colors.2)
    }
}

/// Four signal segments: green from 3 up, tan below, the rest empty.
struct SignalBars: View {
    let level: Int
    var height: CGFloat = 12
    var on: Color
    var weak: Color
    var empty: Color

    var body: some View {
        HStack(alignment: .bottom, spacing: 2) {
            ForEach(0..<4, id: \.self) { i in
                Rectangle()
                    .fill(i < level ? (level >= 3 ? on : weak) : empty)
                    .frame(width: 3, height: height)
            }
        }
        .accessibilityLabel("Signal \(level) of 4")
    }
}
