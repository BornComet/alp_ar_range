import ARKit
import Flutter
import SceneKit
import UIKit

class ArRangeView: NSObject, FlutterPlatformView, ARSessionDelegate, FlutterStreamHandler {
  private let sceneView: ARSCNView
  private let eventChannel: FlutterEventChannel
  private var sink: FlutterEventSink?
  private let plateWidth: Float
  private let plateHeight: Float
  private let plateDistance: Float
  private let plateElevation: Float
  private let onDispose: () -> Void

  private var phase = "scanning"
  /// Smoothed horizontal look direction (x, z) while placing.
  private var direction: simd_float2?
  private var previewTransform: simd_float4x4?
  private var plateAnchor: ARAnchor?
  private var interrupted = false
  private var paused = false
  private var disposed = false
  private var pendingFailure: String?

  /// Assumed eye height (m) when no ground plane is tracked.
  private static let defaultEyeHeight: Float = 1.4
  /// Below this, the phone points too vertically to give a direction.
  private static let minHorizontalLook: Float = 0.2
  /// Share of the new look direction taken each frame.
  private static let smoothing: Float = 0.15

  init(
    frame: CGRect,
    viewId: Int64,
    plateWidth: Float,
    plateHeight: Float,
    plateDistance: Float,
    plateElevation: Float,
    messenger: FlutterBinaryMessenger,
    onDispose: @escaping () -> Void
  ) {
    sceneView = ARSCNView(frame: frame)
    eventChannel = FlutterEventChannel(name: "alp_ar_range/frames/\(viewId)", binaryMessenger: messenger)
    self.plateWidth = plateWidth
    self.plateHeight = plateHeight
    self.plateDistance = plateDistance
    self.plateElevation = plateElevation
    self.onDispose = onDispose
    super.init()
    sceneView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    sceneView.automaticallyUpdatesLighting = false
    sceneView.session.delegate = self
    eventChannel.setStreamHandler(self)
    run()
  }

  func view() -> UIView { sceneView }

  deinit { dispose() }

  func dispose() {
    guard !disposed else { return }
    disposed = true
    sceneView.session.pause()
    sceneView.session.delegate = nil
    sink = nil
    eventChannel.setStreamHandler(nil)
    onDispose()
  }

  private func sendFailure(_ failure: String) {
    guard let sink = sink else {
      pendingFailure = failure
      return
    }
    sink(["tracking": false, "failure": failure, "phase": phase, "planeArea": 0.0])
  }

  private func run() {
    guard ARWorldTrackingConfiguration.isSupported else {
      sendFailure("unsupported")
      return
    }
    let config = ARWorldTrackingConfiguration()
    config.planeDetection = [.horizontal]
    sceneView.session.run(config)
  }

  func setPhase(_ value: String) {
    phase = value
    if value == "placing" {
      direction = nil
      previewTransform = nil
    }
    if value != "anchored", let anchor = plateAnchor {
      sceneView.session.remove(anchor: anchor)
      plateAnchor = nil
    }
  }

  func confirmPlacement() {
    guard let transform = previewTransform else { return }
    let anchor = ARAnchor(name: "alp_ar_plate", transform: transform)
    sceneView.session.add(anchor: anchor)
    plateAnchor = anchor
    phase = "anchored"
  }

  func pause() {
    paused = true
    sceneView.session.pause()
  }

