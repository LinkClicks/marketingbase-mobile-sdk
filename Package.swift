// swift-tools-version:5.9
// The iOS SDK. Package.swift sits at the repo root because SwiftPM requires it there;
// the sources live in ios/. See SPEC.md.
import PackageDescription

let package = Package(
    name: "MarketingBase",
    platforms: [.iOS(.v14), .macOS(.v12)],
    products: [
        .library(name: "MarketingBase", targets: ["MarketingBase"]),
    ],
    targets: [
        .target(
            name: "MarketingBase",
            path: "ios/Sources/MarketingBase",
            resources: [.copy("PrivacyInfo.xcprivacy")]
        ),
        .testTarget(
            name: "MarketingBaseTests",
            dependencies: ["MarketingBase"],
            path: "ios/Tests/MarketingBaseTests"
        ),
    ]
)
