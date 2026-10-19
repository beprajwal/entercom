// Renders Entercom brand rasters with CoreGraphics/CoreText.
// usage: swift render.swift <fontsDir> <outDir>
import AppKit
import CoreText
import Foundation

let fontsDir = URL(fileURLWithPath: CommandLine.arguments[1])
let outDir = URL(fileURLWithPath: CommandLine.arguments[2])
for f in ["ChakraPetch-Bold.ttf", "ChakraPetch-SemiBold.ttf", "FragmentMono-Regular.ttf"] {
    CTFontManagerRegisterFontsForURL(fontsDir.appendingPathComponent(f) as CFURL, .process, nil)
}

func color(_ hex: UInt32, _ a: CGFloat = 1) -> CGColor {
    CGColor(red: CGFloat((hex >> 16) & 0xFF) / 255, green: CGFloat((hex >> 8) & 0xFF) / 255,
            blue: CGFloat(hex & 0xFF) / 255, alpha: a)
}
let olive: UInt32 = 0x39422F, oliveDark: UInt32 = 0x272E21, oliveLight: UInt32 = 0x4C5740
let tan: UInt32 = 0xCF9B3A, orange: UInt32 = 0xBF4F24, lcd: UInt32 = 0xE2A83D, paper: UInt32 = 0xE6DFC8

/// Draws in a 100×100 design space with a y-down origin at (x, y), size s.
func poly(_ ctx: CGContext, _ pts: [(CGFloat, CGFloat)], x: CGFloat, y: CGFloat, s: CGFloat, H: CGFloat, fill: UInt32) {
    ctx.beginPath()
    for (i, p) in pts.enumerated() {
        let pt = CGPoint(x: x + p.0 * s / 100, y: H - (y + p.1 * s / 100))
        if i == 0 { ctx.move(to: pt) } else { ctx.addLine(to: pt) }
    }
    ctx.closePath()
    ctx.setFillColor(color(fill))
    ctx.fillPath()
}
func rect(_ ctx: CGContext, _ r: (CGFloat, CGFloat, CGFloat, CGFloat), x: CGFloat, y: CGFloat, s: CGFloat, H: CGFloat, fill: UInt32) {
    poly(ctx, [(r.0, r.1), (r.0 + r.2, r.1), (r.0 + r.2, r.1 + r.3), (r.0, r.1 + r.3)], x: x, y: y, s: s, H: H, fill: fill)
}

/// Stroked open polyline in the 100×100 design space (miter joins, butt caps).
func stroke(_ ctx: CGContext, _ pts: [(CGFloat, CGFloat)], x: CGFloat, y: CGFloat, s: CGFloat, H: CGFloat, width: CGFloat, color c: UInt32, alpha: CGFloat = 1) {
    ctx.beginPath()
    for (i, p) in pts.enumerated() {
        let pt = CGPoint(x: x + p.0 * s / 100, y: H - (y + p.1 * s / 100))
        if i == 0 { ctx.move(to: pt) } else { ctx.addLine(to: pt) }
    }
    ctx.setLineJoin(.miter); ctx.setLineCap(.butt)
    ctx.setLineWidth(width * s / 100)
    ctx.setStrokeColor(color(c, alpha))
    ctx.strokePath()
}

