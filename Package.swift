// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapacitorVideoObjectTracking",
    platforms: [.iOS(.v15)],
    products: [
        .library(
            name: "CapacitorVideoObjectTracking",
            targets: ["VideoObjectTrackingPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", "7.0.0"..<"9.0.0")
    ],
    targets: [
        // AVFoundation and Accelerate only: the tracker, its frame reader and the job queue.
        .target(
            name: "VideoObjectTrackingCore",
            path: "ios/Sources/VideoObjectTrackingCore"),
        .target(
            name: "VideoObjectTrackingPlugin",
            dependencies: [
                "VideoObjectTrackingCore",
                .product(name: "Capacitor", package: "capacitor-swift-pm"),
                .product(name: "Cordova", package: "capacitor-swift-pm")
            ],
            path: "ios/Sources/VideoObjectTrackingPlugin")
        // The core's tests are in ios/CoreTests, a package of their own that builds on a Mac
        // without Capacitor's iOS-only binaries: `npm run test:ios`.
    ]
)
