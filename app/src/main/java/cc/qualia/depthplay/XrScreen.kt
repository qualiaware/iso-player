package cc.qualia.depthplay

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.View
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.Hand
import androidx.xr.arcore.HandJointType
import androidx.xr.runtime.HandTrackingMode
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
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin

/** What the screen reports back to the app. */
interface ScreenEvents {
    fun settings(): Settings
    fun locked(): Boolean
    fun onTap()
    /** zone: -1 left third, 0 middle, 1 right third */
    fun onDoubleTap(zone: Int)
    /** The viewer dragged or resized the screen; null fields are unchanged. */
    fun onPlaced(distance: Float?, width: Float?, final: Boolean)
    fun onUnlocked()
    /** Pointer position on the picture, 0..1 across and down; on=false when it leaves. */
    fun onCursor(u: Float, v: Float, on: Boolean)
}

/**
 * Owns the floating stereo screen and the gestures on it. The picture is one flat quad, a row of narrow quads
 * along an arc, or (experimental) a single curved mesh. The app's own window becomes the control bar under it.
 */
class XrScreen(private val activity: Activity, private val events: ScreenEvents) {
    var session: Session? = null
        private set
    private var root: Entity? = null
    private var facets: List<SurfaceEntity> = emptyList()
    private var builtKind = -1                      // 0 flat, 1 strips, 2 mesh
    private var catcher: SurfaceEntity? = null       // while the screen is being carried around: a huge unseen sheet, so a pinch anywhere lands on something
    /** Set while the screen is being carried: the next pinch anywhere calls this and does nothing else. */
    var onDrop: (() -> Unit)? = null
    fun setCatcher(on: Boolean) {
        val s = session ?: return
        if (!on) { try { catcher?.dispose() } catch (t: Throwable) { }; catcher = null; return }
        if (catcher != null || root == null) return
        try {
            catcher = SurfaceEntity.create(s, Pose(Vector3(0f, 0f, -0.4f), Quaternion.Identity), SurfaceEntity.Shape.Quad(FloatSize2d(60f, 60f)), SurfaceEntity.StereoMode.MONO).also {
                it.parent = root
                it.setAlpha(0f)
                it.addComponent(InteractableComponent.create(s, activity.mainExecutor) { ev -> onInput(ev) })
            }
        } catch (t: Throwable) { note("catcher: $t") }
    }
    private var proxy: SurfaceEntity? = null         // unseen flat sheet behind a curved picture that catches the pointer
    private var aspect = 16f / 9f                   // shape of the picture, width over height
    private var stereo: SurfaceEntity.StereoMode = SurfaceEntity.StereoMode.SIDE_BY_SIDE
    private var disc = true                         // disc playback draws its own side-by-side frames at a fixed size
    private var nHover = 0; private var nMove = 0; private var nDown = 0; private var lastUv = "-"

    /** How the incoming video is packed and what shape it is. Discs are always side by side at 16:9. */
    private var dome = false                        // VR180: the picture wraps a half sphere around the viewer
    private var domeFov = 180f; private var fisheye = false
    /** Pixel size the screen's surface should have when the app draws into it itself; null lets the decoder decide. */
    private var surfacePx: IntSize2d? = null; private var builtPx: IntSize2d? = null
    /** True when the picture is on a shape the app built itself (curved sheet, custom dome): the system shows those with the eyes swapped. */
    fun customShape(st: Settings): Boolean = kindFor(st) == 2 || kindFor(st) == 4
    fun setFormat(mode: SurfaceEntity.StereoMode, aspectRatio: Float, isDisc: Boolean, isDome: Boolean = false, fov: Float = 180f, fish: Boolean = false, px: IntSize2d? = null) {
        surfacePx = px
        stereo = mode; aspect = aspectRatio.coerceIn(0.5f, 4f); disc = isDisc; dome = isDome; domeFov = fov.coerceIn(90f, 360f); fisheye = fish
    }

