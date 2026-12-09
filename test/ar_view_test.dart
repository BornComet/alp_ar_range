import 'package:alp_ar_range/alp_ar_range.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  /// Builds [view] as on iOS and returns the params sent to the native view.
  Future<Map<Object?, Object?>> paramsOf(WidgetTester tester, AlpArView view) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.iOS;
    try {
      await tester.pumpWidget(Directionality(textDirection: TextDirection.ltr, child: view));
      final native = tester.widget<UiKitView>(find.byType(UiKitView));
      return native.creationParams! as Map<Object?, Object?>;
    } finally {
      debugDefaultTargetPlatformOverride = null;
    }
  }

  testWidgets('sends the fixed distance and elevation by default', (tester) async {
    final params = await paramsOf(
      tester,
      AlpArView(plateWidthMeters: 2.6, plateHeightMeters: 0.6, onCreated: (_) {}),
    );

    expect(params, {
      'plateWidth': 2.6,
      'plateHeight': 0.6,
      'plateDistance': 5.0,
      'plateElevation': 0.8,
    });
  });

  testWidgets('sends a custom distance and elevation', (tester) async {
    final params = await paramsOf(
      tester,
      AlpArView(
        plateWidthMeters: 2.6,
        plateHeightMeters: 0.6,
        plateDistanceMeters: 8,
        plateElevationMeters: 1,
        onCreated: (_) {},
      ),
    );

    expect(params['plateDistance'], 8.0);
    expect(params['plateElevation'], 1.0);
  });

  test('rejects a distance that is not positive', () {
    expect(
      () => AlpArView(
        plateWidthMeters: 2.6,
        plateHeightMeters: 0.6,
        plateDistanceMeters: 0,
        onCreated: (_) {},
      ),
      throwsAssertionError,
    );
  });
}
