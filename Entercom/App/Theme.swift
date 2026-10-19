import SwiftUI

#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

/// "Field Radio" tokens from docs/design/ui-design-language.md, as adaptive
/// semantic colours: dark is the night chassis, light the daylight theme.
/// Signal orange means act-now and appears nowhere else.
enum Theme {
    /// Screen ground.
    static let surface = Color(light: 0xE6DFC8, dark: 0x39422F)
    /// Roster plates, inset panels, key shadow base.
    static let panel = Color(light: 0xD6CEB4, dark: 0x272E21)
    /// The 4 pt base edge under a pressable plate: always darker than the key,
    /// so depth reads correctly in light mode too.
    static let keyEdge = Color(light: 0xA39B80, dark: 0x272E21)
    /// Idle keys, SET.
    static let key = Color(light: 0xC9C1A6, dark: 0x4C5740)
    /// Text on surface, panels and keys.
    static let ink = Color(light: 0x272E21, dark: 0xE6DFC8)
    /// Secondary text on panels ("NO PEERS"). Light is darkened from the
    /// 60 % ink blend to hold 4.5:1 on `panel`; dark is that same blend.
    static let inkMuted = Color(light: 0x55584A, dark: 0x9A9885)

    /// Primary action / selected option plate (tan) and its ink.
    static let primary = Color(hex: 0xCF9B3A)
    static let primaryInk = Color(hex: 0x272E21)

    /// Hold-to-talk plate at rest.
    static let pttFill = Color(light: 0x39422F, dark: 0xCF9B3A)
    /// Dark ink on the tan dark-mode plate (5.6:1); paper on the olive light-mode plate (7.9:1).
    /// Paper on tan was only 1.9:1 — illegible on the main control.
    static let pttInk = Color(light: 0xE6DFC8, dark: 0x272E21)

    /// Urgent only: hazard key, ON AIR, lost rider. Light ink is white,
    /// the only ink that reaches 4.5:1 on this orange.
    static let urgent = Color(hex: 0xBF4F24)
    static let urgentInk = Color(light: 0xFFFFFF, dark: 0xE6DFC8)

    /// The QR / code plate: printed paper in both modes, so the camera always
    /// sees dark modules on light.
    static let paper = Color(hex: 0xE6DFC8)
    static let paperInk = Color(hex: 0x272E21)

    /// Hardware readout: identical in both modes except its bezel.
    static let lcdGlass = Color(hex: 0x181510)
    static let lcdText = Color(hex: 0xE2A83D)
    static let lcdUrgent = Color(hex: 0xBF4F24)
    static let lcdBorder = Color(light: 0x4C5740, dark: 0x272E21)

    /// Signal-age segments on a roster plate.
    static let signalFresh = Color(light: 0x3F6B30, dark: 0x7BB069)
    static let signalStale = Color(light: 0x9A6F1E, dark: 0xCF9B3A)
    static let signalLost = Color(hex: 0xBF4F24)
    static let signalUnfilled = Color(light: 0xBDB59A, dark: 0x39422F)
    /// `·N` hop badge on a roster plate (light darkened for 4.5:1).
    static let hopBadge = Color(light: 0x6E5119, dark: 0xE2A83D)

    /// Operator voice: headlines, keys, body.
    static func operatorFont(_ size: CGFloat, bold: Bool = false) -> Font {
        .custom(bold ? "ChakraPetch-Bold" : "ChakraPetch-SemiBold", size: size)
    }

    /// Machine voice: LCD traffic, data readouts.
    static func machineFont(_ size: CGFloat) -> Font {
        .custom("FragmentMono-Regular", size: size)
    }
}

/// System / Light / Dark, persisted in `Settings.appearance`.
enum AppearanceMode: String, CaseIterable, Identifiable {
    case system, light, dark

    var id: String { rawValue }
    var label: String { rawValue.uppercased() }

    /// `nil` follows the system.
    var colorScheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255
        )
    }

    /// Resolves per appearance at draw time, so `.preferredColorScheme`
    /// and system changes repaint without view code knowing the mode.
    init(light: UInt32, dark: UInt32) {
        #if os(iOS)
        self.init(uiColor: UIColor { traits in
            UIColor(rgb: traits.userInterfaceStyle == .dark ? dark : light)
        })
        #elseif os(macOS)
        self.init(nsColor: NSColor(name: nil) { appearance in
            let isDark = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
            return NSColor(rgb: isDark ? dark : light)
        })
        #endif
    }
}

#if os(iOS)
private extension UIColor {
    convenience init(rgb: UInt32) {
        self.init(
            red: CGFloat((rgb >> 16) & 0xFF) / 255,
            green: CGFloat((rgb >> 8) & 0xFF) / 255,
            blue: CGFloat(rgb & 0xFF) / 255,
            alpha: 1
        )
    }
}
#elseif os(macOS)
private extension NSColor {
    convenience init(rgb: UInt32) {
        self.init(
            srgbRed: CGFloat((rgb >> 16) & 0xFF) / 255,
            green: CGFloat((rgb >> 8) & 0xFF) / 255,
            blue: CGFloat(rgb & 0xFF) / 255,
            alpha: 1
        )
    }
}
#endif

/// Cut-metal-tag plate: top-left and bottom-right corners chamfered.
/// The product has no rounded corners anywhere.
struct Chamfer: Shape {
    var cut: CGFloat = 10

    func path(in r: CGRect) -> Path {
        Path { p in
            p.move(to: CGPoint(x: r.minX + cut, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.maxY - cut))
            p.addLine(to: CGPoint(x: r.maxX - cut, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.minY + cut))
            p.closeSubpath()
        }
    }
}

/// Physical key: a darker base edge that collapses as the key travels
/// 4 pt down on press. Depth means pressable, never decoration.
struct PlateButtonStyle: ButtonStyle {
    var fill: Color = Theme.key
    var ink: Color = Theme.ink

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(Theme.operatorFont(17, bold: true))
            .tracking(3)
            .foregroundStyle(ink)
            .frame(maxWidth: .infinity, minHeight: 64)
            .background(Chamfer().fill(fill))
            .background(Chamfer().fill(Theme.keyEdge).offset(y: pressed ? 0 : 4))
            .offset(y: pressed ? 4 : 0)
            .padding(.bottom, 4)
    }
}
