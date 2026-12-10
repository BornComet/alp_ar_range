package com.alpvengers.alp_ar_range

import android.app.Activity
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.ar.core.ArCoreApk
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.embedding.engine.plugins.lifecycle.HiddenLifecycleReference
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

/** ARCore session that anchors a flat plate on the ground (Android side of `alp_ar_range`). */
class AlpArRangePlugin : FlutterPlugin, MethodChannel.MethodCallHandler, ActivityAware {

    private var channel: MethodChannel? = null
    private var lookChannel: EventChannel? = null
    private var lookHandler: LookStreamHandler? = null
    private var appContext: Context? = null
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var pendingInstall: MethodChannel.Result? = null
    private var hostResumed = true
    private val views = HashMap<Int, ArRangeView>()

    private val lifecycleObserver = LifecycleEventObserver { _: LifecycleOwner, event: Lifecycle.Event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> onHostResume()
            Lifecycle.Event.ON_PAUSE -> onHostPause()
            else -> Unit
        }
    }

    // ───────────────────────────── FlutterPlugin ─────────────────────────────

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL).also { it.setMethodCallHandler(this) }
        binding.platformViewRegistry.registerViewFactory(VIEW_TYPE, ViewFactory(binding.binaryMessenger))
        val handler = LookStreamHandler(binding.applicationContext)
        lookHandler = handler
        lookChannel = EventChannel(binding.binaryMessenger, LOOK_CHANNEL).also { it.setStreamHandler(handler) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        lookChannel?.setStreamHandler(null)
        lookChannel = null
        lookHandler?.stop()
        lookHandler = null
        appContext = null
        for (view in views.values.toList()) view.dispose()
        views.clear()
    }

    // ───────────────────────────── ActivityAware ─────────────────────────────

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() {
        lifecycle?.removeObserver(lifecycleObserver)
        lifecycle = null
        activity = null
    }

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        activity = binding.activity
        lifecycle = (binding.lifecycle as? HiddenLifecycleReference)?.lifecycle
        // Replays ON_RESUME at once when the activity is already resumed.
        lifecycle?.addObserver(lifecycleObserver)
    }

    private fun detach() {
        lifecycle?.removeObserver(lifecycleObserver)
        lifecycle = null
        activity = null
        completeInstall(false)
    }

    private fun onHostResume() {
        hostResumed = true
        for (view in views.values) view.onHostResume()
        val result = pendingInstall ?: return
        val activity = activity
        pendingInstall = null
        if (activity == null) {
            result.success(false)
            return
        }
        val installed = try {
            ArCoreApk.getInstance().requestInstall(activity, false) == ArCoreApk.InstallStatus.INSTALLED
        } catch (e: Exception) {
            false
        }
        result.success(installed)
    }

    private fun onHostPause() {
        hostResumed = false
        for (view in views.values) view.onHostPause()
    }

    // ───────────────────────────── Methods ─────────────────────────────

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val view = (call.argument<Any>("viewId") as? Number)?.let { views[it.toInt()] }
        when (call.method) {
            "availability" -> result.success(availability())
            "ensureInstalled" -> ensureInstalled(result)
            "setPhase" -> {
                view?.setPhase(call.argument<String>("phase") ?: ArRangeView.PHASE_SCANNING)
                result.success(null)
            }
            "confirmPlacement" -> {
                view?.confirmPlacement()
                result.success(null)
            }
            "pause" -> {
                view?.pause()
                result.success(null)
            }
            "resume" -> {
                view?.resume()
                result.success(null)
            }
            "dispose" -> result.success(null)
            else -> result.notImplemented()
        }
    }

    private fun availability(): String {
        val context = activity ?: appContext ?: return "unsupported"
        val availability = try {
            ArCoreApk.getInstance().checkAvailability(context)
        } catch (e: Exception) {
            return "unsupported"
        }
        return when (availability) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> "supported"
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> "needs_install"
            ArCoreApk.Availability.UNKNOWN_CHECKING -> "checking"
            else -> "unsupported"
        }
    }

    private fun ensureInstalled(result: MethodChannel.Result) {
        val activity = activity
        if (activity == null) {
            result.success(false)
            return
        }
        // Only one install flow at a time: the previous caller gets false.
        completeInstall(false)
        try {
            when (ArCoreApk.getInstance().requestInstall(activity, true)) {
                ArCoreApk.InstallStatus.INSTALLED -> result.success(true)
                // The Play Store flow is running; it ends when the activity resumes.
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> pendingInstall = result
            }
        } catch (e: Exception) {
            // UnavailableUserDeclinedInstallationException, device not compatible, ...
            result.success(false)
        }
    }

    private fun completeInstall(value: Boolean) {
        val result = pendingInstall ?: return
        pendingInstall = null
        result.success(value)
    }

    // ───────────────────────────── Views ─────────────────────────────

    private inner class ViewFactory(
        private val messenger: BinaryMessenger,
    ) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
        override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
            val params = args as? Map<*, *>
            val view = ArRangeView(
                context = context,
                activity = activity,
                viewId = viewId,
                plateWidth = ((params?.get("plateWidth") as? Number)?.toFloat()) ?: DEFAULT_PLATE_WIDTH,
                plateHeight = ((params?.get("plateHeight") as? Number)?.toFloat()) ?: DEFAULT_PLATE_HEIGHT,
                plateDistance = ((params?.get("plateDistance") as? Number)?.toFloat()) ?: DEFAULT_PLATE_DISTANCE,
                plateElevation = ((params?.get("plateElevation") as? Number)?.toFloat()) ?: DEFAULT_PLATE_ELEVATION,
                messenger = messenger,
                hostResumed = hostResumed,
                onDispose = { views.remove(viewId) },
            )
            views[viewId] = view
            return view
        }
    }

    private companion object {
        const val CHANNEL = "alp_ar_range"
        const val VIEW_TYPE = "alp_ar_range/view"
        const val LOOK_CHANNEL = "alp_ar_range/look"
        const val DEFAULT_PLATE_WIDTH = 2.6f
        const val DEFAULT_PLATE_HEIGHT = 0.6f
        const val DEFAULT_PLATE_DISTANCE = 5f
        const val DEFAULT_PLATE_ELEVATION = 0.8f
    }
}
