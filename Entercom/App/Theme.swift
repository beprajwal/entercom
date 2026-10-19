import SwiftUI

/// "Field Radio" tokens from docs/design/ui-design-language.md.
/// Signal orange means act-now and appears nowhere else.
enum Theme {
    static let olive = Color(hex: 0x39422F)        // screen surface
    static let oliveDark = Color(hex: 0x272E21)    // chassis / inset panels
    static let oliveLight = Color(hex: 0x4C5740)   // idle keys
    static let tan = Color(hex: 0xCF9B3A)          // primary action
    static let signalOrange = Color(hex: 0xBF4F24) // urgent only
    static let lcdText = Color(hex: 0xE2A83D)
    static let lcdGlass = Color(hex: 0x181510)
    static let paper = Color(hex: 0xE6DFC8)
    static let fresh = Color(hex: 0x7BB069)

    /// Operator voice: headlines, keys, body.
    static func operatorFont(_ size: CGFloat, bold: Bool = false) -> Font {
        .custom(bold ? "ChakraPetch-Bold" : "ChakraPetch-SemiBold", size: size)
    }

    /// Machine voice: LCD traffic, data readouts.
    static func machineFont(_ size: CGFloat) -> Font {
        .custom("FragmentMono-Regular", size: size)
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
}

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
    var fill: Color = Theme.oliveLight
    var ink: Color = Theme.paper

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(Theme.operatorFont(17, bold: true))
            .tracking(3)
            .foregroundStyle(ink)
            .frame(maxWidth: .infinity, minHeight: 64)
            .background(Chamfer().fill(fill))
            .background(Chamfer().fill(Theme.oliveDark).offset(y: pressed ? 0 : 4))
            .offset(y: pressed ? 4 : 0)
            .padding(.bottom, 4)
    }
}
