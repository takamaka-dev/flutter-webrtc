// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "flutter_webrtc",
    platforms: [
        .iOS("13.0")
    ],
    products: [
        .library(name: "flutter-webrtc", targets: ["flutter_webrtc"]),
        // Lets dependent plugins (e.g. livekit_client) import WebRTC without
        // declaring a second copy of the binary target.
        .library(name: "WebRTC", targets: ["WebRTC"])
    ],
    dependencies: [
        .package(name: "FlutterFramework", path: "../FlutterFramework")
    ],
    targets: [
        // C182 (iOS, SwiftPM): OUR WebRTC.xcframework, the same archive ios/tkm/WebRTC-SDK.podspec pins for
        // CocoaPods: webrtc-sdk/webrtc 67c45788 + tkm_sframe.patch tkm.10 (RTCSFrameKeyStore / RTCSFrameCryptor,
        // the S-7 leg binding required by default), built by takamaka-dev/webrtc-build tkm-ios.yml and published
        // as the pre-release ios-c182-sframe.3 (webrtc-build 2f1c0b2, run 41091248622, published
        // 2026-10-30T20:42:25Z; slices ios-arm64 + ios-arm64_x86_64-simulator; asset
        // WebRTC-150.7871.03-tkm.10.xcframework.zip). SwiftPM's checksum is the SHA-256 of the archive, so it is
        // the podspec's :sha256 (97583de2...4d05); SwiftPM REFUSES the zip on a mismatch.
        //
        // NEVER the stock webrtc-sdk/Specs binary here: it has no RTCSFrame*, so FlutterSFrame.m compiles to the
        // fail-closed `sframe-unavailable` and an app built with Flutter's SwiftPM integration ON (the default
        // from Flutter 3.44, see README; the wallet app since its release 36) can place no call.
        // The product stays named "WebRTC": livekit_client depends on .product(name: "WebRTC", package:
        // "flutter_webrtc"), so the app links ONE copy, ours.
        //
        // A new framework = a new release tag + url + checksum here AND in ios/tkm/WebRTC-SDK.podspec, together
        // (pinned equal by test/unit/ios_swiftpm_webrtc_pin_guard_test.dart). macOS stays stock: our build has no
        // macOS slice (macos/flutter_webrtc/Package.swift), calls there fail closed.
        .binaryTarget(
            name: "WebRTC",
            url: "https://github.com/takamaka-dev/webrtc-build/releases/download/ios-c182-sframe.3/WebRTC-150.7871.03-tkm.10.xcframework.zip",
            checksum: "97583de2175d463fc53f06a0ead2655ac8a62561e569f3dc64efad7665954d05"
        ),
        .target(
            name: "flutter_webrtc",
            dependencies: [
                "WebRTC",
                .product(name: "FlutterFramework", package: "FlutterFramework")
            ],
            cSettings: [
                .headerSearchPath("include/flutter_webrtc")
            ],
            linkerSettings: [
                .linkedLibrary("c++")
            ]
        )
    ],
    cxxLanguageStandard: .cxx14
)