  func resume() {
    guard paused, !disposed else { return }
    paused = false
    run()
  }

  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    sink = events
    if let failure = pendingFailure {
      pendingFailure = nil
      sendFailure(failure)
    }
    return nil
  }

  func onCancel(withArguments arguments: Any?) -> FlutterError? {
    sink = nil
    return nil
  }

  func session(_ session: ARSession, didUpdate frame: ARFrame) {
    guard let sink = sink else { return }
    var tracking = false
    var failure = "none"
    switch frame.camera.trackingState {
    case .normal:
      tracking = !interrupted
    case .notAvailable:
      failure = "not_available"
    case .limited(let reason):
      switch reason {
      case .excessiveMotion: failure = "excessive_motion"
      case .insufficientFeatures: failure = "insufficient_features"
      case .initializing: failure = "initializing"
      case .relocalizing: failure = "relocalizing"
      @unknown default: failure = "limited"
      }
    }
    if interrupted { failure = "interrupted" }

    var event: [String: Any] = [
      "tracking": tracking,
      "failure": failure,
      "phase": phase,
      "planeArea": planeArea(frame),
    ]
    if let transform = plateTransform(frame), let corners = project(transform, camera: frame.camera) {
      event["corners"] = FlutterStandardTypedData(float64: corners.withUnsafeBufferPointer { Data(buffer: $0) })
    }
    sink(event)
  }

  func sessionWasInterrupted(_ session: ARSession) {
    interrupted = true
    sink?(["tracking": false, "failure": "interrupted", "phase": phase, "planeArea": 0.0])
  }

  func sessionInterruptionEnded(_ session: ARSession) {
    interrupted = false
    if !paused && !disposed { run() }
  }

  func session(_ session: ARSession, didFailWithError error: Error) {
    sendFailure("session_failed")
  }

  private func planeArea(_ frame: ARFrame) -> Double {
    var area: Float = 0
    for case let plane as ARPlaneAnchor in frame.anchors where plane.alignment == .horizontal {
      area += extentArea(plane)
    }
    return Double(area)
  }

  private func extentArea(_ plane: ARPlaneAnchor) -> Float {
    if #available(iOS 16.0, *) {
      return plane.planeExtent.width * plane.planeExtent.height
    }
    return plane.extent.x * plane.extent.z
  }

  private func plateTransform(_ frame: ARFrame) -> simd_float4x4? {
    switch phase {
    case "anchored":
      guard let id = plateAnchor?.identifier else { return nil }
      return frame.anchors.first { $0.identifier == id }?.transform ?? plateAnchor?.transform
    case "placing":
      if case .normal = frame.camera.trackingState, let transform = placeAhead(frame) {
        previewTransform = transform
      }
      return previewTransform
    default:
      return nil
    }
  }

  /// Plate transform at `plateDistance` straight ahead of the camera, along the
  /// horizontal direction the phone faces, the same for every player. The
  /// plate's bottom edge stands `plateElevation` above the ground, and it faces
  /// the camera. Returns nil while the phone points at the floor or the sky,
  /// so the last preview stays.
  private func placeAhead(_ frame: ARFrame) -> simd_float4x4? {
    let camera = frame.camera.transform
    let position = simd_make_float3(camera.columns.3)
    // The camera looks down -Z; keep the horizontal part.
    let look = -simd_make_float3(camera.columns.2)
    var forward = simd_float2(look.x, look.z)
    let length = simd_length(forward)
    guard length >= ArRangeView.minHorizontalLook else { return nil }
    forward /= length
    // Smoothing: the plate follows the phone without shaking with the hand.
    if let previous = direction {
      let mixed = previous * (1 - ArRangeView.smoothing) + forward * ArRangeView.smoothing
      let mixedLength = simd_length(mixed)
      if mixedLength > 1e-3 { forward = mixed / mixedLength }
    }
    direction = forward

    let center = simd_make_float3(
      position.x + forward.x * plateDistance,
      groundY(frame, below: position.y) + plateElevation + plateHeight / 2,
      position.z + forward.y * plateDistance
    )
    let yaw = atan2(-forward.x, -forward.y)
    var transform = simd_float4x4(simd_quatf(angle: yaw, axis: simd_make_float3(0, 1, 0)))
    transform.columns.3 = simd_make_float4(center, 1)
    return transform
  }

  /// Height of the largest horizontal plane below the camera (never a
  /// ceiling), or `defaultEyeHeight` below the camera when there is none.
  private func groundY(_ frame: ARFrame, below cameraY: Float) -> Float {
    var best: (area: Float, y: Float)?
    for case let plane as ARPlaneAnchor in frame.anchors where plane.alignment == .horizontal {
      // Pattern match: Classification is Equatable only from iOS 16; apps may target iOS 15.
      if ARPlaneAnchor.isClassificationSupported, case .ceiling = plane.classification { continue }
      let y = plane.transform.columns.3.y
      guard y < cameraY else { continue }
      let area = extentArea(plane)
      if best == nil || area > best!.area { best = (area, y) }
    }
    return best?.y ?? cameraY - ArRangeView.defaultEyeHeight
  }

  private func project(_ transform: simd_float4x4, camera: ARCamera) -> [Double]? {
    let w = plateWidth / 2
    let h = plateHeight / 2
    let local: [simd_float4] = [
      simd_make_float4(-w, h, 0, 1),
      simd_make_float4(w, h, 0, 1),
      simd_make_float4(w, -h, 0, 1),
      simd_make_float4(-w, -h, 0, 1),
    ]
    let view = camera.viewMatrix(for: .portrait)
    let viewport = sceneView.bounds.size
    var out: [Double] = []
    for corner in local {
      let world = transform * corner
      if (view * world).z >= 0 { return nil }
      let p = camera.projectPoint(simd_make_float3(world), orientation: .portrait, viewportSize: viewport)
      out.append(Double(p.x))
      out.append(Double(p.y))
    }
    return out
  }
}
