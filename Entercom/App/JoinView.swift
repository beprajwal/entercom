import EntercomLoop
import SwiftUI

#if os(iOS)
import AVFoundation
#endif

/// L4: join a loop by scanning its QR (iOS) or typing the code shown on L3
/// (both; a Mac can also paste a whole invite). Nothing is saved until the
/// confirm: "JOIN SUNDAY RIDE (RIDE)?".
struct JoinView: View {
    let model: AppModel
    @State private var typed = ""

    var body: some View {
        if case .confirm(let preview) = model.joinPhase {
            ScrollView {
                VStack(spacing: 14) {
                    ScreenHeader(title: "JOIN BY QR", back: { model.closeJoin() })
                    ConfirmJoinPanel(preview: preview, join: { Task { await model.confirmJoin() } }, cancel: {
                        model.cancelJoin()
                    })
                }
                .padding(16)
                .frame(maxWidth: 520)
                .frame(maxWidth: .infinity)
            }
            .foregroundStyle(Theme.ink)
            .background(Theme.surface.ignoresSafeArea())
        } else {
            // L4 as designed: header band · full-height viewfinder · code band.
            VStack(spacing: 0) {
                ScreenHeader(title: "JOIN BY QR", back: { model.closeJoin() })
                    .padding(.horizontal, 24)
                    .padding(.top, 16)
                    .padding(.bottom, 16)
                    .background(Theme.surface)
                #if os(iOS)
                CameraSection(active: !model.joinPhase.isWorking) { model.scanned($0) }
                #else
                Theme.lcdGlass.frame(maxHeight: .infinity)
                    .overlay {
                        Text("NO CAMERA ON THIS MAC · TYPE THE CODE BELOW")
                            .font(Theme.machineFont(14))
                            .foregroundStyle(Theme.lcdText)
                            .padding(24)
                    }
                #endif
                codeBand
            }
            .foregroundStyle(Theme.ink)
            .background(Theme.lcdGlass.ignoresSafeArea())
        }
    }

    /// Bottom band: "OR TYPE THE CODE", field and JOIN side by side, the
    /// pairing note, then live status.
    private var codeBand: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("OR TYPE THE CODE")
                .font(Theme.operatorFont(13))
                .tracking(3)
            HStack(spacing: 10) {
                LCDField(placeholder: "XXXX-XXXX-XXXX", text: $typed)
                    .onSubmit(join)
                Button(model.joinPhase.isWorking ? "…" : "JOIN", action: join)
                    .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                    .frame(width: 96)
                    .disabled(typedIsEmpty || model.joinPhase.isWorking)
                    .opacity(typedIsEmpty || model.joinPhase.isWorking ? 0.45 : 1)
            }
            if let lines = statusLines {
                LCDReadout(lines: lines)
                if model.joinPhase.isWorking {
                    Button("STOP") { model.cancelJoin() }
                        .buttonStyle(PlateButtonStyle())
                }
            } else {
                Text("Stay near the person who started the loop — the code pairs over the radio.")
                    .font(Theme.machineFont(12))
                    .foregroundStyle(Theme.inkMuted)
            }
        }
        .padding(.horizontal, 24)
        .padding(.top, 20)
        .padding(.bottom, 32)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.surface.ignoresSafeArea(edges: .bottom))
    }

    private var typedIsEmpty: Bool { typed.trimmingCharacters(in: .whitespaces).isEmpty }

    private func join() {
        guard !model.joinPhase.isWorking else { return }
        model.join(typed: typed)
    }

    private var statusLines: [String]? {
        switch model.joinPhase {
        case .idle, .confirm: nil
        case .searching: ["LOOKING FOR THE CODE NEARBY…", "KEEP THE INVITING PHONE ON ITS CODE"]
        case .found: ["FOUND IT · PAIRING…"]
        case .busy: ["INVITER BUSY · RETRYING…"]
        case .saving: ["SAVING THE LOOP…"]
        case .failed(let message): [message]
        }
    }
}

/// The confirm before anything is saved, from `loop.preview`.
struct ConfirmJoinPanel: View {
    let preview: LoopPreview
    let join: () -> Void
    let cancel: () -> Void

    private var keys: [PresetKey] {
        let urgent = preview.keyLabels.firstIndex(of: preview.urgentLabel)
        return preview.keyLabels.enumerated().map { PresetKey(label: $1, urgent: $0 == urgent) }
    }

    var body: some View {
        VStack(spacing: 14) {
            Text(preview.confirmPrompt)
                .font(Theme.operatorFont(22, bold: true))
                .tracking(3)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 8)
            SectionLabel("KEYS FOR THIS LOOP")
            KeyPreviewGrid(keys: keys)
            Button("JOIN", action: join)
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
            Button("CANCEL", action: cancel)
                .buttonStyle(PlateButtonStyle())
        }
    }
}

#if os(iOS)
/// The viewfinder, or why there isn't one (camera denied / unavailable).
private struct CameraSection: View {
    let active: Bool
    let found: (String) -> Void
    @State private var access = AVCaptureDevice.authorizationStatus(for: .video)
    @Environment(\.openURL) private var openURL

