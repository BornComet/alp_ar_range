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
  });

  static const viewType = 'alp_ar_range/view';

  final double plateWidthMeters;
  final double plateHeightMeters;
  final ValueChanged<int> onCreated;

  @override
  Widget build(BuildContext context) {
    final params = {
      'plateWidth': plateWidthMeters,
      'plateHeight': plateHeightMeters,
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
