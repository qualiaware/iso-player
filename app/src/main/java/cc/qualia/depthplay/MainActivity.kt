package cc.qualia.depthplay

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.xr.scenecore.SurfaceEntity
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val HEAD_TRACKING = "android.permission.HEAD_TRACKING"
private const val VERSION = "0.9.0"

/** Player control styles in menu order: index 1 is the bare timeline, the rest are skins of the strip. */
private val StyleNames = listOf("Console strip", "Timeline") + Skins.drop(1).map { it.name }

private data class Item(val uri: String, val name: String, val recent: Store.Recent?)

class MainActivity : ComponentActivity(), ScreenEvents {
    private lateinit var store: Store
    private lateinit var xr: XrScreen
    private var engine = 0L

    private var page by mutableStateOf("library")
    private var disc by mutableStateOf<Disc?>(null)
    private var discUri by mutableStateOf<Uri?>(null)
    private var discName by mutableStateOf("")
    private var fileName = ""
    private var scanned by mutableStateOf(listOf<Pair<String, String>>())
    private var folders by mutableStateOf(listOf<String>())
    private var resumeInfo by mutableStateOf<Store.Recent?>(null)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var playingTitle by mutableStateOf<Title?>(null)
    private var isPlaying by mutableStateOf(false)
    private var positionMs by mutableStateOf(0L)
    private var audioIdx by mutableStateOf(0)
    private var subIdx by mutableStateOf(-1)
    private var settings by mutableStateOf(Settings())
    private var controlsShown by mutableStateOf(true)
    private var drawerOpen by mutableStateOf(false)
    private var locked by mutableStateOf(false)
    private var following by mutableStateOf(false)
    private var stats by mutableStateOf("")
    private var diag by mutableStateOf("")
    private var recents by mutableStateOf(listOf<Store.Recent>())
    private var escalated = false
    private var curvePop by mutableStateOf(false)
    // video files (anything that isn't a disc image) play through the system decoders
    private var exo: ExoPlayer? = null
    private var fileLayout by mutableStateOf(0)       // 0 auto, 1 2D, 2 full SBS, 3 half SBS, 4 full over-under, 5 half over-under, 6 MV-HEVC
    private var fileAspect by mutableStateOf(0)       // 0 auto, 1 16:9, 2 1.85, 3 2.39, 4 4:3
    private var fileInfo by mutableStateOf("")
    private var vidW = 0; private var vidH = 0; private var vidMv = false
    private var fileAudio = listOf<Pair<TrackGroup, Int>>()
    private var screenReady = false
    private val fileMode: Boolean get() = exo != null
    private val playerSkin: Skin get() = skinFor(settings.barStyle)
    private val menuSkin: Skin get() = if (settings.themeMenus) skinFor(settings.barStyle) else Skins[0]
    private val skin: Skin get() = if (playingTitle != null) playerSkin else menuSkin
    private val dim: Color get() = if (skin === Skins[0]) Dim else skin.text.copy(alpha = 0.8f)
    private var followJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        settings = store.loadSettings()
        recents = store.recents()
        folders = store.folders()
        rescan()
        xr = XrScreen(this, this)
        xr.init()
        xr.onSystemRecenter { if (playingTitle != null) lifecycleScope.launch { delay(350); doRecenter() } }
        if (checkSelfPermission(HEAD_TRACKING) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(HEAD_TRACKING), 1)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The screen-settings drawer lives in a panel of its own, so it can be turned toward the viewer.
        try {
            val v = androidx.compose.ui.platform.ComposeView(this)
            v.setViewTreeLifecycleOwner(this); v.setViewTreeSavedStateRegistryOwner(this); v.setViewTreeViewModelStoreOwner(this)
            v.setContent {
                val k = playerSkin
                MaterialTheme(colorScheme = darkColorScheme(primary = k.fill, onPrimary = Color.Black, surface = k.panel, onSurface = k.fg, background = k.panel, onBackground = k.fg)) {
                    if (playingTitle != null && drawerOpen && controlsShown) Drawer()
                }
            }
            xr.attachDrawer(v)
        } catch (t: Throwable) { android.util.Log.i("isoplayer", "drawer view: $t") }
        window.setBackgroundDrawable(ColorDrawable(0))      // the player bar and its drawer are separate shapes on a clear window
        setContent {
            val k = skin
            MaterialTheme(colorScheme = darkColorScheme(primary = k.fill, onPrimary = Color.Black, surface = k.panel, onSurface = k.fg, background = k.panel, onBackground = k.fg, secondaryContainer = k.btn, onSecondaryContainer = k.fg)) { Root() }
        }
        intent?.data?.let { openUri(it, null, true) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        xr.configureTracking()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); intent.data?.let { openUri(it, null, true) } }

    override fun onStop() {
        super.onStop()
        if (playingTitle != null && isPlaying) { pbPlay(false); isPlaying = false }
        saveResume()
    }

    override fun onDestroy() { closeDisc(); super.onDestroy() }

    // ------------------------------------------------------------ gestures coming from the screen

    override fun settings(): Settings = settings
    override fun locked(): Boolean = locked

    override fun onTap() {
        toggleControls()
    }

    override fun onDoubleTap(zone: Int) {
        if (playingTitle == null) return
        when (zone) { 0 -> { togglePlay(); xr.flash(if (isPlaying) 0 else 1, 0) }; -1 -> { seekTo(positionMs - 10_000); xr.flash(2, -1) }; else -> { seekTo(positionMs + 10_000); xr.flash(3, 1) } }
    }

    override fun onPlaced(distance: Float?, width: Float?, final: Boolean) {
        var n = settings
        if (distance != null) n = n.copy(distance = distance, height = 0f)
        if (width != null) n = n.copy(width = width)
        if (n != settings) { settings = n; xr.layout(n) }
        if (!final && controlsShown) xr.fadeControls()
        if (final) { store.saveSettings(settings); xr.placeControls(controlsShown, drawerOpen) }
    }

    override fun onCursor(u: Float, v: Float, on: Boolean) { if (engine != 0L) Native.setCursor(engine, u, v, on && !locked) }

    override fun onUnlocked() { locked = false; controlsShown = true; xr.placeControls(true, drawerOpen) }

    // ------------------------------------------------------------ disc handling

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        } catch (e: Exception) { }
        return uri.lastPathSegment ?: "Disc image"
    }

    private fun openUri(uri: Uri, resume: Store.Recent?, autoPlay: Boolean) {
        if (busy) return
        val nm = displayName(uri)
        if (!nm.endsWith(".iso", true) && (store.isVideo(nm) || (contentResolver.getType(uri) ?: "").startsWith("video/"))) { closeDisc(); message = null; startFile(uri, nm, resume); return }
        closeDisc()
        busy = true; message = null; page = "library"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
                    val pfd = contentResolver.openFileDescriptor(uri, "r") ?: return@withContext "Could not open that file."
                    val h = Native.create()
                    if (!Native.open(h, pfd.detachFd(), cacheDir.absolutePath)) {
                        val err = Native.error(h); Native.destroy(h); return@withContext err.ifBlank { "Could not read this image." }
                    }
                    engine = h
                    try { Native.cover(h)?.let { bytes -> store.coverFile(uri.toString()).writeBytes(bytes) } } catch (e: Exception) { }
                    parseDisc(Native.describe(h))
                } catch (e: Exception) { "Could not open that file: ${e.message}" }
            }
            busy = false
            if (result is Disc) {
                val file = displayName(uri)
                fileName = file
                disc = result; discUri = uri
                discName = if (result.name.isNotBlank() && result.name.any { it.isLowerCase() }) result.name else file.ifBlank { result.name.ifBlank { "Disc image" } }
                val r = resume ?: store.recents().firstOrNull { it.uri == uri.toString() }
                resumeInfo = r?.takeIf { it.title in result.titles.indices && it.positionMs > 0 }
                if (autoPlay) {
                    val t = result.titles.getOrNull(r?.title ?: result.main) ?: result.titles[result.main.coerceIn(0, result.titles.size - 1)]
                    startTitle(t, if (settings.alwaysResume) r?.positionMs ?: 0 else 0, r?.audio ?: 0, r?.sub ?: -1)
                }
            } else message = result as String
        }
    }

    /** Looks through the chosen folders (and a few levels of subfolders) for .iso files. */
    private fun rescan() {
        val list = folders
        lifecycleScope.launch {
            scanned = withContext(Dispatchers.IO) {
                val out = ArrayList<Pair<String, String>>()
                for (f in list) try {
                    val tree = Uri.parse(f)
                    fun walk(docId: String, depth: Int) {
                        val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
                        contentResolver.query(kids, arrayOf("document_id", "_display_name", "mime_type"), null, null, null)?.use { c ->
                            while (c.moveToNext() && out.size < 500) {
                                val id = c.getString(0); val name = c.getString(1) ?: ""; val mime = c.getString(2)
                                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) { if (depth < 3) walk(id, depth + 1) }
                                else if (name.endsWith(".iso", true) || store.isVideo(name)) out.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id).toString() to name)
                            }
                        }
                    }
                    walk(android.provider.DocumentsContract.getTreeDocumentId(tree), 0)
                } catch (e: Exception) { }
                out
            }
        }
    }

    private fun addFolder(uri: Uri) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        folders = (folders + uri.toString()).distinct(); store.setFolders(folders); rescan()
    }

    private fun removeFolder(f: String) {
        try { contentResolver.releasePersistableUriPermission(Uri.parse(f), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        folders = folders - f; store.setFolders(folders); rescan()
    }

    private fun folderLabel(f: String): String = Uri.decode(f).substringAfterLast(':').ifBlank { "Storage" }

    private fun items(): List<Item> {
        val byUri = recents.associateBy { it.uri }; val byName = recents.associateBy { it.name }
        val out = scanned.map { (u, n) -> Item(u, n, byUri[u] ?: byName[n]) }.toMutableList()
        val names = scanned.map { it.second }.toSet(); val uris = scanned.map { it.first }.toSet()
        recents.filter { it.uri !in uris && it.name !in names }.forEach { out.add(Item(it.uri, it.name, it)) }
        return out.sortedWith(compareBy<Item> { val i = recents.indexOf(it.recent); if (i < 0) Int.MAX_VALUE else i }.thenBy { it.name.lowercase() })
    }

    // ------------------------------------------------------------ video files

    private fun pbPlay(on: Boolean) { val x = exo; if (x != null) { if (on) x.play() else x.pause() } else if (engine != 0L) Native.setPlaying(engine, on) }
    private fun pbSeek(ms: Long) { val x = exo; if (x != null) x.seekTo(ms) else if (engine != 0L) Native.seek(engine, ms) }
    private fun pbSub(i: Int) { subIdx = i; if (engine != 0L) Native.setSubTrack(engine, i) }
    private fun pbAudio(i: Int) {
        audioIdx = i
        val x = exo
        if (x == null) { if (engine != 0L) Native.setAudioTrack(engine, i); return }
        fileAudio.getOrNull(i)?.let { (g, t) -> x.trackSelectionParameters = x.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g, t)).build() }
    }

    private val layoutNames = listOf("Auto", "2D", "SBS", "Half SBS", "Over-under", "Half OU", "MV-HEVC", "VR180 SBS", "VR180 OU")

    /** Works out how the two eyes are packed: your override first, then the file itself, then hints in the name, then the frame shape. */
    private fun resolvedLayout(): Int {
        if (fileLayout != 0) return fileLayout
        val n = fileName.lowercase()
        fun has(vararg t: String) = t.any { Regex("(^|[^a-z0-9])" + Regex.escape(it) + "([^a-z0-9]|$)").containsMatchIn(n) }
        val shape = if (vidH > 0) vidW.toFloat() / vidH else 0f
        return when {
            has("vr180", "180x180", "180", "180sbs", "3dh") -> if (has("ou", "tab", "3dv") || shape in 0.01f..1.2f) 8 else 7
            vidMv -> 6
            has("hsbs", "h-sbs", "half-sbs", "halfsbs") -> 3
            has("hou", "h-ou", "htab", "half-ou", "halfou") -> 5
            has("fsbs", "f-sbs", "full-sbs") -> 2
            has("fou", "ftab", "full-ou") -> 4
            has("sbs", "3dsbs") -> if (shape > 3f) 2 else 3
            has("ou", "tab") -> if (shape in 0.01f..1.2f) 4 else 5
            shape > 3.2f -> 2
            else -> 1
        }
    }

    private fun applyFileLayout() {
        val x = exo ?: return
        val l = resolvedLayout()
        val w = vidW.coerceAtLeast(1).toFloat(); val h = vidH.coerceAtLeast(1).toFloat()
        val auto = if (vidW == 0) 16f / 9f else when (l) { 2 -> (w / 2f) / h; 4 -> w / (h / 2f); else -> w / h }
        val asp = when (fileAspect) { 1 -> 16f / 9f; 2 -> 1.85f; 3 -> 2.39f; 4 -> 4f / 3f; else -> auto }
        val mode = when (l) {
            2, 3, 7 -> SurfaceEntity.StereoMode.SIDE_BY_SIDE
            4, 5, 8 -> SurfaceEntity.StereoMode.TOP_BOTTOM
            6 -> if (settings.swapEyes != (settings.curve >= 0.02f && xr.meshCurves)) SurfaceEntity.StereoMode.MULTIVIEW_RIGHT_PRIMARY else SurfaceEntity.StereoMode.MULTIVIEW_LEFT_PRIMARY
            else -> SurfaceEntity.StereoMode.MONO
        }
        xr.setFormat(mode, asp, false, l == 7 || l == 8)
        if (xr.domeMode && !controlsShown) controlsShown = true      // nothing to tap on a dome, so the bar stays
        fileInfo = (if (fileLayout == 0) "Detected: " else "Set to: ") + layoutNames[l] + (if (vidW > 0) " · ${vidW}×${vidH}" else "")
        if (screenReady && playingTitle != null) {
            if (xr.needsRebuild(settings)) x.clearVideoSurface()
            xr.layout(settings)?.let { x.setVideoSurface(it[0]) }
            xr.placeControls(controlsShown, drawerOpen)
        }
    }

    private fun startFile(uri: Uri, name: String, resume: Store.Recent?) {
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val r = resume ?: store.recents().firstOrNull { it.uri == uri.toString() || it.name == name }
        val p = ExoPlayer.Builder(this).build()
        exo = p; discUri = uri; fileName = name; discName = name
        fileLayout = 0; fileAspect = 0; vidW = 0; vidH = 0; vidMv = false; fileAudio = emptyList(); screenReady = false
        p.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(vs: VideoSize) {
                if (exo !== p || vs.width == 0) return
                vidW = (vs.width * vs.pixelWidthHeightRatio).toInt(); vidH = vs.height; applyFileLayout()
            }
            override fun onTracksChanged(tracks: Tracks) {
                if (exo !== p) return
                val au = ArrayList<Pair<TrackGroup, Int>>(); val names = ArrayList<Track>()
                for (g in tracks.groups) {
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        if (g.type == C.TRACK_TYPE_VIDEO && ((f.sampleMimeType ?: "") + (f.codecs ?: "")).contains("mv-hevc", true)) vidMv = true
                        if (g.type == C.TRACK_TYPE_AUDIO) {
                            au.add(g.mediaTrackGroup to i)
                            names.add(Track(f.language ?: "", (f.sampleMimeType ?: "").substringAfter('/').uppercase() + (if (g.isTrackSupported(i)) "" else " (can't decode)"), if (f.channelCount > 0) "${f.channelCount}ch" else ""))
                            if (g.isTrackSelected(i)) audioIdx = au.size - 1
                        }
                    }
                }
                fileAudio = au
                playingTitle = playingTitle?.copy(audio = names)
                applyFileLayout()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (exo !== p) return
                if (state == Player.STATE_READY && p.duration > 0 && playingTitle?.durationMs != p.duration) playingTitle = playingTitle?.copy(durationMs = p.duration)
                if (state == Player.STATE_ENDED) { store.remember(Store.Recent(uri.toString(), name, 0, 0, 0, -1)); recents = store.recents(); stopPlayback() }
            }
            override fun onPlayerError(e: PlaybackException) { if (exo === p) { stopPlayback(); message = "Couldn't play $name (${e.errorCodeName})." } }
        })
        p.setMediaItem(MediaItem.fromUri(uri)); p.prepare()
        val start = if (settings.alwaysResume) r?.positionMs ?: 0 else 0
        if (start > 0) p.seekTo(start)
        playingTitle = Title(0, 0, 0, true, emptyList(), emptyList(), emptyList())
        positionMs = start; controlsShown = true; drawerOpen = false; locked = false; following = false; audioIdx = 0; subIdx = -1
        xr.setFormat(SurfaceEntity.StereoMode.MONO, 16f / 9f, false)
        xr.enterFullSpace()
        lifecycleScope.launch {
            var waited = 0
            while (!xr.canShow3D() && waited < 40) { delay(100); waited++ }
            if (exo !== p) return@launch
            try { xr.recenter(); screenReady = true; applyFileLayout() } catch (e: Throwable) { message = "Could not create the 3D screen: ${e.message}" }
            p.play(); isPlaying = true
        }
    }

    private fun closeDisc() {
        stopPlayback()
        if (engine != 0L) { val h = engine; engine = 0L; Native.destroy(h) }
        disc = null; discUri = null; resumeInfo = null
    }

    // ------------------------------------------------------------ playback

    private fun pushRender() {
        if (engine == 0L) return
        val s = settings
        val swap = s.swapEyes != (s.curve >= 0.02f && xr.meshCurves)
        Native.setRenderParams(engine, if (s.mode == 1) 1 else 0, swap, s.brightness, s.convergence / 100f,
            s.subDepth / 100f, s.subScale, s.subShift / 100f, s.zoom)
    }

    private fun applySettings(n: Settings, relayout: Boolean = false) {
        val decoderChanged = n.decoder != settings.decoder
        settings = n
        store.saveSettings(n)
        pushRender()
        if (decoderChanged && engine != 0L) { escalated = false; Native.setDecoderThreads(engine, if (n.decoder == 2) -1 else 0) }
        if (relayout && playingTitle != null) {
            val x = exo
            if (x != null) { if (screenReady) { if (xr.needsRebuild(n)) x.clearVideoSurface(); xr.layout(n)?.let { x.setVideoSurface(it[0]) } } }
            else {
                if (xr.needsRebuild(n)) Native.setSurfaces(engine, null)     // release the old surfaces before they go away
                xr.layout(n)?.let { Native.setSurfaces(engine, it) }
            }
        }
    }

    private fun startTitle(t: Title, startMs: Long, audio: Int, sub: Int) {
        if (engine == 0L) return
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
        xr.setFormat(SurfaceEntity.StereoMode.SIDE_BY_SIDE, 16f / 9f, true)
        audioIdx = if (t.audio.isEmpty()) -1 else audio.coerceIn(0, t.audio.size - 1)
        subIdx = if (sub in t.subs.indices) sub else -1
        escalated = false
        Native.setDecoderThreads(engine, if (settings.decoder == 2) -1 else 0)
        pushRender()
        if (!Native.selectTitle(engine, t.index, audioIdx, subIdx, startMs.coerceIn(0, (t.durationMs - 5000).coerceAtLeast(0)))) {
            message = "Could not start that title."; return
        }
        playingTitle = t; positionMs = startMs; controlsShown = true; drawerOpen = false; locked = false; following = false
        xr.enterFullSpace()
        lifecycleScope.launch {
            // The 3D screen can only be created once the system has moved the app into full space.
            var waited = 0
            while (!xr.canShow3D() && waited < 40) { delay(100); waited++ }
            if (playingTitle == null) return@launch
            try {
                xr.recenter()
                xr.layout(settings)?.let { Native.setSurfaces(engine, it) }
                xr.placeControls(true, false)
            } catch (e: Throwable) { message = "Could not create the 3D screen: ${e.message}" }
            Native.setPlaying(engine, true); isPlaying = true
        }
    }

    private fun saveResume() {
        val t = playingTitle ?: return
        val uri = discUri ?: return
        val pos = exo?.currentPosition ?: if (engine != 0L) Native.position(engine) else positionMs
        store.remember(Store.Recent(uri.toString(), fileName.ifBlank { discName }, t.index, if (pos > t.durationMs - 120_000) 0 else pos, audioIdx, subIdx))
        recents = store.recents()
    }

    private fun stopPlayback() {
        if (playingTitle == null) return
        stopFollowing(false)
        saveResume()
        exo?.let { it.clearVideoSurface(); it.release() }; exo = null; screenReady = false
        if (engine != 0L) { Native.setPlaying(engine, false); Native.setSurfaces(engine, null) }
        xr.dispose()
        xr.restoreWindow()
        xr.enterHomeSpace()
        playingTitle = null; isPlaying = false; locked = false
        if (engine != 0L) { val h = engine; engine = 0L; Native.destroy(h) }
        disc = null; discUri = null; resumeInfo = null; page = "library"
    }

    private fun togglePlay() { if (playingTitle == null) return; isPlaying = !isPlaying; pbPlay(isPlaying) }

    private fun lockNow() { if (xr.domeMode) return; locked = true; controlsShown = false; xr.placeControls(false, drawerOpen) }

    private fun toggleControls() {
        if (playingTitle == null || xr.domeMode) return
        controlsShown = !controlsShown
        xr.placeControls(controlsShown, drawerOpen)
    }

    private fun doRecenter() {
        if (playingTitle == null) return
        xr.recenter(); applySettings(settings, true); xr.placeControls(controlsShown, drawerOpen)
    }

    /** The screen trails the viewer's gaze until the next tap on it. */
    private fun startFollowing() {
        if (playingTitle == null || following) return
        following = true
        xr.beginFollow()
        // HUD mode: gestures only. Tap the picture if you want the bar back; it follows along too.
        controlsShown = false; xr.placeControls(false, drawerOpen)
        followJob = lifecycleScope.launch {
            while (following) {
                if (xr.followStep()) { xr.layout(settings); if (controlsShown) xr.placeControls(true, drawerOpen) }
                delay(16)
            }
        }
    }

    private fun stopFollowing(showControls: Boolean = true) {
        if (!following) return
        following = false; followJob?.cancel(); followJob = null
        if (showControls && playingTitle != null) xr.placeControls(controlsShown, drawerOpen)
    }

    private fun seekTo(ms: Long) {
        val t = playingTitle ?: return
        val target = ms.coerceIn(0, (t.durationMs - 2000).coerceAtLeast(0))
        pbSeek(target); positionMs = target
    }

    // ------------------------------------------------------------ UI

    @Composable
    private fun Root() {
        val t = playingTitle
        if (t != null) {
            LaunchedEffect(t) {
                var tick = 0
                while (true) {
                    delay(250)
                    val x = exo
                    if (x != null) { positionMs = x.currentPosition; if (settings.showStats) { stats = "{}"; diag = xr.diagnostics() }; if (++tick % 40 == 0) saveResume(); continue }
                    if (engine == 0L) break
                    positionMs = Native.position(engine)
                    if (Native.ended(engine)) { store.remember(Store.Recent(discUri.toString(), fileName.ifBlank { discName }, t.index, 0, audioIdx, subIdx)); recents = store.recents(); stopPlayback(); break }
                    val js = Native.stats(engine)
                    if (settings.showStats) { stats = js; diag = xr.diagnostics() }
                    if (settings.decoder == 0 && !escalated) {
                        // Auto: start on the well-tested single-thread path, switch to worker threads if the picture stalls.
                        if (JSONObject(js).optLong("stalls") >= 3) { escalated = true; Native.setDecoderThreads(engine, -1) }
                    }
                    if (++tick % 40 == 0) saveResume()
                }
            }
            PlayerUi(t)
        } else {
            val k = menuSkin; val plain = k === Skins[0]
            Box(Modifier.fillMaxSize().skinPanel(if (plain) k.copy(panel = Ink, border = Color.Transparent) else k, if (plain) 28.dp else k.radius)) {
                CompositionLocalProvider(LocalContentColor provides k.fg) {
                    Column {
                        TitleBar(k, "")
                        ProvideTextStyle(androidx.compose.ui.text.TextStyle(fontFamily = k.font)) {
                            Box(Modifier.weight(1f)) { if (page == "settings") SettingsPage() else if (disc != null) DiscPage(disc!!) else Library() }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun IconBtn(icon: ImageVector, label: String, size: Dp = 52.dp, role: Int = NORMAL, below: Boolean = false, onClick: () -> Unit) {
        val k = skin
        val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val hovered by src.collectIsHoveredAsState()
        var tip by remember { mutableStateOf(false) }
        LaunchedEffect(hovered) { tip = false; if (hovered) { delay(500); tip = true } }
        val tipA by androidx.compose.animation.core.animateFloatAsState(if (tip) 1f else 0f, label = "tip")
        Box(contentAlignment = Alignment.Center) {
            if (k.words) {
                // text looks: a bracketed command, inverse video when it is the main action or switched on
                val hot = role == PLAY || role == ON || hovered
                Box(Modifier.defaultMinSize(minHeight = 40.dp).background(if (hovered) Color.White else if (hot) k.fill else Color.Transparent).clickable(interactionSource = src, indication = null, onClick = onClick).padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
                    Text("[" + wordFor(label, icon === Ic.pause) + "]", color = if (hot) Color.Black else k.fg, fontFamily = k.font, fontSize = 22.sp, maxLines = 1, softWrap = false)
                }
            } else {
                val circle = k === Skins[0] || (role == PLAY && k.orb)
                val tint = when { role == ON && k.invertOn -> Color.Black; hovered && k.hardShadow && role != OVERLAY -> Color.Black; role == PLAY -> k.accentFg; role == DANGER && k.danger != null -> k.dangerFg; role == OVERLAY -> Color.White; else -> k.fg }
                Box(Modifier.size(size).skinFace(k, role, circle, hovered).clickable(interactionSource = src, indication = null, onClick = onClick), contentAlignment = Alignment.Center) {
                    Icon(icon, label, tint = tint, modifier = Modifier.size(size * 0.46f))
                }
            }
            // a small name tag after hovering for a moment; drawn outside the button without moving anything
            // measured on its own and reported as zero size, so it can never push its neighbours around; fades up into place
            if (tipA > 0.01f) Text(label, Modifier.layout { m, _ ->
                val p = m.measure(androidx.compose.ui.unit.Constraints())
                layout(0, 0) { p.place(-p.width / 2, ((size.toPx() / 2 + 16.dp.toPx() + (1f - tipA) * 8.dp.toPx()) * (if (below) 1 else -1)).toInt() - p.height / 2) }
            }.zIndex(5f).graphicsLayer { alpha = tipA }.background(Color(0xF0000000), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                fontSize = 12.sp, color = Color.White, maxLines = 1, softWrap = false)
        }
    }

    @Composable
    private fun Pill(text: String, selected: Boolean = false, onClick: () -> Unit) {
        val k = skin
        if (k.words) {
            Text((if (selected) "[*] " else "[ ] ") + text, Modifier.clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 8.dp), color = k.fg, fontFamily = k.font, fontSize = 20.sp, maxLines = 1)
            return
        }
        val filled = selected && !k.bevel
        Box(Modifier.then(if (filled) Modifier.background(k.fill, RoundedCornerShape(k.btnRadius)) else Modifier.skinFace(k, if (selected) ON else NORMAL, false)).clickable(onClick = onClick)) {
            Text(text, Modifier.padding(horizontal = 14.dp, vertical = 9.dp), fontSize = 14.sp * k.fontScale.coerceAtMost(1f), fontFamily = k.font, color = if (filled) Color.Black else k.fg, maxLines = 1)
        }
    }

    // ---- library

    @Composable
    private fun Header(trailing: @Composable RowScope.() -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("ISO Player", fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text("MVC 3D .iso Player", color = dim, fontSize = 15.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = trailing)
        }
    }

    @Composable
    private fun Cover(uri: String, name: String, modifier: Modifier) {
        val bmp = remember(uri, recents) { try { store.coverFile(uri).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) } } catch (e: Exception) { null } }
        Box(modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xFF1A2130)), contentAlignment = Alignment.Center) {
            if (bmp != null) Image(bmp.asImageBitmap(), name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(name.removeSuffix(".iso").take(28), Modifier.padding(10.dp), color = Color(0xFF8EA0BD), fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun Library() {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openUri(uri, null, true) }
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) addFolder(uri) }
        val all = items()
        fun play(it: Item) = openUri(Uri.parse(it.uri), it.recent, true)
        fun details(it: Item) = openUri(Uri.parse(it.uri), it.recent, false)
        fun status(it: Item) = it.recent?.takeIf { r -> r.positionMs > 0 }?.let { r -> "Stopped at " + fmtTime(r.positionMs) } ?: if (it.recent != null) "Watched" else "New"
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Header {
                IconBtn(if (settings.gallery) Ic.list else Ic.grid, if (settings.gallery) "List view" else "Gallery view", below = true) { applySettings(settings.copy(gallery = !settings.gallery)) }
                IconBtn(Ic.folder, "Add a folder", below = true) { folderPicker.launch(null) }
                IconBtn(Ic.gear, "Settings", below = true) { page = "settings" }
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open file") }
            }
            if (busy) { Spacer(Modifier.height(16.dp)); Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(10.dp)); Text("Reading disc…") } }
            message?.let { Spacer(Modifier.height(12.dp)); Text(it, color = Color(0xFFFF8A80)) }
            if (!xr.available) { Spacer(Modifier.height(12.dp)); Text("No Android XR session on this device, so the 3D screen can't be shown here.", color = Color(0xFFFFCC80)) }
            Spacer(Modifier.height(22.dp))
            if (all.isEmpty()) Text("Nothing here yet. Add a folder with the folder button and every .iso and video file in it shows up here, or open a single file.", color = dim)
            else if (settings.gallery) {
                all.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { it ->
                            Column(Modifier.weight(1f).clickable(enabled = !busy) { play(it) }) {
                                Box {
                                    Cover(it.recent?.uri ?: it.uri, it.name, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                                    Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { IconBtn(Ic.info, "Details", 38.dp, OVERLAY) { details(it) } }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(it.name.substringBeforeLast('.'), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                Text(status(it), color = dim, fontSize = 12.sp)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else {
                all.forEach { it ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { play(it) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Cover(it.recent?.uri ?: it.uri, it.name, Modifier.width(112.dp).height(63.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(it.name.substringBeforeLast('.'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(status(it), color = dim, fontSize = 13.sp)
                        }
                        if (it.recent != null && scanned.none { s -> s.first == it.uri }) TextButton(onClick = { store.forget(it.uri); recents = store.recents() }) { Text("Remove") }
                        IconBtn(Ic.info, "Details", 44.dp) { details(it) }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = settings.alwaysResume, onCheckedChange = { applySettings(settings.copy(alwaysResume = it)) })
                Spacer(Modifier.width(10.dp)); Text("Always resume", fontSize = 15.sp)
            }
        }
    }

    // ---- one disc

    @Composable
    private fun DiscPage(d: Disc) {
        var showOthers by remember(d) { mutableStateOf(false) }
        var showShort by remember(d) { mutableStateOf(false) }
        val main = d.titles.getOrNull(d.main) ?: d.titles.first()
        val others = d.titles.filter { it.index != main.index }.sortedByDescending { it.durationMs }.distinctBy { it.durationMs / 1000 to it.is3D }
        val extras = others.filter { it.durationMs >= 120_000 }
        val shorts = others.filter { it.durationMs < 120_000 }
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "Back to library", below = true) { closeDisc() }
                Spacer(Modifier.width(14.dp))
                Text(discName, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            message?.let { Spacer(Modifier.height(10.dp)); Text(it, color = Color(0xFFFF8A80)) }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(skin.radius.coerceAtMost(18.dp))).background(if (skin === Skins[0]) Card else skin.btn).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(discUri.toString(), discName, Modifier.width(240.dp).height(135.dp))
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text("Main feature", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Text("${fmtTime(main.durationMs)} · ${if (main.is3D) "3D" else "2D"} · ${main.chaptersMs.size} chapters", color = dim)
                    Text("${main.audio.size} audio tracks · ${main.subs.size} subtitle tracks", color = dim, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val r = resumeInfo?.takeIf { it.title == main.index }
                        if (r != null) Button(onClick = { startTitle(main, r.positionMs, r.audio, r.sub) }) { Text("Resume ${fmtTime(r.positionMs)}") }
                        if (r != null) OutlinedButton(onClick = { startTitle(main, 0, r.audio, r.sub) }) { Text("From the start") }
                        else Button(onClick = { startTitle(main, 0, 0, -1) }) { Text("Play") }
                    }
                }
            }
            if (extras.isNotEmpty() || shorts.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Row(Modifier.clickable { showOthers = !showOthers }.padding(vertical = 8.dp)) {
                    Text((if (showOthers) "Hide" else "Show") + " everything else on this disc (${extras.size + shorts.size})", color = skin.fill)
                }
                if (showOthers) {
                    @Composable fun Item(t: Title) {
                        Row(Modifier.fillMaxWidth().clickable { startTitle(t, 0, 0, -1) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Ic.play, null, tint = dim, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp))
                            Text(fmtTime(t.durationMs), Modifier.width(90.dp))
                            Text(listOf(if (t.is3D) "3D" else "2D", "${t.chaptersMs.size} ch", "${t.audio.size} audio", "playlist %05d".format(t.playlist)).joinToString(" · "), color = dim, fontSize = 13.sp)
                        }
                    }
                    if (extras.isNotEmpty()) { Text("Extras", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp)); extras.forEach { Item(it) } }
                    if (shorts.isNotEmpty()) {
                        Text((if (showShort) "Hide" else "Show") + " ${shorts.size} short clips (logos, warnings, menu loops)", color = skin.fill, modifier = Modifier.clickable { showShort = !showShort }.padding(vertical = 10.dp))
                        if (showShort) shorts.forEach { Item(it) }
                    }
                }
            }
        }
    }

    // ---- settings page

    @Composable
    private fun Toggle(title: String, detail: String, on: Boolean, set: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(title, fontSize = 16.sp); if (detail.isNotBlank()) Text(detail, color = dim, fontSize = 13.sp) }
            Switch(checked = on, onCheckedChange = set)
        }
    }

    @Composable
    private fun SettingsPage() {
        val s = settings
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "Back", below = true) { page = "library" }
                Spacer(Modifier.width(14.dp)); Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(12.dp))
            Text("Folders", fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
            Text("Every .iso and video file in these folders (and their subfolders) shows up in the library.", color = dim, fontSize = 13.sp)
            val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) addFolder(uri) }
            folders.forEach { f ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(folderLabel(f), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { removeFolder(f) }) { Text("Remove") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                Pill("Add folder") { folderPicker.launch(null) }
                Pill("Rescan") { rescan() }
            }
            Toggle("Always resume", "Tapping a movie picks up where you stopped. Off: it starts from the beginning.", s.alwaysResume) { applySettings(s.copy(alwaysResume = it)) }
            Toggle("Gallery view", "Show recent discs as a grid of covers instead of a list.", s.gallery) { applySettings(s.copy(gallery = it)) }
            Text("Player controls", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            StyleNames.withIndex().chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                    row.forEach { (v, n) -> Pill(n, s.barStyle == v) { applySettings(s.copy(barStyle = v)) } }
                }
            }
            Toggle("Theme the menus too", "The library and settings wear the same look as the player controls. Off: plain menus, themed player only.", s.themeMenus) { applySettings(s.copy(themeMenus = it)) }
            Toggle("Easy controls", "", s.easyControls) { applySettings(s.copy(easyControls = it)) }
            Column(Modifier.padding(start = 4.dp, bottom = 8.dp)) {
                listOf("Tap the picture: show or hide the controls",
                    "Double tap the middle: play or pause",
                    "Double tap the left or right side: back or forward 10 seconds",
                    "Pinch and drag the picture: move the screen",
                    "Pinch with both hands and pull apart: resize (experimental)",
                    "When locked, pinch and hold on the picture until the ring fills to unlock").forEach { Text("·  $it", color = dim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
            }
            Toggle("Mirror the curved picture", "Only if text looks backwards when the screen is curved.", s.meshVariant != 0) { applySettings(s.copy(meshVariant = if (it) 1 else 0), true) }
            Toggle("Show playback stats", "Decode time, dropped frames and placement details in the screen drawer.", s.showStats) { applySettings(s.copy(showStats = it)) }
            Text("Decoder", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Auto", 1 to "Single thread", 2 to "Multi-thread").forEach { (v, n) -> Pill(n, s.decoder == v) { applySettings(s.copy(decoder = v)) } }
            }
            Text("Auto starts on one thread and moves to several if the picture stalls.", color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(20.dp))
            Text("ISO Player $VERSION · github.com/qualiaware/iso-player", color = Color(0xFF6F7B87), fontSize = 12.sp)
            Text("For discs you own. Plays unencrypted images only and has no way to decrypt anything.", color = Color(0xFF6F7B87), fontSize = 12.sp)
        }
    }

    // ---- player: one wide bar, with a settings drawer that opens to its right

    @Composable
    private fun PlayerUi(t: Title) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (!controlsShown) return@BoxWithConstraints
            val inWindow = drawerOpen && !xr.drawerDetached
            val barH = if (inWindow) maxHeight * (XrScreen.BAR_H.toFloat() / XrScreen.DRAWER_H) else maxHeight
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Top) {
                Box(Modifier.weight(XrScreen.BAR_W.toFloat()).height(barH)) { if (settings.barStyle == 1) TimelineBar(t) else Bar(t, playerSkin) }
                if (inWindow) Box(Modifier.weight(XrScreen.DRAWER_W.toFloat()).fillMaxHeight().padding(start = 14.dp)) { Drawer() }
            }
        }
    }

    @Composable
    private fun CurveRow(k: Skin) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Curve", color = k.text, fontFamily = k.font, fontSize = 14.sp)
            Slider(value = settings.curve, onValueChange = { applySettings(settings.copy(curve = if (it < 0.03f) 0f else it), true) }, modifier = Modifier.weight(1f).padding(horizontal = 14.dp))
            Text(if (settings.curve < 0.02f) "Flat" else "%d%%".format((settings.curve * 100).toInt()), color = k.text, fontFamily = k.font, fontSize = 14.sp, modifier = Modifier.width(54.dp))
            Pill("Done") { curvePop = false }
        }
    }

    @Composable
    private fun Bar(t: Title, k: Skin) {
        var audioMenu by remember { mutableStateOf(false) }
        var subMenu by remember { mutableStateOf(false) }
        val console = k === Skins[0]
        val frac = (positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        @Composable fun Time(ms: Long) = Text(fmtTime(ms), fontSize = 14.sp * k.fontScale, color = if (k.well) k.fill else k.text, fontFamily = k.font)
        @Composable fun Skip(text: String, by: Long) = Text(if (k.words) "[$text]" else text, Modifier.clickable { seekTo(positionMs + by) }.padding(horizontal = 8.dp, vertical = 10.dp), color = k.fg, fontFamily = k.font, fontSize = if (k.words) 22.sp else 15.sp * k.fontScale)
        Box(Modifier.fillMaxSize().skinPanel(k, if (console) 36.dp else k.radius)) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
                Column {
                    TitleBar(k, fileName.ifBlank { discName })
                    if (k.topSeek && !curvePop) SeekBar(frac, t, Modifier.fillMaxWidth().height(22.dp), k) { seekTo((it * t.durationMs).toLong()) }
                    Column(Modifier.weight(1f).padding(horizontal = 22.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                        if (curvePop) CurveRow(k)
                        else if (!k.topSeek) Row(if (k.well) Modifier.skinWell(k).padding(horizontal = 12.dp, vertical = 2.dp) else Modifier, verticalAlignment = Alignment.CenterVertically) {
                            Time(positionMs)
                            SeekBar(frac, t, Modifier.weight(1f).padding(horizontal = 14.dp), k) { seekTo((it * t.durationMs).toLong()) }
                            Time(t.durationMs)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconBtn(Ic.center, "Recenter") { doRecenter() }
                                IconBtn(Ic.curve, "Curve", role = if (curvePop || settings.curve >= 0.02f) ON else NORMAL) { curvePop = !curvePop }
                                IconBtn(Ic.follow, "Follow my view", role = if (following) ON else NORMAL) { if (following) stopFollowing() else startFollowing() }
                                IconBtn(Ic.lock, "Lock hand controls") { lockNow() }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (k.topSeek) Time(positionMs)
                                IconBtn(Ic.prev, "Previous chapter", 46.dp, if (console || k.orb) GHOST else NORMAL) { seekTo(t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L) }
                                Skip("−10", -10_000)
                                IconBtn(if (isPlaying) Ic.pause else Ic.play, "Play or pause", if (k.orb) 72.dp else 64.dp, PLAY) { togglePlay() }
                                Skip("+30", 30_000)
                                IconBtn(Ic.next, "Next chapter", 46.dp, if (console || k.orb) GHOST else NORMAL) { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }
                                if (k.topSeek) Time(t.durationMs)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box {
                                    IconBtn(Ic.audio, "Audio track") { audioMenu = true }
                                    DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                        t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; pbAudio(i) }) }
                                    }
                                }
                                Box {
                                    IconBtn(Ic.subs, "Subtitles", role = if (subIdx >= 0) ON else NORMAL) { subMenu = true }
                                    DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                        DropdownMenuItem(text = { Text((if (subIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; pbSub(-1) })
                                        t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pbSub(i) }) }
                                    }
                                }
                                IconBtn(Ic.screen, "Screen settings", role = if (drawerOpen) ON else NORMAL) { drawerOpen = !drawerOpen; xr.placeControls(true, drawerOpen) }
                                IconBtn(Ic.close, "Close movie", role = DANGER) { stopPlayback() }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Seek bar that stays thin until the pointer is over it, then thickens and shows the time under the pointer,
     * so it is obvious where a pinch would land before you commit to it.
     */
    @Composable
    private fun SeekBar(frac: Float, t: Title, modifier: Modifier, k: Skin, onSeek: (Float) -> Unit) {
        var hover by remember { mutableStateOf<Float?>(null) }
        var drag by remember { mutableStateOf<Float?>(null) }
        val active = hover != null || drag != null
        val thick by androidx.compose.animation.core.animateDpAsState(seekHeight(k, active), label = "seek")
        BoxWithConstraints(modifier.height(44.dp).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent()
                    val x = (e.changes.first().position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    when (e.type) {
                        PointerEventType.Enter, PointerEventType.Move -> { hover = x; if (drag != null) drag = x }
                        PointerEventType.Exit -> { hover = null }
                        PointerEventType.Press -> { drag = x }
                        PointerEventType.Release -> { drag?.let(onSeek); drag = null }
                    }
                }
            }
        }, contentAlignment = Alignment.CenterStart) {
            val shown = drag ?: frac
            if (k.seek == SeekLook.ASCII) {
                val n = ((maxWidth - 60.dp) / 9.dp).toInt().coerceIn(8, 160); val f = (shown * n).toInt().coerceIn(0, n)
                Text("[" + "#".repeat(f) + "-".repeat(n - f) + "] %2d%%".format((shown * 100).toInt()), fontFamily = k.font, fontSize = 22.sp, color = k.fill, maxLines = 1, softWrap = false)
            } else androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(thick)) { drawSeek(k, shown) }
            if (active) t.chaptersMs.drop(1).forEach { c ->
                Box(Modifier.offset(x = maxWidth * (c.toFloat() / t.durationMs.coerceAtLeast(1))).width(2.dp).height(thick).background(Color(0x66FFFFFF)))
            }
            (drag ?: hover)?.let { p ->
                Box(Modifier.offset(x = maxWidth * p - 1.dp).width(3.dp).height(26.dp).background(Color.White))
                Text(fmtTime((p * t.durationMs).toLong()), Modifier.offset(x = (maxWidth * p - 30.dp).coerceIn(0.dp, maxWidth - 64.dp), y = (-20).dp), fontSize = 12.sp, color = Color.White)
            }
        }
    }

    /** The quiet layout: a hairline timeline and plain words. */
    @Composable
    private fun TimelineBar(t: Title) {
        var audioMenu by remember { mutableStateOf(false) }
        var subMenu by remember { mutableStateOf(false) }
        val mono = androidx.compose.ui.text.font.FontFamily.Monospace
        @Composable fun Word(text: String, color: Color = Color(0xFFAAB3C0), onClick: () -> Unit) {
            Text(text, Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 12.dp), color = color, fontFamily = mono, fontSize = 14.sp, letterSpacing = 1.sp, maxLines = 1)
        }
        Surface(Modifier.fillMaxSize(), color = Color(0xF0050607), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                if (curvePop) CurveRow(TimelineSkin) else SeekBar((positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f), t, Modifier.fillMaxWidth(), TimelineSkin) { seekTo((it * t.durationMs).toLong()) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word(if (isPlaying) "PAUSE" else "PLAY", Color.White) { togglePlay() }
                        Word("◂CH") { seekTo(t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L) }
                        Word("CH▸") { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }
                        Text(fmtTime(positionMs) + " / " + fmtTime(t.durationMs), color = Color.White, fontFamily = mono, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word("RECENTER") { doRecenter() }
                        Word(if (settings.curve < 0.02f) "CURVE OFF" else "CURVE %d%%".format((settings.curve * 100).toInt()), if (curvePop) Color.White else Color(0xFFAAB3C0)) { curvePop = !curvePop }
                        Word("FOLLOW", if (following) Color.White else Color(0xFFAAB3C0)) { if (following) stopFollowing() else startFollowing() }
                        Word("LOCK") { lockNow() }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            Word(t.audio.getOrNull(audioIdx)?.lang?.uppercase()?.ifBlank { "AUDIO" } ?: "AUDIO") { audioMenu = true }
                            DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; pbAudio(i) }) }
                            }
                        }
                        Box {
                            Word(if (subIdx >= 0) "SUBS " + (t.subs.getOrNull(subIdx)?.lang?.uppercase() ?: "") else "SUBS OFF") { subMenu = true }
                            DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                DropdownMenuItem(text = { Text((if (subIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; pbSub(-1) })
                                t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pbSub(i) }) }
                            }
                        }
                        Word("SCREEN", if (drawerOpen) Color.White else Color(0xFFAAB3C0)) { drawerOpen = !drawerOpen; xr.placeControls(true, drawerOpen) }
                        Word("CLOSE", Color(0xFFFF5A36)) { stopPlayback() }
                    }
                }
            }
        }
    }

    @Composable
    private fun Adjust(label: String, value: Float, def: Float, range: ClosedFloatingPointRange<Float>, text: String, relayout: Boolean = false, set: (Float) -> Settings) {
        fun settle() { if (relayout && playingTitle != null) xr.placeControls(controlsShown, drawerOpen) }
        val moved = kotlin.math.abs(value - def) > 0.001f
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), fontSize = 13.sp, color = skin.text)
                Text(text, fontSize = 13.sp, color = dim)
                Text("↺", Modifier.padding(start = 8.dp).clickable(enabled = moved) { applySettings(set(def), relayout); settle() }.padding(horizontal = 8.dp, vertical = 2.dp),
                    fontSize = 16.sp, color = if (moved) skin.fill else dim.copy(alpha = 0.3f))
            }
            Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = { applySettings(set(it), relayout) }, valueRange = range, modifier = Modifier.height(34.dp), onValueChangeFinished = { settle() })
        }
    }

    @Composable
    private fun Drawer() {
        val s = settings
        val k = playerSkin
        Box(Modifier.fillMaxSize().skinPanel(k, if (k === Skins[0]) 26.dp else k.radius)) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
            Column(Modifier.padding(18.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (s.showStats) StatsBlock()
                Text("Look", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                StyleNames.withIndex().chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { row.forEach { (v, n) -> Pill(n, s.barStyle == v) { applySettings(s.copy(barStyle = v)) } } }
                }
                Spacer(Modifier.height(8.dp))
                Text("Screen", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Adjust("Size", s.width, Settings().width, 1f..8f, "%.1f m".format(s.width), true) { s.copy(width = it) }
                Adjust("Distance", s.distance, Settings().distance, 1.2f..12f, "%.1f m".format(s.distance), true) { s.copy(distance = it) }
                Adjust("Height", s.height, Settings().height, -1.5f..2.5f, "%+.1f m".format(s.height), true) { s.copy(height = it) }
                Adjust("Curve", s.curve, Settings().curve, 0f..1f, if (s.curve < 0.02f) "Flat" else "%d%%".format((s.curve * 100).toInt()), true) { s.copy(curve = if (it < 0.03f) 0f else it) }
                Spacer(Modifier.height(8.dp))
                if (fileMode) {
                    Text("3D format", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(fileInfo, fontSize = 12.sp, color = dim)
                    layoutNames.withIndex().chunked(4).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { row.forEach { (v, n) -> Pill(n, fileLayout == v) { fileLayout = v; applyFileLayout() } } } }
                    Text("Shape", fontSize = 13.sp, color = skin.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Auto", "16:9", "1.85", "2.39", "4:3").forEachIndexed { v, n -> Pill(n, fileAspect == v) { fileAspect = v; applyFileLayout() } } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Swap eyes (MV-HEVC)", s.swapEyes) { applySettings(s.copy(swapEyes = !s.swapEyes)); applyFileLayout() } }
                    Adjust("Dim the room", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                } else {
                Text("Picture", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("3D", s.mode == 0 && !s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = false)) }
                    Pill("Swap eyes", s.mode == 0 && s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = true)) }
                    Pill("2D", s.mode == 1) { applySettings(s.copy(mode = 1)) }
                }
                Adjust("Brightness", s.brightness, Settings().brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt())) { s.copy(brightness = it) }
                Adjust("dim the room", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                Adjust("3D depth shift", s.convergence, Settings().convergence, -2f..2f, "%+.1f%%".format(s.convergence)) { s.copy(convergence = it) }
                Adjust("Zoom", s.zoom, Settings().zoom, 1f..1.35f, "%.2f×".format(s.zoom)) { s.copy(zoom = it) }
                Spacer(Modifier.height(8.dp))
                Text("Subtitles", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Adjust("Depth", s.subDepth, Settings().subDepth, -1f..2f, "%+.1f%%".format(s.subDepth)) { s.copy(subDepth = it) }
                Adjust("Size", s.subScale, Settings().subScale, 0.6f..1.6f, "%d%%".format((s.subScale * 100).toInt())) { s.copy(subScale = it) }
                Adjust("Position", s.subShift, Settings().subShift, -10f..40f, "%+d%%".format(s.subShift.toInt())) { s.copy(subShift = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Reset all") { val d = Settings(); applySettings(s.copy(width = d.width, distance = d.distance, height = d.height, curve = d.curve, brightness = d.brightness, roomDim = d.roomDim, convergence = d.convergence, zoom = d.zoom, subDepth = d.subDepth, subScale = d.subScale, subShift = d.subShift), true) }
                    Pill("Stats", s.showStats) { applySettings(s.copy(showStats = !s.showStats)) }
                }
            }
            }
        }
    }

    @Composable
    private fun StatsBlock() {
        val o = try { JSONObject(stats.ifBlank { "{}" }) } catch (e: Exception) { JSONObject() }
        val ms = o.optDouble("decodeMs", 0.0)
        val head = if (fileMode) "file · $fileInfo · system decoder"
            else "%dx%d %s · decode %.1f ms (needs < 41.7) · shown %d · late %d · stalls %d · errors %d · audio gaps %d · %s\n%s".format(
                o.optInt("w"), o.optInt("h"), if (o.optBoolean("stereo")) "stereo" else "mono", ms, o.optLong("shown"), o.optLong("dropped"),
                o.optLong("stalls"), o.optLong("errors"), o.optLong("underruns"), if (escalated || settings.decoder == 2) "multi-thread" else "single thread", o.optString("gl"))
        Text(head + "\n" + diag.ifBlank { xr.diagnostics() }, Modifier.fillMaxWidth().background(Color(0x66000000)).padding(8.dp),
            fontSize = 11.sp, lineHeight = 14.sp, color = if (ms > 38) Color(0xFFFF8A80) else Color(0xFFD0D6DE))
    }

}