/// The diagonal relay mark. `chevrons`: 2 = both rings, 1 = inner only, 0 = none.
func mark(_ ctx: CGContext, x: CGFloat, y: CGFloat, s: CGFloat, H: CGFloat,
          link: UInt32 = oliveLight, nodes: UInt32 = tan, waves: UInt32 = tan, relay: UInt32 = orange,
          linkAlpha: CGFloat = 1, chevrons: Int = 2, outerAlpha: CGFloat = 0.55, innerWidth: CGFloat = 5) {
    if linkAlpha < 1 {
        ctx.saveGState(); ctx.setAlpha(linkAlpha)
    }
    poly(ctx, [(12, 80), (80, 12), (88, 20), (20, 88)], x: x, y: y, s: s, H: H, fill: link)
    if linkAlpha < 1 { ctx.restoreGState() }
    poly(ctx, [(10, 70), (26, 70), (30, 74), (30, 90), (14, 90), (10, 86)], x: x, y: y, s: s, H: H, fill: nodes)
    poly(ctx, [(70, 10), (86, 10), (90, 14), (90, 30), (74, 30), (70, 26)], x: x, y: y, s: s, H: H, fill: nodes)
    poly(ctx, [(39, 39), (57, 39), (61, 43), (61, 61), (43, 61), (39, 57)], x: x, y: y, s: s, H: H, fill: relay)
    if chevrons >= 1 {
        stroke(ctx, [(45.8, 31.6), (33, 33), (31.6, 45.8)], x: x, y: y, s: s, H: H, width: innerWidth, color: waves)
        stroke(ctx, [(68.4, 54.2), (67, 67), (54.2, 68.4)], x: x, y: y, s: s, H: H, width: innerWidth, color: waves)
    }
    if chevrons >= 2 {
        stroke(ctx, [(44.4, 21.2), (24, 24), (21.2, 44.4)], x: x, y: y, s: s, H: H, width: 5, color: waves, alpha: outerAlpha)
        stroke(ctx, [(78.8, 55.6), (76, 76), (55.6, 78.8)], x: x, y: y, s: s, H: H, width: 5, color: waves, alpha: outerAlpha)
    }
}

/// Full-bleed app icon: ground + mark at 84%, centred (clears OS corner masks).
func icon(_ ctx: CGContext, size: CGFloat, ground: UInt32 = olive, link: UInt32 = oliveLight, linkAlpha: CGFloat = 1,
          nodes: UInt32 = tan, relay: UInt32 = orange) {
    ctx.setFillColor(color(ground)); ctx.fill(CGRect(x: 0, y: 0, width: size, height: size))
    let chevrons = size < 32 ? 0 : (size < 96 ? 1 : 2)
    mark(ctx, x: size * 0.08, y: size * 0.08, s: size * 0.84, H: size, link: link, nodes: nodes, waves: nodes, relay: relay,
         linkAlpha: linkAlpha, chevrons: chevrons, innerWidth: size < 96 ? 7 : 5)
}

/// Draws text with its top-left at (x, yTop) (y-down coordinates); returns its width.
@discardableResult
func text(_ ctx: CGContext, _ str: String, font: String, size: CGFloat, tracking: CGFloat, x: CGFloat, yTop: CGFloat, H: CGFloat, fill: UInt32) -> CGFloat {
    let f = CTFontCreateWithName(font as CFString, size, nil)
    let attrs: [NSAttributedString.Key: Any] = [
        .font: f, .foregroundColor: color(fill), .kern: tracking,
    ]
    let line = CTLineCreateWithAttributedString(NSAttributedString(string: str, attributes: attrs))
    let ascent = CTFontGetAscent(f)
    ctx.textPosition = CGPoint(x: x, y: H - yTop - ascent)
    CTLineDraw(line, ctx)
    return CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil))
}

func png(_ name: String, w: Int, h: Int, opaque: Bool = true, _ draw: (CGContext) -> Void) {
    let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                        space: CGColorSpace(name: CGColorSpace.sRGB)!,
                        bitmapInfo: (opaque ? CGImageAlphaInfo.noneSkipLast : CGImageAlphaInfo.premultipliedLast).rawValue)!
    ctx.setShouldAntialias(true)
    draw(ctx)
    let rep = NSBitmapImageRep(cgImage: ctx.makeImage()!)
    let data = rep.representation(using: .png, properties: [:])!
    let url = outDir.appendingPathComponent(name)
    try! FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    try! data.write(to: url)
    print("wrote", name, w, h)
}

