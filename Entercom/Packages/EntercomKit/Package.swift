// swift-tools-version: 6.0
import PackageDescription

// EntercomKit — walkie-talkie slice libraries.
// Dependency direction is enforced by target dependencies:
// EntercomBLE / EntercomMPC / EntercomVoice → EntercomCore; EntercomListen →
// EntercomVoice (the shared input ring); EntercomLocked → nothing. Core imports
// Foundation (and os for logging) only (no CoreBluetooth, MultipeerConnectivity
// or AVFoundation).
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
        .library(name: "EntercomLocked", targets: ["EntercomLocked"]),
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
        // Shares EntercomVoice's `InputRing` with the standby mic.
        .target(name: "EntercomListen", dependencies: ["EntercomVoice"]),
        // Locked phone (M4): the lock-screen card's content state as a pure
        // reducer. Foundation only (ActivityKit glue is availability-gated).
        .target(name: "EntercomLocked"),
        // Golden vectors for the Android port (spec: android §3): the Swift
        // tests write `fixtures/*.json` at the repo root and check them back.
        // Foundation only; used by test targets alone.
        .target(name: "FixtureKit"),
        // Core's tests also run the mesh with the real LoopCipher sealing
        // payloads (Core itself only sees the PayloadSealer protocol).
        .testTarget(name: "EntercomCoreTests", dependencies: ["EntercomCore", "EntercomLoop", "FixtureKit"]),
        .testTarget(name: "EntercomBLETests", dependencies: ["EntercomBLE", "EntercomCore", "FixtureKit"]),
        .testTarget(name: "EntercomMPCTests", dependencies: ["EntercomMPC", "EntercomCore"]),
        .testTarget(name: "EntercomVoiceTests", dependencies: ["EntercomVoice", "EntercomCore", "FixtureKit"]),
        .testTarget(name: "EntercomLoopTests", dependencies: ["EntercomLoop", "FixtureKit"]),
        .testTarget(name: "EntercomListenTests", dependencies: ["EntercomListen", "EntercomLoop", "EntercomVoice", "FixtureKit"]),
        .testTarget(name: "EntercomLockedTests", dependencies: ["EntercomLocked"]),
    ]
)
