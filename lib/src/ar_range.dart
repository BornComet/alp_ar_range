import 'dart:async';

import 'package:flutter/services.dart';

import 'ar_frame.dart';
import 'look_direction.dart';

class AlpArRange {
  const AlpArRange();

  static const _methods = MethodChannel('alp_ar_range');

  Future<ArAvailability> availability({
    Duration timeout = const Duration(seconds: 3),
  }) async {
    final deadline = DateTime.now().add(timeout);
    while (true) {
      final String? status;
      try {
        status = await _methods.invokeMethod<String>('availability');
      } on PlatformException {
        return ArAvailability.unsupported;
      } on MissingPluginException {
        return ArAvailability.unsupported;
      }
      switch (status) {
        case 'supported':
          return ArAvailability.supported;
        case 'needs_install':
          return ArAvailability.needsInstall;
        case 'checking':
          if (DateTime.now().isAfter(deadline)) return ArAvailability.unsupported;
          await Future<void>.delayed(const Duration(milliseconds: 200));
        default:
          return ArAvailability.unsupported;
      }
    }
  }

  Future<bool> ensureInstalled({Duration timeout = const Duration(seconds: 60)}) async {
    try {
      return await _methods
              .invokeMethod<bool>('ensureInstalled')
              .timeout(timeout, onTimeout: () => false) ??
          false;
    } on PlatformException {
      return false;
    } on MissingPluginException {
      return false;
    }
  }

  Future<void> setPhase(int viewId, ArPhase phase) =>
      _invoke('setPhase', {'viewId': viewId, 'phase': phase.name});

  Future<void> confirmPlacement(int viewId) =>
      _invoke('confirmPlacement', {'viewId': viewId});

  Future<void> pause(int viewId) => _invoke('pause', {'viewId': viewId});

  Future<void> resume(int viewId) => _invoke('resume', {'viewId': viewId});

  Future<void> dispose(int viewId) => _invoke('dispose', {'viewId': viewId});

  /// Where the back camera points, about 60 times a second, from the OS
  /// sensor fusion (no AR session needed). Errors with a [PlatformException]
  /// (code `unavailable`) when the phone has no gyroscope-based orientation.
  ///
  /// One shared broadcast stream: several listeners are fine.
  Stream<LookDirection> lookDirections() => _look;

  static final Stream<LookDirection> _look = const EventChannel('alp_ar_range/look')
      .receiveBroadcastStream()
      .map(LookDirection.fromList);

  Stream<ArFrame> frames(int viewId) => EventChannel('alp_ar_range/frames/$viewId')
      .receiveBroadcastStream()
      .map((e) => ArFrame.fromMap(e as Map<Object?, Object?>));

  Future<void> _invoke(String method, Map<String, Object?> args) async {
    try {
      await _methods.invokeMethod<void>(method, args);
    } on PlatformException {
      // The view is gone or the session failed; the frame stream reports it.
    } on MissingPluginException {
      // Not available on this platform.
    }
  }
}
