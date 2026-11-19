// C182 (iOS, SwiftPM) — operator ruling 2026-11-19 «fix our fork's SwiftPM».
//
// The plugin reaches an iOS app by one of two dependency managers, and each names its own WebRTC binary:
//   - CocoaPods: ios/tkm/WebRTC-SDK.podspec (:http + :sha256), OUR tkm framework;
//   - SwiftPM:   ios/flutter_webrtc/Package.swift, the `WebRTC` binaryTarget (url + checksum).
// Until this guard the SwiftPM manifest still named the STOCK webrtc-sdk/Specs archive, which has no RTCSFrame*:
// FlutterSFrame.m then compiles to the fail-closed `sframe-unavailable`, so an app built with Flutter's SwiftPM
// integration ON could place no call. This guard pins the two managers to the SAME archive, byte for byte (SwiftPM's
// checksum is the SHA-256 of the zip, i.e. the podspec's :sha256), and keeps the stock binary out.
//
// Text only: no network, no Xcode. `flutter test` runs with the package root as the working directory.
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

const _manifestPath = 'ios/flutter_webrtc/Package.swift';
const _podspecPath = 'ios/tkm/WebRTC-SDK.podspec';
const _ourReleases = 'https://github.com/takamaka-dev/webrtc-build/releases/download/ios-c182-sframe.';

/// The source with its comments removed (`//` for Swift, `#` for Ruby), so prose can never satisfy an assertion.
String _code(String path, String commentMarker) {
  final file = File(path);
  expect(file.existsSync(), isTrue, reason: '$path not found (cwd: ${Directory.current.path})');
  return file.readAsLinesSync().where((l) => !l.trimLeft().startsWith(commentMarker)).join('\n');
}

String _only(RegExp re, String source, String what) {
  final matches = re.allMatches(source).toList();
  expect(matches, hasLength(1), reason: 'expected exactly one $what, found ${matches.length}');
  return matches.single.group(1)!;
}

void main() {
  late String manifest;
  late String podspec;
  late String binaryTarget;

  setUpAll(() {
    manifest = _code(_manifestPath, '//');
    podspec = _code(_podspecPath, '#');
    // The one binaryTarget named "WebRTC": from `.binaryTarget(` to its closing parenthesis.
    binaryTarget = _only(RegExp(r'\.binaryTarget\(([^)]*name:\s*"WebRTC"[^)]*)\)'), manifest,
        '.binaryTarget(name: "WebRTC") in $_manifestPath');
  });

  test('the manifest declares exactly one binaryTarget (no second WebRTC copy)', () {
    expect(RegExp(r'\.binaryTarget\(').allMatches(manifest), hasLength(1));
  });

  test('the SwiftPM url is the podspec :http url (one archive for both managers)', () {
    final url = _only(RegExp(r'url:\s*"([^"]+)"'), binaryTarget, 'url in the WebRTC binaryTarget');
    final http = _only(RegExp(r''':http\s*=>\s*['"]([^'"]+)['"]'''), podspec, ':http in $_podspecPath');
    expect(url, http);
  });

  test('the SwiftPM checksum is the podspec :sha256', () {
    final checksum = _only(RegExp(r'checksum:\s*"([^"]+)"'), binaryTarget, 'checksum in the WebRTC binaryTarget');
    final sha256 = _only(RegExp(r''':sha256\s*=>\s*['"]([^'"]+)['"]'''), podspec, ':sha256 in $_podspecPath');
    expect(checksum, matches(RegExp(r'^[0-9a-f]{64}$')), reason: 'a full lowercase SHA-256');
    expect(checksum, sha256);
  });

  test('the SwiftPM url is OUR ios-c182-sframe release, never the stock webrtc-sdk/Specs binary', () {
    final url = _only(RegExp(r'url:\s*"([^"]+)"'), binaryTarget, 'url in the WebRTC binaryTarget');
    expect(url, startsWith(_ourReleases));
    expect(url, endsWith('.xcframework.zip'));
    expect(manifest, isNot(contains('webrtc-sdk/Specs')),
        reason: 'the stock framework has no RTCSFrame*: the binding would compile fail-closed');
  });

  test('the product "WebRTC" exists and is served by the WebRTC target (livekit_client links this one copy)', () {
    expect(RegExp(r'\.library\(\s*name:\s*"WebRTC"\s*,\s*targets:\s*\[\s*"WebRTC"\s*\]\s*\)').hasMatch(manifest),
        isTrue,
        reason: 'livekit_client depends on .product(name: "WebRTC", package: "flutter_webrtc")');
  });
}
