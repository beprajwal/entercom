import SwiftUI

// The locked-phone boards' glyphs (LK1–LK4, T1+), drawn from their SVG
// paths as shapes (they render in Live Activities as in the app): the mark
// on a 100-unit grid, the rest on 24 units. Shared by the app (the Talk
// header's mic tag) and the widget extension (the card, the island).

/// A path drawn on a `grid`-unit square, scaled into the shape's rect.
private struct GridShape: Shape {
    let grid: CGFloat
    let draw: @Sendable (inout Path) -> Void

    func path(in rect: CGRect) -> Path {
        var p = Path()
        draw(&p)
        let s = min(rect.width, rect.height) / grid
        return p.applying(CGAffineTransform(translationX: rect.minX, y: rect.minY).scaledBy(x: s, y: s))
    }
}

/// Points on a circle in y-down coordinates, `from` → `to` radians.
private func arc(_ p: inout Path, center: CGPoint, radius: CGFloat, from: Double, to: Double, move: Bool = false) {
    let steps = 24
    for i in 0...steps {
        let t = from + (to - from) * Double(i) / Double(steps)
        let pt = CGPoint(x: center.x + radius * CGFloat(cos(t)), y: center.y + radius * CGFloat(sin(t)))
        if i == 0, move { p.move(to: pt) } else { p.addLine(to: pt) }
    }
}

private func polygon(_ p: inout Path, _ pts: [(CGFloat, CGFloat)]) {
    p.addLines(pts.map { CGPoint(x: $0.0, y: $0.1) })
    p.closeSubpath()
}

private func polyline(_ p: inout Path, _ pts: [(CGFloat, CGFloat)]) {
    p.addLines(pts.map { CGPoint(x: $0.0, y: $0.1) })
}

/// The Entercom mark: a diagonal bar (`track`), two end nodes and their
/// arrowheads (`nodes`), and the centre square (`core`).
struct EntercomMark: View {
    var track: Color
    var nodes: Color
    var core: Color

    var body: some View {
        GeometryReader { geo in
            let s = min(geo.size.width, geo.size.height) / 100
            ZStack {
                GridShape(grid: 100) { polygon(&$0, [(12, 80), (80, 12), (88, 20), (20, 88)]) }.fill(track)
                GridShape(grid: 100) {
                    polygon(&$0, [(10, 70), (26, 70), (30, 74), (30, 90), (14, 90), (10, 86)])
                    polygon(&$0, [(70, 10), (86, 10), (90, 14), (90, 30), (74, 30), (70, 26)])
                }.fill(nodes)
                GridShape(grid: 100) { polygon(&$0, [(39, 39), (57, 39), (61, 43), (61, 61), (43, 61), (39, 57)]) }
                    .fill(core)
                GridShape(grid: 100) {
                    polyline(&$0, [(45.8, 31.6), (33, 33), (31.6, 45.8)])
                    $0.move(to: CGPoint(x: 68.4, y: 54.2))
                    $0.addLine(to: CGPoint(x: 67, y: 67))
                    $0.addLine(to: CGPoint(x: 54.2, y: 68.4))
                }.stroke(nodes, style: StrokeStyle(lineWidth: 6 * s, lineCap: .butt, lineJoin: .miter))
            }
        }
        .aspectRatio(1, contentMode: .fit)
        .accessibilityHidden(true)
    }
}

/// The boards' small glyphs on a 24-unit grid.
struct EntercomGlyph: View {
    enum Kind {
        case mic
        case speaker
        case lock
    }

    let kind: Kind
    var color: Color
    var filled = false

    var body: some View {
        GeometryReader { geo in
            let w = 2 * min(geo.size.width, geo.size.height) / 24
            let stroke = StrokeStyle(lineWidth: w)
            ZStack {
                switch kind {
                case .mic:
                    let capsule = GridShape(grid: 24) {
                        $0.addRoundedRect(in: CGRect(x: 8.5, y: 2.5, width: 7, height: 12),
                                          cornerSize: CGSize(width: 3.5, height: 3.5))
                    }
                    if filled { capsule.fill(color) }
                    capsule.stroke(color, style: stroke)
                    GridShape(grid: 24) {
                        arc(&$0, center: CGPoint(x: 12, y: 11), radius: 7, from: .pi, to: 0, move: true)
                        $0.move(to: CGPoint(x: 12, y: 18))
                        $0.addLine(to: CGPoint(x: 12, y: 22))
                    }.stroke(color, style: stroke)
                case .speaker:
                    GridShape(grid: 24) {
                        polygon(&$0, [(3, 9), (8, 9), (13, 4.5), (13, 19.5), (8, 15), (3, 15)])
                    }.fill(color)
                    GridShape(grid: 24) {
                        let half = asin(0.75) // both waves span ±48.6°
                        arc(&$0, center: CGPoint(x: 16 - 7.0.squareRoot(), y: 12), radius: 4,
                            from: -half, to: half, move: true)
                        arc(&$0, center: CGPoint(x: 18.5 - 28.0.squareRoot(), y: 12), radius: 8,
                            from: -half, to: half, move: true)
                    }.stroke(color, style: stroke)
                case .lock:
                    GridShape(grid: 24) {
                        $0.addRoundedRect(in: CGRect(x: 5, y: 10.5, width: 14, height: 11),
                                          cornerSize: CGSize(width: 2, height: 2))
                    }.fill(color)
                    GridShape(grid: 24) {
                        $0.move(to: CGPoint(x: 8, y: 10.5))
                        $0.addLine(to: CGPoint(x: 8, y: 7))
                        arc(&$0, center: CGPoint(x: 12, y: 7), radius: 4, from: .pi, to: 2 * .pi)
                        $0.addLine(to: CGPoint(x: 16, y: 10.5))
                    }.stroke(color, style: stroke)
                }
            }
        }
        .aspectRatio(1, contentMode: .fit)
        .accessibilityHidden(true)
    }
}
