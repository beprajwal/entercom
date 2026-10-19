import CoreGraphics
import EntercomLoop
import SwiftUI

/// A QR code as its module matrix (true = dark), read from CoreImage's
/// 1-pixel-per-module output so it can be drawn as crisp squares.
struct QRModules: Equatable {
    let rows: [[Bool]]
    var count: Int { rows.count }

    init?(rows: [[Bool]]) {
        guard !rows.isEmpty, rows.allSatisfy({ $0.count == rows.count }) else { return nil }
        self.rows = rows
    }

    /// `cgImage` must be 1 pixel per module (`QRImage.make(scale: 1)`).
    init?(cgImage: CGImage) {
        let w = cgImage.width, h = cgImage.height
        guard w == h, w > 0 else { return nil }
        var pixels = [UInt8](repeating: 255, count: w * h)
        let drawn = pixels.withUnsafeMutableBytes { buf -> Bool in
            guard let ctx = CGContext(
                data: buf.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w,
                space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue
            ) else { return false }
            ctx.interpolationQuality = .none
            ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: w, height: h))
            return true
        }
        guard drawn else { return nil }
        // The bitmap is stored top row first, matching the image.
        self.init(rows: (0..<h).map { y in (0..<w).map { x in pixels[y * w + x] < 128 } })
    }

    init?(for loop: Loop) {
        guard let image = QRImage.make(for: loop, scale: 1) else { return nil }
        self.init(cgImage: image)
    }
}

/// Square modules in chassis ink, pixel-aligned, with a 2-module quiet zone.
struct QRCanvas: View {
    let modules: QRModules
    static let quietModules = 2

    var body: some View {
        Canvas(rendersAsynchronously: false) { context, size in
            let total = modules.count + 2 * Self.quietModules
            // Whole device pixels per module keeps every edge crisp.
            let pixel = max(1, context.environment.displayScale)
            let module = max(1, (min(size.width, size.height) * pixel / CGFloat(total)).rounded(.down)) / pixel
            let side = module * CGFloat(total)
            let origin = CGPoint(x: ((size.width - side) / 2 * pixel).rounded() / pixel,
                                 y: ((size.height - side) / 2 * pixel).rounded() / pixel)
            var path = Path()
            for (y, row) in modules.rows.enumerated() {
                for (x, dark) in row.enumerated() where dark {
                    path.addRect(CGRect(
                        x: origin.x + CGFloat(x + Self.quietModules) * module,
                        y: origin.y + CGFloat(y + Self.quietModules) * module,
                        width: module, height: module))
                }
            }
            context.fill(path, with: .color(Theme.paperInk))
        }
        .aspectRatio(1, contentMode: .fit)
        .accessibilityLabel("Loop invite QR code")
    }
}
