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
    @Volatile private var placementX = -1f
    @Volatile private var placementY = -1f
    @Volatile private var confirmRequested = false
    @Volatile private var confirmPose: Pose? = null

    // Placement state (written on the GL thread).
    @Volatile private var previewPose: Pose? = null
    private var anchor: Anchor? = null
    private var anchorPose: Pose? = null
    private var viewWidth = 0
    private var viewHeight = 0

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewProj = FloatArray(16)
    private val invViewProj = FloatArray(16)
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
        // The GL thread detaches the anchor when the phase is not anchored.
        phase = value
    }

    /** [x], [y] in logical pixels; a negative value means the centre of the view. */
    fun setPlacementPoint(x: Double, y: Double) {
        if (x < 0 || y < 0) {
            placementX = -1f
            placementY = -1f
        } else {
            placementX = (x * density).toFloat()
            placementY = (y * density).toFloat()
        }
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
                if (tracking) placeOnGround(s, frame, camera)?.let { previewPose = it }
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
     * Plate pose under the aimed point: ARCore hit-test inside a ground plane
     * polygon, otherwise the aiming ray on the largest ground plane (ARCore
     * polygons are often incomplete). The plate stands upright above the
     * ground, faces the camera, and stays within [MAX_DISTANCE] of it.
     */
    private fun placeOnGround(s: Session, frame: Frame, camera: Camera): Pose? {
        if (viewWidth == 0 || viewHeight == 0) return null
        val x = if (placementX < 0) viewWidth / 2f else placementX
        val y = if (placementY < 0) viewHeight / 2f else placementY
        val cam = camera.pose.translation

        val hit = frame.hitTest(x, y).firstOrNull {
            val t = it.trackable
            t is Plane && isGround(t) && t.isPoseInPolygon(it.hitPose)
        }
        val ground = hit?.hitPose?.translation ?: run {
            val plane = s.getAllTrackables(Plane::class.java)
                .filter { isGround(it) }
                .maxByOrNull { it.extentX * it.extentZ } ?: return null
            rayOnPlane(x, y, plane.centerPose.ty()) ?: return null
        }

        val fx = ground[0] - cam[0]
        val fz = ground[2] - cam[2]
        val distance = sqrt(fx * fx + fz * fz)
        if (distance > MAX_DISTANCE) {
            ground[0] = cam[0] + fx / distance * MAX_DISTANCE
            ground[2] = cam[2] + fz / distance * MAX_DISTANCE
        }
        val cx = ground[0]
        val cy = ground[1] + plateHeight / 2 + LIFT_ABOVE_GROUND
        val cz = ground[2]
        if (sqrt((cam[0] - cx) * (cam[0] - cx) + (cam[2] - cz) * (cam[2] - cz)) < 1e-3f) return null
        // Rotation about Y so the plate's +Z faces the camera.
        val yaw = atan2(cam[0] - cx, cam[2] - cz)
        return Pose(floatArrayOf(cx, cy, cz), floatArrayOf(0f, sin(yaw / 2), 0f, cos(yaw / 2)))
    }

    /** Intersection of the camera ray through view pixel (x, y) with the plane y = [planeY]. */
    private fun rayOnPlane(x: Float, y: Float, planeY: Float): FloatArray? {
        if (!Matrix.invertM(invViewProj, 0, viewProj, 0)) return null
        val nx = 2f * x / viewWidth - 1f
        val ny = 1f - 2f * y / viewHeight
        fun unproject(z: Float): FloatArray {
            tmpIn[0] = nx; tmpIn[1] = ny; tmpIn[2] = z; tmpIn[3] = 1f
            Matrix.multiplyMV(tmpOut, 0, invViewProj, 0, tmpIn, 0)
            return floatArrayOf(tmpOut[0] / tmpOut[3], tmpOut[1] / tmpOut[3], tmpOut[2] / tmpOut[3])
        }
        val near = unproject(-1f)
        val far = unproject(1f)
        val dx = far[0] - near[0]
        val dy = far[1] - near[1]
        val dz = far[2] - near[2]
        if (dy > -1e-4f) return null // Not aiming at the ground.
        val t = (planeY - near[1]) / dy
        if (t <= 0f) return null
        return floatArrayOf(near[0] + dx * t, planeY, near[2] + dz * t)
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
        private const val MAX_DISTANCE = 12f
        private const val LIFT_ABOVE_GROUND = 0.25f
        private const val NEAR = 0.05f
        private const val FAR = 200f
    }
}
