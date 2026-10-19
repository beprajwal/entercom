// swift-tools-version: 6.0
import PackageDescription

// EntercomKit — walkie-talkie slice libraries.
// Dependency direction is enforced by target dependencies:
// EntercomBLE / EntercomMPC / EntercomVoice → EntercomCore. Core imports
// Foundation only (no CoreBluetooth, MultipeerConnectivity or AVFoundation).
let package = Package(
    name: "EntercomKit",
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [
        .library(name: "EntercomCore", targets: ["EntercomCore"]),
        .library(name: "EntercomBLE", targets: ["EntercomBLE"]),
        .library(name: "EntercomMPC", targets: ["EntercomMPC"]),
        .library(name: "EntercomVoice", targets: ["EntercomVoice"]),
        .library(name: "EntercomLoop", targets: ["EntercomLoop"]),
        .library(name: "EntercomListen", targets: ["EntercomListen"]),
    ],
    targets: [
        .target(name: "EntercomCore"),
        .target(name: "EntercomBLE", dependencies: ["EntercomCore"]),
        .target(name: "EntercomMPC", dependencies: ["EntercomCore"]),
        .target(name: "EntercomVoice", dependencies: ["EntercomCore"]),
        // Loops & security (M3): CryptoKit, CommonCrypto, Security, CoreImage.
        // Its own target so Core stays Foundation-only.
        .target(name: "EntercomLoop", dependencies: ["EntercomCore"]),
        // Hands-free input (M4): wake word + voice commands via on-device
        // SpeechAnalyzer (iOS/macOS 26 APIs are availability-gated inside).
        .target(name: "EntercomListen"),
        .testTarget(name: "EntercomCoreTests", dependencies: ["EntercomCore"]),
        .testTarget(name: "EntercomBLETests", dependencies: ["EntercomBLE", "EntercomCore"]),
        .testTarget(name: "EntercomVoiceTests", dependencies: ["EntercomVoice"]),
        .testTarget(name: "EntercomLoopTests", dependencies: ["EntercomLoop"]),
        .testTarget(name: "EntercomListenTests", dependencies: ["EntercomListen", "EntercomLoop"]),
    ]
)
