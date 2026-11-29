package cc.qualia.depthplay

import android.app.Activity
import android.util.Log
import android.view.Surface
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Config
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.ExperimentalSurfaceEntityPixelDimensionsApi
import androidx.xr.scenecore.InputEvent
import androidx.xr.scenecore.InteractableComponent
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import kotlin.math.cos
import kotlin.math.sin

/**
 * Owns the floating stereo screen: one flat quad, or several narrow quads laid along an arc for a curved screen.
 * The app's own window becomes the control bar that sits under it.
 */
class XrScreen(private val activity: Activity, private val onTap: () -> Unit) {
    var session: Session? = null
        private set
    private var root: Entity? = null
    private var facets: List<SurfaceEntity> = emptyList()
    private var builtCurve = -1
    private var head = Vector3(0f, 0f, 0f)
    private var forward = Vector3(0f, 0f, -1f)
    private var haveAnchor = false
    private var lastTap = 0L
    private var anchor = "none"
    private val notes = ArrayList<String>()
    private fun note(s: String) { Log.i(TAG, s); if (notes.size < 8) notes.add(s.take(110)) }
    var attachToBar = false

    val available: Boolean get() = session != null

    fun init(): Boolean {
        if (session != null) return true
        return try {
            val r = Session.create(activity)
            session = (r as? SessionCreateSuccess)?.session
            configureTracking()
            session != null
        } catch (e: Throwable) { Log.i(TAG, "no XR session: $e"); false }
    }

    /** Head position is only used to put the screen in front of the viewer; without it the app window is the reference. */
    fun configureTracking() {
        val s = session ?: return
        try { s.configure(Config(deviceTracking = DeviceTrackingMode.SPATIAL_LAST_KNOWN)) } catch (e: Throwable) { note("no device tracking: $e") }
    }

    fun canShow3D(): Boolean = session?.scene?.spatialCapabilities?.contains(SpatialCapability.SPATIAL_3D_CONTENT) == true

    fun enterFullSpace() { try { session?.scene?.requestFullSpaceMode() } catch (e: Throwable) { note("full space: $e") } }
    fun enterHomeSpace() { try { session?.scene?.requestHomeSpaceMode() } catch (e: Throwable) { Log.i(TAG, "home space: $e") } }

    /** Remember where the viewer is and which way they face; the screen is laid out relative to that. */
    fun recenter() {
        val s = session ?: return
        var ok = false
        try {
            val state = ArDevice.getInstance(s).state.value
            if (state.trackingState != TrackingState.TRACKING) throw IllegalStateException("not tracking")
            val p = s.scene.perceptionSpace.transformPoseTo(state.devicePose, s.scene.activitySpace)
            val f = p.forward
            if (f.length > 0.5f) {
                // Follow where the viewer is actually looking, up or down included (lying back, looking at the ceiling...).
                val n = f.toNormalized()
                val y = n.y.coerceIn(-0.94f, 0.94f)
                val flat = Vector3(n.x, 0f, n.z)
                val fl = if (flat.length > 0.05f) flat.toNormalized() else Vector3(forward.x, 0f, forward.z).toNormalized()
                val c = kotlin.math.sqrt(1f - y * y)
                head = p.translation; forward = Vector3(fl.x * c, y, fl.z * c); ok = true; anchor = "head tracking"
            }
        } catch (e: Throwable) { note("head pose unavailable: $e") }
        if (!ok) {
            // Fall back to the app window: assume the viewer is about 1.3 m in front of it.
            try {
                val p = s.scene.mainPanelEntity.getPose()
                val f = p.forward
                val flat = Vector3(f.x, 0f, f.z)
                forward = if (flat.length > 0.2f) flat.toNormalized() else Vector3(0f, 0f, -1f)
                head = p.translation - forward * 0.95f + Vector3(0f, 0.62f, 0f)
                anchor = "app window"
            } catch (e: Throwable) { head = Vector3(0f, 0f, 1.3f); forward = Vector3(0f, 0f, -1f); anchor = "default"; note("panel pose: $e") }
        }
        haveAnchor = true
    }

