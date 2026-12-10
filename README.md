# alp_ar_range

A Flutter plugin that runs an ARKit (iOS) or ARCore (Android) session, places a
flat rectangular plate at a fixed distance straight ahead of the phone, and
reports the plate's four corners in screen coordinates every frame. Draw your
own Flutter widgets on top of those corners, for example targets on a shooting range.

## Platforms

| Platform | Engine | Minimum |
|----------|--------|---------|
| iOS      | ARKit + SceneKit | iOS 15.0 |
| Android  | ARCore 1.56 | minSdk 24 |

Other platforms show a black box and report `ArAvailability.unsupported`.

## Setup

### iOS

Add a camera usage string to `ios/Runner/Info.plist`:

```xml
<key>NSCameraUsageDescription</key>
<string>The camera is used to place targets in augmented reality.</string>
```

### Android

The plugin declares the `CAMERA` permission and marks ARCore as **optional**,
so your app still installs on devices without ARCore. Ask for the camera
permission at runtime before showing the view (for example with
`permission_handler`).

## Usage

```dart
import 'package:alp_ar_range/alp_ar_range.dart';

const ar = AlpArRange();

// 1. Check support (ARCore may need to be installed first on Android).
final availability = await ar.availability();
if (availability == ArAvailability.needsInstall) {
  await ar.ensureInstalled();
}

// 2. Show the AR camera view.
AlpArView(
  plateWidthMeters: 1.2,
  plateHeightMeters: 0.3,
  plateDistanceMeters: 5, // same for every user (default 5 m)
  plateElevationMeters: 0.8, // bottom edge above the ground (default 0.8 m)
  onCreated: (viewId) {
    ar.frames(viewId).listen((frame) {
      // frame.phase: scanning -> placing -> anchored
      // frame.corners: 4 screen points of the plate once placed, else null
      // frame.failure: why tracking is limited (light, motion, ...)
    });
    ar.setPhase(viewId, ArPhase.placing);
  },
);

// 3. While placing, the preview follows the direction the phone faces at
//    plateDistanceMeters. Lock it in place:
await ar.confirmPlacement(viewId);

// 4. Pause / resume with the app lifecycle, dispose when done.
await ar.pause(viewId);
await ar.resume(viewId);
await ar.dispose(viewId);
```

## Frames

Each `ArFrame` carries:

- `tracking`: whether the camera is tracking normally.
- `failure`: an `ArTrackingFailure` explaining limited tracking. `isFatal` is
  true when the session can't continue (`sessionFailed`, `unsupported`).
- `phase`: the current `ArPhase`.
- `planeArea`: the total area in m² of the horizontal planes found so far.
- `corners`: the plate's 4 corners in logical screen pixels, or `null` when
  the plate isn't placed or is off screen.

## Look direction (no AR session)

`lookDirections()` streams where the back camera points, about 60 times a
second, from the OS sensor fusion: Core Motion attitude on iOS, the game
rotation vector on Android. Unlike an integrated gyroscope rate it shows no
visible drift while the phone is held still. Useful as a "phone as a gun sight"
fallback when AR is not available.

```dart
final sub = const AlpArRange().lookDirections().listen(
  (look) {
    // look.yaw: heading in radians, counter-clockwise from above (arbitrary origin)
    // look.pitch: radians, positive when the camera points up
    // look.horizontal: ~0 when pointing straight up or down (yaw is then noise)
  },
  onError: (e) {
    // PlatformException(code: 'unavailable'): no gyroscope on this phone
    // (a virtual, compass-based rotation vector is not used: it lags and drifts).
  },
);
```

The heading origin is arbitrary and can change each time the stream is listened
to again: compare directions within one subscription. Several listeners share
one sensor stream.

## Releasing

1. Bump `version` in `pubspec.yaml`, `ios/alp_ar_range.podspec` and
   `android/build.gradle`, and add the release to `CHANGELOG.md`.
2. Commit, then tag and push: `git tag v0.1.1 && git push origin main v0.1.1`.
3. GitHub Actions runs the tests and publishes to pub.dev.

## License

MIT