    // How a VR dome is being looked at: turned by hand, and pushed away (small, like a little planet) or pulled in (bigger, wrapping further round).
    private var domeYaw = 0f; private var domePitch = 0f; private var domePush = 0f; private var domePush0 = 0f
    private var domeKey = ""
    val domeMoved: Boolean get() = domeYaw != 0f || domePitch != 0f || domePush != 0f
    private fun domePose(): Pose = Pose(head + forward * domePush,
        facing() * Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), domeYaw) * Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), domePitch))
    fun reposeDome() { try { if (builtKind >= 3) root?.setPose(domePose()) } catch (t: Throwable) { } }
    fun resetDome(zoomToo: Boolean = true) { domeYaw = 0f; domePitch = 0f; if (zoomToo) domePush = 0f; reposeDome() }

    // Hand tracking is only switched on while it is wanted, and the hand is only looked at a few times a second.
    private var handsOn = false; private var pinched = false; private var handsFailed = false
    private fun applyConfig() {
        val s = session ?: return
        try { s.configure(Config(deviceTracking = DeviceTrackingMode.SPATIAL_LAST_KNOWN, handTracking = if (handsOn) HandTrackingMode.BOTH else HandTrackingMode.DISABLED)) }
        catch (e: Throwable) {
            note("tracking config: $e"); if (handsOn) handsFailed = true; handsOn = false
            try { s.configure(Config(deviceTracking = DeviceTrackingMode.SPATIAL_LAST_KNOWN)) } catch (e2: Throwable) { note("no device tracking: $e2") }
        }
    }
    fun setHands(on: Boolean) { if (on == handsOn || (on && handsFailed)) return; handsOn = on; pinched = false; applyConfig() }
    val handsActive: Boolean get() = handsOn

    /** True once for each pinch of the left hand made while the viewer is looking at that hand. */
    fun leftPinch(): Boolean {
        val s = session ?: return false
        if (!handsOn) return false
        return try {
            val st = Hand.left(s)?.state?.value ?: return false
            if (st.trackingState != TrackingState.TRACKING) { pinched = false; return false }
            val j = st.handJoints
            val a = j[HandJointType.THUMB_TIP]?.translation ?: return false
            val b = j[HandJointType.INDEX_TIP]?.translation ?: return false
            val palm = j[HandJointType.PALM]?.translation ?: return false
            val d = (a - b).length
            val was = pinched
            if (d < 0.022f) pinched = true else if (d > 0.045f) pinched = false
            if (!pinched || was) return false
            val dev = ArDevice.getInstance(s).state.value.devicePose       // same space as the hand joints
            val to = palm - dev.translation
            to.length > 0.08f && to.length < 0.9f && angle(dev.forward, to) < 24f
        } catch (t: Throwable) { false }
    }

    /** Where the viewer and the screen are, so a mode that moves the screen can put it back afterwards. */
    class Place(val head: Vector3, val forward: Vector3)
    fun place() = Place(head, forward)
    fun restore(p: Place) { head = p.head; forward = p.forward; haveAnchor = true }
    val hudDirection: Vector3 get() = hudDir

    /** One step of "stick to my gaze": the screen eases toward wherever the viewer is looking. */
    fun gazeStep(): Boolean {
        val p = headPose() ?: return false
        val f = p.forward; if (f.length < 0.5f) return false
        head = head + (p.translation - head) * 0.35f
        forward = (forward * 0.7f + f.toNormalized() * 0.3f).toNormalized().let { Vector3(it.x, it.y.coerceIn(-0.94f, 0.94f), it.z).toNormalized() }
        haveAnchor = true
        return true
    }

    val domeMode: Boolean get() = dome
    /** True when a curved screen is drawn as one mesh. The system hands that mesh the two eyes the other way round. */
    val meshCurves: Boolean get() = meshOk

    // ---- follow: the screen keeps its place in the viewer's field of view, catching up smoothly
    private var hudDir = Vector3(0f, 0f, -1f)       // where the screen sits, in the head's own axes
    private var chasing = false
    /** dir: a remembered spot in the viewer's field of view to jump to; null keeps the screen where it is now. */
    fun beginFollow(dir: Vector3? = null) {
        val p = headPose()
        if (dir != null && dir.length > 0.5f && p != null) { hudDir = dir.toNormalized(); head = p.translation; forward = (p.rotation * hudDir).toNormalized() }
        else hudDir = if (p != null) (p.rotation.inverse * forward).toNormalized() else Vector3(0f, 0f, -1f)
        chasing = false
    }
    /** One step of following. Returns true when the screen moved and needs laying out again. */
    fun followStep(): Boolean {
        val p = headPose() ?: return false
        if (ptrs.values.any { it.dragging }) { hudDir = (p.rotation.inverse * forward).toNormalized(); head = p.translation; return false }   // being placed by hand
        val want = (p.rotation * hudDir).toNormalized()
        val off = angle(forward, want)
        if (!chasing && off > 6f) chasing = true          // small head movements don't drag the screen around
        if (chasing && off < 0.6f) chasing = false
        val slide = p.translation - head
        if (!chasing && slide.length < 0.02f) return false
        head = head + slide * 0.25f
        if (chasing) forward = (forward * 0.90f + want * 0.10f).toNormalized()
        return true
    }

    private var head = Vector3(0f, 0f, 0f)
    private var forward = Vector3(0f, 0f, -1f)
    private var haveAnchor = false
    private var anchor = "none"
    private val notes = ArrayList<String>()
    private fun note(s: String) { Log.i(TAG, s); if (notes.size < 8) notes.add(s.take(110)) }
    private val ui = Handler(Looper.getMainLooper())

    val available: Boolean get() = session != null
    /** The screen was placed from head tracking (not a guess from the app window, as happens while tracking is still starting). */
    val placedByHead: Boolean get() = anchor == "head tracking"
    /** Head tracking is running now. */
    fun headReady(): Boolean = headPose() != null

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
    fun configureTracking() { applyConfig() }

    fun canShow3D(): Boolean = session?.scene?.spatialCapabilities?.contains(SpatialCapability.SPATIAL_3D_CONTENT) == true
    fun enterFullSpace() { try { session?.scene?.requestFullSpaceMode() } catch (e: Throwable) { note("full space: $e") } }
    fun enterHomeSpace() { try { session?.scene?.requestHomeSpaceMode() } catch (e: Throwable) { Log.i(TAG, "home space: $e") } }

    /** Calls back when the system re-centres the space (for example the glasses' recenter button). */
    fun onSystemRecenter(cb: () -> Unit) {
        try { session?.scene?.activitySpace?.addOriginChangedListener(activity.mainExecutor) { cb() } } catch (t: Throwable) { note("origin listener: $t") }
    }

    private fun headPose(): Pose? {
        val s = session ?: return null
        return try {
            val state = ArDevice.getInstance(s).state.value
            if (state.trackingState != TrackingState.TRACKING) null
            else s.scene.perceptionSpace.transformPoseTo(state.devicePose, s.scene.activitySpace)
        } catch (e: Throwable) { null }
    }

    // ---- when the glasses lose their place (a dark room: the cameras see too little), tracking falls back to turning only.
    // The pose is then not "tracking", but if it still turns with the head its direction is good enough to put the screen in front.
    private var looseRot: Quaternion? = null
    private var looseTurnedAt = 0L
    private var lastState: TrackingState? = null
    private var lastStateLog = 0L
    private var watching = false
    private val watchTick = object : Runnable {
        override fun run() {
            if (!watching) return
            sampleTracking()
            ui.postDelayed(this, 200)
        }
    }
    /** Watches head tracking a few times a second, so a recenter in the dark knows whether the direction is still live. */
    fun watchTracking(on: Boolean) {
        if (on == watching) return
        watching = on; ui.removeCallbacks(watchTick)
        if (on) ui.post(watchTick)
    }
    private fun sampleTracking() {
        val s = session ?: return
        try {
            val state = ArDevice.getInstance(s).state.value
            val now = System.currentTimeMillis()
            val r = state.devicePose.rotation
            val was = looseRot
            if (was == null || angleBetween(was, r) > 0.3f) { looseRot = r; looseTurnedAt = now }
            if (state.trackingState != lastState || (state.trackingState != TrackingState.TRACKING && now - lastStateLog > 5000)) {
                val f = state.devicePose.forward
                Log.i(TAG, "tracking: ${state.trackingState} turning ${if (now - looseTurnedAt < 2000) "live" else "still"}, looking %.2f,%.2f,%.2f at %s".format(f.x, f.y, f.z, state.devicePose.translation))
                lastState = state.trackingState; lastStateLog = now
            }
        } catch (t: Throwable) { }
    }
    private fun angleBetween(a: Quaternion, b: Quaternion): Float {
        val d = kotlin.math.abs(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w).coerceAtMost(1f)
        return Math.toDegrees(2.0 * kotlin.math.acos(d.toDouble())).toFloat()
    }
    /** The head pose while only turning is known: used when it has followed the head in the last few seconds. */
    private fun turningPose(): Pose? {
        val s = session ?: return null
        if (System.currentTimeMillis() - looseTurnedAt > 4000) return null
        return try {
            val state = ArDevice.getInstance(s).state.value
            if (state.trackingState == TrackingState.STOPPED) null
            else s.scene.perceptionSpace.transformPoseTo(state.devicePose, s.scene.activitySpace)
        } catch (e: Throwable) { null }
    }
    /** How the screen was last placed, for the log and the stats. */
    val anchorName: String get() = anchor

    /** Remember where the viewer is and which way they are looking; the screen is laid out relative to that. */
    fun recenter(asked: Boolean = false) {
        val s = session ?: return
        domeYaw = 0f; domePitch = 0f
        var ok = false
        val tracked = headPose()
        val p = tracked ?: turningPose()
        if (p != null && p.forward.length > 0.5f) {
            val n = p.forward.toNormalized()
            val y = n.y.coerceIn(-0.94f, 0.94f)
            val flat = Vector3(n.x, 0f, n.z)
            val fl = if (flat.length > 0.05f) flat.toNormalized() else Vector3(forward.x, 0f, forward.z).toNormalized()
            val c = kotlin.math.sqrt(1f - y * y)
            head = p.translation; forward = Vector3(fl.x * c, y, fl.z * c); ok = true
            anchor = if (tracked != null) "head tracking" else "head turning only"
        }
        if (!ok && asked) {
            // Nothing from the head at all. While playing, the app window is the control bar placed from this same anchor, so it
            // can't help; note where the spaces are for working out a better fallback.
            try {
                val o = s.scene.activitySpace.transformPoseTo(Pose.Identity, s.scene.perceptionSpace)
                Log.i(TAG, "recenter with no head pose: activity origin in perception space ${o.translation} fwd ${o.forward}, window ${s.scene.mainPanelEntity.getPose()}")
            } catch (t: Throwable) { }
        }
        if (!ok && !haveAnchor) {
            // No head pose: fall back to the app window and assume the viewer sits about a metre in front of it.
            try {
                val pp = s.scene.mainPanelEntity.getPose()
                val flat = Vector3(pp.forward.x, 0f, pp.forward.z)
                forward = if (flat.length > 0.2f) flat.toNormalized() else Vector3(0f, 0f, -1f)
                head = pp.translation - forward * 0.95f + Vector3(0f, 0.62f, 0f)
                anchor = "app window"
            } catch (e: Throwable) { head = Vector3(0f, 0f, 1.3f); forward = Vector3(0f, 0f, -1f); anchor = "default" }
        }
        haveAnchor = true
        Log.i(TAG, "recenter${if (asked) " (asked)" else ""}: placed by $anchor, looking %.2f,%.2f,%.2f".format(forward.x, forward.y, forward.z))
    }

    // Rotation whose back (-Z) points along the viewing direction, so the front (+Z) faces the viewer.
    private fun facing(): Quaternion {
        val yaw = Math.toDegrees(kotlin.math.atan2(-forward.x.toDouble(), -forward.z.toDouble())).toFloat()
        val pitch = Math.toDegrees(kotlin.math.asin(forward.y.toDouble().coerceIn(-1.0, 1.0))).toFloat()
        return Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), yaw) * Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), pitch)
    }
    private fun upDir(): Vector3 = facing() * Vector3(0f, 1f, 0f)
    private fun centre(st: Settings): Vector3 = head + forward * st.distance + upDir() * st.height

    private var meshOk = true
    /**
     * The app's renderer draws this picture (cutout, or the App renderer setting). For VR that means the app's own dome mesh,
     * the shape that path was made for, never the system's hemisphere.
     */
    var appPicture = false
    private fun kindFor(st: Settings) = if (dome) (if (domeFov == 180f && !fisheye && !appPicture) 3 else 4) else if (st.curve < 0.02f) 0 else if (meshOk) 2 else if (disc) 1 else 0
    // Curve is the angle the picture wraps through, up to about 100 degrees at full.
    private fun radiusFor(st: Settings) = st.width / (st.curve.coerceIn(0.02f, 1f) * 1.75f)

    /** True when the next layout has to replace the surfaces (flat, strips and mesh are different builds). */
    fun needsRebuild(st: Settings): Boolean = root == null || builtKind != kindFor(st) || builtPx != surfacePx

    private fun floats(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Texture coordinates for a custom mesh. s runs left to right and t top to bottom across one eye's picture.
    // The system lays the picture onto a custom mesh flipped both ways, so the coordinates are flipped back here.
    // Coordinates outside 0..1 draw nothing at all, so there is no reaching across into the other eye's half.
    private fun uvFor(s: Float, t: Float, right: Boolean, st: Settings): Pair<Float, Float> = (if (st.meshVariant != 0) s else 1f - s) to (1f - t)

    // A sheet of nu by nv cells; at(a, b) gives position x, y, z and picture s, t for a and b in 0..1.
    private fun gridMesh(nu: Int, nv: Int, st: Settings, at: (Float, Float) -> FloatArray): SurfaceEntity.Shape {
        fun eye(right: Boolean): SurfaceEntity.Shape.TriangleMesh {
            val pos = floats((nu + 1) * (nv + 1) * 3); val uv = floats((nu + 1) * (nv + 1) * 2)
            val idx = ByteBuffer.allocateDirect(nu * nv * 12 * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            for (i in 0..nu) for (j in 0..nv) {
                val v = at(i / nu.toFloat(), j / nv.toFloat())
                pos.put(v[0]); pos.put(v[1]); pos.put(v[2])
                val (tu, tv) = uvFor(v[3], v[4], right, st); uv.put(tu); uv.put(tv)
            }
            for (i in 0 until nu) for (j in 0 until nv) {
                val a = i * (nv + 1) + j; val b = a + 1; val c = a + nv + 1; val d = c + 1
                intArrayOf(a, b, c, c, b, d, a, c, b, c, d, b).forEach { idx.put(it) }     // both windings: visible from either side
            }
            pos.rewind(); uv.rewind(); idx.rewind()
            return SurfaceEntity.Shape.TriangleMesh(pos, uv, idx)
        }
        return SurfaceEntity.Shape.CustomMesh(eye(false), eye(true))
    }

    // One smooth curved sheet.
    private fun curvedMesh(w: Float, h: Float, radius: Float, st: Settings): SurfaceEntity.Shape {
        val theta = w / radius
        return gridMesh(48, 1, st) { a, b -> val phi = (a - 0.5f) * theta; floatArrayOf(radius * sin(phi), (0.5f - b) * h, radius - radius * cos(phi), a, b) }
    }

    // A dome around the viewer for VR video, opening forward. Equirectangular by default, or a fisheye circle.
    private fun domeMesh(st: Settings): SurfaceEntity.Shape {
        val r = DOME_RADIUS; val half = Math.toRadians(domeFov / 2.0).toFloat()
        return if (fisheye) gridMesh(48, 24, st) { a, b ->
            val phi = a * 2f * Math.PI.toFloat(); val th = b * half
            floatArrayOf(r * sin(th) * cos(phi), r * sin(th) * sin(phi), -r * cos(th), 0.5f + 0.5f * b * cos(phi), 0.5f - 0.5f * b * sin(phi))
        } else gridMesh(64, 32, st) { a, b ->
            val lon = (a - 0.5f) * 2f * half; val lat = (0.5f - b) * Math.PI.toFloat()
            floatArrayOf(r * sin(lon) * cos(lat), r * sin(lat), -r * cos(lon) * cos(lat), a, b)
        }
    }

    /** Half the straight-line width of the picture (the chord, when curved) and how far its side edges bend toward the viewer. */
    private fun edgeOf(st: Settings): Pair<Float, Float> {
        if (st.curve < 0.02f || builtKind == 0) return st.width / 2f to 0f
        val r = radiusFor(st); val half = st.width / r / 2f
        return r * sin(half) to (r - r * cos(half))
    }
    /** How much of the picture's width the chord is: 1 when flat. */
    private fun chordShare(st: Settings): Float = 2f * edgeOf(st).first / st.width.coerceAtLeast(0.01f)
    /** The corner handles' reach: how close to a corner the pointer has to be, in metres. */
    private fun cornerReach(st: Settings) = (st.width * 0.07f).coerceIn(0.10f, 0.32f)

    // A curved sheet or custom dome doesn't receive pointer events, so an unseen flat one behind it takes them.
    // Flat and curved screens get one a little bigger than the picture too, so the corner handles can be found just outside it.
    private fun ensureProxy(s: Session, size: FloatSize2d, z: Float) {
        try {
            val p = proxy ?: SurfaceEntity.create(s, Pose.Identity, SurfaceEntity.Shape.Quad(size), SurfaceEntity.StereoMode.MONO).also {
                it.parent = root
                it.addComponent(InteractableComponent.create(s, activity.mainExecutor) { ev -> onInput(ev) })
                proxy = it
            }
            p.shape = SurfaceEntity.Shape.Quad(size)
            p.setPose(Pose(Vector3(0f, 0f, z), Quaternion.Identity))
        } catch (t: Throwable) { note("proxy: $t") }
    }

    /** Creates or re-shapes the screen. Returns new surfaces when they had to be rebuilt, else null. */
    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    fun layout(st: Settings): Array<Surface>? {
        val s = session ?: return null
        if (!haveAnchor) recenter()
        val w = st.width; val h = w / aspect
        var created: Array<Surface>? = null
        var kind = kindFor(st)
        if (root == null || builtKind != kind || builtPx != surfacePx) {
            dispose()
            root = Entity.create(s, "screen", Pose(centre(st), facing()))
            // Without a parent the entity is not part of the scene and nothing under it is drawn.
            try { root?.parent = s.scene.activitySpace } catch (t: Throwable) { note("parent: $t") }
            var shapes: List<SurfaceEntity.Shape>? = null
            if (kind == 2) {
                try { shapes = listOf(curvedMesh(w, h, radiusFor(st), st)) } catch (t: Throwable) { note("mesh: $t"); meshOk = false; kind = 1 }
            }
            val k = if (kind == 1) FACETS else 1
            facets = (0 until k).map { i ->
                val shape = if (kind == 3) SurfaceEntity.Shape.Hemisphere(DOME_RADIUS) else if (kind == 4) domeMesh(st) else shapes?.get(i) ?: SurfaceEntity.Shape.Quad(FloatSize2d(w / k, h))
                val e = SurfaceEntity.create(s, Pose.Identity, shape, stereo)
                e.parent = root
                if (disc) try { e.setSurfacePixelDimensions(IntSize2d(((1920 + k - 1) / k) * 2, 1080)) } catch (t: Throwable) { note("pixel dims: $t") }
                else surfacePx?.let { px -> try { e.setSurfacePixelDimensions(px) } catch (t: Throwable) { note("pixel dims: $t") } }
                try { e.addComponent(InteractableComponent.create(s, activity.mainExecutor) { ev -> onInput(ev) }) } catch (t: Throwable) { note("interactable: $t") }
                e
            }
            builtKind = kind; builtPx = surfacePx
            domeKey = if (kind == 4) "$domeFov/$fisheye/${st.meshVariant}" else ""
            created = facets.map { it.getSurface() }.toTypedArray()
        }
        root?.setPose(Pose(centre(st), facing()))
        facets.forEach { try { if (it.stereoMode != stereo) it.stereoMode = stereo } catch (t: Throwable) { note("stereo: $t") } }
        val k = facets.size
        if (builtKind >= 3) root?.setPose(domePose())      // the dome is centred on the viewer, unless it has been pushed or turned
        if (builtKind == 3) { try { proxy?.dispose() } catch (t: Throwable) { }; proxy = null }
        when (builtKind) {
            3 -> { }
            0 -> {
                facets[0].shape = SurfaceEntity.Shape.Quad(FloatSize2d(w, h)); facets[0].setPose(Pose.Identity)
                val m = cornerReach(st) * 1.6f
                ensureProxy(s, FloatSize2d(w + m, h + m), -0.01f)
            }
            4 -> {
                val key = "$domeFov/$fisheye/${st.meshVariant}"
                if (key != domeKey) { try { facets[0].shape = domeMesh(st); domeKey = key } catch (t: Throwable) { note("dome: $t") } }
                ensureProxy(s, FloatSize2d(80f, 80f), -(DOME_RADIUS + 0.5f))
            }
            2 -> {
                try { facets[0].shape = curvedMesh(w, h, radiusFor(st), st) } catch (t: Throwable) { note("mesh: $t") }
                // in front of the bent-in edges, so it catches the pointer all the way to the corners (hits are worked out on the curve itself)
                val (half, sag) = edgeOf(st); val m = cornerReach(st) * 1.6f
                ensureProxy(s, FloatSize2d(half * 2f + m, h + m), sag + 0.01f)
            }
            else -> {
                val (half, sag) = edgeOf(st); val m = cornerReach(st) * 1.6f
                ensureProxy(s, FloatSize2d(half * 2f + m, h + m), sag + 0.01f)
                val radius = radiusFor(st)
                val step = (w / radius) / k
                val facetW = 2f * radius * sin(step / 2f)
                val apothem = radius * cos(step / 2f)
                facets.forEachIndexed { i, e ->
                    val phi = (i - (k - 1) / 2f) * step
                    e.shape = SurfaceEntity.Shape.Quad(FloatSize2d(facetW, h))
                    e.setPose(Pose(Vector3(apothem * sin(phi), 0f, radius - apothem * cos(phi)),
                        Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toDegrees(-phi.toDouble()).toFloat())))
                }
            }
        }
        // a cutout shows the room through the cut-out backdrop, so the room isn't dimmed then
        try { s.scene.spatialEnvironment.preferredPassthroughOpacity = if (cutout) 1f else (1f - st.roomDim).coerceIn(0.03f, 1f) } catch (t: Throwable) { }
        placeSubs(st)
        return created
    }

    // ------------------------------------------------------------ subtitles from files: a panel of their own, really in front of the screen

    private var subPanel: PanelEntity? = null
    private var subPanelW = 0f
    private var subsOn = false

    fun attachSubs(view: View) {
        if (subPanel != null) return
        val s = session ?: return
        try {
            val p = PanelEntity.create(s, view, IntSize2d(SUB_W, SUB_H), "subtitles")
            p.parent = s.scene.activitySpace
            p.setEnabled(false)
            subPanelW = p.size.width
            subPanel = p
        } catch (t: Throwable) { note("subtitle panel: $t") }
    }

    /** Shown only while there's a line on screen, so it doesn't sit in the way of taps the rest of the time. */
    fun showSubs(on: Boolean, st: Settings) {
        if (on == subsOn) return
        subsOn = on
        if (on) placeSubs(st)
        try { subPanel?.setEnabled(on && root != null) } catch (t: Throwable) { }
    }

    /**
     * Puts the subtitles where the depth setting says. The setting is the same one discs use, the gap between the two
     * eyes' pictures as a share of the screen width; negative is in front of the screen. The panel goes to the distance
     * where that gap would put it, along the line from the eyes to the bottom of the picture, and shrinks by the same
     * amount so it looks the same size.
     */
    fun placeSubs(st: Settings) {
        val p = subPanel ?: return
        if (!subsOn || root == null) return
        try {
            val w = st.width; val h = w / aspect
            val target: Vector3; val scale: Float
            if (dome) {
                target = head + forward * 2.5f - upDir() * 0.55f; scale = 1.1f / subPanelW.coerceAtLeast(0.01f)
            } else {
                // The panel's bottom edge (where the text sits) goes just inside the picture's bottom, so the panel never
                // reaches down over the control bar: on wide 2.39:1 pictures it used to, and caught pinches meant for the sliders.
                val bottom = centre(st) + upDir() * (-h / 2f + h * (0.05f + st.subShift / 100f))
                val gap = st.subDepth / 100f * w; val ipd = 0.063f
                val f = (if (gap < 0f) ipd / (ipd - gap) else ipd / (ipd - gap.coerceAtMost(0.05f))).coerceIn(0.25f, 1.5f)
                scale = f * w * 0.9f * st.subScale / subPanelW.coerceAtLeast(0.01f)
                val panelH = (p.size.height.takeIf { it > 0f } ?: subPanelW * SUB_H / SUB_W) * scale
                target = head + (bottom - head) * f + upDir() * (panelH / 2f)
            }
            p.setPose(Pose(target, facing()))
            p.setScale(scale)
        } catch (t: Throwable) { }
    }


    fun surfaces(): Array<Surface> = facets.map { it.getSurface() }.toTypedArray()

    // ------------------------------------------------------------------ gestures on the picture

    private class Ptr(val t0: Long, val dir0: Vector3, val origin0: Vector3) {
        var moved = false; var dragging = false; var grabDist = 0f; var handDepth0 = 0f
        var corner = -1; var w0 = 0f; var reach0 = 0f; var wSmooth = 0f
    }
    private val ptrs = HashMap<Any, Ptr>()
    private var lastTapAt = 0L
    private var pendingTap: Runnable? = null
    private var resizeSep0 = 0f
    private var resizeW0 = 0f
    private var holdTick: Runnable? = null
    private var ring: PanelEntity? = null
    private var ringView: RingView? = null

    private fun angle(a: Vector3, b: Vector3): Float {
        val d = (a.toNormalized().dot(b.toNormalized())).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(d).toDouble()).toFloat()
    }

    // Where a pointing ray meets the screen plane, as 0..1 across the picture (0.5 when it misses).
    private fun hitU(origin: Vector3, dir: Vector3, st: Settings): Pair<Float, Vector3?> {
        val c = centre(st); val q = facing()
        val n = q * Vector3(0f, 0f, 1f); val right = q * Vector3(1f, 0f, 0f)
        val denom = dir.dot(n)
        if (kotlin.math.abs(denom) < 1e-4f) return 0.5f to null
        val t = (c - origin).dot(n) / denom
        if (t <= 0f) return 0.5f to null
        val hit = origin + dir * t
        return ((hit - c).dot(right) / st.width + 0.5f) to hit
    }

    // Where a ray lands on the picture as (u, v) in 0..1, following the curve when there is one. Null when it misses.
    private fun hitUV(origin: Vector3, dir: Vector3, st: Settings): Pair<Float, Float>? {
        val q = facing(); val c = centre(st)
        val right = q * Vector3(1f, 0f, 0f); val up = q * Vector3(0f, 1f, 0f); val n = q * Vector3(0f, 0f, 1f)
        val o = origin - c
        val ox = o.dot(right); val oy = o.dot(up); val oz = o.dot(n)
        val dx = dir.dot(right); val dy = dir.dot(up); val dz = dir.dot(n)
        val w = st.width; val h = w / aspect
        val u: Float; val y: Float
        if (st.curve < 0.02f || builtKind == 0) {
            if (kotlin.math.abs(dz) < 1e-4f) return null
            val t = -oz / dz; if (t <= 0f) return null
            u = (ox + t * dx) / w + 0.5f; y = oy + t * dy
        } else {
            val r = radiusFor(st)
            val a = dx * dx + dz * dz; val b = 2f * (ox * dx + (oz - r) * dz); val cc = ox * ox + (oz - r) * (oz - r) - r * r
            val disc = b * b - 4f * a * cc
            if (a < 1e-6f || disc < 0f) return null
            val t = (-b + kotlin.math.sqrt(disc)) / (2f * a); if (t <= 0f) return null
            val x = ox + t * dx; val z = oz + t * dz
            u = kotlin.math.atan2(x, r - z) / (w / r) + 0.5f; y = oy + t * dy
        }
        val v = 0.5f - y / h
        return if (u in 0f..1f && v in 0f..1f) u to v else null
    }

    /**
     * Where a ray lands on a VR dome, as (u, v) across one eye's picture: equirectangular over the lens width, or a fisheye
     * circle. Follows the dome's turn and zoom. Null when it misses the picture.
     */
    private fun domeUV(origin: Vector3, dir: Vector3): Pair<Float, Float>? {
        val pose = domePose(); val c = pose.translation; val d = dir.toNormalized()
        // the far side of the dome's sphere from where the ray starts
        val o = origin - c; val b = o.dot(d); val disc = b * b - (o.dot(o) - DOME_RADIUS * DOME_RADIUS)
        if (disc < 0f) return null
        val t = -b + kotlin.math.sqrt(disc); if (t <= 0f) return null
        val l = (pose.rotation.inverse * (o + d * t)).toNormalized()          // in the dome's own axes, -Z is its middle
        val half = Math.toRadians(domeFov / 2.0).toFloat()
        val (u, v) = if (fisheye) {
            val th = kotlin.math.acos((-l.z).coerceIn(-1f, 1f)); val phi = kotlin.math.atan2(l.y, l.x); val r = th / half
            (0.5f + 0.5f * r * cos(phi)) to (0.5f - 0.5f * r * sin(phi))
        } else {
            val lon = kotlin.math.atan2(l.x, -l.z); val lat = kotlin.math.asin(l.y.coerceIn(-1f, 1f))
            (lon / (2f * half) + 0.5f) to (0.5f - lat / Math.PI.toFloat())
        }
        return if (u in 0f..1f && v in 0f..1f) u to v else null
    }

    /** Where a ray meets the plane through the picture's four corners, as metres right of and above its centre. */
    private fun cornerPlaneHit(origin: Vector3, dir: Vector3, st: Settings): Pair<Float, Float>? {
        val q = facing(); val (_, sag) = edgeOf(st)
        val n = q * Vector3(0f, 0f, 1f); val c = centre(st) + n * sag
        val denom = dir.dot(n); if (kotlin.math.abs(denom) < 1e-4f) return null
        val t = (c - origin).dot(n) / denom; if (t <= 0f) return null
        val d = origin + dir * t - c
        return d.dot(q * Vector3(1f, 0f, 0f)) to d.dot(q * Vector3(0f, 1f, 0f))
    }

    /** Which corner the ray is near: 0 top left, 1 top right, 2 bottom left, 3 bottom right, -1 none. */
    private fun cornerAt(origin: Vector3, dir: Vector3, st: Settings): Int {
        if (dome || builtKind == 3 || builtKind == 4 || !st.easyControls || events.locked()) return -1
        val (x, y) = cornerPlaneHit(origin, dir, st) ?: return -1
        val half = edgeOf(st).first; val hh = st.width / aspect / 2f; val r = cornerReach(st)
        val ax = kotlin.math.abs(x); val ay = kotlin.math.abs(y)
        if (ax < half - r || ay < hh - r || ax > half + r * 0.8f || ay > hh + r * 0.8f) return -1
        return (if (y > 0f) 0 else 2) + (if (x > 0f) 1 else 0)
    }

    /** The size a corner drag asks for: the hit projected onto the line from the centre through the corner. */
    private fun cornerWidth(x: Float, y: Float, st: Settings): Float {
        val ux = chordShare(st) / 2f; val uy = 1f / (2f * aspect)
        return (kotlin.math.abs(x) * ux + kotlin.math.abs(y) * uy) / (ux * ux + uy * uy)
    }

    private fun onInput(ev: InputEvent) {
        val st = events.settings()
        val key: Any = ev.pointerType
        // The system pointer isn't drawn on the picture, so the app draws its own there.
        when (ev.action) { InputEvent.Action.HOVER_MOVE, InputEvent.Action.HOVER_ENTER -> nHover++; InputEvent.Action.MOVE -> nMove++; InputEvent.Action.DOWN -> nDown++; else -> { } }
        when (ev.action) {
            InputEvent.Action.HOVER_ENTER, InputEvent.Action.HOVER_MOVE, InputEvent.Action.MOVE, InputEvent.Action.DOWN ->
                hitUV(ev.origin, ev.direction, st).let { lastUv = if (it == null) "miss" else "%.2f,%.2f".format(it.first, it.second); if (it != null && ptrs.values.none { p -> p.dragging }) events.onCursor(it.first, it.second, true) else events.onCursor(0f, 0f, false) }
            InputEvent.Action.HOVER_EXIT, InputEvent.Action.CANCEL -> events.onCursor(0f, 0f, false)
            else -> { }
        }
        // corner handles: faded in while the pointer is near a corner, and while one is being dragged
        when (ev.action) {
            InputEvent.Action.HOVER_ENTER, InputEvent.Action.HOVER_MOVE -> if (ptrs.isEmpty()) showCorner(cornerAt(ev.origin, ev.direction, st), false)
            InputEvent.Action.HOVER_EXIT -> if (ptrs.values.none { it.corner >= 0 }) showCorner(-1, false)
            else -> { }
        }
        if (ev.action == InputEvent.Action.DOWN) onDrop?.let { it(); return }
        when (ev.action) {
            InputEvent.Action.DOWN -> {
                val np = Ptr(System.currentTimeMillis(), ev.direction, ev.origin)
                ptrs[key] = np
                if (events.locked()) startHold(ev, st)
                else if (ptrs.size == 1 && cornerAt(ev.origin, ev.direction, st).also { np.corner = it } >= 0) {
                    // a corner handle: from here the corner follows the hand and the screen grows or shrinks about its centre
                    val hit = cornerPlaneHit(ev.origin, ev.direction, st)
                    np.w0 = st.width; np.wSmooth = st.width; np.reach0 = hit?.let { cornerWidth(it.first, it.second, st) }?.coerceAtLeast(0.2f) ?: st.width
                    np.moved = true
                    showCorner(np.corner, true)
                }
                else if (ptrs.size == 2 && st.easyControls) {
                    val l = ptrs.values.toList()
                    resizeSep0 = angle(l[0].dir0, l[1].dir0).coerceAtLeast(1f); resizeW0 = st.width; domePush0 = domePush
                    l.forEach { it.moved = true; it.dragging = false }
                }
            }
            InputEvent.Action.MOVE -> {
                val p = ptrs[key] ?: return
                if (p.corner >= 0) {
                    if (events.locked() || ptrs.size != 1) return
                    val hit = cornerPlaneHit(ev.origin, ev.direction, st) ?: return
                    val want = (p.w0 * cornerWidth(hit.first, hit.second, st) / p.reach0).coerceIn(MIN_W, MAX_W)
                    p.wSmooth += (want - p.wSmooth) * 0.55f          // a little smoothing so the edge doesn't shiver with the hand
                    events.onPlaced(null, p.wSmooth, false)
                    showCorner(p.corner, true)
                    return
                }
                if (!p.moved && angle(ev.direction, p.dir0) > 2.5f) {
                    p.moved = true
                    if (!events.locked()) cancelHold()      // while locked the hold keeps counting even if the hand drifts
                    if (!events.locked() && st.easyControls && ptrs.size == 1 && !dome) {
                        // Grab: from here the screen centre rides on the pointing ray at the distance it was grabbed.
                        val c = centre(st)
                        p.dragging = true; p.grabDist = (c - ev.origin).length
                        p.handDepth0 = (ev.origin - head).dot(ev.direction.toNormalized())
                        forward = (c - head).toNormalized()
                        events.onPlaced((c - head).length, null, false)
                    }
                }
                if (events.locked()) return
                if (dome) {
                    if (ptrs.size == 2 && st.easyControls && resizeSep0 > 0f) {
                        // two hands: apart pulls the dome in around you, together pushes it away into a little planet
                        val dirs = ptrs.entries.map { if (it.key == key) ev.direction else (lastDir[it.key] ?: it.value.dir0) }
                        val sep = angle(dirs[0], dirs[1]).coerceAtLeast(1f)
                        domePush = (domePush0 - DOME_RADIUS * 1.2f * kotlin.math.ln(sep / resizeSep0)).coerceIn(-DOME_RADIUS * 0.8f, DOME_RADIUS * 2.5f)
                        reposeDome()
                    } else if (p.moved && ptrs.size == 1 && st.easyControls) {
                        // one hand, pinched and dragged: the video turns with the hand
                        val a = lastDir[key] ?: p.dir0; val b = ev.direction
                        fun yaw(d: Vector3) = Math.toDegrees(kotlin.math.atan2(d.x.toDouble(), -d.z.toDouble())).toFloat()
                        fun pitch(d: Vector3) = Math.toDegrees(kotlin.math.asin((d.y / d.length.coerceAtLeast(0.001f)).toDouble().coerceIn(-1.0, 1.0))).toFloat()
                        var dy = yaw(b) - yaw(a); if (dy > 180f) dy -= 360f; if (dy < -180f) dy += 360f
                        domeYaw -= dy * 1.5f; domePitch = (domePitch + (pitch(b) - pitch(a)) * 1.5f).coerceIn(-80f, 80f)
                        reposeDome()
                    }
                    lastDir[key] = ev.direction
                    return
                }
                if (ptrs.size == 2 && st.easyControls && resizeSep0 > 0f) {
                    val dirs = ptrs.entries.map { if (it.key == key) ev.direction else (lastDir[it.key] ?: it.value.dir0) }
                    val sep = angle(dirs[0], dirs[1])
                    events.onPlaced(null, (resizeW0 * sep / resizeSep0).coerceIn(MIN_W, MAX_W), false)
                } else if (p.dragging) {
                    // pulling the hand in or pushing it out moves the screen more than the hand moves, more so the further away it is
                    val dirN = ev.direction.toNormalized()
                    val handMove = (ev.origin - head).dot(dirN) - p.handDepth0
                    val gain = (1f + PUSH_GAIN * p.grabDist).coerceIn(1.8f, 4f)
                    val target = ev.origin + dirN * (p.grabDist + handMove * (gain - 1f)).coerceAtLeast(0.3f)
                    val d = target - head
                    if (d.length > 0.5f) { forward = d.toNormalized(); events.onPlaced(d.length.coerceIn(1.2f, 12f), null, false) }
                }
                lastDir[key] = ev.direction
            }
            InputEvent.Action.UP, InputEvent.Action.CANCEL -> {
                val p = ptrs.remove(key) ?: return
                lastDir.remove(key)
                cancelHold()
                if (ptrs.isEmpty()) resizeSep0 = 0f
                if (p.corner >= 0) { showCorner(cornerAt(ev.origin, ev.direction, st), false); events.onPlaced(null, null, true); return }
                if (events.locked()) return
                if (p.dragging || p.moved) { events.onPlaced(null, null, true); return }
                if (ev.action == InputEvent.Action.CANCEL) return
                val now = System.currentTimeMillis()
                if (now - p.t0 > 450) return
                val uv = if (dome) null else hitUV(ev.origin, ev.direction, st)
                if (!dome && uv == null) return        // the margin round the picture is only there for the corner handles
                if (uv != null) onPickTap?.let { if (it(uv.first, uv.second)) return }
                if (dome) onPickTap?.let { pick -> domeUV(ev.origin, ev.direction)?.let { (u, v) -> if (pick(u, v)) return } }
                if (!st.easyControls) { events.onTap(); return }
                if (now - lastTapAt < DOUBLE_MS && pendingTap != null) {
                    pendingTap?.let { ui.removeCallbacks(it) }; pendingTap = null; lastTapAt = 0
                    val u = hitU(ev.origin, ev.direction, st).first
                    events.onDoubleTap(if (u < 0.33f) -1 else if (u > 0.67f) 1 else 0)
                } else {
                    lastTapAt = now
                    val r = Runnable { pendingTap = null; events.onTap() }
                    pendingTap = r; ui.postDelayed(r, DOUBLE_MS)
                }
            }
            else -> { }
        }
    }
    private val lastDir = HashMap<Any, Vector3>()

    // Locked: a steady pinch held on the picture fills a ring, then unlocks.
    private fun startHold(ev: InputEvent, st: Settings) {
        cancelHold()
        val t0 = System.currentTimeMillis()
        showRing(hitU(ev.origin, ev.direction, st).second, 0f)
        val tick = object : Runnable {
            override fun run() {
                val f = (System.currentTimeMillis() - t0) / HOLD_MS.toFloat()
                if (f >= 1f) { hideRing(); holdTick = null; ptrs.values.forEach { it.moved = true }; events.onUnlocked() }
                else { ringView?.let { it.progress = f; it.invalidate() }; ui.postDelayed(this, 33) }
            }
        }
        holdTick = tick; ui.postDelayed(tick, 33)
    }
    private fun cancelHold() { holdTick?.let { ui.removeCallbacks(it) }; holdTick = null; hideRing() }

    private fun showRing(at: Vector3?, progress: Float) {
        val s = session ?: return
        try {
            if (ring == null) {
                val v = RingView(activity); ringView = v
                ring = PanelEntity.create(s, v, IntSize2d(200, 200), "hold-ring")
                try { ring?.parent = s.scene.activitySpace } catch (t: Throwable) { }
            }
            ringView?.progress = progress
            val pos = (at ?: centre(events.settings())) - forward * 0.12f
            ring?.setPose(Pose(pos, facing()))
            ring?.setEnabled(true)
        } catch (t: Throwable) { note("ring: $t") }
    }
    private fun hideRing() { try { ring?.setEnabled(false) } catch (t: Throwable) { } }

    /** Set while the cutout colour is being picked: the next tap on the picture goes here (u, v across one eye) instead. */
    var onPickTap: ((Float, Float) -> Boolean)? = null
    /** A cutout is on: the room stays undimmed so it shows through the cut-out backdrop. */
    var cutout = false

    // ---- corner handles: hidden until the pointer comes near a corner, then a soft arc hugging it from outside
    private var handle: PanelEntity? = null
    private var handleView: CornerView? = null
    private var handleCorner = -1
    private var handleA = 0f; private var handleWant = 0f
    private var handleTick: Runnable? = null

    private fun showCorner(corner: Int, active: Boolean) {
        val s = session ?: return
        if (corner < 0) { handleWant = 0f; animateHandle(); return }
        try {
            if (handle == null) {
                val v = CornerView(activity); handleView = v
                handle = PanelEntity.create(s, v, IntSize2d(HANDLE_PX, HANDLE_PX), "corner-handle").also { it.parent = s.scene.activitySpace; it.setAlpha(0f) }
            }
            val p = handle ?: return
            val st = events.settings()
            val (half, sag) = edgeOf(st); val hh = st.width / aspect / 2f
            val sx = if (corner % 2 == 1) 1f else -1f; val sy = if (corner < 2) 1f else -1f
            val q = facing()
            // just behind the frame that takes the pointer, so the handle never gets in the way of a pinch
            val frameZ = if (sag > 0f) sag + 0.01f else -0.01f
            val pos = centre(st) + q * Vector3(sx * half, sy * hh, frameZ - 0.006f)
            val size = cornerReach(st) * 2.2f
            val base = p.size.width.takeIf { it > 0f } ?: 0.2f
            try { p.setScale(size / base) } catch (t: Throwable) { }
            p.setPose(Pose(pos, q))
            handleView?.let { if (it.corner != corner || it.active != active) { it.corner = corner; it.active = active; it.invalidate() } }
            if (handleCorner != corner) handleA = handleA.coerceAtMost(0.35f)
            handleCorner = corner
            p.setEnabled(true)
            handleWant = 1f; animateHandle()
        } catch (t: Throwable) { note("handle: $t") }
    }

    private fun animateHandle() {
        if (handleTick != null) return
        val tick = object : Runnable {
            override fun run() {
                val p = handle
                handleA += (handleWant - handleA) * 0.28f
                if (kotlin.math.abs(handleWant - handleA) < 0.02f) handleA = handleWant
                try { p?.setAlpha(handleA); if (handleA <= 0f) { p?.setEnabled(false); handleCorner = -1 } } catch (t: Throwable) { }
                if (handleA != handleWant) ui.postDelayed(this, 16) else handleTick = null
            }
        }
        handleTick = tick; ui.post(tick)
    }

    /** A quarter arc round the outside of one corner, with a faint dark rim so it reads against bright pictures. */
    private class CornerView(ctx: Context) : View(ctx) {
        var corner = 0; var active = false
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = 0x66000000 }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        init { setBackgroundColor(0x00000000); setLayerType(LAYER_TYPE_HARDWARE, null) }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val k = w * 0.20f; val r = k + w * 0.09f
            val sx = if (corner % 2 == 1) -1f else 1f; val sy = if (corner < 2) 1f else -1f     // towards the inside of the picture
            val cx = w / 2f + sx * k; val cy = w / 2f + sy * k
            val start = when (corner) { 0 -> 180f; 1 -> 270f; 3 -> 0f; else -> 90f }
            val oval = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
            val sw = w * (if (active) 0.075f else 0.06f)
            rim.strokeWidth = sw + w * 0.025f; arc.strokeWidth = sw
            arc.color = if (active) 0xFFFFFFFF.toInt() else 0xE6F2F4F8.toInt()
            c.drawArc(oval, start + 4f, 82f, false, rim)
            c.drawArc(oval, start + 4f, 82f, false, arc)
        }
    }

    private var toast: PanelEntity? = null
    private var toastView: ToastView? = null
    private var toastGen = 0

    /** A brief symbol over the picture: 0 play, 1 pause, 2 back, 3 forward. zone -1/0/1 puts it left, middle or right. */
    fun flash(kind: Int, zone: Int) {
        val s = session ?: return
        try {
            if (toast == null) {
                val v = ToastView(activity); toastView = v
                toast = PanelEntity.create(s, v, IntSize2d(260, 260), "flash").also { it.parent = s.scene.activitySpace }
            }
            val p = toast ?: return
            val st = events.settings()
            toastView?.let { it.kind = kind; it.invalidate() }
            val q = facing(); val x = zone * st.width * 0.28f
            val bulge = if (st.curve >= 0.02f) radiusFor(st).let { r -> r - kotlin.math.sqrt((r * r - x * x).coerceAtLeast(0f)) } else 0f
            val base = p.size.width.takeIf { it > 0f } ?: 0.18f
            try { p.setScale(st.width * 0.11f / base) } catch (t: Throwable) { }
            p.setPose(Pose(centre(st) + (q * Vector3(1f, 0f, 0f)) * x - forward * (bulge + 0.1f), q))
            p.setAlpha(0.9f); p.setEnabled(true)
            val gen = ++toastGen
            for (i in 1..8) ui.postDelayed({
                if (gen == toastGen) try { if (i == 8) p.setEnabled(false) else p.setAlpha(0.9f * (1f - i / 8f)) } catch (t: Throwable) { }
            }, 280L + i * 45L)
        } catch (t: Throwable) { note("flash: $t") }
    }

    private class ToastView(ctx: Context) : View(ctx) {
        var kind = 0
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; textSize = 84f; isFakeBoldText = true }
        init { setBackgroundColor(0x00000000) }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            c.drawCircle(w / 2, h / 2, w * 0.46f, bg)
            when (kind) {
                0 -> c.drawPath(android.graphics.Path().apply { moveTo(w * 0.40f, h * 0.30f); lineTo(w * 0.70f, h * 0.50f); lineTo(w * 0.40f, h * 0.70f); close() }, fg)
                1 -> { c.drawRect(w * 0.36f, h * 0.31f, w * 0.45f, h * 0.69f, fg); c.drawRect(w * 0.55f, h * 0.31f, w * 0.64f, h * 0.69f, fg) }
                2 -> c.drawText("−10", w / 2, h / 2 + 30f, fg)
                else -> c.drawText("+10", w / 2, h / 2 + 30f, fg)
            }
        }
    }

    private class RingView(ctx: Context) : View(ctx) {
        var progress = 0f
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 16f; color = 0x55FFFFFF }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 16f; color = 0xFFFFFFFF.toInt(); strokeCap = Paint.Cap.ROUND }
        init { setBackgroundColor(0x00000000) }
        override fun onDraw(c: Canvas) {
            val m = 24f
            c.drawArc(m, m, width - m, height - m, 0f, 360f, false, track)
            c.drawArc(m, m, width - m, height - m, -90f, 360f * progress.coerceIn(0f, 1f), false, arc)
        }
    }

    // ------------------------------------------------------------------ the control bar (the app's own window)

    private var mPerPx = 0f
    // Where the app window sat, and how big, before the first movie borrowed it as a control bar. It goes back there every time.
    private var homePose: Pose? = null; private var homeScale = 1f
    /** Extra pixels of window above the bar, for a small slider that pops up over the seek bar. */
    var barExtra = 0
    private var drawerPanel: PanelEntity? = null

    /** Gives the settings drawer its own panel so it can be angled toward the viewer. False means it stays inside the bar's window. */
    // ---- the system rounds the corners of the app's window (and won't be told otherwise), so the themes keep their corners clear
    /** How far the system rounds the app window's corners, in dp; 0 until it can be read. */
    fun windowCornerDp(): Float {
        val p = try { session?.scene?.mainPanelEntity } catch (t: Throwable) { null } ?: return 0f
        return try {
            val px = p.sizeInPixels.width; if (px <= 0) return 0f
            val dp = p.cornerRadius * px / p.size.width / activity.resources.displayMetrics.density
            Log.i(TAG, "corners: the system rounds the window by %.4f m = %.1f dp".format(p.cornerRadius, dp))
            dp
        } catch (t: Throwable) { 0f }
    }

    fun attachDrawer(view: View): Boolean {
        if (drawerPanel != null) return true
        val s = session ?: return false
        return try {
            val p = PanelEntity.create(s, view, IntSize2d(DRAWER_W, DRAWER_H), "screen-settings")
            p.parent = s.scene.activitySpace
            p.setEnabled(false)
            drawerPanel = p; true
        } catch (t: Throwable) { note("drawer panel: $t"); false }
    }
    val drawerDetached: Boolean get() = drawerPanel != null

    /** Hides the bar at once, used while the screen is being dragged. */
    fun fadeControls() { try { session?.scene?.mainPanelEntity?.setAlpha(0f); drawerPanel?.setEnabled(false) } catch (t: Throwable) { } }

    /**
     * The bar hangs just under the picture and is sized with it, so the two always travel together.
     * drawer: the settings column is open; the window then grows to the right and downward, away from the picture.
     * Hidden means invisible and parked behind the picture, so nothing is left floating in view.
     */
    fun placeControls(shown: Boolean, drawer: Boolean) {
        val s = session ?: return
        try {
            val panel = s.scene.mainPanelEntity
            val st = events.settings()
            val dp = drawerPanel
            if (!shown) {
                panel.setAlpha(0f)
                // parked out of reach: behind the picture, or outside the dome, so it can't swallow a tap meant for the video
                panel.setPose(Pose(if (dome) head + forward * (DOME_RADIUS + 1.5f) else centre(st) + forward * 0.6f, facing()))
                dp?.setEnabled(false)
                return
            }
            if (homePose == null) rememberHome()
            if (mPerPx == 0f) { val px = panel.sizeInPixels; mPerPx = if (px.width > 0) panel.size.width / px.width else 0.0007f }
            val wPx = if (drawer && dp == null) BAR_W + DRAWER_W else BAR_W
            val hPx = if (drawer && dp == null) DRAWER_H else BAR_H + barExtra
            val cur = panel.sizeInPixels
            if (cur.width != wPx || cur.height != hPx) panel.sizeInPixels = IntSize2d(wPx, hPx)
            if (!haveAnchor) recenter()
            val gh = if (dome) gazeBarHead else null
            val barW = if (gh != null) GAZE_BAR_W else (st.width * 0.62f).coerceIn(0.9f, 3.4f)   // metres across for the bar itself
            val scale = barW / (BAR_W * mPerPx)
            try { panel.setScale(scale) } catch (t: Throwable) { note("scale: $t") }
            val u = scale * mPerPx                                             // metres per pixel as shown
            val q: Quaternion; val barCentre: Vector3
            if (gh != null) {
                // a little below the line of sight, tilted up toward the eyes
                val saved = forward; forward = gazeBarFwd; val face = facing(); forward = saved
                val down = face * Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), -GAZE_BAR_DOWN)
                q = down                                              // square on to the line from the eyes
                barCentre = gh + (down * Vector3(0f, 0f, -1f)) * GAZE_BAR_DIST
            } else {
                q = facing() * Quaternion.fromAxisAngle(Vector3(1f, 0f, 0f), -12f)
                val h = st.width / aspect
                barCentre = centre(st) - upDir() * (h / 2f + 0.02f * st.width + BAR_H * u / 2f + st.barDrop) - forward * st.barForward
            }
            // an in-window drawer grows down and to the right; the pop-up row grows up, so the buttons never move under the pointer
            val grow = if (drawer && dp == null) -(hPx - BAR_H) / 2f * u else barExtra / 2f * u
            val pos = barCentre + (q * Vector3(1f, 0f, 0f)) * ((wPx - BAR_W) / 2f * u) + (q * Vector3(0f, 1f, 0f)) * grow
            panel.setPose(Pose(pos, q))
            panel.setAlpha(1f)
            if (dp != null) {
                if (!drawer) dp.setEnabled(false) else {
                    // Hinged on the right end of the bar and swung toward the viewer, like the side leaf of a desk.
                    val dpx = dp.sizeInPixels
                    val du = (if (dpx.width > 0) dp.size.width / dpx.width else mPerPx) * scale
                    try { dp.setScale(scale) } catch (t: Throwable) { }
                    val side = if (st.drawerLeft) -1f else 1f                 // which side: the panel is mirrored for the left
                    if (st.drawerBeside && dome) {
                        // VR: "beside the screen" means up, the way the panel sits up beside a flat screen above its bar.
                        // Here it stands on that end of the bar, square on, at the same arm's length.
                        val c = barCentre + (q * Vector3(0f, 1f, 0f)) * (BAR_H * u / 2f + 0.02f + DRAWER_H * du / 2f) + (q * Vector3(side, 0f, 0f)) * (BAR_W * u / 2f - DRAWER_W * du / 2f)
                        dp.setPose(Pose(c, q))
                    } else if (st.drawerBeside) {
                        // beside the picture's real edge (bent in when curved), a small gap away, swung toward the viewer
                        val f = facing(); val (half, sag) = edgeOf(st)
                        val bend = if (sag > 0f) Math.toDegrees((st.width / radiusFor(st) / 2f).toDouble()).toFloat() else 0f
                        val dq = f * Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), -side * (DRAWER_ANGLE * 0.6f + bend))
                        val hinge = centre(st) + f * Vector3(side * (half + 0.03f * st.width), 0f, sag)
                        dp.setPose(Pose(hinge + (dq * Vector3(side, 0f, 0f)) * (DRAWER_W * du / 2f), dq))
                    } else {
                        val dq = q * Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), -side * DRAWER_ANGLE)
                        val hinge = barCentre + (q * Vector3(side, 0f, 0f)) * (BAR_W / 2f * u + 0.03f)
                        val top = BAR_H * u / 2f + DRAWER_H * du * 0.25f
                        val c = hinge + (dq * Vector3(side, 0f, 0f)) * (DRAWER_W * du / 2f) + (q * Vector3(0f, 1f, 0f)) * (top - DRAWER_H * du / 2f)
                        dp.setPose(Pose(c, dq))
                    }
                    dp.setEnabled(true)
                }
            }
        } catch (t: Throwable) { note("controls: $t") }
    }

    // VR video: the controls come up just under wherever the viewer is looking, at arm's length, instead of back at the front
    private var gazeBarHead: Vector3? = null; private var gazeBarFwd = Vector3(0f, 0f, -1f)
    /** Puts the controls (VR video only) under the current gaze; they stay there until they are shown again. */
    fun controlsToGaze() {
        if (!dome) { gazeBarHead = null; return }
        val p = headPose() ?: return
        val f = p.forward.toNormalized(); if (f.length < 0.5f) return
        gazeBarHead = p.translation; gazeBarFwd = Vector3(f.x, f.y.coerceIn(-0.9f, 0.9f), f.z).toNormalized()
    }

    /** Notes where the app window is in the room, just before a movie borrows it as the control bar. */
    fun rememberHome() {
        val s = session ?: return
        try { val p = s.scene.mainPanelEntity; homePose = p.getPose(Space.REAL_WORLD); homeScale = p.getScale().takeIf { it > 0.01f } ?: 1f; Log.i(TAG, "window: remembered ${homePose?.translation} in the room") } catch (t: Throwable) { }
    }
    /** Where the app window is in the room now, for the log. */
    fun logWindow(what: String) {
        try { val p = session?.scene?.mainPanelEntity ?: return; Log.i(TAG, "window: $what at ${p.getPose(Space.REAL_WORLD).translation} (wanted ${homePose?.translation})") } catch (t: Throwable) { }
    }

    /**
     * Puts the app window back where it was in the room. Called again a few times after the switch back to Home Space, which moves it.
     * On the Aura (Android XR, 2026-12) this does nothing: in Home Space the window's pose reads as the origin and the system
     * places the window in front of the viewer itself, so there's no remembered spot to go back to.
     */
    fun reHome() {
        val s = session ?: return
        val hp = homePose ?: return
        try { val p = s.scene.mainPanelEntity; p.setScale(homeScale); p.setPose(hp, Space.REAL_WORLD) } catch (t: Throwable) { }
    }

    /** Shows the app window again once Home Space has put it in its place: a short fade, not a jump. */
    fun revealWindow() {
        val p = try { session?.scene?.mainPanelEntity } catch (t: Throwable) { null } ?: return
        var a = 0f
        val step = object : Runnable { override fun run() { a = (a + 0.2f).coerceAtMost(1f); try { p.setAlpha(a) } catch (t: Throwable) { }; if (a < 1f) ui.postDelayed(this, 16) } }
        ui.post(step)
    }

    fun restoreWindow() {
        val s = session ?: return
        try {
            val panel = s.scene.mainPanelEntity
            // kept hidden through the switch back to Home Space, which moves it about for a moment; revealWindow() shows it after
            panel.setAlpha(0f)
            try { drawerPanel?.setEnabled(false) } catch (t: Throwable) { }
            panel.sizeInPixels = IntSize2d(1700, 1000)
            try { panel.setScale(homeScale) } catch (t: Throwable) { }
            homePose?.let { try { panel.setPose(it, Space.REAL_WORLD) } catch (t: Throwable) { } }
            s.scene.spatialEnvironment.preferredPassthroughOpacity = 1f
        } catch (t: Throwable) { }
    }

    private fun v(p: Vector3) = "%.2f,%.2f,%.2f".format(p.x, p.y, p.z)

    /** One block of text describing what the XR side believes is going on. */
    fun diagnostics(): String {
        val s = session ?: return "no XR session"
        val sb = StringBuilder()
        try {
            sb.append("anchor: ").append(anchor).append(" · head ").append(v(head)).append(" · forward ").append(v(forward))
            val panel = s.scene.mainPanelEntity
            sb.append("\nbar: %.2fx%.2f m · %dx%d px".format(panel.size.width, panel.size.height, panel.sizeInPixels.width, panel.sizeInPixels.height))
            val r = root
            if (r == null) sb.append("\nscreen: not created") else
                sb.append("\nscreen: ").append(arrayOf("flat", "strips", "mesh", "dome", "dome mesh")[builtKind.coerceIn(0, 4)]).append(" · ").append(facets.size).append(" surface(s) · centre ").append(v(r.getPose(Space.ACTIVITY).translation))
        } catch (t: Throwable) { sb.append("\ndiag error: ").append(t.toString().take(100)) }
        sb.append("\ninput: hover $nHover · move $nMove · down $nDown · last $lastUv")
        if (notes.isNotEmpty()) sb.append("\nnotes: ").append(notes.joinToString(" | "))
        return sb.toString()
    }

    fun dispose() {
        cancelHold()
        handleWant = 0f; handleA = 0f; handleTick?.let { ui.removeCallbacks(it) }; handleTick = null; handleCorner = -1
        try { handle?.setEnabled(false) } catch (t: Throwable) { }
        toastGen++; try { toast?.setEnabled(false) } catch (t: Throwable) { }
        facets.forEach { try { it.dispose() } catch (t: Throwable) { } }
        facets = emptyList()
        try { proxy?.dispose() } catch (t: Throwable) { }; proxy = null
        try { catcher?.dispose() } catch (t: Throwable) { }; catcher = null
        try { root?.dispose() } catch (t: Throwable) { }
        root = null; builtKind = -1; domeKey = ""; gazeBarHead = null
        ptrs.clear(); lastDir.clear()
    }

    companion object {
        const val TAG = "isoplayer"
        const val FACETS = 6
        const val DOME_RADIUS = 6f
        const val DOUBLE_MS = 300L
        const val HOLD_MS = 1500L
        const val BAR_W = 1760; const val BAR_H = 330
        const val DRAWER_W = 620; const val DRAWER_H = 980
        const val DRAWER_ANGLE = 32f
        const val HANDLE_PX = 256
        const val GAZE_BAR_W = 1.0f; const val GAZE_BAR_DIST = 1.5f; const val GAZE_BAR_DOWN = 20f
        const val MIN_W = 0.6f; const val MAX_W = 8f
        /** How much more than the hand the screen moves when pushed or pulled, per metre it is away. */
        const val PUSH_GAIN = 0.4f
        const val POP_H = 124
        const val SUB_W = 1800
        const val SUB_H = 420
    }
}
