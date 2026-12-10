import 'dart:math' as math;

/// Where the back camera points, as a unit vector in a gravity-aligned frame:
/// `z` is up, `x` and `y` are horizontal with an arbitrary heading.
///
/// Comes from the OS sensor fusion (iOS Core Motion attitude, Android game
/// rotation vector), so it does not drift like an integrated gyroscope rate.
/// The heading origin is arbitrary and can change each time the stream is
/// listened to again: compare directions within one subscription only.
class LookDirection {
  const LookDirection(this.x, this.y, this.z);

  /// Reads `[x, y, z]` as sent by the platform side.
  factory LookDirection.fromList(Object? value) {
    final list = value as List<Object?>;
    return LookDirection(
      (list[0] as num).toDouble(),
      (list[1] as num).toDouble(),
      (list[2] as num).toDouble(),
    );
  }

  final double x;
  final double y;
  final double z;

  /// Heading in radians, counter-clockwise seen from above. Meaningless when
  /// [horizontal] is close to 0 (camera pointing straight up or down).
  double get yaw => math.atan2(y, x);

  /// Elevation in radians: positive when the camera points up.
  double get pitch => math.asin(z.clamp(-1.0, 1.0));

  /// Length of the horizontal part, 1 when level, 0 when pointing straight
  /// up or down. Use it to ignore [yaw] when it is too small.
  double get horizontal => math.sqrt(x * x + y * y);

  @override
  String toString() => 'LookDirection($x, $y, $z)';
}
