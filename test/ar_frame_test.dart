import 'dart:typed_data';

import 'package:alp_ar_range/alp_ar_range.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('a frame with 4 corners parses them as offsets', () {
    final f = ArFrame.fromMap({
      'tracking': true,
      'failure': 'none',
      'phase': 'anchored',
      'planeArea': 0.8,
      'corners': Float64List.fromList([1, 2, 3, 4, 5, 6, 7, 8]),
    });
    expect(f.tracking, isTrue);
    expect(f.phase, ArPhase.anchored);
    expect(f.planeArea, 0.8);
    expect(f.corners, const [Offset(1, 2), Offset(3, 4), Offset(5, 6), Offset(7, 8)]);
  });

  test('missing or partial corners give null, unknown phase gives scanning', () {
    final f = ArFrame.fromMap({'corners': [1.0, 2.0], 'phase': 'x'});
    expect(f.corners, isNull);
    expect(f.phase, ArPhase.scanning);
    expect(f.tracking, isFalse);
    expect(f.failure, ArTrackingFailure.none);
  });

  test('failure names from native map to the enum, unknown ones to other', () {
    ArTrackingFailure parse(String name) => ArFrame.fromMap({'failure': name}).failure;
    expect(parse('excessive_motion'), ArTrackingFailure.excessiveMotion);
    expect(parse('insufficient_light'), ArTrackingFailure.insufficientLight);
    expect(parse('session_failed'), ArTrackingFailure.sessionFailed);
    expect(parse('session_failed').isFatal, isTrue);
    expect(parse('bad_state'), ArTrackingFailure.other);
    expect(parse('bad_state').isFatal, isFalse);
  });
}
