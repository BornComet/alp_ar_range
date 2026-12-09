import 'package:flutter/foundation.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

class AlpArView extends StatelessWidget {
  const AlpArView({
    super.key,
    required this.plateWidthMeters,
    required this.plateHeightMeters,
    required this.onCreated,
    this.plateDistanceMeters = defaultPlateDistanceMeters,
    this.plateElevationMeters = defaultPlateElevationMeters,
  })  : assert(plateDistanceMeters > 0),
        assert(plateElevationMeters >= 0);

  static const viewType = 'alp_ar_range/view';
  static const defaultPlateDistanceMeters = 5.0;
  static const defaultPlateElevationMeters = 0.8;

  final double plateWidthMeters;
  final double plateHeightMeters;
  final ValueChanged<int> onCreated;

  /// Horizontal distance from the phone to the plate, the same for every
  /// player: the plate is placed straight ahead, never where the user taps.
  final double plateDistanceMeters;

  /// Height of the plate's bottom edge above the detected ground.
  final double plateElevationMeters;

  @override
  Widget build(BuildContext context) {
    final params = {
      'plateWidth': plateWidthMeters,
      'plateHeight': plateHeightMeters,
      'plateDistance': plateDistanceMeters,
      'plateElevation': plateElevationMeters,
    };
    switch (defaultTargetPlatform) {
      case TargetPlatform.iOS:
        return UiKitView(
          viewType: viewType,
          creationParams: params,
          creationParamsCodec: const StandardMessageCodec(),
          hitTestBehavior: PlatformViewHitTestBehavior.transparent,
          onPlatformViewCreated: onCreated,
        );
      case TargetPlatform.android:
        return AndroidView(
          viewType: viewType,
          creationParams: params,
          creationParamsCodec: const StandardMessageCodec(),
          hitTestBehavior: PlatformViewHitTestBehavior.transparent,
          onPlatformViewCreated: onCreated,
        );
      default:
        return const ColoredBox(color: Color(0xFF000000));
    }
  }
}
