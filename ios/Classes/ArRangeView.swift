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
  private let onDispose: () -> Void

  private var phase = "scanning"
  private var placementPoint: CGPoint?
  private var previewTransform: simd_float4x4?
  private var plateAnchor: ARAnchor?
  private var interrupted = false
  private var paused = false
  private var disposed = false
  private var pendingFailure: String?

  private static let maxDistance: Float = 12
  private static let liftAboveGround: Float = 0.25

  init(
    frame: CGRect,
    viewId: Int64,
    plateWidth: Float,
    plateHeight: Float,
    messenger: FlutterBinaryMessenger,
    onDispose: @escaping () -> Void
  ) {
    sceneView = ARSCNView(frame: frame)
    eventChannel = FlutterEventChannel(name: "alp_ar_range/frames/\(viewId)", binaryMessenger: messenger)
    self.plateWidth = plateWidth
    self.plateHeight = plateHeight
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
    if value != "anchored", let anchor = plateAnchor {
      sceneView.session.remove(anchor: anchor)
      plateAnchor = nil
    }
  }

  func setPlacementPoint(_ point: CGPoint?) { placementPoint = point }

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
      if #available(iOS 16.0, *) {
        area += plane.planeExtent.width * plane.planeExtent.height
      } else {
        area += plane.extent.x * plane.extent.z
      }
    }
    return Double(area)
  }

  private func plateTransform(_ frame: ARFrame) -> simd_float4x4? {
    switch phase {
    case "anchored":
      guard let id = plateAnchor?.identifier else { return nil }
      return frame.anchors.first { $0.identifier == id }?.transform ?? plateAnchor?.transform
    case "placing":
      previewTransform = placeOnGround(frame)
      return previewTransform
    default:
      return nil
    }
  }

  private func placeOnGround(_ frame: ARFrame) -> simd_float4x4? {
    let bounds = sceneView.bounds
    let point = placementPoint ?? CGPoint(x: bounds.midX, y: bounds.midY)
    guard
      let query = sceneView.raycastQuery(from: point, allowing: .estimatedPlane, alignment: .horizontal),
      let hit = sceneView.session.raycast(query).first
    else { return previewTransform }

    let camera = frame.camera.transform.columns.3
    var ground = simd_make_float3(hit.worldTransform.columns.3)
    let flat = simd_make_float3(ground.x - camera.x, 0, ground.z - camera.z)
    let distance = simd_length(flat)
    if distance > ArRangeView.maxDistance, distance > 0 {
      let clamped = flat / distance * ArRangeView.maxDistance
      ground = simd_make_float3(camera.x + clamped.x, ground.y, camera.z + clamped.z)
    }
    let center = ground + simd_make_float3(0, plateHeight / 2 + ArRangeView.liftAboveGround, 0)
    let yaw = atan2(camera.x - center.x, camera.z - center.z)
    var transform = simd_float4x4(simd_quatf(angle: yaw, axis: simd_make_float3(0, 1, 0)))
    transform.columns.3 = simd_make_float4(center, 1)
    return transform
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
