import 'dart:math' as math;

import 'package:alp_ar_range/alp_ar_range.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

class _MockLook extends MockStreamHandler {
  MockStreamHandlerEventSink? sink;
  int listens = 0;
  int cancels = 0;

  @override
  void onListen(Object? arguments, MockStreamHandlerEventSink events) {
    listens++;
    sink = events;
  }

  @override
  void onCancel(Object? arguments) => cancels++;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('LookDirection', () {
    test('level and facing the x axis: yaw 0, pitch 0, fully horizontal', () {
      const look = LookDirection(1, 0, 0);
      expect(look.yaw, 0);
      expect(look.pitch, 0);
      expect(look.horizontal, 1);
    });

    test('turned a quarter left (counter-clockwise from above): yaw +90°', () {
      expect(const LookDirection(0, 1, 0).yaw, closeTo(math.pi / 2, 1e-12));
      expect(const LookDirection(0, -1, 0).yaw, closeTo(-math.pi / 2, 1e-12));
    });

    test('camera pointing up is a positive pitch', () {
      final up30 = LookDirection(math.cos(math.pi / 6), 0, math.sin(math.pi / 6));
      expect(up30.pitch, closeTo(math.pi / 6, 1e-12));
      expect(up30.horizontal, closeTo(math.cos(math.pi / 6), 1e-12));
    });

    test('phone flat, camera pointing at the floor: pitch -90°, nothing horizontal', () {
      const down = LookDirection(0, 0, -1);
      expect(down.pitch, closeTo(-math.pi / 2, 1e-12));
      expect(down.horizontal, 0);
    });

    test('a z slightly past ±1 from float rounding does not give NaN', () {
      expect(const LookDirection(0, 0, 1.0000001).pitch, closeTo(math.pi / 2, 1e-12));
    });

    test('reads the platform list, ints included', () {
      final look = LookDirection.fromList(<Object?>[0.5, 1, -0.25]);
      expect([look.x, look.y, look.z], [0.5, 1.0, -0.25]);
    });
  });

  group('AlpArRange.lookDirections', () {
    const channel = EventChannel('alp_ar_range/look');
    late _MockLook mock;

    setUp(() {
      mock = _MockLook();
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockStreamHandler(channel, mock);
    });

    tearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockStreamHandler(channel, null);
    });

    test('maps each platform event to a LookDirection', () async {
      final received = <LookDirection>[];
      final sub = const AlpArRange().lookDirections().listen(received.add);
      await pumpEventQueue();

      mock.sink!.success(<Object?>[0.0, 1.0, 0.0]);
      await pumpEventQueue();

      expect(received, hasLength(1));
      expect(received.single.yaw, closeTo(math.pi / 2, 1e-12));
      await sub.cancel();
    });

    test('several listeners share one sensor stream; cancelling one keeps the other', () async {
      final a = <LookDirection>[];
      final b = <LookDirection>[];
      final subA = const AlpArRange().lookDirections().listen(a.add);
      final subB = const AlpArRange().lookDirections().listen(b.add);
      await pumpEventQueue();
      expect(mock.listens, 1);

      mock.sink!.success(<Object?>[1.0, 0.0, 0.0]);
      await pumpEventQueue();
      expect(a, hasLength(1));
      expect(b, hasLength(1));

      await subA.cancel();
      await pumpEventQueue();
      expect(mock.cancels, 0);
      mock.sink!.success(<Object?>[1.0, 0.0, 0.0]);
      await pumpEventQueue();
      expect(a, hasLength(1));
      expect(b, hasLength(2));

      await subB.cancel();
      await pumpEventQueue();
      expect(mock.cancels, 1);
    });

    test('no sensor: the stream errors with code "unavailable"', () async {
      final errors = <Object>[];
      final sub = const AlpArRange().lookDirections().listen((_) {}, onError: errors.add);
      await pumpEventQueue();

      mock.sink!.error(code: 'unavailable', message: 'no sensor');
      await pumpEventQueue();

      expect(errors.single, isA<PlatformException>().having((e) => e.code, 'code', 'unavailable'));
      await sub.cancel();
    });
  });
}
