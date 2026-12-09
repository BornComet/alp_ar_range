package com.alpvengers.alp_ar_range

import android.app.Activity
import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.platform.PlatformView
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ARCore view: camera feed, horizontal plane detection and the anchor of the
 * plate. The plate is not rendered here: every frame its corners are projected
 * on screen and sent to Flutter, which draws it as an overlay.
 *
 * Threads: commands arrive on the main thread; [onDrawFrame] runs on the GL
 * thread. Anchors are only created and detached on the GL thread.
 */
internal class ArRangeView(
    private val context: Context,
    private val activity: Activity?,
    viewId: Int,
    private val plateWidth: Float,
    private val plateHeight: Float,
    private val plateDistance: Float,
    private val plateElevation: Float,
    messenger: BinaryMessenger,
    hostResumed: Boolean,
    private val onDispose: () -> Unit,
) : PlatformView, GLSurfaceView.Renderer, EventChannel.StreamHandler {

    private val density = context.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    private val main = Handler(Looper.getMainLooper())
    private val eventChannel = EventChannel(messenger, "alp_ar_range/frames/$viewId")
    private val background = BackgroundRenderer()

    private val surface = GLSurfaceView(context).apply {
        preserveEGLContextOnPause = true
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(this@ArRangeView)
        renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    @Volatile private var session: Session? = null
    private var sink: EventChannel.EventSink? = null
    private var sessionFailed = false
    private var disposed = false

    // Run state (main thread): the session runs only when neither Dart nor the host paused it.
    private var dartPaused = false
    private var hostPaused = !hostResumed
    @Volatile private var running = false

    // Commands from Flutter (main thread), read by the GL thread.
    @Volatile private var phase = PHASE_SCANNING
    @Volatile private var resetDirection = true
    @Volatile private var confirmRequested = false
    @Volatile private var confirmPose: Pose? = null

    // Placement state (written on the GL thread).
    @Volatile private var previewPose: Pose? = null
    /** Smoothed horizontal look direction (x, z) while placing. */
    private var direction: FloatArray? = null
    private var anchor: Anchor? = null
    private var anchorPose: Pose? = null
    private var viewWidth = 0
    private var viewHeight = 0

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewProj = FloatArray(16)
    private val tmpIn = FloatArray(4)
    private val tmpOut = FloatArray(4)

    /** Only one pending send to Flutter at a time (avoids flooding the main thread). */
    private val emitPending = AtomicBoolean(false)

    init {
        eventChannel.setStreamHandler(this)
        try {
            session = Session(activity ?: context).also { s ->
                s.configure(
                    Config(s).apply {
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                        focusMode = Config.FocusMode.AUTO
                        // BLOCKING: one render per camera image, no GPU/CPU overload.
                        updateMode = Config.UpdateMode.BLOCKING
                        lightEstimationMode = Config.LightEstimationMode.DISABLED
                    },
                )
            }
        } catch (e: Exception) {
            // UnavailableArcoreNotInstalledException, UnavailableDeviceNotCompatibleException,
            // UnavailableSdkTooOldException, UnavailableApkTooOldException, ...
            Log.e(TAG, "Unable to create the ARCore session", e)
            failSession()
        }
        updateRunState()
    }

    override fun getView(): View = surface

    override fun dispose() {
        if (disposed) return
        disposed = true
        stop()
        eventChannel.setStreamHandler(null)
        sink = null
        session?.close()
        session = null
        onDispose()
    }

    // ───────────────────────────── Commands (main thread) ─────────────────────────────

    fun setPhase(value: String) {
        if (value != PHASE_ANCHORED) {
            confirmRequested = false
            confirmPose = null
        }
        // The GL thread restarts the placement direction when placing begins.
        if (value == PHASE_PLACING) {
            previewPose = null
            resetDirection = true
        }
        // The GL thread detaches the anchor when the phase is not anchored.
        phase = value
    }

    fun confirmPlacement() {
        val pose = previewPose ?: return
        confirmPose = pose
        confirmRequested = true
        phase = PHASE_ANCHORED
    }

    fun pause() {
        dartPaused = true
        updateRunState()
    }

    fun resume() {
        dartPaused = false
        updateRunState()
    }

    fun onHostPause() {
        hostPaused = true
        updateRunState()
    }

    fun onHostResume() {
        hostPaused = false
        updateRunState()
    }

    private fun updateRunState() {
        if (!disposed && !dartPaused && !hostPaused) start() else stop()
    }

    private fun start() {
        if (running) return
        val s = session ?: run {
            surface.onPause()
            return
        }
        try {
            s.resume()
            surface.onResume()
            running = true
        } catch (e: Exception) {
            // CameraNotAvailableException, SecurityException (no camera permission), ...
            Log.e(TAG, "Unable to resume the ARCore session", e)
            surface.onPause()
            failSession()
        }
    }

    /** Pauses rendering, then the session, which releases the camera. */
    private fun stop() {
        surface.onPause()
        if (!running) return
        running = false
        try {
            session?.pause()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to pause the ARCore session", e)
        }
    }

    // ───────────────────────────── Events (main thread) ─────────────────────────────

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
        if (sessionFailed) events?.success(failureEvent())
    }

    override fun onCancel(arguments: Any?) {
        sink = null
    }

    private fun failSession() {
        sessionFailed = true
        sink?.success(failureEvent())
    }

    private fun failureEvent(): Map<String, Any> = hashMapOf(
        "tracking" to false,
        "failure" to FAILURE_SESSION,
        "phase" to phase,
        "planeArea" to 0.0,
    )

    /** Posts [event] on the main thread, dropping it while a previous one is pending. */
    private fun emit(event: Map<String, Any>) {
        if (!emitPending.compareAndSet(false, true)) return
        main.post {
            emitPending.set(false)
            if (!disposed) sink?.success(event)
        }
    }

    // ───────────────────────────── GL thread ─────────────────────────────

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.createOnGlThread()
        session?.setCameraTextureName(background.textureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewWidth = width
        viewHeight = height
        session?.setDisplayGeometry(displayRotation(), width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (!running) return
        try {
            val frame = s.update()
            background.draw(frame)
            emit(frameEvent(s, frame))
        } catch (e: Exception) {
            Log.w(TAG, "ARCore frame failed", e)
        }
    }

    private fun frameEvent(s: Session, frame: Frame): Map<String, Any> {
        val camera = frame.camera
        val state = camera.trackingState
        val tracking = state == TrackingState.TRACKING
        val currentPhase = phase

        if (currentPhase != PHASE_ANCHORED) {
            anchor?.detach()
            anchor = null
            anchorPose = null
        }

        val event = HashMap<String, Any>()
        event["tracking"] = tracking
        event["failure"] = if (tracking) "none" else failureName(camera.trackingFailureReason)
        event["planeArea"] = planeArea(s)

        if (state != TrackingState.STOPPED && currentPhase != PHASE_SCANNING) {
            camera.getProjectionMatrix(projMatrix, 0, NEAR, FAR)
            camera.getViewMatrix(viewMatrix, 0)
            Matrix.multiplyMM(viewProj, 0, projMatrix, 0, viewMatrix, 0)

            val pose = if (currentPhase == PHASE_PLACING) {
                if (tracking) placeAhead(s, camera)?.let { previewPose = it }
                previewPose
            } else {
                anchoredPose(s, tracking)
            }
            pose?.let { projectPlate(it) }?.let { event["corners"] = it }
        }
        event["phase"] = phase
        return event
    }

    private fun failureName(reason: TrackingFailureReason): String = when (reason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "insufficient_light"
        TrackingFailureReason.EXCESSIVE_MOTION -> "excessive_motion"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "insufficient_features"
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "camera_unavailable"
        TrackingFailureReason.BAD_STATE -> "bad_state"
        else -> "none"
    }

    private fun isGround(plane: Plane) =
        plane.trackingState == TrackingState.TRACKING && plane.subsumedBy == null &&
            plane.type == Plane.Type.HORIZONTAL_UPWARD_FACING

    private fun planeArea(s: Session): Double {
        var area = 0.0
        for (plane in s.getAllTrackables(Plane::class.java)) {
            if (isGround(plane)) area += plane.extentX.toDouble() * plane.extentZ
        }
        return area
    }

    /** Creates the anchor requested by [confirmPlacement], then returns the plate pose. */
    private fun anchoredPose(s: Session, tracking: Boolean): Pose? {
        if (confirmRequested && tracking) {
            val pose = confirmPose
            if (pose != null) {
                try {
                    val created = s.createAnchor(pose)
                    anchor?.detach()
                    anchor = created
                    anchorPose = pose
                    confirmRequested = false
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to create the plate anchor", e)
                }
            } else {
                confirmRequested = false
            }
        }
        val a = anchor
        return when {
            a != null && a.trackingState != TrackingState.STOPPED -> a.pose
            a != null -> anchorPose
            confirmRequested -> confirmPose
            else -> null
        }
    }

    /**
     * Plate pose at [plateDistance] straight ahead of the camera, along the
     * horizontal direction the phone faces, the same for every player. The
     * plate's bottom edge stands [plateElevation] above the largest ground
     * plane below the camera (or [DEFAULT_EYE_HEIGHT] below the camera when
     * there is none), and it faces the camera. Returns null while the phone
     * points at the floor or the sky, so the last preview stays.
     */
    private fun placeAhead(s: Session, camera: Camera): Pose? {
        if (resetDirection) {
            resetDirection = false
            direction = null
        }
        val pose = camera.pose
        val cam = pose.translation
        // The camera looks down -Z; keep the horizontal part.
        val z = pose.zAxis
        var fx = -z[0]
        var fz = -z[2]
        val length = sqrt(fx * fx + fz * fz)
        if (length < MIN_HORIZONTAL_LOOK) return null
        fx /= length
        fz /= length
        // Smoothing: the plate follows the phone without shaking with the hand.
        direction?.let { previous ->
            val sx = previous[0] * (1 - SMOOTHING) + fx * SMOOTHING
            val sz = previous[1] * (1 - SMOOTHING) + fz * SMOOTHING
            val mixed = sqrt(sx * sx + sz * sz)
            if (mixed > 1e-3f) {
                fx = sx / mixed
                fz = sz / mixed
            }
        }
        direction = floatArrayOf(fx, fz)

        val groundY = s.getAllTrackables(Plane::class.java)
            .filter { isGround(it) && it.centerPose.ty() < cam[1] }
            .maxByOrNull { it.extentX * it.extentZ }
            ?.centerPose?.ty() ?: (cam[1] - DEFAULT_EYE_HEIGHT)
        val cx = cam[0] + fx * plateDistance
        val cy = groundY + plateElevation + plateHeight / 2
        val cz = cam[2] + fz * plateDistance
        // Rotation about Y so the plate's +Z faces the camera.
        val yaw = atan2(-fx, -fz)
        return Pose(floatArrayOf(cx, cy, cz), floatArrayOf(0f, sin(yaw / 2), 0f, cos(yaw / 2)))
    }

    /** Plate corners (TL, TR, BR, BL) in logical pixels, or null when one is behind the camera. */
    private fun projectPlate(pose: Pose): DoubleArray? {
        val w = plateWidth / 2
        val h = plateHeight / 2
        val local = arrayOf(
            floatArrayOf(-w, h, 0f), floatArrayOf(w, h, 0f),
            floatArrayOf(w, -h, 0f), floatArrayOf(-w, -h, 0f),
        )
        val corners = DoubleArray(8)
        for ((i, p) in local.withIndex()) {
            if (!project(pose.transformPoint(p), corners, i * 2)) return null
        }
        return corners
    }

    private fun project(p: FloatArray, out: DoubleArray, i: Int): Boolean {
        tmpIn[0] = p[0]; tmpIn[1] = p[1]; tmpIn[2] = p[2]; tmpIn[3] = 1f
        Matrix.multiplyMV(tmpOut, 0, viewProj, 0, tmpIn, 0)
        if (tmpOut[3] <= 1e-4f) return false
        val ndcX = tmpOut[0] / tmpOut[3]
        val ndcY = tmpOut[1] / tmpOut[3]
        out[i] = ((ndcX + 1) / 2 * viewWidth / density).toDouble()
        out[i + 1] = ((1 - ndcY) / 2 * viewHeight / density).toDouble()
        return true
    }

    private fun displayRotation(): Int = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (activity?.display ?: context.display).rotation
        } else {
            val windowManager = activity?.windowManager
                ?: context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    } catch (e: Exception) {
        0
    }

    companion object {
        private const val TAG = "AlpArRange"
        const val PHASE_SCANNING = "scanning"
        const val PHASE_PLACING = "placing"
        const val PHASE_ANCHORED = "anchored"
        private const val FAILURE_SESSION = "session_failed"
        /** Assumed eye height (m) when no ground plane is tracked. */
        private const val DEFAULT_EYE_HEIGHT = 1.4f
        /** Below this, the phone points too vertically to give a direction. */
        private const val MIN_HORIZONTAL_LOOK = 0.2f
        /** Share of the new look direction taken each frame. */
        private const val SMOOTHING = 0.15f
        private const val NEAR = 0.05f
        private const val FAR = 200f
    }
}
