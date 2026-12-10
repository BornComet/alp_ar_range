import ARKit
import Flutter
import UIKit

public class AlpArRangePlugin: NSObject, FlutterPlugin {
  private var views: [Int64: ArRangeView] = [:]
  private let lookHandler = LookStreamHandler()

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = AlpArRangePlugin()
    let channel = FlutterMethodChannel(name: "alp_ar_range", binaryMessenger: registrar.messenger())
    registrar.addMethodCallDelegate(instance, channel: channel)
    let factory = ArRangeViewFactory(messenger: registrar.messenger(), plugin: instance)
    registrar.register(factory, withId: "alp_ar_range/view")
    let look = FlutterEventChannel(name: "alp_ar_range/look", binaryMessenger: registrar.messenger())
    look.setStreamHandler(instance.lookHandler)
  }

  func add(_ view: ArRangeView, id: Int64) { views[id] = view }
  func remove(id: Int64) { views[id] = nil }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    let args = call.arguments as? [String: Any] ?? [:]
    let view = (args["viewId"] as? NSNumber).flatMap { views[$0.int64Value] }
    switch call.method {
    case "availability":
      result(ARWorldTrackingConfiguration.isSupported ? "supported" : "unsupported")
    case "ensureInstalled":
      result(ARWorldTrackingConfiguration.isSupported)
    case "setPhase":
      view?.setPhase(args["phase"] as? String ?? "scanning")
      result(nil)
    case "confirmPlacement":
      view?.confirmPlacement()
      result(nil)
    case "pause":
      view?.pause()
      result(nil)
    case "resume":
      view?.resume()
      result(nil)
    case "dispose":
      view?.dispose()
      result(nil)
    default:
      result(FlutterMethodNotImplemented)
    }
  }
}

class ArRangeViewFactory: NSObject, FlutterPlatformViewFactory {
  private let messenger: FlutterBinaryMessenger
  private weak var plugin: AlpArRangePlugin?

  init(messenger: FlutterBinaryMessenger, plugin: AlpArRangePlugin) {
    self.messenger = messenger
    self.plugin = plugin
    super.init()
  }

  func createArgsCodec() -> FlutterMessageCodec & NSObjectProtocol {
    FlutterStandardMessageCodec.sharedInstance()
  }

  func create(withFrame frame: CGRect, viewIdentifier viewId: Int64, arguments args: Any?) -> FlutterPlatformView {
    let params = args as? [String: Any] ?? [:]
    let view = ArRangeView(
      frame: frame,
      viewId: viewId,
      plateWidth: Float((params["plateWidth"] as? NSNumber)?.doubleValue ?? 2.6),
      plateHeight: Float((params["plateHeight"] as? NSNumber)?.doubleValue ?? 0.6),
      plateDistance: Float((params["plateDistance"] as? NSNumber)?.doubleValue ?? 5),
      plateElevation: Float((params["plateElevation"] as? NSNumber)?.doubleValue ?? 0.8),
      messenger: messenger,
      onDispose: { [weak plugin] in plugin?.remove(id: viewId) }
    )
    plugin?.add(view, id: viewId)
    return view
  }
}