    // Rotation whose back (-Z) points along the viewing direction, so the front (+Z) faces the viewer:
    // turn about the vertical axis, then tip up or down. Built by hand to avoid look-at convention surprises.
    private fun facing(): Quaternion {
        val yaw = Math.toDegrees(kotlin.math.atan2(-forward.x.toDouble(), -forward.z.toDouble())).toFloat()
        val pitch = Math.toDegrees(kotlin.math.asin(forward.y.toDouble().coerceIn(-1.0, 1.0))).toFloat()
        return Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), yaw) * Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), pitch)
    }
    private fun upDir(): Vector3 = facing() * Vector3(0f, 1f, 0f)

    /** Calls back when the system re-centres the space (for example the glasses' recenter button). */
    fun onSystemRecenter(cb: () -> Unit) {
        try { session?.scene?.activitySpace?.addOriginChangedListener(activity.mainExecutor) { cb() } } catch (t: Throwable) { note("origin listener: $t") }
    }

    /** True when the next layout has to replace the surfaces (flat <-> curved, or nothing built yet). */
    fun needsRebuild(st: Settings): Boolean = root == null || builtCurve != st.curve.coerceAtMost(1)

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    /** Creates or re-shapes the screen. Returns new surfaces when they had to be rebuilt, else null. */
    fun layout(st: Settings): Array<Surface>? {
        val s = session ?: return null
        if (!haveAnchor) recenter()
        val w = st.width; val h = w * 9f / 16f
        val centre = head + forward * st.distance + upDir() * st.height
        var created: Array<Surface>? = null
        if (root == null || builtCurve != st.curve.coerceAtMost(1)) {
            dispose()
            root = Entity.create(s, "screen", Pose(centre, facing()))
            val k = if (st.curve == 0) 1 else FACETS
            facets = (0 until k).map {
                val e = SurfaceEntity.create(s, Pose.Identity, SurfaceEntity.Shape.Quad(FloatSize2d(w / k, h)), SurfaceEntity.StereoMode.SIDE_BY_SIDE)
                e.parent = root
                try { e.setSurfacePixelDimensions(IntSize2d(((1920 + k - 1) / k) * 2, 1080)) } catch (t: Throwable) { note("pixel dims: $t") }
                try {
                    e.addComponent(InteractableComponent.create(s, activity.mainExecutor) { ev ->
                        if (ev.action == InputEvent.Action.UP) {
                            val now = System.currentTimeMillis()
                            if (now - lastTap > 350) { lastTap = now; onTap() }
                        }
                    })
                } catch (t: Throwable) { note("interactable: $t") }
                e
            }
            builtCurve = st.curve.coerceAtMost(1)
            created = facets.map { it.getSurface() }.toTypedArray()
        }
        try {
            if (attachToBar) {
                // Debug placement: hang the screen directly above and a little behind the control bar.
                val panel = s.scene.mainPanelEntity
                if (root?.parent != panel) root?.parent = panel
                root?.setPose(Pose(Vector3(0f, panel.size.height / 2f + h / 2f + 0.05f, -0.3f), Quaternion.Identity))
            } else {
                if (root?.parent != s.scene.activitySpace) root?.parent = s.scene.activitySpace
                root?.setPose(Pose(centre, facing()))
            }
        } catch (t: Throwable) { note("place: $t"); root?.setPose(Pose(centre, facing())) }
        val k = facets.size
        if (k == 1) {
            facets[0].shape = SurfaceEntity.Shape.Quad(FloatSize2d(w, h))
            facets[0].setPose(Pose.Identity)
        } else {
            // Arc radius as a multiple of the viewing distance: deeper curve = tighter radius.
            val radius = st.distance * when (st.curve) { 1 -> 2.2f; 2 -> 1.4f; else -> 1.0f }
            val theta = w / radius
            val step = theta / k
            val facetW = 2f * radius * sin(step / 2f) * 1.002f
            val apothem = radius * cos(step / 2f)
            facets.forEachIndexed { i, e ->
                val phi = (i - (k - 1) / 2f) * step
                val pos = Vector3(apothem * sin(phi), 0f, radius - apothem * cos(phi))
                e.shape = SurfaceEntity.Shape.Quad(FloatSize2d(facetW, h))
                e.setPose(Pose(pos, Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toDegrees(-phi.toDouble()).toFloat())))
            }
        }
        try { s.scene.spatialEnvironment.preferredPassthroughOpacity = (1f - st.roomDim).coerceIn(0f, 1f) } catch (t: Throwable) { }
        return created
    }

    /** Puts the app window under the screen as a control bar (big) or a small handle (collapsed). */
    fun placeControls(expanded: Boolean, wide: Boolean) {
        val s = session ?: return
        try {
            val panel = s.scene.mainPanelEntity
            panel.sizeInPixels = if (!expanded) IntSize2d(420, 120) else if (wide) IntSize2d(1300, 1100) else IntSize2d(1300, 420)
            if (haveAnchor) {
                val drop = if (!expanded) -0.60f else if (wide) -0.70f else -0.62f
                val pos = head + forward * 0.95f + upDir() * drop
                val tilt = Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), -35f)
                panel.setPose(Pose(pos, facing() * tilt))
            }
        } catch (t: Throwable) { note("controls: $t") }
    }

    fun surfaces(): Array<Surface> = facets.map { it.getSurface() }.toTypedArray()

    private fun v(p: Vector3) = "%.2f,%.2f,%.2f".format(p.x, p.y, p.z)

    /** One block of text describing what the XR side believes is going on. */
    fun diagnostics(): String {
        val s = session ?: return "no XR session"
        val sb = StringBuilder()
        try {
            sb.append("capabilities: ").append(s.scene.spatialCapabilities.joinToString(",") { it.toString().substringAfterLast('.').take(22) })
            sb.append("\nanchor: ").append(anchor).append(" · head ").append(v(head)).append(" · forward ").append(v(forward))
            val panel = s.scene.mainPanelEntity
            sb.append("\nbar: at ").append(v(panel.getPose(androidx.xr.scenecore.Space.ACTIVITY).translation)).append(" · %.2fx%.2f m · %dx%d px".format(panel.size.width, panel.size.height, panel.sizeInPixels.width, panel.sizeInPixels.height))
            val r = root
            if (r == null) sb.append("\nscreen: not created") else {
                sb.append("\nscreen: ").append(facets.size).append(" surface(s) · centre ").append(v(r.getPose(androidx.xr.scenecore.Space.ACTIVITY).translation))
                facets.firstOrNull()?.let { f -> sb.append(" · %.2fx%.2f m · enabled %s · alpha %.1f · surface valid %s".format(f.dimensions.width, f.dimensions.height, f.isEnabled(true), f.getAlpha(androidx.xr.scenecore.Space.ACTIVITY), f.getSurface().isValid)) }
            }
        } catch (t: Throwable) { sb.append("\ndiag error: ").append(t.toString().take(100)) }
        if (notes.isNotEmpty()) sb.append("\nnotes: ").append(notes.joinToString(" | "))
        return sb.toString()
    }

    fun restoreWindow() {
        val s = session ?: return
        try {
            s.scene.mainPanelEntity.sizeInPixels = IntSize2d(1500, 1000)
            s.scene.spatialEnvironment.preferredPassthroughOpacity = 1f
        } catch (t: Throwable) { }
    }

    fun dispose() {
        facets.forEach { try { it.dispose() } catch (t: Throwable) { } }
        facets = emptyList()
        try { root?.dispose() } catch (t: Throwable) { }
        root = null; builtCurve = -1
    }

    companion object { const val TAG = "depthplay"; const val FACETS = 5 }
}
