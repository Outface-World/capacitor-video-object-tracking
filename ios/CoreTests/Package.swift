// swift-tools-version: 5.9
import PackageDescription

// Runs the plugin's core tests on a Mac (`swift test`, `npm run test:ios`) and on an iOS
// simulator (`npm run test:ios:simulator`), away from the plugin package, whose Capacitor
// binaries are iOS-only. The sources are symlinks to ios/Sources/VideoObjectTrackingCore and
// ios/Tests/VideoObjectTrackingCoreTests.
let package = Package(
    name: "VideoObjectTrackingCoreTests",
    platforms: [.macOS(.v12), .iOS(.v15)],
    targets: [
        .target(name: "VideoObjectTrackingCore", path: "Sources/VideoObjectTrackingCore"),
        .testTarget(name: "VideoObjectTrackingCoreTests", dependencies: ["VideoObjectTrackingCore"],
                    path: "Tests/VideoObjectTrackingCoreTests")
    ]
)