// README banner (2x of 1280×320).
png("docs/brand/entercom-banner.png", w: 2560, h: 640) { ctx in
    let H: CGFloat = 640
    ctx.setFillColor(color(olive)); ctx.fill(CGRect(x: 0, y: 0, width: 2560, height: 640))
    mark(ctx, x: 136, y: 144, s: 352, H: H)
    text(ctx, "ENTERCOM", font: "ChakraPetch-Bold", size: 168, tracking: 32, x: 568, yTop: 196, H: H, fill: paper)
    text(ctx, "OFFLINE GROUP RADIO FOR RIDERS · PHONE TO PHONE", font: "FragmentMono-Regular", size: 40, tracking: 6, x: 572, yTop: 412, H: H, fill: lcd)
    // hazard stripe along the bottom edge
    ctx.saveGState()
    ctx.clip(to: CGRect(x: 0, y: 0, width: 2560, height: 16))
    ctx.setFillColor(color(oliveDark)); ctx.fill(CGRect(x: 0, y: 0, width: 2560, height: 16))
    ctx.setFillColor(color(orange))
    var sx: CGFloat = -40
    while sx < 2600 {
        ctx.beginPath(); ctx.move(to: CGPoint(x: sx, y: 0)); ctx.addLine(to: CGPoint(x: sx + 20, y: 0))
        ctx.addLine(to: CGPoint(x: sx + 36, y: 16)); ctx.addLine(to: CGPoint(x: sx + 16, y: 16)); ctx.closePath(); ctx.fillPath()
        sx += 40
    }
    ctx.restoreGState()
}

// Social preview card (GitHub: 1280×640).
png("docs/brand/entercom-social.png", w: 1280, h: 640) { ctx in
    let H: CGFloat = 640
    ctx.setFillColor(color(olive)); ctx.fill(CGRect(x: 0, y: 0, width: 1280, height: 640))
    mark(ctx, x: 80, y: 80, s: 128, H: H)
    text(ctx, "ENTERCOM", font: "ChakraPetch-Bold", size: 72, tracking: 16, x: 240, yTop: 104, H: H, fill: paper)
    text(ctx, "Hold to talk to your whole group.", font: "ChakraPetch-SemiBold", size: 60, tracking: 0, x: 80, yTop: 300, H: H, fill: paper)
    text(ctx, "No signal needed.", font: "ChakraPetch-SemiBold", size: 60, tracking: 0, x: 80, yTop: 376, H: H, fill: paper)
    ctx.setFillColor(color(0x181510)); ctx.fill(CGRect(x: 80, y: 640 - 560, width: 1120, height: 64))
    text(ctx, "09:41 MAYA · HAZARD     09:41 YOU · 3.0 S CLIP", font: "FragmentMono-Regular", size: 28, tracking: 0, x: 104, yTop: 512, H: H, fill: lcd)
}

// App icon master + variants.
png("Entercom/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png", w: 1024, h: 1024) { icon($0, size: 1024) }
png("Entercom/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024-dark.png", w: 1024, h: 1024) { icon($0, size: 1024, ground: 0x181510, link: 0x3A332A, nodes: lcd) }
png("Entercom/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024-tinted.png", w: 1024, h: 1024) { icon($0, size: 1024, ground: 0x000000, link: 0xFFFFFF, linkAlpha: 0.3, nodes: 0xFFFFFF, relay: 0xFFFFFF) }
for px in [16, 32, 64, 128, 256, 512, 1024] {
    png("Entercom/App/Assets.xcassets/AppIcon.appiconset/AppIcon-mac-\(px).png", w: px, h: px) { icon($0, size: CGFloat(px)) }
}

// Launch-screen mark (transparent, centred by the system), @1x/@2x/@3x of 120 pt.
for scale in [1, 2, 3] {
    let n = 120 * scale
    png("Entercom/App/Assets.xcassets/LaunchMark.imageset/LaunchMark@\(scale)x.png", w: n, h: n, opaque: false) { ctx in
        mark(ctx, x: 0, y: 0, s: CGFloat(n), H: CGFloat(n))
    }
}
