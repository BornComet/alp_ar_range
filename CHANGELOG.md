## 0.3.1

- iOS: builds again for apps targeting iOS 15. The ceiling-plane check uses a
  pattern match, since `ARPlaneAnchor.Classification` is only Equatable from iOS 16.

## 0.3.0

- New `AlpArRange.lookDirections()`: where the back camera points, from the OS
  sensor fusion (iOS Core Motion attitude, Android game rotation vector). For a
  gyroscope sight that follows the phone without the drift of an integrated
  gyroscope rate. Errors with code `unavailable` when the phone has no
  gyroscope (Android phones without one can expose a virtual, compass-based
  game rotation vector: it is not used).

## 0.2.0

- **Breaking:** the plate is no longer placed where the user points.
  `AlpArRange.setPlacementPoint` is removed. While placing, the plate stays
  at a fixed distance straight ahead of the phone (`plateDistanceMeters`,
  default 5 m), so every player gets the same distance.
- The plate stands with its bottom edge `plateElevationMeters` (default 0.8 m)
  above the largest ground plane below the camera, close to eye level.
- The preview only moves while tracking is normal (iOS now matches Android).

## 0.1.0

- First release: ARKit (iOS) and ARCore (Android) session that finds a
  horizontal plane, places a flat plate on it and streams the plate's four
  projected screen corners every frame.
