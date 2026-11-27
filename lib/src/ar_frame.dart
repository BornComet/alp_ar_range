import 'dart:typed_data';
import 'dart:ui';

enum ArPhase { scanning, placing, anchored }

enum ArAvailability { supported, needsInstall, unsupported }

enum ArTrackingFailure {
  none('none'),
  initializing('initializing'),
  relocalizing('relocalizing'),
  excessiveMotion('excessive_motion'),
  insufficientFeatures('insufficient_features'),
  insufficientLight('insufficient_light'),
  interrupted('interrupted'),
  sessionFailed('session_failed'),
  unsupported('unsupported'),
  other('other');

  const ArTrackingFailure(this.wireName);

  final String wireName;

  bool get isFatal => this == sessionFailed || this == unsupported;

  static ArTrackingFailure fromWire(Object? value) => value == null
      ? none
      : values.firstWhere((f) => f.wireName == value, orElse: () => other);
}

class ArFrame {
  const ArFrame({
    required this.tracking,
    required this.failure,
    required this.phase,
    required this.planeArea,
    this.corners,
  });

  final bool tracking;
  final ArTrackingFailure failure;
  final ArPhase phase;
  final double planeArea;

  final List<Offset>? corners;

  factory ArFrame.fromMap(Map<Object?, Object?> map) {
    final raw = map['corners'];
    final values = raw is Float64List
        ? raw
        : raw is List
            ? Float64List.fromList([for (final v in raw) (v as num).toDouble()])
            : Float64List(0);
    final corners = [
      for (var i = 0; i + 1 < values.length; i += 2) Offset(values[i], values[i + 1]),
    ];
    return ArFrame(
      tracking: map['tracking'] == true,
      failure: ArTrackingFailure.fromWire(map['failure']),
      phase: ArPhase.values.firstWhere(
        (p) => p.name == map['phase'],
        orElse: () => ArPhase.scanning,
      ),
      planeArea: (map['planeArea'] as num?)?.toDouble() ?? 0,
      corners: corners.length == 4 ? corners : null,
    );
  }
}
