// swift-tools-version: 6.0
import PackageDescription

// NOTE: With CommandLineTools only (no Xcode), XCTest is unavailable, so tests
// use Swift Testing. SwiftPM does not auto-detect the CLT Testing.framework;
// run tests with:
//   swift test \
//     -Xswiftc -F -Xswiftc /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
//     -Xlinker -F -Xlinker /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
//     -Xlinker -rpath -Xlinker /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
//     -Xlinker -rpath -Xlinker /Library/Developer/CommandLineTools/Library/Developer/usr/lib
let package = Package(
    name: "BLEKit",
    platforms: [.macOS(.v14), .iOS(.v16)],
    products: [
        .library(name: "BLEKit", targets: ["BLEKit"]),
        .executable(name: "blepeer", targets: ["blepeer"]),
    ],
    dependencies: [
        .package(path: "../../AwareProbe/MeasureCore"),
    ],
    targets: [
        .target(name: "BLEKit", dependencies: ["MeasureCore"]),
        .executableTarget(name: "blepeer", dependencies: ["BLEKit"]),
        .testTarget(name: "BLEKitTests", dependencies: ["BLEKit"]),
    ]
)
