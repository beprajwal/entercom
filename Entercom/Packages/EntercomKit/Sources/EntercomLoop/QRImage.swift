import CoreGraphics
import CoreImage
import CoreImage.CIFilterBuiltins
import Foundation

/// Renders QR codes with CoreImage, as a `CGImage` so both the iOS and macOS
/// apps can wrap it (UIImage / NSImage / SwiftUI `Image(decorative:scale:)`).
public enum QRImage {
    /// - Parameters:
    ///   - text: the contents, e.g. `LoopInvite.url(for:).absoluteString`.
    ///   - scale: pixels per module. Integer scaling with no interpolation
    ///     keeps module edges sharp for the camera.
    /// - Returns: nil if CoreImage can't encode it (e.g. too long).
    public static func make(_ text: String, scale: Int = 10) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        // M (15 %) survives glare on a screen or a creased printout without
        // growing the code as much as Q/H would.
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: CGFloat(scale), y: CGFloat(scale)))
        return CIContext().createCGImage(scaled, from: scaled.extent)
    }

    /// The QR for a loop's invite.
    public static func make(for loop: Loop, scale: Int = 10) -> CGImage? {
        make(LoopInvite.url(for: loop).absoluteString, scale: scale)
    }
}