    var body: some View {
        // Full-width, full-height viewfinder: dark glass, faint scan lines,
        // centred 250 pt tan brackets with an orange scan line, LCD strip.
        ZStack {
            Theme.lcdGlass
            switch access {
            case .authorized:
                QRScannerView(active: active, found: found)
            case .notDetermined:
                Button("TURN ON CAMERA") {
                    Task {
                        _ = await AVCaptureDevice.requestAccess(for: .video)
                        access = AVCaptureDevice.authorizationStatus(for: .video)
                    }
                }
                .buttonStyle(PlateButtonStyle())
                .frame(maxWidth: 260)
            default:
                VStack(spacing: 12) {
                    LCDReadout(lines: ["CAMERA OFF", "ALLOW IT IN SETTINGS, OR TYPE THE CODE"])
                    Button("OPEN SETTINGS") { openURL(URL(string: "app-settings:")!) }
                        .buttonStyle(PlateButtonStyle())
                }
                .padding(24)
            }
            ScanLines().allowsHitTesting(false)
            if access == .authorized {
                ZStack {
                    CornerBrackets().stroke(Theme.primary, style: StrokeStyle(lineWidth: 6, lineCap: .butt, lineJoin: .miter))
                    Rectangle().fill(Theme.urgent).frame(height: 3).padding(.horizontal, 12)
                }
                .frame(width: 250, height: 250)
                .allowsHitTesting(false)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .clipped()
        .overlay(alignment: .bottom) {
            Text("POINT AT A RIDER'S LOOP CODE")
                .font(Theme.machineFont(14))
                .foregroundStyle(Theme.lcdText)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(Theme.lcdGlass)
                .padding(24)
        }
    }
}

/// Faint horizontal scan lines over the viewfinder (2 pt dark every 4 pt).
private struct ScanLines: View {
    var body: some View {
        Canvas { ctx, size in
            var y: CGFloat = 0
            while y < size.height {
                ctx.fill(Path(CGRect(x: 0, y: y, width: size.width, height: 2)), with: .color(.black.opacity(0.12)))
                y += 4
            }
        }
    }
}

/// Tan corner brackets framing where to hold the QR.
private struct CornerBrackets: Shape {
    func path(in r: CGRect) -> Path {
        let arm = min(r.width, r.height) * 0.18
        return Path { p in
            p.move(to: CGPoint(x: r.minX, y: r.minY + arm))
            p.addLine(to: CGPoint(x: r.minX, y: r.minY))
            p.addLine(to: CGPoint(x: r.minX + arm, y: r.minY))
            p.move(to: CGPoint(x: r.maxX - arm, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY + arm))
            p.move(to: CGPoint(x: r.maxX, y: r.maxY - arm))
            p.addLine(to: CGPoint(x: r.maxX, y: r.maxY))
            p.addLine(to: CGPoint(x: r.maxX - arm, y: r.maxY))
            p.move(to: CGPoint(x: r.minX + arm, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.maxY - arm))
        }
    }
}

/// `AVCaptureSession` + `AVCaptureMetadataOutput` for `.qr`, shown through
/// an `AVCaptureVideoPreviewLayer`. Reports each decoded string while
/// `active` (the model ignores repeats once a join is under way).
private struct QRScannerView: UIViewRepresentable {
    let active: Bool
    let found: (String) -> Void

    func makeUIView(context: Context) -> ScannerPreview {
        let view = ScannerPreview()
        view.found = found
        view.active = active
        view.start()
        return view
    }

    func updateUIView(_ view: ScannerPreview, context: Context) {
        view.found = found
        view.active = active
    }

    static func dismantleUIView(_ view: ScannerPreview, coordinator: ()) {
        view.stop()
    }
}

/// `AVCaptureSession` isn't Sendable; this box only crosses to the
/// session queue, where every start/stop call runs.
private final class CaptureBox: @unchecked Sendable {
    let session = AVCaptureSession()
    let queue = DispatchQueue(label: "entercom.qr.session")
}

private final class ScannerPreview: UIView, AVCaptureMetadataOutputObjectsDelegate {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }

    var found: ((String) -> Void)?
    var active = true
    private let box = CaptureBox()
    private var configured = false

    func start() {
        guard !configured else { return }
        configured = true
        let session = box.session
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else { return }
        session.beginConfiguration()
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        if session.canAddOutput(output) {
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            if output.availableMetadataObjectTypes.contains(.qr) { output.metadataObjectTypes = [.qr] }
        }
        session.commitConfiguration()
        let preview = layer as? AVCaptureVideoPreviewLayer
        preview?.session = session
        preview?.videoGravity = .resizeAspectFill
        let box = box
        // startRunning blocks; keep it off the main thread.
        box.queue.async { box.session.startRunning() }
    }

    func stop() {
        let box = box
        box.queue.async { box.session.stopRunning() }
    }

    nonisolated func metadataOutput(
        _ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection
    ) {
        let strings = metadataObjects.compactMap { ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue }
        guard let text = strings.first else { return }
        // Delivered on `.main` (see `setMetadataObjectsDelegate`).
        MainActor.assumeIsolated {
            guard active else { return }
            found?(text)
        }
    }
}
#endif
