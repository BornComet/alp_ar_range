import CoreMotion
import Flutter

/// Streams where the back camera points, as `[x, y, z]` in a gravity-aligned frame
/// (z up, arbitrary heading), from Core Motion's fused attitude (bias-corrected).
class LookStreamHandler: NSObject, FlutterStreamHandler {
  private let motion = CMMotionManager()

  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    motion.stopDeviceMotionUpdates()
    guard motion.isDeviceMotionAvailable else {
      // Sent on the stream: an error returned from onListen never reaches the Dart listener.
      events(FlutterError(code: "unavailable", message: "Device motion is not available", details: nil))
      return nil
    }
    motion.deviceMotionUpdateInterval = 1.0 / 60.0
    motion.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: .main) { data, error in
      guard let data = data else {
        if let error = error {
          events(FlutterError(code: "unavailable", message: error.localizedDescription, details: nil))
        }
        return
      }
      let look = LookStreamHandler.look(data)
      events([look.x, look.y, look.z])
    }
    return nil
  }

  func onCancel(withArguments arguments: Any?) -> FlutterError? {
    motion.stopDeviceMotionUpdates()
    return nil
  }

  /// The camera looks along the device's -Z axis. `gravity` (device frame, documented) tells which
  /// way the attitude matrix maps frames: it equals minus the reference "down" seen from the device,
  /// i.e. minus the third column when the matrix maps reference → device, or minus the third row
  /// otherwise. The look direction in the reference frame is then minus the other one.
  static func look(_ data: CMDeviceMotion) -> (x: Double, y: Double, z: Double) {
    let m = data.attitude.rotationMatrix
    let g = data.gravity
    let column = (m.m13, m.m23, m.m33)
    let row = (m.m31, m.m32, m.m33)
    func distance(_ v: (Double, Double, Double)) -> Double {
      let dx = g.x + v.0, dy = g.y + v.1, dz = g.z + v.2
      return dx * dx + dy * dy + dz * dz
    }
    let v = distance(column) <= distance(row) ? row : column
    return (-v.0, -v.1, -v.2)
  }
}
