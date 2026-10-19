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
    name: "MeasureCore",
    platforms: [.macOS(.v14), .iOS(.v16)],
    products: [
        .library(name: "MeasureCore", targets: ["MeasureCore"]),
    ],
    targets: [
        .target(name: "MeasureCore"),
        .testTarget(name: "MeasureCoreTests", dependencies: ["MeasureCore"]),
    ]
)
