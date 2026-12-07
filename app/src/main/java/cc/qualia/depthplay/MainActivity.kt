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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.lerp
import androidx.xr.runtime.math.Vector3
import kotlinx.coroutines.ensureActive
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.ui.input.pointer.PointerEventPass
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
private const val HAND_TRACKING = "android.permission.HAND_TRACKING"
private const val VERSION = "0.13.3"

/** Player control styles in menu order: index 1 is the bare timeline, the rest are skins of the strip. */
private val StyleNames = listOf("Console strip", "Timeline") + Skins.drop(1).map { it.name }

private data class Item(val uri: String, val name: String, val recent: Store.Recent?, val dir: String = "", val title: String = name.substringBeforeLast('.'))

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
    private var pop by mutableStateOf(0)              // the small slider above the seek bar: 0 none, 1 curve, 2 dim surroundings
    private var popTouch by mutableStateOf(0)
    private var gazing by mutableStateOf(false)       // recenter held on: the screen rides the viewer's gaze until the next tap
    private var gazeJob: Job? = null
    private var preFollow: Pair<XrScreen.Place, Settings>? = null
    private var selecting by mutableStateOf(false)
    private var selected by mutableStateOf(setOf<String>())
    private var privateView by mutableStateOf(false)
    private var hidden by mutableStateOf(setOf<String>())
    private var shelf by mutableStateOf(setOf<String>())
    private var coverTick by mutableStateOf(0)
    private var thumbJob: Job? = null
    private var netBusy by mutableStateOf(false)
    private var names by mutableStateOf(mapOf<String, String>())     // library names the person chose; files stay as they are
    private var renaming by mutableStateOf<Item?>(null)
    private var fileCard by mutableStateOf<Item?>(null)                // a video file's details card
    // ---- updates from GitHub releases
    private var update by mutableStateOf<Updater.Release?>(null)        // a newer release, when there is one
    private var updateState by mutableStateOf("")                       // "", "checking", "downloading 42%", "installing", or a message
    private var updateHidden by mutableStateOf(false)

    /** Looks for a newer release, at most twice a day unless [now]. */
    private fun checkForUpdate(now: Boolean = false) {
        val p = getSharedPreferences("depthplay", MODE_PRIVATE)
        val last = p.getLong("updateChecked", 0L)
        if (!now && (!settings.autoUpdate || System.currentTimeMillis() - last < 12 * 3600_000L)) return
        if (now) updateState = "checking"
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { Updater.latest(VERSION) }
            p.edit().putLong("updateChecked", System.currentTimeMillis()).apply()
            if (r != null && Updater.newer(r.version, VERSION)) { update = r; updateHidden = false; if (now) updateState = "" }
            else if (now) updateState = if (r == null) "Couldn't reach GitHub just now." else "You have the latest version."
        }
    }

    /** Downloads the newer release and hands it to Android's installer (which asks first). */
    private fun installUpdate() {
        val r = update ?: return
        if (!Updater.canInstall(this)) { updateState = "Allow ISO Player to install apps on the page that opens, then come back and tap Update again."; Updater.askToAllow(this); return }
        updateState = "downloading 0%"
        lifecycleScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { Updater.download(this@MainActivity, r) { f -> runOnUiThread { updateState = "downloading ${(f * 100).toInt()}%" } } }
                updateState = "installing"
                Updater.install(this@MainActivity, apk) { msg -> runOnUiThread { updateState = msg ?: "" } }
            } catch (e: Exception) { updateState = "The download didn't finish (${e.message ?: e.javaClass.simpleName})." }
        }
    }
    // Folders made in the app: their paths ("Kids", "Kids/Pixar"), one set for the library and one for the private shelf,
    // and which folder each title was put in (overrides where scanning found it; "" is the top of the library).
    private var userFolders by mutableStateOf(setOf<String>())         // "m:<path>" library, "p:<path>" private shelf
    private var userDir by mutableStateOf(mapOf<String, String>())
    private var selFolders by mutableStateOf(setOf<String>())          // folders selected (full paths)
    private var folderDialog by mutableStateOf<String?>(null)          // "new", "move", "rename"
    // Subtitles shown in their own panel: from files next to the movie, ones added by hand, and text tracks inside video files.
    private data class SubSrc(val label: String, val uri: String? = null, val track: Pair<TrackGroup, Int>? = null)
    private var extSubs by mutableStateOf(listOf<SubSrc>())
    private var extIdx by mutableStateOf(-1)
    private var extCues = listOf<SubText.Cue>()
    private var cueText by mutableStateOf("")
    private var cueBitmap by mutableStateOf<android.graphics.Bitmap?>(null)
    private var subJob: Job? = null
    private var fileFps = 23.976
    private var fileSwap by mutableStateOf(false)                    // eye order for the video file that's playing, remembered per file
    private var netServers by mutableStateOf(mapOf<String, Net.Server>())
    private var netSources by mutableStateOf(listOf<Net.Source>())
    private var scanDirs by mutableStateOf(mapOf<String, String>())   // file -> folder path, for sources that keep their folders
    private var keepFolders by mutableStateOf(setOf<String>())        // local folders that keep their folder structure
    private var groupFolders by mutableStateOf(setOf<String>())       // folders and network sources shown as one library folder of every movie inside
    private var libPath by mutableStateOf("")                         // which folder of the library is open
    private var search by mutableStateOf("")                          // library search: every word has to be in the title or file name
    private var searchOpen by mutableStateOf(false)                   // the search box shows only after the magnifier is tapped

    /** Words to compare: lower case, with the dots, underscores and dashes of file names read as spaces. */
    private fun words(t: String) = t.lowercase().replace(Regex("[._\\-\\[\\]()]+"), " ").split(' ').filter { it.isNotBlank() }
    private fun matches(it: Item, q: List<String>): Boolean { val hay = (it.title + " " + it.name + " " + it.dir).lowercase().replace(Regex("[._\\-\\[\\]()/]+"), " "); return q.all { w -> hay.contains(w) } }
    // the network browser
    private var nvServer by mutableStateOf<Net.Server?>(null)
    private var nvShares by mutableStateOf<List<String>?>(null)
    private var nvShare by mutableStateOf<String?>(null)
    private var nvPath by mutableStateOf("")
    private var nvEntries by mutableStateOf<List<Net.Entry>?>(null)
    private var nvErr by mutableStateOf<String?>(null)
    private var nvLoading by mutableStateOf(false)
    private var nvKeep by mutableStateOf(true)
    private var nvNote by mutableStateOf<String?>(null)
    private var nvFound by mutableStateOf(listOf<NetFind.Found>())
    private var nvScanning by mutableStateOf(false)
    private var loginFor by mutableStateOf<Net.Server?>(null)
    private var privFolders by mutableStateOf(setOf<String>())
    private var barNote by mutableStateOf<String?>(null)
    private var gl: FileGl? = null                    // the app's own renderer for video files, when it is in use
    private var fileApp by mutableStateOf(false)
    private var domeMoved by mutableStateOf(false)
    private var sysVol by mutableStateOf(0.5f)         // the device's own media volume, 0..1
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as android.media.AudioManager }
    private fun readVolume() { try { val mx = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1); sysVol = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / mx } catch (e: Exception) { } }
    private fun writeVolume(v: Float) { try { val mx = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1); val i = Math.round(v * mx).coerceIn(0, mx); audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, i, 0); sysVol = i.toFloat() / mx } catch (e: Exception) { } }
    private var lastScroll = 0L
    // video files (anything that isn't a disc image) play through the system decoders
    private var exo: ExoPlayer? = null
    private var fileLayout by mutableStateOf(0)       // 0 auto, 1 2D, 2 full SBS, 3 half SBS, 4 full over-under, 5 half over-under, 6 MV-HEVC
    private var fileAspect by mutableStateOf(0)       // 0 auto, 1 16:9, 2 1.85, 3 2.39, 4 4:3
    private var fileInfo by mutableStateOf("")
    private var vidW = 0; private var vidH = 0; private var vidMv = false
    private var fileAudio = listOf<Pair<TrackGroup, Int>>()
    private var screenReady = false
    // what the player is doing with a file, for the stats
    private var vidFmt: androidx.media3.common.Format? = null
    // Dolby Vision profile 5: no decoder here takes it, so the HEVC decoder gives the raw picture and the app's renderer
    // puts the colours right with each frame's metadata (DvTap + DoviGl)
    private var vidDv5 = false
    private var vidPeak = 1000f
    private var picProblem by mutableStateOf<String?>(null)
    private var audFmt: androidx.media3.common.Format? = null
    private var vidDecoder = ""; private var audDecoder = ""
    private var statTick by mutableStateOf(0)
    private var surroundOut = false
    private var renderers: PlayerRenderers? = null

    // ---- sound delay, remembered for each output (Bluetooth headphones lag; the built-in speakers don't)
    private var audioDelay by mutableStateOf(0f)
    /** A name for where sound goes now, to remember a delay against. */
    private fun outputKey(): String = try {
        (if (android.os.Build.VERSION.SDK_INT >= 33) audio.getAudioDevicesForAttributes(mediaAttrs) else emptyList()).firstOrNull()?.let { "${it.type}:${it.productName}" } ?: "default"
    } catch (t: Throwable) { "default" }
    private fun outputName(): String = audioOutput()
    private fun loadAudioDelay() { audioDelay = store.map("audioDelays")[outputKey()]?.toFloatOrNull() ?: 0f; pushAudioDelay() }
    private fun changeAudioDelay(v: Float) {
        audioDelay = (Math.round(v * 100) / 100f).coerceIn(-1f, 1f)
        val k = outputKey(); val m = store.map("audioDelays")
        store.putMap("audioDelays", if (audioDelay == 0f) m - k else m + (k to audioDelay.toString()))
        pushAudioDelay()
    }
    private fun pushAudioDelay() {
        renderers?.audioDelayUs = (audioDelay * 1_000_000).toLong()
        if (engine != 0L) Native.setAudioDelay(engine, audioDelay)
    }

    /** 3D sound or a stereo mix, switched while the movie plays: the audio track is reopened so the new mix takes effect. */
    private fun setSurround(mode: Int) {
        applySettings(settings.copy(surround = mode))
        val on = mode == 0 && spatialOk()
        if (on == surroundOut) { if (mode == 0 && !on) note("3D sound isn't available on this output right now"); return }
        surroundOut = on
        if (engine != 0L && exo == null) { Native.setAudioChannels(engine, if (on) 8 else 2); note(if (on) "3D sound" else "Stereo mix"); return }
        renderers?.surround = on
        val x = exo ?: return
        x.trackSelectionParameters = x.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        lifecycleScope.launch { delay(150); if (exo === x) x.trackSelectionParameters = x.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build() }
        note(if (on) "3D sound" else "Stereo mix")
    }
    // a seek asked for before the file's index has been read (it sits at the end of the file, slow over the network)
    private var pendingSeek: Long? = null
    private var resumeTarget: Long? = null
    private var wasSeekable = false
    private var fileStart = 0L
    // the last perf sample (time, share bytes, share wait, frames shown, frames dropped) and what it worked out for the network
    private var perf = LongArray(5); private var netLine = ""
    private var langDone = false
    // the cutout, kept with each video
    private var fileKey by mutableStateOf(KeyOpts())
    private var picking by mutableStateOf(false)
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
        Net.load(this); netServers = Net.servers; netSources = Net.sources
        keepFolders = store.set("keepFolders"); groupFolders = store.set("groupFolders")
        names = store.map("names")
        userFolders = store.set("userFolders"); userDir = store.map("userDir")
        hidden = store.set("hidden"); shelf = store.set("private"); privFolders = store.set("privFolders")
        rescan()
        xr = XrScreen(this, this)
        xr.init()
        xr.onSystemRecenter { if (playingTitle != null) lifecycleScope.launch { delay(350); doRecenter() } }
        val want = listOf(HEAD_TRACKING, HAND_TRACKING).filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), 1)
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
        try {
            val v = androidx.compose.ui.platform.ComposeView(this)
            v.setViewTreeLifecycleOwner(this); v.setViewTreeSavedStateRegistryOwner(this); v.setViewTreeViewModelStoreOwner(this)
            v.setContent { SubOverlay() }
            xr.attachSubs(v)
        } catch (t: Throwable) { android.util.Log.i("isoplayer", "subtitle view: $t") }
        window.setBackgroundDrawable(ColorDrawable(0))      // the player bar and its drawer are separate shapes on a clear window
        setContent {
            val k = skin
            MaterialTheme(colorScheme = darkColorScheme(primary = k.fill, onPrimary = Color.Black, surface = k.panel, onSurface = k.fg, background = k.panel, onBackground = k.fg, secondaryContainer = k.btn, onSecondaryContainer = k.fg)) { Root() }
        }
        intent?.let { openFromApp(it) }
        try { java.io.File(cacheDir, "update.apk").delete() } catch (e: Exception) { }
        checkForUpdate()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        xr.configureTracking()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); openFromApp(intent) }

    // A file opened from another app ("Open with ISO Player"). It joins the library only if Settings says so;
    // otherwise it plays this once and is forgotten afterwards, unless it was already in the library.
    private var onceUri: String? = null

    private fun openFromApp(i: Intent) {
        if (i.action != Intent.ACTION_VIEW) return
        val uri = i.data ?: return
        val nm = displayName(uri)
        val type = i.type ?: contentResolver.getType(uri) ?: ""
        if (!nm.endsWith(".iso", true) && !store.isVideo(nm) && !type.startsWith("video/") && type != "application/x-iso9660-image" && type != "application/x-cd-image" && type != "application/vnd.efi.iso") {
            message = "ISO Player opens .iso disc images and video files. \"$nm\" isn't one of those."; return
        }
        if (playingTitle != null) stopPlayback()
        privateView = false; libPath = ""; page = "library"
        val known = recents.any { it.uri == uri.toString() } || scanned.any { it.first == uri.toString() }
        openUri(uri, recents.firstOrNull { it.uri == uri.toString() }, true)
        // keeping it needs lasting access to the file, which only some apps hand over
        onceUri = if (known || settings.keepOpened) null else uri.toString()
    }

    private fun dropOnce() {
        val u = onceUri ?: return
        onceUri = null
        store.forget(u); recents = store.recents()
        try { contentResolver.releasePersistableUriPermission(Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
    }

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
        if (gazing) { stopGazing(); return }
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
        if (final) { if (following) rememberHud(); persist(); xr.placeControls(controlsShown, drawerOpen) }
    }

    // Android XR draws its own pointer over the picture, so the app's own (drawn into disc pictures) stays hidden.
    override fun onCursor(u: Float, v: Float, on: Boolean) { if (engine != 0L) Native.setCursor(engine, u, v, false) }

    override fun onUnlocked() { locked = false; controlsShown = true; if (xr.domeMode) xr.controlsToGaze(); xr.placeControls(true, drawerOpen) }

    // ------------------------------------------------------------ disc handling

    private fun displayName(uri: Uri): String {
        if (Net.isNet(uri)) return Net.nameOf(uri)
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        } catch (e: Exception) { }
        return uri.lastPathSegment ?: "Disc image"
    }

    private fun openUri(uri: Uri, resume: Store.Recent?, autoPlay: Boolean) {
        if (busy) return
        if (privateView && uri.toString() !in shelf) { shelf = shelf + uri.toString(); store.putSet("private", shelf) }
        val nm = displayName(uri)
        if (!nm.endsWith(".iso", true) && (store.isVideo(nm) || (!Net.isNet(uri) && (contentResolver.getType(uri) ?: "").startsWith("video/")))) { closeDisc(); message = null; startFile(uri, nm, resume); return }
        closeDisc()
        busy = true; message = null; page = "library"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
                    val pfd = try { openFd(uri) } catch (e: Exception) { return@withContext if (Net.isNet(uri)) "Couldn't open that over the network: " + Net.plain(e) else "Could not open that file." } ?: return@withContext "Could not open that file."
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
        val list = folders; val priv = privFolders; val keep = keepFolders; val group = groupFolders
        val fromPriv = java.util.Collections.synchronizedSet(HashSet<String>())
        val dirs = java.util.concurrent.ConcurrentHashMap<String, String>()
        lifecycleScope.launch {
            scanned = withContext(Dispatchers.IO) {
                val out = ArrayList<Pair<String, String>>()
                for (f in list) try {
                    val tree = Uri.parse(f)
                    fun walk(docId: String, depth: Int, rel: String) {
                        val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
                        contentResolver.query(kids, arrayOf("document_id", "_display_name", "mime_type"), null, null, null)?.use { c ->
                            while (c.moveToNext() && out.size < 800) {
                                val id = c.getString(0); val name = c.getString(1) ?: ""; val mime = c.getString(2)
                                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) { if (depth < 5) walk(id, depth + 1, "$rel/$name") }
                                else if (name.endsWith(".iso", true) || store.isVideo(name)) {
                                    val u = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
                                    out.add(u to name); if (f in priv) fromPriv.add(u); if (f in keep) dirs[u] = rel else if (f in group) dirs[u] = folderLabel(f)
                                }
                            }
                        }
                    }
                    walk(android.provider.DocumentsContract.getTreeDocumentId(tree), 0, folderLabel(f))
                } catch (e: Exception) { }
                out
            }
            scanDirs = dirs.toMap()
            // network sources are slower, so local files show first and the network ones are added as they answer
            val srcs = Net.sources
            if (srcs.isNotEmpty()) {
                netBusy = true
                val found = withContext(Dispatchers.IO) {
                    srcs.flatMap { s -> Net.scan(s, { n -> n.endsWith(".iso", true) || store.isVideo(n) }).also { l -> if (s.key in priv) l.forEach { fromPriv.add(it.first) } }
                        .map { t -> if (s.key in group && !s.file) Triple(t.first, t.second, s.leaf) else t } }
                }
                scanned = (scanned + found.map { it.first to it.second }).distinctBy { it.first }
                scanDirs = scanDirs + found.filter { it.third.isNotEmpty() }.associate { it.first to it.third }
                netBusy = false
            }
            // what turns up in a folder added from the private shelf goes onto the shelf, once; moving a title back sticks
            val seen = store.set("privSeen"); val fresh = fromPriv.toSet() - seen
            if (fresh.isNotEmpty()) { shelf = shelf + fresh; store.putSet("private", shelf); store.putSet("privSeen", seen + fresh) }
            fetchCovers()
        }
    }

    /** Fills in missing thumbnails in the background: the cover a disc carries, or a frame from somewhere in a video. */
    private fun fetchCovers() {
        thumbJob?.cancel()
        val list = (scanned + recents.map { it.uri to it.name }).distinctBy { it.first }
        val tmp = java.io.File(cacheDir, "thumbs").apply { mkdirs() }
        thumbJob = lifecycleScope.launch(Dispatchers.IO) {
            var checked = store.set("coverDvChecked")
            for ((u, name) in list) {
                ensureActive()
                while (playingTitle != null || busy) delay(1000)
                val out = store.coverFile(u); val none = store.noCover(u)
                // once per file: a frame cover made before the app could colour Dolby Vision profile 5 is purple and green
                if ((out.exists() || none.exists()) && !name.endsWith(".iso", true) && u !in checked) {
                    val dv5 = try { withExtractor(Uri.parse(u)) { DoviThumb.isProfile5(it) } ?: false } catch (t: Throwable) { false }
                    if (dv5) { out.delete(); none.delete() }
                    checked = checked + u; store.putSet("coverDvChecked", checked)
                }
                if (out.exists() || none.exists()) continue
                val ok = try { if (name.endsWith(".iso", true)) discCover(Uri.parse(u), out, tmp) else frameCover(Uri.parse(u), name, out) } catch (t: Throwable) { false }
                if (ok) withContext(Dispatchers.Main) { coverTick++ } else try { none.createNewFile() } catch (e: Exception) { }
            }
        }
    }

    private fun discCover(uri: Uri, out: java.io.File, tmp: java.io.File): Boolean {
        val pfd = openFd(uri) ?: return false
        val h = Native.create()
        try {
            if (!Native.open(h, pfd.detachFd(), tmp.absolutePath)) return false
            val b = Native.cover(h) ?: return false
            out.writeBytes(b); return true
        } finally { Native.destroy(h) }
    }

    private fun <T> withExtractor(uri: Uri, f: (android.media.MediaExtractor) -> T): T? {
        val ex = android.media.MediaExtractor()
        val netFd = if (Net.isNet(uri)) Net.openFd(this, uri) else null
        try {
            if (netFd != null) ex.setDataSource(netFd.fileDescriptor) else ex.setDataSource(this, uri, null)
            return f(ex)
        } catch (t: Throwable) { return null } finally { ex.release(); try { netFd?.close() } catch (e: Exception) { } }
    }

    private fun frameCover(uri: Uri, name: String, out: java.io.File): Boolean {
        // Dolby Vision profile 5: decoded and coloured by the app (the system's frame grabber shows it purple and green)
        withExtractor(uri) { ex ->
            if (!DoviThumb.isProfile5(ex)) null else {
                val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.first { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                val dur = try { f.getLong(android.media.MediaFormat.KEY_DURATION) } catch (e: Exception) { 0L }
                val b = DoviThumb.frame(ex, (dur * (0.15 + Math.random() * 0.45)).toLong(), 640)
                b?.let { bmp -> out.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) } }
                android.util.Log.i("isoplayer", "cover: $name Dolby Vision profile 5 frame " + (if (b != null) "made" else "failed"))
                b != null
            }
        }?.let { return it }
        val r = android.media.MediaMetadataRetriever()
        try {
            val netFd = if (Net.isNet(uri)) Net.openFd(this, uri) else null
            if (netFd != null) r.setDataSource(netFd.fileDescriptor) else r.setDataSource(this, uri)
            val dur = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val at = (dur * (0.15 + Math.random() * 0.45)).toLong() * 1000
            var b = r.getScaledFrameAtTime(at, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1280, 1280) ?: return false
            // one eye only, and un-squeezed if the file packs two half-width or half-height pictures
            val l = guessLayout(name, b.width, b.height, false)
            if (l == 2 || l == 3 || l == 7) b = android.graphics.Bitmap.createBitmap(b, 0, 0, b.width / 2, b.height)
            if (l == 4 || l == 5 || l == 8) b = android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height / 2)
            val w = 640; val h = (when (l) { 3 -> b.height / 2f; 5 -> b.height * 2f; else -> b.height.toFloat() } * w / b.width).toInt().coerceIn(120, 960)
            b = android.graphics.Bitmap.createScaledBitmap(b, w, h, true)
            out.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }
            return true
        } finally { try { r.release() } catch (e: Exception) { } }
    }

    private fun addFolder(uri: Uri) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        if (privateView) { privFolders = privFolders + uri.toString(); store.putSet("privFolders", privFolders) }
        folders = (folders + uri.toString()).distinct(); store.setFolders(folders); rescan()
    }

    private fun removeFolder(f: String) {
        try { contentResolver.releasePersistableUriPermission(Uri.parse(f), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        folders = folders - f; store.setFolders(folders)
        if (f in privFolders) { privFolders = privFolders - f; store.putSet("privFolders", privFolders) }
        rescan()
    }

    /** A readable file descriptor for a local file or one on a network share. */
    private fun openFd(uri: Uri): android.os.ParcelFileDescriptor? = if (Net.isNet(uri)) Net.openFd(this, uri) else contentResolver.openFileDescriptor(uri, "r")

    private fun netChanged() { netServers = Net.servers; netSources = Net.sources }

    private fun addSource(src: Net.Source) {
        Net.putSource(this, src); netChanged()
        if (privateView) { privFolders = privFolders + src.key; store.putSet("privFolders", privFolders) }
        rescan()
    }

    private fun removeSource(src: Net.Source) {
        Net.removeSource(this, src.id); netChanged()
        if (src.key in privFolders) { privFolders = privFolders - src.key; store.putSet("privFolders", privFolders) }
        rescan()
    }

    private fun toggleKeep(f: String) {
        keepFolders = if (f in keepFolders) keepFolders - f else keepFolders + f; store.putSet("keepFolders", keepFolders)
        if (f in keepFolders && f in groupFolders) { groupFolders = groupFolders - f; store.putSet("groupFolders", groupFolders) }
        rescan()
    }
    /** Keep main folder only: everything found anywhere inside shows together in one library folder, named after it. */
    private fun toggleGroup(key: String) {
        groupFolders = if (key in groupFolders) groupFolders - key else groupFolders + key; store.putSet("groupFolders", groupFolders)
        if (key in groupFolders && key in keepFolders) { keepFolders = keepFolders - key; store.putSet("keepFolders", keepFolders) }
        rescan()
    }
    /** The same switches for a network folder: its own keep flag, and grouping by its key. */
    private fun setNetFolders(src: Net.Source, keep: Boolean, group: Boolean) {
        Net.putSource(this, src.copy(keep = keep)); netChanged()
        groupFolders = if (group) groupFolders + src.key else groupFolders - src.key; store.putSet("groupFolders", groupFolders)
        rescan()
    }

    // ---- the network browser: computers, then their shared folders, then folders and files inside

    private fun nvLoad(block: suspend () -> Unit) {
        nvLoading = true; nvErr = null
        lifecycleScope.launch { try { block() } catch (e: Exception) { nvErr = Net.plain(e) }; nvLoading = false }
    }

    private fun nvOpenServer(s: Net.Server) {
        nvServer = s; nvShare = null; nvShares = null; nvEntries = null; nvPath = ""; nvNote = null
        nvLoad { nvShares = withContext(Dispatchers.IO) { Net.shares(s) } }
    }

    private fun nvOpen(share: String, path: String) {
        val s = nvServer ?: return
        nvShare = share; nvPath = path; nvEntries = null; nvNote = null
        nvLoad { nvEntries = withContext(Dispatchers.IO) { Net.list(s, share, path) } }
    }

    private fun nvUp() {
        when {
            nvShare != null && nvPath.isNotEmpty() -> nvOpen(nvShare!!, nvPath.substringBeforeLast('/', ""))
            nvShare != null -> { nvShare = null; nvEntries = null; nvErr = null; if (nvShares == null) nvServer?.let { nvOpenServer(it) } }
            nvServer != null -> { nvServer = null; nvShares = null; nvErr = null }
            else -> page = "library"
        }
    }

    private fun scanNetwork() {
        if (nvScanning) return
        nvScanning = true; nvFound = emptyList()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { NetFind(this@MainActivity).scan({ f -> runOnUiThread { nvFound = nvFound.filter { it.host != f.host } + f } }) }
            nvScanning = false
        }
    }

    private fun folderLabel(f: String): String = Uri.decode(f).substringAfterLast(':').ifBlank { "Storage" }

    private fun items(): List<Item> {
        val byUri = recents.associateBy { it.uri }; val byName = recents.associateBy { it.name }
        val out = scanned.map { (u, n) -> Item(u, n, byUri[u] ?: byName[n], userDir[u] ?: scanDirs[u] ?: "", names[u] ?: n.substringBeforeLast('.')) }.toMutableList()
        val names = scanned.map { it.second }.toSet(); val uris = scanned.map { it.first }.toSet()
        recents.filter { it.uri !in uris && it.name !in names }.forEach { out.add(Item(it.uri, it.name, it, userDir[it.uri] ?: "", this.names[it.uri] ?: it.name.substringBeforeLast('.'))) }
        val vis = out.filter { it.uri !in hidden && (it.uri in shelf) == privateView && ((settings.showMask shr kindOf(it.name)) and 1) == 1 &&
            (settings.watchMask and watchBit(it)) != 0 && (settings.whereMask and (if (Net.isNet(Uri.parse(it.uri))) 2 else 1)) != 0 }
        return when (settings.sortBy) {
            1 -> vis.sortedBy { it.title.lowercase() }
            2 -> vis.sortedWith(compareBy<Item> { listOf(0, 2, 1, 3).indexOf(kindOf(it.name)) }.thenBy { it.name.lowercase() })
            else -> vis.sortedWith(compareBy<Item> { val i = recents.indexOf(it.recent); if (i < 0) Int.MAX_VALUE else i }.thenBy { it.name.lowercase() })
        }
    }

    /** 1 new, 2 partly watched, 4 watched: for the library's watched filter. */
    private fun watchBit(it: Item): Int = when { it.recent?.let { r -> r.positionMs > 0 } == true -> 2; it.recent != null -> 4; else -> 1 }

    private fun endSelect() { selecting = false; selected = emptySet(); selFolders = emptySet() }

    // ---- folders made in the app (they only exist in the library: nothing on disk or the network changes)

    private val shelfTag: String get() = if (privateView) "p:" else "m:"
    private fun userPaths(priv: Boolean = privateView): Set<String> = userFolders.filter { it.startsWith(if (priv) "p:" else "m:") }.map { it.drop(2) }.toSet()
    private fun under(dir: String, path: String) = dir == path || dir.startsWith("$path/")
    private fun saveFolders() { store.putSet("userFolders", userFolders); store.putMap("userDir", userDir) }

    /** A new folder here, with the selected titles put in it. */
    private fun newFolder(name: String) {
        val clean = name.trim().replace('/', '-').ifBlank { return }
        val path = if (libPath.isEmpty()) clean else "$libPath/$clean"
        userFolders = userFolders + (shelfTag + path)
        userDir = userDir + selected.associateWith { path }
        moveFoldersInto(path)
        saveFolders(); endSelect()
    }

    /** The selected titles (and folders) go into [path] ("" is the top of the library). */
    private fun moveTo(path: String) {
        userDir = userDir + selected.associateWith { path }
        moveFoldersInto(path)
        saveFolders(); endSelect()
    }

    /** Selected folders move inside [dest], with everything in them. */
    private fun moveFoldersInto(dest: String) {
        val all = items()
        for (f in selFolders) {
            if (under(dest, f)) continue                      // not into itself
            val leaf = f.substringAfterLast('/')
            val to = if (dest.isEmpty()) leaf else "$dest/$leaf"
            if (to == f) continue
            all.filter { under(it.dir, f) }.forEach { userDir = userDir + (it.uri to to + it.dir.removePrefix(f)) }
            userFolders = userFolders.map { e -> val p = e.drop(2); if (e.startsWith(shelfTag) && under(p, f)) shelfTag + to + p.removePrefix(f) else e }.toSet() + (shelfTag + to)
        }
    }

    /** Renames the one selected folder (its titles go with it). */
    private fun renameFolder(f: String, name: String) {
        val clean = name.trim().replace('/', '-').ifBlank { return }
        val to = (f.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }) + clean
        if (to == f) { endSelect(); return }
        items().filter { under(it.dir, f) }.forEach { userDir = userDir + (it.uri to to + it.dir.removePrefix(f)) }
        userFolders = userFolders.map { e -> val p = e.drop(2); if (e.startsWith(shelfTag) && under(p, f)) shelfTag + to + p.removePrefix(f) else e }.toSet() + (shelfTag + to)
        if (under(libPath, f)) libPath = to + libPath.removePrefix(f)
        saveFolders(); endSelect()
    }

    /** Takes the selected folders away: what was in them moves up one level. Nothing on disk is touched. */
    private fun removeFolders() {
        val all = items()
        for (f in selFolders) {
            val parent = f.substringBeforeLast('/', "")
            all.filter { under(it.dir, f) }.forEach { userDir = userDir + (it.uri to parent) }
            userFolders = userFolders.filterNot { e -> e.startsWith(shelfTag) && under(e.drop(2), f) }.toSet()
        }
        saveFolders(); endSelect()
    }

    /** Selected folders go between the library and the private shelf, with everything in them. */
    private fun shelveFolders() {
        val all = items(); val to = if (privateView) "m:" else "p:"
        for (f in selFolders) {
            val uris = all.filter { under(it.dir, f) }.map { it.uri }
            // titles keep their folder on the other side
            all.filter { under(it.dir, f) }.forEach { userDir = userDir + (it.uri to it.dir) }
            shelf = if (privateView) shelf - uris.toSet() else shelf + uris
            userFolders = userFolders.map { e -> if (e.startsWith(shelfTag) && under(e.drop(2), f)) to + e.drop(2) else e }.toSet() + (to + f)
        }
        store.putSet("private", shelf); saveFolders()
    }
    private fun removeSelected() { hidden = hidden + selected; store.putSet("hidden", hidden); endSelect() }
    private fun shelveSelected() {
        if (selFolders.isNotEmpty()) shelveFolders()
        // titles moved on their own go to the top of the other side, unless their folder is there too
        val mine = userPaths(!privateView)
        userDir = userDir + selected.filter { u -> (userDir[u] ?: scanDirs[u] ?: "").let { d -> d.isNotEmpty() && d !in mine && scanDirs[u] == null } }.associateWith { "" }
        shelf = if (privateView) shelf - selected else shelf + selected; store.putSet("private", shelf); saveFolders(); endSelect()
    }

    // ------------------------------------------------------------ video files

    private fun pbPlay(on: Boolean) { val x = exo; if (x != null) { if (on) x.play() else x.pause() } else if (engine != 0L) Native.setPlaying(engine, on) }
    private fun pbSeek(ms: Long) { val x = exo; if (x != null) x.seekTo(ms) else if (engine != 0L) Native.seek(engine, ms) }
    private fun pbSub(i: Int) { subIdx = i; if (engine != 0L) Native.setSubTrack(engine, i); if (i >= 0 && extIdx >= 0) pickSub(-1) }
    private fun pbAudio(i: Int) {
        audioIdx = i
        val x = exo
        if (x == null) { if (engine != 0L) Native.setAudioTrack(engine, i); return }
        fileAudio.getOrNull(i)?.let { (g, t) -> x.trackSelectionParameters = x.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g, t)).build() }
    }

    private val layoutNames = listOf("Auto", "2D", "SBS", "Half SBS", "Over-under", "Half OU", "MV-HEVC", "VR180 SBS", "VR180 OU", "Anaglyph")

    // ---- the cutout (chroma key), kept with each video

    private fun setKey(k: KeyOpts) {
        fileKey = k
        val u = discUri?.toString() ?: return
        val all = store.map("keyOpts")
        store.putMap("keyOpts", if (k.mode == 0) all - u else all + (u to k.save()))
        applyFileLayout(); gl?.let { pushKey(it) }
    }

    /** Auto: the renderer looks round the picture's edges for the backdrop colour (green, blue or anything strongly coloured). */
    private fun autoKey() {
        setKey(fileKey.copy(mode = 4))                                  // starts the app's renderer, which does the looking
        lifecycleScope.launch {
            var g = gl; var waited = 0
            while ((g == null || g.frames < 2) && waited < 40) { delay(100); waited++; g = gl }
            if (g == null) { note("Couldn't read the picture here"); return@launch }
            g.detectKey { c ->
                if (c == null) { note("No backdrop colour found round the edges: pick it from the picture"); setKey(fileKey.copy(mode = 1)) }
                else { setKey(fileKey.copy(mode = 4, rgb = c.toList())); note("Cutout colour found") }
            }
        }
    }

    /** Pick the cutout colour: the next tap on the picture reads the colour there. */
    private fun startPick() {
        if (fileKey.mode == 0) setKey(fileKey.copy(mode = 3))          // the app's renderer has to be running to read the picture
        picking = true; note("Tap the backdrop in the picture")
        xr.onPickTap = { u, v ->
            if (!picking) false else {
                picking = false
                val g = gl
                if (g == null) note("Couldn't read the picture here") else g.pick(u, v) { c -> setKey(fileKey.copy(mode = 3, rgb = c.toList())); note("Cutout colour picked") }
                true
            }
        }
    }

    /** The cutout settings to the app's renderer: backdrop colour, how much counts as backdrop, edge softness. */
    private fun pushKey(g: FileGl) {
        val k = fileKey
        g.keyOn = k.mode != 0
        g.keyRgb = k.colour.toFloatArray()
        g.keyTol = k.tol; g.keySoft = k.soft
        g.redraw()
    }

    /**
     * The default audio and subtitle languages from Settings, once per file when its tracks are first known: the first
     * audio track in that language, and the first subtitle track (in the file, or a subtitle file whose name says so).
     */
    private fun applyDefaultLanguages() {
        val wantA = Lang.wanted(settings.prefAudio); val wantS = Lang.wanted(settings.prefSub)
        if (wantA.isNotEmpty()) fileAudio.indexOfFirst { (g, i) -> Lang.key(g.getFormat(i).language) == wantA }.takeIf { it >= 0 && it != audioIdx }?.let { pbAudio(it) }
        if (wantS.isNotEmpty() && extIdx < 0) {
            val i = extSubs.indexOfFirst { src ->
                src.track?.let { (g, k) -> Lang.key(g.getFormat(k).language) == wantS }
                    ?: src.uri?.let { u -> Regex("[._ -]([a-z]{2,3})(?:[._ -](?:forced|sdh|cc))?\\.[a-z0-9]+$").find(Uri.decode(u).lowercase())?.groupValues?.get(1)?.let { Lang.key(it) == wantS } } ?: false
            }
            if (i >= 0) pickSub(i)
        }
    }

    /** Works out how the two eyes are packed: your override first, then the file itself, then hints in the name, then the frame shape. */
    private fun saveFileOpts() {
        val u = discUri?.toString() ?: return
        val all = store.map("fileOpts")
        store.putMap("fileOpts", if (fileLayout == 0 && !fileSwap) all - u else all + (u to "$fileLayout,${if (fileSwap) 1 else 0}"))
    }

    private fun resolvedLayout(): Int = if (fileLayout != 0) fileLayout else guessLayout(fileName, vidW, vidH, vidMv)

    private fun guessLayout(name: String, vidW: Int, vidH: Int, vidMv: Boolean): Int {
        val n = name.lowercase()
        fun has(vararg t: String) = t.any { Regex("(^|[^a-z0-9])" + Regex.escape(it) + "([^a-z0-9]|$)").containsMatchIn(n) }
        val shape = if (vidH > 0) vidW.toFloat() / vidH else 0f
        return when {
            has("anaglyph") -> 9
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
        val dome = l == 7 || l == 8
        val packed = l in 2..5 || dome
        // first pass with the system's modes, so the screen knows what shape it is about to be
        var mode = when (l) {
            2, 3, 7 -> SurfaceEntity.StereoMode.SIDE_BY_SIDE
            4, 5, 8 -> SurfaceEntity.StereoMode.TOP_BOTTOM
            6 -> if (fileSwap != (settings.curve >= 0.02f && xr.meshCurves)) SurfaceEntity.StereoMode.MULTIVIEW_RIGHT_PRIMARY else SurfaceEntity.StereoMode.MULTIVIEW_LEFT_PRIMARY
            else -> SurfaceEntity.StereoMode.MONO
        }
        xr.appPicture = vidW > 0 && l != 6 && ((fileKey.mode != 0) || settings.fileRenderer == 2)
        xr.setFormat(mode, asp, false, dome, settings.domeFov, settings.fisheye)
        val custom = xr.customShape(settings)
        // The app's own renderer steps in where the system can't do the job: anaglyph, swapped eyes, and packed 3D on a
        // curved sheet or custom dome (the system shows those with the eyes the wrong way round).
        // a cutout needs the app's own renderer too: it's the one that can turn the backdrop black (clear on the glasses)
        val keying = fileKey.mode != 0 && l != 6
        xr.cutout = keying
        xr.appPicture = vidW > 0 && l != 6 && (keying || settings.fileRenderer == 2)
        val app = vidW > 0 && l != 6 && (keying || vidDv5 || when (settings.fileRenderer) { 1 -> false; 2 -> true; else -> l == 9 || (packed && (custom || fileSwap)) })
        var px: androidx.xr.runtime.math.IntSize2d? = null
        if (app) {
            val g = gl ?: FileGl().takeIf { it.start() }?.also { gl = it }
            if (g != null) {
                val two = packed || l == 9
                val ew = (if (l == 2 || l == 3 || l == 7) vidW / 2 else vidW).coerceIn(16, 4096); val eh = (if (l == 4 || l == 5 || l == 8) vidH / 2 else vidH).coerceIn(16, 4096)
                g.packing = when (l) { 2, 3, 7 -> 1; 4, 5, 8 -> 2; 9 -> 3; else -> 0 }
                pushKey(g)
                g.dv = if (vidDv5 && l != 9) 1 else 0
                g.peakNits = vidPeak
                if (g.dv != 0 && g.dvProblem.isNotEmpty()) picProblem = "Dolby Vision colours can't be shown here (${g.dvProblem}): the picture will look purple and green."
                g.twoEyes = two; g.swap = two && (fileSwap != custom); g.brightness = settings.brightness; g.anaType = settings.anaType; g.anaMode = anaShader(); g.anaShift = settings.anaShift / 100f; g.srcW = vidW.coerceAtLeast(16); g.srcH = vidH.coerceAtLeast(16)
                mode = if (two) SurfaceEntity.StereoMode.SIDE_BY_SIDE else SurfaceEntity.StereoMode.MONO
                px = androidx.xr.runtime.math.IntSize2d(if (two) ew * 2 else ew, eh)
                g.redraw()
            }
        }
        val g = gl?.takeIf { px != null }
        if (g == null && gl != null) { x.clearVideoSurface(); gl?.release(); gl = null; xr.dispose() }
        fileApp = g != null
        xr.setFormat(mode, asp, false, dome, settings.domeFov, settings.fisheye, px)
        if (dome) stopFollowing(false)      // a dome doesn't do HUD follow
        fileInfo = (if (fileLayout == 0) "Detected: " else "Set to: ") + layoutNames[l] + (if (vidW > 0) " · ${vidW}×${vidH}" else "") + (if (g != null) " · app renderer" else "")
        if (screenReady && playingTitle != null) {
            if (xr.needsRebuild(settings)) { x.clearVideoSurface(); g?.setOutput(null) }
            xr.layout(settings)?.let { if (g != null) { g.setOutput(it[0]); x.setVideoSurface(g.input) } else x.setVideoSurface(it[0]) }
            xr.placeControls(controlsShown, drawerOpen)
        }
    }

    private fun startFile(uri: Uri, name: String, resume: Store.Recent?) {
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val r = resume ?: store.recents().firstOrNull { it.uri == uri.toString() || it.name == name }
        if (playingTitle == null) xr.rememberHome()
        // opening a file that was removed from the library puts it back
        if (uri.toString() in hidden) { hidden = hidden - uri.toString(); store.putSet("hidden", hidden) }
        // surround tracks to the system's spatializer (3D sound) when it's on and takes 5.1 on the current output
        surroundOut = settings.surround == 0 && spatialOk()
        val rf = PlayerRenderers(this, surroundOut); renderers = rf
        loadAudioDelay()
        val p = ExoPlayer.Builder(this, rf).apply {
            // MP4s get the 3D fixes (ThreeD.kt): stereo view flags some files leave empty, and Dolby Vision 3D read as MV-HEVC
            val net = Net.isNet(uri)
            val source: androidx.media3.datasource.DataSource.Factory = if (net) Net.Factory() else androidx.media3.datasource.DefaultDataSource.Factory(this@MainActivity)
            val mp4 = listOf(".mp4", ".m4v", ".mov").any { name.endsWith(it, true) }
            setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(if (mp4) StereoFixDataSource.Factory(source) else source, ThreeDExtractors()))
            if (net) {
                // a bigger buffer (in bytes) for a share: the default 144 MB is under 5 s of an 8K VR180 file at 240 Mb/s,
                // too little to ride out a Wi-Fi dip. Fits in the large heap the manifest asks for.
                setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder().setTargetBufferBytes(256 shl 20).build())
            }
        }.build()
        exo = p; discUri = uri; fileName = name; discName = name
        fileAspect = 0; vidW = 0; vidH = 0; vidMv = false; fileAudio = emptyList(); screenReady = false
        vidFmt = null; audFmt = null; vidDecoder = ""; audDecoder = ""; vidDv5 = false; vidPeak = 1000f; picProblem = null; DvTap.reset(false); langDone = false; pendingSeek = null; resumeTarget = null; wasSeekable = false; fileStart = System.currentTimeMillis(); perf = LongArray(5); netLine = ""
        fileKey = KeyOpts.load(store.map("keyOpts")[uri.toString()]); picking = false; xr.onPickTap = null
        // the 3D layout and eye order picked for this file last time
        store.map("fileOpts")[uri.toString()]?.split(',').let { o -> fileLayout = o?.getOrNull(0)?.toIntOrNull() ?: 0; fileSwap = o?.getOrNull(1) == "1" }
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
                        // 3D: MV-HEVC, or Dolby Vision profile 20 left as Dolby Vision for a decoder that does it
                        if (g.type == C.TRACK_TYPE_VIDEO && (((f.sampleMimeType ?: "") + (f.codecs ?: "")).contains("mv-hevc", true) || Regex("dv[a-z0-9]{2}\\.0?20\\b").containsMatchIn(f.codecs ?: ""))) vidMv = true
                        if (g.type == C.TRACK_TYPE_VIDEO && g.isTrackSelected(i)) {
                            vidDv5 = f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION && Regex("dv[h][e1]\\.0?5\\b").containsMatchIn(f.codecs ?: "")
                            if (vidDv5 != DvTap.active) DvTap.reset(vidDv5)
                            vidPeak = hdrPeak(f)
                            // profile 5 goes to the app's renderer from its first frame (the size would otherwise only come with that frame)
                            if (vidDv5 && vidW == 0 && f.width > 0) { vidW = (f.width * f.pixelWidthHeightRatio).toInt(); vidH = f.height }
                        }
                        if (g.type == C.TRACK_TYPE_AUDIO) {
                            au.add(g.mediaTrackGroup to i)
                            names.add(Track(f.language ?: "", (f.sampleMimeType ?: "").substringAfter('/').uppercase() + (if (g.isTrackSupported(i)) "" else " (can't decode)"), if (f.channelCount > 0) "${f.channelCount}ch" else ""))
                            if (g.isTrackSelected(i)) audioIdx = au.size - 1
                        }
                    }
                }
                fileAudio = au
                val texts = ArrayList<SubSrc>()
                for (g in tracks.groups) if (g.type == C.TRACK_TYPE_TEXT) for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    texts.add(SubSrc(listOfNotNull(f.label, f.language?.uppercase()).joinToString(" ").ifBlank { "Track ${texts.size + 1}" } + " (in file)", null, g.mediaTrackGroup to i))
                }
                for (g in tracks.groups) if (g.type == C.TRACK_TYPE_VIDEO) for (i in 0 until g.length) g.getTrackFormat(i).frameRate.takeIf { it > 1f }?.let { fileFps = it.toDouble() }
                val current = extSubs.getOrNull(extIdx)
                extSubs = texts + extSubs.filter { it.track == null }
                extIdx = if (current == null) -1 else extSubs.indexOfFirst { it == current || (it.uri != null && it.uri == current.uri) }
                playingTitle = playingTitle?.copy(audio = names)
                applyFileLayout()
                if (!langDone && tracks.groups.isNotEmpty()) { langDone = true; applyDefaultLanguages() }
            }
            override fun onCues(cues: androidx.media3.common.text.CueGroup) {
                if (exo !== p || extSubs.getOrNull(extIdx)?.track == null) return
                setCue(cues.cues.mapNotNull { it.text?.toString() }.joinToString("\n"), cues.cues.firstOrNull { it.bitmap != null }?.bitmap)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (exo !== p) return
                if (state == Player.STATE_READY && p.duration > 0 && playingTitle?.durationMs != p.duration) playingTitle = playingTitle?.copy(durationMs = p.duration)
                if (state == Player.STATE_ENDED) { store.remember(Store.Recent(uri.toString(), name, 0, 0, 0, -1)); recents = store.recents(); stopPlayback() }
            }
            override fun onPlayerError(e: PlaybackException) {
                android.util.Log.e("isoplayer", "playback error in $name: ${e.errorCodeName}", e)
                if (exo === p) { stopPlayback(); message = "Couldn't play $name (${e.errorCodeName}${e.cause?.let { c -> ": " + (c.message ?: c.javaClass.simpleName).take(120) } ?: ""})." }
            }
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (exo === p && (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) android.util.Log.i("isoplayer", "position: ${old.positionMs} -> ${new.positionMs} ms (reason $reason)")
            }
        })
        p.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { if (exo === p) vidDecoder = decoderName }
            override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { if (exo === p) audDecoder = decoderName }
            override fun onVideoInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) { if (exo === p) vidFmt = format }
            override fun onAudioInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) { if (exo === p) audFmt = format }
        })
        p.setVideoFrameMetadataListener(DvTap.frameListener)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        extSubs = emptyList(); fileFps = 23.976
        p.setMediaItem(MediaItem.fromUri(uri)); p.prepare()
        loadExtSubs(uri, name)
        val start = if (settings.alwaysResume) r?.positionMs ?: 0 else 0
        if (start > 0) p.seekTo(start)
        // Over the network a file's seek index can arrive seconds later, and a seek made before then restarts the file from
        // the top. So the resume point is kept, and checked again once the file can seek.
        resumeTarget = start.takeIf { it > 0 }
        playingTitle = Title(0, 0, 0, true, emptyList(), emptyList(), emptyList())
        positionMs = start; controlsShown = true; drawerOpen = false; locked = false; following = false; audioIdx = 0; subIdx = -1
        xr.setFormat(SurfaceEntity.StereoMode.MONO, 16f / 9f, false)
        xr.enterFullSpace()
        lifecycleScope.launch {
            var waited = 0
            while (!xr.canShow3D() && waited < 100) { delay(100); waited++ }
            if (exo !== p) return@launch
            val early = !xr.canShow3D()
            try { xr.recenter(); screenReady = true; pushRender(); applyFileLayout() } catch (e: Throwable) { message = "Could not create the 3D screen: ${e.message}" }
            android.util.Log.i("isoplayer", "file start: 3D space ready after ${waited * 100} ms" + (if (early) " (not yet, went ahead)" else "") + ", placed by " + (if (xr.placedByHead) "head tracking" else "a guess"))
            p.play(); isPlaying = true
            // After a long time away the 3D space and head tracking can take a while to come up, and a screen made before
            // then can stay invisible. Once both are there, place and build it again.
            if (early || !xr.placedByHead) {
                var t = 0
                while (exo === p && t < 150 && !(xr.canShow3D() && xr.headReady())) { delay(100); t++ }
                if (exo === p && xr.canShow3D()) {
                    android.util.Log.i("isoplayer", "file start: rebuilding the screen now the 3D space and head tracking are up (${t * 100} ms later)")
                    rebuildScreen()
                }
            }
        }
    }

    /** Throws the screen away and builds it again where the viewer is now (what changing the lens width used to fix by accident). */
    private fun rebuildScreen() {
        val x = exo ?: return
        xr.recenter()
        x.clearVideoSurface(); gl?.setOutput(null)
        xr.dispose()
        applyFileLayout()
        xr.placeControls(controlsShown, drawerOpen)
    }

    private fun closeDisc() {
        stopPlayback()
        if (engine != 0L) { val h = engine; engine = 0L; Native.destroy(h) }
        disc = null; discUri = null; resumeInfo = null
        dropOnce()
    }

    // ------------------------------------------------------------ playback

    private fun pushRender() {
        val s = settings
        xr.placeSubs(s)
        if (engine == 0L) return
        val swap = s.swapEyes != (s.curve >= 0.02f && xr.meshCurves)
        Native.setRenderParams(engine, if (s.mode == 1) 1 else 0, swap, s.brightness, s.convergence / 100f,
            s.subDepth / 100f, s.subScale, s.subShift / 100f, s.zoom)
        Native.setSubDelay(engine, (s.subDelay * 1000).toInt())
    }

    // While the screen is following, its size and distance are the follow placement; the everyday ones are what gets stored.
    private fun persist(n: Settings = settings) {
        val pre = preFollow?.second
        store.saveSettings(if (following && pre != null) n.copy(distance = pre.distance, width = pre.width, height = pre.height, roomDim = pre.roomDim, followDim = n.roomDim) else n)
    }

    private fun rememberHud() {
        val d = xr.hudDirection
        settings = settings.copy(hudSet = true, hudX = d.x, hudY = d.y, hudZ = d.z, hudDist = settings.distance, hudWidth = settings.width)
    }

    private fun showPop(n: Int) {
        pop = n; popTouch++
        if (n != 0 && drawerOpen && !xr.drawerDetached) drawerOpen = false
        xr.barExtra = if (n != 0) XrScreen.POP_H else 0
        if (playingTitle != null) xr.placeControls(controlsShown, drawerOpen)
    }

    private fun applySettings(n: Settings, relayout: Boolean = false) {
        val decoderChanged = n.decoder != settings.decoder
        settings = n
        persist(n)
        pushRender()
        if (decoderChanged && engine != 0L) { escalated = false; Native.setDecoderThreads(engine, if (n.decoder == 2) -1 else 0) }
        if (relayout && playingTitle != null) {
            val x = exo
            if (x != null) applyFileLayout()
            else {
                if (xr.needsRebuild(n)) Native.setSurfaces(engine, null)     // release the old surfaces before they go away
                xr.layout(n)?.let { Native.setSurfaces(engine, it) }
            }
        }
    }

    private fun startTitle(t: Title, startMs: Long, audio: Int, sub: Int) {
        if (engine == 0L) return
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
        if (playingTitle == null) xr.rememberHome()
        xr.setFormat(SurfaceEntity.StereoMode.SIDE_BY_SIDE, 16f / 9f, true)
        // the default languages from Settings, unless a choice was saved for this disc
        val wantA = Lang.wanted(settings.prefAudio); val wantS = Lang.wanted(settings.prefSub)
        val a = if (audio == 0 && wantA.isNotEmpty()) t.audio.indexOfFirst { Lang.key(it.lang) == wantA }.takeIf { it >= 0 } ?: audio else audio
        val sb = if (sub == -1 && wantS.isNotEmpty()) t.subs.indexOfFirst { Lang.key(it.lang) == wantS }.takeIf { it >= 0 } ?: sub else sub
        audioIdx = if (t.audio.isEmpty()) -1 else a.coerceIn(0, t.audio.size - 1)
        subIdx = if (sb in t.subs.indices) sb else -1
        escalated = false
        Native.setDecoderThreads(engine, if (settings.decoder == 2) -1 else 0)
        // surround discs to the spatializer (3D sound) when it's on and takes surround on this output
        surroundOut = settings.surround == 0 && spatialOk()
        Native.setAudioChannels(engine, if (surroundOut) 8 else 2)
        loadAudioDelay()
        pushRender()
        if (!Native.selectTitle(engine, t.index, audioIdx, subIdx, startMs.coerceIn(0, (t.durationMs - 5000).coerceAtLeast(0)))) {
            message = "Could not start that title."; return
        }
        playingTitle = t; positionMs = startMs; controlsShown = true; drawerOpen = false; locked = false; following = false
        fileFps = 23.976; discUri?.let { loadExtSubs(it, fileName.ifBlank { discName }) }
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
        gazing = false; gazeJob?.cancel(); gazeJob = null; xr.onDrop = null
        subJob?.cancel(); subJob = null; extIdx = -1; extSubs = emptyList(); extCues = emptyList(); setCue("")
        xr.setHands(false); xr.resetDome()
        stopFollowing(false)
        pop = 0; xr.barExtra = 0
        saveResume()
        exo?.let { it.clearVideoSurface(); it.release() }; exo = null; screenReady = false
        gl?.release(); gl = null; fileApp = false; domeMoved = false
        xr.cutout = false; xr.onPickTap = null; picking = false; pendingSeek = null
        if (engine != 0L) { Native.setPlaying(engine, false); Native.setSurfaces(engine, null) }
        xr.dispose()
        xr.restoreWindow()
        xr.enterHomeSpace()
        lifecycleScope.launch { for (t in listOf(150L, 250L, 400L, 700L)) { delay(t); if (playingTitle == null) xr.reHome() } }
        playingTitle = null; isPlaying = false; locked = false
        if (engine != 0L) { val h = engine; engine = 0L; Native.destroy(h) }
        disc = null; discUri = null; resumeInfo = null; page = "library"
        fetchCovers()
        dropOnce()
    }

    private fun anaShader() = when (settings.anaMode) { 1 -> 1; 2 -> 2; 3 -> 0; else -> 3 }

    private fun pushAna() {
        val g = gl ?: return
        val s = settings
        g.anaType = s.anaType; g.anaMode = anaShader(); g.anaShift = s.anaShift / 100f; g.srcW = vidW.coerceAtLeast(16); g.srcH = vidH.coerceAtLeast(16)
        g.redraw()
    }

    private fun note(text: String) { barNote = text; lifecycleScope.launch { delay(4500); if (barNote == text) barNote = null } }

    private fun toggleFollow() { if (following) { stopFollowing(); note("Follow off") } else if (!xr.domeMode) { startFollowing(); note("Follow on") } }

    /** Two-finger scroll over the control bar: up for a normal screen, down for follow, sideways to skip. */
    private fun onScroll(dx: Float, dy: Float) {
        val now = System.currentTimeMillis()
        if (now - lastScroll < 350 || playingTitle == null) return
        if (kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.5f) { lastScroll = now + 400; if (dy < 0 && following) toggleFollow() else if (dy > 0 && !following) toggleFollow() }
        else if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) { lastScroll = now; seekTo(positionMs + if (dx > 0) 10_000 else -10_000) }
    }

    private fun togglePlay() { if (playingTitle == null) return; isPlaying = !isPlaying; pbPlay(isPlaying) }

    private fun lockNow() { locked = true; controlsShown = false; xr.placeControls(false, drawerOpen) }

    private fun toggleControls() {
        if (playingTitle == null) return
        controlsShown = !controlsShown
        if (controlsShown && xr.domeMode) xr.controlsToGaze()      // VR: the controls come up where you're looking
        xr.placeControls(controlsShown, drawerOpen)
    }

    private fun doRecenter() {
        if (playingTitle == null) return
        xr.recenter(); applySettings(settings, true); xr.placeControls(controlsShown, drawerOpen)
    }

    /** Recenter, held on: the screen rides wherever the viewer looks, and the next pinch anywhere drops it there. */
    private fun toggleGaze() {
        if (playingTitle == null) return
        if (gazing) { stopGazing(); return }
        stopFollowing()
        if (xr.domeMode) xr.resetDome(false)
        gazing = true
        xr.onDrop = { stopGazing() }
        gazeJob = lifecycleScope.launch {
            while (gazing) {
                xr.setCatcher(true)
                if (xr.gazeStep()) { if (xr.domeMode) xr.reposeDome() else xr.layout(settings); if (controlsShown) xr.placeControls(true, drawerOpen) }
                delay(16)
            }
        }
    }

    private fun stopGazing() {
        if (!gazing) return
        gazing = false; gazeJob?.cancel(); gazeJob = null
        xr.onDrop = null; xr.setCatcher(false)
        if (playingTitle != null) { applySettings(settings, true); xr.placeControls(controlsShown, drawerOpen) }
    }

    /** Follow: the screen keeps its spot in the viewer's field of view, HUD style, and remembers that spot between movies. */
    private fun startFollowing() {
        if (playingTitle == null || following || xr.domeMode) return
        stopGazing()
        val s = settings
        preFollow = xr.place() to s
        following = true
        // follow brings its own dim setting (see-through unless changed while following)
        if (s.hudSet) {
            settings = s.copy(distance = s.hudDist, width = s.hudWidth, height = 0f, roomDim = s.followDim)
            xr.beginFollow(Vector3(s.hudX, s.hudY, s.hudZ))
        } else { settings = s.copy(roomDim = s.followDim); xr.beginFollow() }
        applySettings(settings, true)
        // HUD mode: gestures only. Tap the picture if you want the bar back; it follows along too.
        controlsShown = false; xr.placeControls(false, drawerOpen)
        followJob = lifecycleScope.launch {
            while (following) {
                if (xr.followStep()) { xr.layout(settings); if (controlsShown) xr.placeControls(true, drawerOpen) }
                delay(16)
            }
        }
    }

    /** Leaving follow puts the screen back where and how it was before. */
    private fun stopFollowing(showControls: Boolean = true) {
        if (!following) return
        rememberHud()
        val pre = preFollow
        following = false; followJob?.cancel(); followJob = null; preFollow = null
        if (pre != null) { xr.restore(pre.first); settings = settings.copy(distance = pre.second.distance, width = pre.second.width, height = pre.second.height, roomDim = pre.second.roomDim, followDim = settings.roomDim) }
        store.saveSettings(settings)
        if (showControls && playingTitle != null) { applySettings(settings, true); xr.placeControls(controlsShown, drawerOpen) }
    }

    private fun seekTo(ms: Long) {
        val t = playingTitle ?: return
        val target = ms.coerceIn(0, (t.durationMs - 2000).coerceAtLeast(0))
        exo?.let { android.util.Log.i("isoplayer", "seek: to $target ms from ${it.currentPosition}, seekable=${it.isCurrentMediaItemSeekable}, duration ${it.duration}") }
        resumeTarget = null
        exo?.let {
            if (!it.isCurrentMediaItemSeekable) {
                // A file's seek index is usually at its very end, so over the network it can take a few seconds to arrive.
                // Until then the seek waits and happens as soon as it can.
                if (System.currentTimeMillis() - fileStart < 45_000) { pendingSeek = target; positionMs = target; note("Reading the file's seek index…") }
                else note("This file has no seek index, so it can't jump around. Remuxing it (MKVToolNix) adds one.")
                return
            }
        }
        pbSeek(target); positionMs = target
    }

    // ------------------------------------------------------------ UI

    @Composable
    private fun Root() {
        val t = playingTitle
        // Back: one step back inside the app (settings, network, a disc, a folder, search, the private shelf) before it ever leaves
        androidx.activity.compose.BackHandler(enabled = t == null && (page != "library" || disc != null || selecting || searchOpen || search.isNotEmpty() || libPath.isNotEmpty() || privateView || fileCard != null || folderDialog != null)) {
            when {
                fileCard != null -> fileCard = null
                folderDialog != null -> folderDialog = null
                page == "network" -> nvUp()
                page != "library" -> page = "library"
                disc != null -> closeDisc()
                selecting -> endSelect()
                searchOpen || search.isNotEmpty() -> { search = ""; searchOpen = false }
                libPath.isNotEmpty() -> libPath = libPath.substringBeforeLast('/', "")
                privateView -> privateView = false
            }
        }
        if (t != null) {
            LaunchedEffect(t) {
                var tick = 0
                while (true) {
                    delay(250)
                    val x = exo
                    domeMoved = xr.domeMode && xr.domeMoved
                    readVolume()
                    if (x != null) {
                        val ps = pendingSeek
                        val canSeek = x.isCurrentMediaItemSeekable
                        if (canSeek != wasSeekable) { wasSeekable = canSeek; android.util.Log.i("isoplayer", "seek index: seekable=$canSeek after ${System.currentTimeMillis() - fileStart} ms, at ${x.currentPosition} ms of ${x.duration}") }
                        resumeTarget?.let { rt -> if (canSeek) { resumeTarget = null; if (kotlin.math.abs(x.currentPosition - rt) > 15_000 && pendingSeek == null) { android.util.Log.i("isoplayer", "resume: was at ${x.currentPosition} ms, going back to $rt"); x.seekTo(rt) } } }
                        if (ps != null && canSeek) { pendingSeek = null; android.util.Log.i("isoplayer", "seek: held seek to $ps ms done"); x.seekTo(ps); barNote = null }
                        else if (ps != null && System.currentTimeMillis() - fileStart > 45_000) { pendingSeek = null; note("This file has no seek index, so it can't jump around. Remuxing it (MKVToolNix) adds one.") }
                        positionMs = pendingSeek ?: x.currentPosition
                        if (settings.showStats) { stats = "{}"; diag = xr.diagnostics(); statTick++ }
                        if (tick % 20 == 0) perfSample(x)
                        if (++tick % 40 == 0) saveResume(); continue
                    }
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
            // look at the left hand and pinch: follow on or off. Tracking is only on during a flat movie, and checked a few times a second.
            LaunchedEffect(settings.handToggle) {
                while (true) {
                    xr.setHands(settings.handToggle && !xr.domeMode && checkSelfPermission(HAND_TRACKING) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    if (xr.handsActive && !locked && xr.leftPinch()) toggleFollow()
                    delay(if (xr.handsActive) 110 else 1500)
                }
            }
            PlayerUi(t)
        } else {
            val plain = menuSkin === Skins[0]
            val away = privateView && page == "library" && disc == null
            val k = if (away) menuSkin.copy(panel = lerp(if (plain) Ink else menuSkin.panel, Color(0xFF34103A), 0.5f)) else if (plain) menuSkin.copy(panel = Ink) else menuSkin
            Box(Modifier.fillMaxSize().skinPanel(if (plain) k.copy(border = Color.Transparent) else k, if (plain) 28.dp else k.radius)) {
                CompositionLocalProvider(LocalContentColor provides k.fg) {
                    Column {
                        TitleBar(k, "")
                        ProvideTextStyle(androidx.compose.ui.text.TextStyle(fontFamily = k.font)) {
                            Box(Modifier.weight(1f)) { if (page == "settings") SettingsPage() else if (page == "network") NetworkPage() else if (disc != null) DiscPage(disc!!) else Library() }
                            loginFor?.let { LoginForm(it) }
                            renaming?.let { RenameForm(it) }
                            fileCard?.let { FileCard(it) }
                            folderDialog?.let { FolderDialog(it) }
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
                // tapping the name swaps between the library and the private shelf; nothing lights up to give it away
                Text("ISO Player", fontSize = 30.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { privateView = !privateView; endSelect() })
                Text(if (privateView) "Private shelf" else "MVC 3D .iso Player", color = dim, fontSize = 15.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = trailing)
        }
    }

    @Composable
    private fun Cover(uri: String, name: String, modifier: Modifier) {
        val bmp = remember(uri, recents, coverTick) { try { store.coverFile(uri).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) } } catch (e: Exception) { null } }
        Box(modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xFF1A2130)), contentAlignment = Alignment.Center) {
            if (bmp != null) Image(bmp.asImageBitmap(), name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(name.removeSuffix(".iso").take(28), Modifier.padding(10.dp), color = Color(0xFF8EA0BD), fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun Library() {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openUri(uri, null, true) }
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) addFolder(uri) }
        val every = items()
        // folders from sources that keep their structure: show the ones at this level, and only the files that live here
        val here = libPath
        // searching looks through the whole library (or private shelf), folders and all, and shows a flat list
        val q = words(search)
        val subs = if (q.isNotEmpty()) java.util.TreeMap<String, List<Item>>() else every.filter { it.dir.isNotEmpty() && (here.isEmpty() || it.dir == here || it.dir.startsWith("$here/")) && it.dir != here }
            .groupBy { (if (here.isEmpty()) it.dir else it.dir.removePrefix("$here/")).substringBefore('/') }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
        // folders made in the app show even while they're empty
        if (q.isEmpty()) userPaths().filter { (here.isEmpty() && it.isNotEmpty()) || it.startsWith("$here/") }.map { (if (here.isEmpty()) it else it.removePrefix("$here/")).substringBefore('/') }
            .forEach { if (it !in subs) subs[it] = emptyList() }
        val all = if (q.isNotEmpty()) every.filter { matches(it, q) } else every.filter { it.dir == here }
        fun play(it: Item) = openUri(Uri.parse(it.uri), it.recent, true)
        fun details(it: Item) { if (it.name.endsWith(".iso", true)) openUri(Uri.parse(it.uri), it.recent, false) else fileCard = it }
        fun status(it: Item) = it.recent?.takeIf { r -> r.positionMs > 0 }?.let { r -> "Stopped at " + fmtTime(r.positionMs) } ?: if (it.recent != null) "Watched" else "New"
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Header {
                if (libPath.isNotEmpty()) IconBtn(Ic.back, "Up a folder", below = true) { libPath = libPath.substringBeforeLast('/', ""); endSelect() }
                else if (privateView) IconBtn(Ic.back, "Back to the library", below = true) { privateView = false; endSelect() }
                IconBtn(if (settings.gallery) Ic.list else Ic.grid, if (settings.gallery) "List view" else "Gallery view", below = true) { applySettings(settings.copy(gallery = !settings.gallery)) }
                IconBtn(Ic.folder, "Add a folder", below = true) { folderPicker.launch(null) }
                IconBtn(Ic.network, "Network", below = true) { page = "network" }
                IconBtn(Ic.gear, "Settings", below = true) { page = "settings" }
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open file") }
            }
            update?.takeIf { !updateHidden }?.let { r ->
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().background(skin.fill.copy(alpha = 0.14f), RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("ISO Player ${r.version} is out", fontSize = 15.sp)
                        Text(updateState.ifEmpty { "You have $VERSION. The update keeps your library and settings." }, color = dim, fontSize = 12.sp)
                    }
                    if (!updateState.startsWith("downloading") && updateState != "installing") {
                        Pill("Update") { installUpdate() }
                        Pill("Later") { updateHidden = true; updateState = "" }
                    }
                }
            }
            if (busy) { Spacer(Modifier.height(16.dp)); Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(10.dp)); Text("Reading disc…") } }
            if (netBusy) { Spacer(Modifier.height(10.dp)); Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Looking through network shares…", color = dim, fontSize = 13.sp) } }
            message?.let { Spacer(Modifier.height(12.dp)); Text(it, color = Color(0xFFFF8A80)) }
            if (!xr.available) { Spacer(Modifier.height(12.dp)); Text("No Android XR session on this device, so the 3D screen can't be shown here.", color = Color(0xFFFFCC80)) }
            if (libPath.isNotEmpty()) Text(libPath.replace("/", "  ›  "), Modifier.padding(top = 12.dp), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(14.dp))
            if (selecting) Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val n = selected.size + selFolders.size
                Text("$n selected", Modifier.padding(end = 8.dp), fontSize = 15.sp)
                Pill("New folder") { folderDialog = "new" }
                if (n > 0) Pill("Move to folder") { folderDialog = "move" }
                if (selected.isNotEmpty()) Pill("Remove from library") { removeSelected() }
                if (n > 0) Pill(if (privateView) "Move back to the library" else "Move to private") { shelveSelected() }
                if (selected.size == 1 && selFolders.isEmpty()) Pill("Rename") { renaming = all.firstOrNull { it.uri in selected } }
                if (selFolders.size == 1 && selected.isEmpty()) Pill("Rename") { folderDialog = "rename" }
                if (selFolders.isNotEmpty() && selected.isEmpty() && selFolders.all { it in userPaths() }) Pill("Remove folder") { removeFolders() }
                Pill("Select all") { selected = all.map { it.uri }.toSet() }
                Pill("Cancel") { endSelect() }
            } else Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                // kept small until wanted: a magnifier that opens into a search box, and a filter icon
                if (searchOpen || search.isNotEmpty()) {
                    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                    LaunchedEffect(Unit) { try { focus.requestFocus() } catch (e: Exception) { } }
                    OutlinedTextField(search, { search = it }, Modifier.width(280.dp).focusRequester(focus), singleLine = true,
                        placeholder = { Text(if (privateView) "Search the shelf" else "Search", fontSize = 14.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp),
                        leadingIcon = { Icon(Ic.search, null, tint = dim, modifier = Modifier.size(20.dp)) },
                        trailingIcon = { Text("✕", Modifier.clickable { search = ""; searchOpen = false }.padding(10.dp), fontSize = 15.sp, color = dim) })
                } else IconBtn(Ic.search, "Search", 44.dp, below = true) { searchOpen = true }
                Spacer(Modifier.width(6.dp))
                FilterMenu()
                Spacer(Modifier.weight(1f))
                Text("Sort", color = dim, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Recent", "Name", "Type").forEachIndexed { v, n -> Pill(n, settings.sortBy == v) { applySettings(settings.copy(sortBy = v)) } } }
            }
            fun tap(it: Item) { if (selecting) selected = if (it.uri in selected) selected - it.uri else selected + it.uri else play(it) }
            fun hold(it: Item) { selecting = true; selected = selected + it.uri }
            @Composable
            fun FolderTile(name: String, count: Int, mod: Modifier) {
                Box(mod.aspectRatio(16f / 9f).background(skin.fill.copy(alpha = 0.10f), RoundedCornerShape(12.dp)).border(1.dp, skin.fill.copy(alpha = 0.3f), RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    Icon(Ic.folder, null, tint = skin.fill, modifier = Modifier.size(44.dp))
                    Text("$count", Modifier.align(Alignment.BottomEnd).padding(8.dp), color = dim, fontSize = 12.sp)
                }
            }
            val open = { name: String -> libPath = if (here.isEmpty()) name else "$here/$name"; endSelect() }
            fun pathOf(name: String) = if (here.isEmpty()) name else "$here/$name"
            fun tapFolder(name: String) { if (selecting) { val f = pathOf(name); selFolders = if (f in selFolders) selFolders - f else selFolders + f } else open(name) }
            fun holdFolder(name: String) { selecting = true; selFolders = selFolders + pathOf(name) }
            if (subs.isNotEmpty()) {
                if (settings.gallery) subs.entries.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { (name, l) ->
                            Column(Modifier.weight(1f).combinedClickable(onClick = { tapFolder(name) }, onLongClick = { holdFolder(name) })) {
                                Box {
                                    FolderTile(name, l.size, Modifier.fillMaxWidth())
                                    if (pathOf(name) in selFolders) Box(Modifier.matchParentSize().background(Color(0x66000000), RoundedCornerShape(12.dp)).border(3.dp, skin.fill, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { Text("✓", fontSize = 34.sp, color = Color.White) }
                                }
                                Spacer(Modifier.height(6.dp)); Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                Text("Folder", color = dim, fontSize = 12.sp)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                } else subs.forEach { (name, l) ->
                    Row(Modifier.fillMaxWidth().background(if (pathOf(name) in selFolders) skin.fill.copy(alpha = 0.22f) else Color.Transparent).combinedClickable(onClick = { tapFolder(name) }, onLongClick = { holdFolder(name) }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FolderTile(name, l.size, Modifier.width(112.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis); Text("Folder · ${l.size}", color = dim, fontSize = 13.sp) }
                    }
                }
            }
            if (q.isNotEmpty()) Text(if (all.isEmpty()) "Nothing matches \"${search.trim()}\"" + (if (filtersOn() > 0) " with these filters." else ".") else "${all.size} found", color = dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
            if (all.isEmpty() && (subs.isNotEmpty() || q.isNotEmpty())) { }
            else if (all.isEmpty()) Text(if (privateView) "Nothing on the private shelf. Pinch and hold a title in the library, then pick Move to private."
                else if (scanned.isEmpty() && recents.isEmpty()) "Nothing here yet. Add a folder with the folder button and every .iso and video file in it shows up here, or open a single file."
                else "Nothing to show with these filters. Filter → Show everything brings it all back.", color = dim)
            else if (settings.gallery) {
                all.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { it ->
                            Column(Modifier.weight(1f).combinedClickable(enabled = !busy, onClick = { tap(it) }, onLongClick = { hold(it) })) {
                                Box {
                                    Cover(it.recent?.uri ?: it.uri, it.name, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                                    if (it.uri in selected) Box(Modifier.matchParentSize().background(Color(0x66000000), RoundedCornerShape(12.dp)).border(3.dp, skin.fill, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { Text("✓", fontSize = 34.sp, color = Color.White) }
                                    if (!selecting) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { IconBtn(Ic.info, "Details", 38.dp, OVERLAY) { details(it) } }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(it.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                Text(status(it) + if (q.isNotEmpty() && it.dir.isNotEmpty()) " · " + it.dir.replace("/", " › ") else "", color = dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else {
                all.forEach { it ->
                    Row(Modifier.fillMaxWidth().background(if (it.uri in selected) skin.fill.copy(alpha = 0.22f) else Color.Transparent).combinedClickable(enabled = !busy, onClick = { tap(it) }, onLongClick = { hold(it) }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Cover(it.recent?.uri ?: it.uri, it.name, Modifier.width(112.dp).height(63.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(it.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(status(it) + if (q.isNotEmpty() && it.dir.isNotEmpty()) " · " + it.dir.replace("/", " › ") else "", color = dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (!selecting) IconBtn(Ic.info, "Details", 44.dp) { details(it) }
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

    @Composable
    private fun SubOverlay() {
        // a pinch on the subtitles counts as a pinch on the picture
        Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onTap() }, contentAlignment = Alignment.BottomCenter) {
            val b = cueBitmap
            if (b != null) androidx.compose.foundation.Image(b.asImageBitmap(), null, Modifier.fillMaxWidth(0.9f).padding(bottom = 10.dp), contentScale = androidx.compose.ui.layout.ContentScale.Fit)
            else if (cueText.isNotEmpty()) Box(contentAlignment = Alignment.Center) {
                val style = androidx.compose.ui.text.TextStyle(fontSize = 46.sp, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center, lineHeight = 54.sp)
                Text(cueText, style = style.copy(color = Color.Black, drawStyle = androidx.compose.ui.graphics.drawscope.Stroke(width = 9f, join = androidx.compose.ui.graphics.StrokeJoin.Round)), modifier = Modifier.padding(horizontal = 30.dp, vertical = 10.dp))
                Text(cueText, style = style.copy(color = Color.White), modifier = Modifier.padding(horizontal = 30.dp, vertical = 10.dp))
            }
        }
    }

    private fun setCue(text: String, bmp: android.graphics.Bitmap? = null) {
        if (text == cueText && bmp == cueBitmap) return
        cueText = text; cueBitmap = bmp
        xr.showSubs(text.isNotEmpty() || bmp != null, settings)
    }

    /** Subtitle files in the same folder as the movie (named after it), or in a Subs folder next to it. */
    private suspend fun findSubs(uri: Uri, name: String): List<SubSrc> = withContext(Dispatchers.IO) {
        val base = name.substringBeforeLast('.')
        fun mine(n: String) = SubText.isSub(n) && n.startsWith(base, true)
        val out = ArrayList<SubSrc>()
        try {
            if (Net.isNet(uri)) {
                val segs = uri.pathSegments; val server = Net.servers[uri.host ?: ""]
                if (server != null && segs.size >= 2) {
                    val share = segs[0]; val dir = segs.drop(1).dropLast(1).joinToString("/")
                    val l = Net.list(server, share, dir)
                    l.filter { !it.dir && mine(it.name) }.forEach { out.add(SubSrc(SubText.label(it.name, name), Net.uriFor(server.id, share, if (dir.isEmpty()) it.name else "$dir/${it.name}"))) }
                    l.firstOrNull { it.dir && it.name.lowercase() in setOf("subs", "subtitles", "sub") }?.let { sd ->
                        val sp = if (dir.isEmpty()) sd.name else "$dir/${sd.name}"
                        Net.list(server, share, sp).filter { !it.dir && SubText.isSub(it.name) }.forEach { out.add(SubSrc(SubText.label(it.name, name), Net.uriFor(server.id, share, "$sp/${it.name}"))) }
                    }
                }
            } else if (android.provider.DocumentsContract.isDocumentUri(this@MainActivity, uri) && runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.isSuccess) {
                // a file found by scanning a folder: its folder can be read through the same folder permission
                val tree = android.provider.DocumentsContract.buildTreeDocumentUri(uri.authority, android.provider.DocumentsContract.getTreeDocumentId(uri))
                val doc = android.provider.DocumentsContract.getDocumentId(uri)
                val parent = doc.substringBeforeLast('/', "").ifEmpty { null }
                if (parent != null) {
                    fun children(id: String): List<Triple<String, String, String>> {
                        val res = ArrayList<Triple<String, String, String>>()
                        contentResolver.query(android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), arrayOf("document_id", "_display_name", "mime_type"), null, null, null)?.use { c ->
                            while (c.moveToNext()) res.add(Triple(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: ""))
                        }
                        return res
                    }
                    val kids = children(parent)
                    kids.filter { mine(it.second) }.forEach { out.add(SubSrc(SubText.label(it.second, name), android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, it.first).toString())) }
                    kids.firstOrNull { it.third == android.provider.DocumentsContract.Document.MIME_TYPE_DIR && it.second.lowercase() in setOf("subs", "subtitles", "sub") }?.let { sd ->
                        children(sd.first).filter { SubText.isSub(it.second) }.forEach { out.add(SubSrc(SubText.label(it.second, name), android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, it.first).toString())) }
                    }
                }
            }
        } catch (e: Exception) { android.util.Log.i("isoplayer", "find subs: $e") }
        // and anything added by hand for this movie before
        store.map("extSubs")[uri.toString()]?.split('\n')?.filter { it.isNotBlank() }?.forEach { line ->
            val (u, n) = line.split('\t').let { it[0] to (it.getOrNull(1) ?: "Subtitles") }
            if (out.none { it.uri == u }) out.add(SubSrc(SubText.label(n, name), u))
        }
        out
    }

    /** Called once a movie starts: lists the subtitle files and turns on the first one if the movie had none of its own on. */
    private fun loadExtSubs(uri: Uri, name: String) {
        extSubs = extSubs.filter { it.track != null }; extIdx = -1; extCues = emptyList(); setCue("")
        lifecycleScope.launch {
            val found = findSubs(uri, name)
            if (discUri != uri) return@launch
            extSubs = extSubs.filter { it.track != null } + found
            if (langDone && extIdx < 0) applyDefaultLanguages()     // subtitle files found after the tracks were known
        }
    }

    private fun addSubFile(sub: Uri) {
        try { contentResolver.takePersistableUriPermission(sub, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val movie = discUri?.toString() ?: return
        val n = displayName(sub)
        val m = store.map("extSubs"); val old = m[movie] ?: ""
        if (!old.contains(sub.toString())) store.putMap("extSubs", m + (movie to (old + sub.toString() + "\t" + n + "\n")))
        val src = SubSrc(SubText.label(n, fileName.ifBlank { discName }), sub.toString())
        extSubs = extSubs.filter { it.uri != sub.toString() } + src
        pickSub(extSubs.indexOfFirst { it.uri == sub.toString() })
    }

    /** -1 turns the panel's subtitles off. Picking one of them turns the disc's own subtitles off, and the other way round. */
    private fun pickSub(i: Int) {
        extIdx = i; extCues = emptyList(); setCue("")
        subJob?.cancel(); subJob = null
        val x = exo
        x?.let { p -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, extSubs.getOrNull(i)?.track == null).build() }
        val src = extSubs.getOrNull(i) ?: return
        if (subIdx >= 0) pbSub(-1)
        if (src.track != null) {
            x?.let { p -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(src.track.first, src.track.second)).build() }
            return
        }
        val u = src.uri ?: return
        subJob = lifecycleScope.launch {
            val cues = withContext(Dispatchers.IO) {
                try {
                    val uri = Uri.parse(u)
                    val bytes = if (Net.isNet(uri)) Net.openFd(this@MainActivity, uri).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
                        else contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    SubText.parse(bytes, Uri.parse(u).lastPathSegment?.substringAfterLast('/') ?: "subs.srt", fileFps)
                } catch (e: Exception) { note(e.message ?: "Couldn't read that subtitle file."); null }
            } ?: run { extIdx = -1; return@launch }
            extCues = cues
            // follows the movie's clock, with the subtitle delay applied
            while (extIdx == i) {
                val pos = (exo?.currentPosition ?: if (engine != 0L) Native.position(engine) else positionMs) - (settings.subDelay * 1000).toLong()
                setCue(SubText.at(extCues, pos))
                delay(60)
            }
        }
    }

    /** Sound delay against the picture, for wireless headphones; kept for the output in use. */
    @Composable
    private fun AudioDelayRow() {
        // name and value on one line, the buttons on their own line under it (all on one line was too squeezed for the panel)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sound delay", Modifier.weight(1f), fontSize = 13.sp, color = skin.text)
            Text("%+.2f s".format(audioDelay), fontSize = 13.sp, color = dim)
            Text("↺", Modifier.padding(start = 8.dp).clickable(enabled = audioDelay != 0f) { changeAudioDelay(0f) }.padding(horizontal = 8.dp, vertical = 2.dp), fontSize = 16.sp, color = if (audioDelay != 0f) skin.fill else dim.copy(alpha = 0.3f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("−0.05") { changeAudioDelay(audioDelay - 0.05f) }; Pill("−0.01") { changeAudioDelay(audioDelay - 0.01f) }
            Pill("+0.01") { changeAudioDelay(audioDelay + 0.01f) }; Pill("+0.05") { changeAudioDelay(audioDelay + 0.05f) }
        }
        Text("+ plays the sound later, − earlier. Kept for ${outputName()}.", fontSize = 12.sp, color = dim)
    }

    /** Depth, size, position and timing for subtitles; the same settings drive disc subtitles and the subtitle panel. */
    @Composable
    private fun SubsControls(s: Settings) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Spacer(Modifier.height(8.dp))
            Text("Subtitles", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Adjust("Depth", s.subDepth, Settings().subDepth, -3f..2f, "%+.1f%%".format(s.subDepth)) { s.copy(subDepth = it) }
            Adjust("Size", s.subScale, Settings().subScale, 0.6f..1.6f, "%d%%".format((s.subScale * 100).toInt())) { s.copy(subScale = it) }
            Adjust("Position", s.subShift, Settings().subShift, -10f..40f, "%+d%%".format(s.subShift.toInt())) { s.copy(subShift = it) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Delay", Modifier.weight(1f), fontSize = 13.sp, color = skin.text)
                fun nudge(by: Int) = applySettings(s.copy(subDelay = (Math.round(s.subDelay * 10) + by).coerceIn(-300, 300) / 10f))
                Pill("−0.5") { nudge(-5) }; Pill("−0.1") { nudge(-1) }
                Text("%+.1f s".format(s.subDelay), Modifier.width(58.dp), fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Pill("+0.1") { nudge(1) }; Pill("+0.5") { nudge(5) }
                Text("↺", Modifier.clickable(enabled = s.subDelay != 0f) { applySettings(s.copy(subDelay = 0f)) }.padding(horizontal = 8.dp, vertical = 2.dp), fontSize = 16.sp, color = if (s.subDelay != 0f) skin.fill else dim.copy(alpha = 0.3f))
            }
        }
    }

    /** How many of the library's filter groups leave something out. */
    private fun filtersOn(): Int = listOf(settings.showMask != 15, settings.watchMask != 7, settings.whereMask != 3).count { it }

    /** The Filter button and its menu: kinds, watched state, and where the files are. */
    @Composable
    private fun FilterMenu() {
        var open by remember { mutableStateOf(false) }
        val n = filtersOn()
        Box {
            Row(Modifier.clip(RoundedCornerShape(10.dp)).background(if (n > 0) skin.fill.copy(alpha = 0.22f) else Color.Transparent).clickable { open = true }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.filter, "Filter", tint = if (n > 0) skin.fill else dim, modifier = Modifier.size(20.dp))
                if (n > 0) Text("  $n", fontSize = 14.sp, color = skin.fill)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                val s = settings
                @Composable fun Head(t: String) = Text(t, Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp), color = dim, fontSize = 12.sp)
                @Composable fun Tick(label: String, on: Boolean, flip: () -> Settings) = DropdownMenuItem(
                    text = { Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = on, onCheckedChange = null); Spacer(Modifier.width(6.dp)); Text(label, fontSize = 14.sp) } },
                    onClick = { applySettings(flip()) })
                Head("Kind")
                listOf("Discs" to 1, "3D" to 4, "VR" to 2, "2D" to 8).forEach { (l, b) -> Tick(l, s.showMask and b != 0) { settings.copy(showMask = settings.showMask xor b) } }
                Head("Watched")
                listOf("New" to 1, "Partly watched" to 2, "Watched" to 4).forEach { (l, b) -> Tick(l, s.watchMask and b != 0) { settings.copy(watchMask = settings.watchMask xor b) } }
                Head("Where")
                listOf("On the headset" to 1, "On the network" to 2).forEach { (l, b) -> Tick(l, s.whereMask and b != 0) { settings.copy(whereMask = settings.whereMask xor b) } }
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(text = { Text("Show everything", fontSize = 14.sp, color = if (n > 0) skin.fill else dim) }, enabled = n > 0,
                    onClick = { applySettings(settings.copy(showMask = 15, watchMask = 7, whereMask = 3)) })
            }
        }
    }

    /** New folder, Move to folder, or renaming a folder. */
    @Composable
    private fun FolderDialog(kind: String) {
        fun close() { folderDialog = null }
        if (kind == "move") {
            // every folder on this side: the ones made here, and the ones scanning found
            val here = (userPaths() + items().map { it.dir }.filter { it.isNotEmpty() }.flatMap { d -> d.split('/').indices.map { i -> d.split('/').take(i + 1).joinToString("/") } })
                .filter { f -> selFolders.none { under(f, it) } }.toSortedSet(String.CASE_INSENSITIVE_ORDER)
            AlertDialog(onDismissRequest = { close() },
                title = { Text("Move to folder") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("Top of the " + (if (privateView) "private shelf" else "library"), Modifier.fillMaxWidth().clickable { close(); moveTo("") }.padding(vertical = 10.dp), color = skin.fill)
                        here.forEach { f -> Text(f.replace("/", "  ›  "), Modifier.fillMaxWidth().clickable { close(); moveTo(f) }.padding(vertical = 10.dp)) }
                        if (here.isEmpty()) Text("No folders yet. Use New folder.", color = dim, fontSize = 13.sp)
                    }
                },
                confirmButton = { }, dismissButton = { TextButton(onClick = { close() }) { Text("Cancel") } })
            return
        }
        val renaming = kind == "rename"
        val old = selFolders.firstOrNull() ?: ""
        var t by remember(kind) { mutableStateOf(if (renaming) old.substringAfterLast('/') else "") }
        AlertDialog(onDismissRequest = { close() },
            title = { Text(if (renaming) "Rename folder" else "New folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(t, { t = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                    Text(if (renaming) "Only changes the library. Folders on disk or the network are left alone."
                        else "A folder in the " + (if (privateView) "private shelf" else "library") + (if (libPath.isNotEmpty()) " (inside ${libPath.substringAfterLast('/')})" else "") +
                            (if (selected.size + selFolders.size > 0) ", with what you selected in it" else "") + ". Only the library changes; your files stay where they are.", color = dim, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { close(); if (renaming) renameFolder(old, t) else newFolder(t) }) { Text(if (renaming) "Rename" else "Make folder") } },
            dismissButton = { TextButton(onClick = { close() }) { Text("Cancel") } })
    }

    /** What's inside a video file, read from its headers, with Resume and Play. */
    @Composable
    private fun FileCard(it: Item) {
        val pos = it.recent?.positionMs ?: 0L
        val uri = Uri.parse(it.uri)
        val net = Net.isNet(uri)
        var info by remember(it.uri) { mutableStateOf<MediaInfo?>(null) }
        var reading by remember(it.uri) { mutableStateOf(true) }
        LaunchedEffect(it.uri) {
            info = withContext(Dispatchers.IO) { try { openFd(uri)?.let { fd -> MediaInfo.read(fd) } } catch (e: Exception) { null } }
            reading = false
        }
        fun play(from: Long) { fileCard = null; openUri(uri, it.recent?.copy(positionMs = from) ?: if (from == 0L) null else it.recent, true) }
        AlertDialog(onDismissRequest = { fileCard = null },
            title = { Text(it.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    @Composable fun Line(label: String, value: String?) {
                        if (value.isNullOrBlank()) return
                        Row { Text(label, Modifier.width(110.dp), color = dim, fontSize = 14.sp); Text(value, fontSize = 14.sp) }
                    }
                    val m = info
                    Line("Length", m?.durationMs?.takeIf { d -> d > 0 }?.let { d -> fmtTime(d) })
                    if (pos > 0) Line("Stopped at", fmtTime(pos))
                    Line("Video", m?.video)
                    Line("HDR", m?.hdr ?: if (m != null) "SDR" else null)
                    Line("3D", m?.threeD ?: guessLayout(it.name, 0, 0, false).takeIf { l -> l != 1 }?.let { l -> layoutNames[l] + " (from the name)" })
                    m?.audio?.forEachIndexed { n, a -> Line(if (n == 0) "Audio" else "", a) }
                    m?.subs?.takeIf { l -> l.isNotEmpty() }?.let { l -> Line("Subtitles", l.joinToString(", ")) }
                    Line("Size", m?.size?.takeIf { b -> b > 0 }?.let { b -> MediaInfo.fmtSize(b) })
                    Line("Bitrate", m?.bitrate?.takeIf { b -> b > 0 }?.let { b -> "%.1f Mb/s".format(b / 1_000_000.0) })
                    Line("File", it.name)
                    Line("Where", (if (net) "Network" else "This device") + (if (it.dir.isNotBlank()) " · " + it.dir else ""))
                    if (reading) Text("Reading the file…", color = dim, fontSize = 13.sp)
                    else if (m == null) Text("Couldn't read what's inside this file.", color = dim, fontSize = 13.sp)
                }
            },
            confirmButton = { Row {
                if (pos > 0) TextButton(onClick = { play(pos) }) { Text("Resume") }
                TextButton(onClick = { play(0L) }) { Text(if (pos > 0) "From the start" else "Play") }
            } },
            dismissButton = { TextButton(onClick = { fileCard = null }) { Text("Close") } })
    }

    /** A name for the library only. The file keeps its own name. */
    @Composable
    private fun RenameForm(it: Item) {
        var t by remember(it) { mutableStateOf(it.title) }
        fun done(v: String?) {
            names = if (v.isNullOrBlank() || v == it.name.substringBeforeLast('.')) names - it.uri else names + (it.uri to v.trim())
            store.putMap("names", names); renaming = null; endSelect()
        }
        AlertDialog(onDismissRequest = { renaming = null },
            title = { Text("Rename") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(t, { t = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("Only changes the name in ISO Player. The file is left alone. File name: ${it.name}", color = dim, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { done(t) }) { Text("Save") } },
            dismissButton = { Row { if (it.uri in names) TextButton(onClick = { done(null) }) { Text("Use the file name") }; TextButton(onClick = { renaming = null }) { Text("Cancel") } } })
    }

    /** Log in to a computer. Remembered (password encrypted) once it connects. */
    @Composable
    private fun LoginForm(start: Net.Server) {
        var host by remember(start) { mutableStateOf(start.host) }
        var user by remember(start) { mutableStateOf(if (start.domain.isNotBlank()) start.domain + "\\" + start.user else start.user) }
        var pass by remember(start) { mutableStateOf(start.pass) }
        var testing by remember(start) { mutableStateOf(false) }
        var err by remember(start) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!testing) loginFor = null },
            title = { Text(if (start.name.isNotBlank()) "Log in to ${start.name}" else if (netServers.containsKey(start.id)) "Edit computer" else "Add a computer") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text("Address (IP, name, or name:port)") }, placeholder = { Text("192.168.1.20") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(user, { user = it }, label = { Text("User name (empty for guest)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Text("On Windows that's your Microsoft account email or local user name. The app remembers this computer and keeps the password encrypted on the headset.", color = dim, fontSize = 12.sp)
                    if (testing) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Connecting…", fontSize = 13.sp) }
                    err?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 13.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = !testing, onClick = {
                    val h = host.trim().removePrefix("smb://").trim('\\', '/').substringBefore('/').substringBefore('\\')
                    if (h.isBlank()) { err = "Fill in the address."; return@TextButton }
                    val (dom, u) = user.trim().let { if ('\\' in it) it.substringBefore('\\') to it.substringAfter('\\') else "" to it }
                    val s = start.copy(host = h, user = u, pass = pass, domain = dom)
                    testing = true; err = null
                    lifecycleScope.launch {
                        try {
                            val l = withContext(Dispatchers.IO) { Net.shares(s) }
                            Net.putServer(this@MainActivity, s); netChanged()
                            loginFor = null; nvServer = s; nvShares = l; nvShare = null; nvEntries = null; nvErr = null
                        } catch (e: Exception) {
                            // some servers won't list their shares but still let you in; keep the login and let a share be typed
                            val m = Net.plain(e)
                            if ("wouldn't list" in m) { Net.putServer(this@MainActivity, s); netChanged(); loginFor = null; nvServer = s; nvShares = emptyList(); nvErr = m }
                            else err = m
                        }
                        testing = false
                    }
                }) { Text("Connect") }
            },
            dismissButton = { TextButton(enabled = !testing, onClick = { loginFor = null }) { Text("Cancel") } })
    }

    @Composable
    private fun NetworkPage() {
        val sv = nvServer; val share = nvShare
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, if (sv == null) "Back" else "Up", below = true) { nvUp() }
                Spacer(Modifier.width(14.dp))
                Text(when { sv == null -> "Network"; share == null -> sv.label; else -> (listOf(sv.label, share) + nvPath.split('/').filter { it.isNotEmpty() }).joinToString("  ›  ") },
                    Modifier.weight(1f), fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (nvLoading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            Spacer(Modifier.height(14.dp))
            nvErr?.let { Text(it, color = Color(0xFFFF8A80)); Spacer(Modifier.height(10.dp)) }
            nvNote?.let { Text(it, color = skin.fill); Spacer(Modifier.height(10.dp)) }
            @Composable
            fun RowItem(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String?, onClick: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
                Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, tint = skin.fill, modifier = Modifier.size(26.dp)); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis); sub?.let { Text(it, color = dim, fontSize = 13.sp, maxLines = 1) } }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), content = trailing)
                }
            }
            when {
                sv == null -> {
                    Text("Your computers", fontSize = 16.sp)
                    if (netServers.isEmpty()) Text("None yet. Scan the network, or add one by its address.", color = dim, fontSize = 13.sp)
                    netServers.values.sortedBy { it.label.lowercase() }.forEach { s ->
                        RowItem(Ic.network, s.label, (if (s.name.isNotBlank()) s.host + " · " else "") + (s.user.ifBlank { "guest" }), { nvOpenServer(s) }) {
                            TextButton(onClick = { loginFor = s }) { Text("Edit") }
                            TextButton(onClick = { Net.removeServer(this@MainActivity, s.id); netChanged(); rescan() }) { Text("Forget") }
                        }
                    }
                    Row(Modifier.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill(if (nvScanning) "Scanning…" else "Scan the network") { scanNetwork() }
                        Pill("Add by address") { loginFor = Net.Server(Net.newId(), "", "", "", "") }
                    }
                    val known = netServers.values.map { it.host.substringBefore(':') }.toSet()
                    val fresh = nvFound.filter { it.host !in known }
                    if (fresh.isNotEmpty() || nvScanning) Text("Found on the network", fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
                    fresh.sortedBy { it.name.lowercase() }.forEach { f ->
                        RowItem(Ic.network, f.name, f.host.takeIf { it != f.name }, { loginFor = Net.Server(Net.newId(), f.host, "", "", "", f.name.takeIf { it != f.host } ?: "") })
                    }
                    if (!nvScanning && nvFound.isNotEmpty() && fresh.isEmpty()) Text("Nothing new found.", color = dim, fontSize = 13.sp)
                    Text("Scanning looks for Macs and NAS boxes that announce themselves, and anything on your network that answers on the file sharing port. If a computer doesn't show up, add it by address. To reach home from somewhere else, put Tailscale on the computer and the headset and use the computer's Tailscale address.", color = dim, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp))
                }
                share == null -> {
                    Text("Shared folders", fontSize = 16.sp)
                    nvShares?.forEach { name -> RowItem(Ic.folder, name, null, { nvOpen(name, "") }) }
                    if (nvShares?.isEmpty() == true) {
                        Text("No shared folders came back. If you know the name of one, type it:", color = dim, fontSize = 13.sp)
                        var typed by remember { mutableStateOf("") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(typed, { typed = it }, label = { Text("Shared folder") }, singleLine = true, modifier = Modifier.weight(1f))
                            Spacer(Modifier.width(8.dp)); Pill("Open") { if (typed.isNotBlank()) nvOpen(typed.trim('/', '\\'), "") }
                        }
                    }
                }
                else -> {
                    val here = Net.Source("", sv.id, share, nvPath, false, false)
                    val added = netSources.firstOrNull { !it.file && it.server == sv.id && it.share.equals(share, true) && it.path.trim('/') == nvPath.trim('/') }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (added != null) {
                            Text("This folder is in your library.", color = skin.fill)
                            Pill("Keep folder structure", added.keep) { setNetFolders(added, !added.keep, false) }
                            Pill("Keep main folder only", added.key in groupFolders) { setNetFolders(added, false, added.key !in groupFolders) }
                            Pill("Take it out") { removeSource(added) }
                        } else {
                            Pill("Add this folder") {
                                val src = here.copy(id = Net.newId(), keep = nvKeep)
                                if (!nvKeep) { groupFolders = groupFolders + src.key; store.putSet("groupFolders", groupFolders) }
                                addSource(src); nvNote = "Added. Its movies will show up in the library."
                            }
                            Text("as", color = dim)
                            Pill("Folder structure", nvKeep) { nvKeep = true }
                            Pill("Main folder only", !nvKeep) { nvKeep = false }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val l = nvEntries
                    if (l != null && l.isEmpty()) Text("Empty folder.", color = dim)
                    l?.filter { it.dir }?.forEach { e -> RowItem(Ic.folder, e.name, null, { nvOpen(share, if (nvPath.isEmpty()) e.name else "$nvPath/${e.name}") }) }
                    val media = l?.filter { !it.dir && (it.name.endsWith(".iso", true) || store.isVideo(it.name)) } ?: emptyList()
                    media.forEach { e ->
                        val path = if (nvPath.isEmpty()) e.name else "$nvPath/${e.name}"
                        val uri = Net.uriFor(sv.id, share, path)
                        val inLib = netSources.any { it.file && it.server == sv.id && it.share.equals(share, true) && it.path == path }
                        RowItem(Ic.play, e.name, "%.1f GB".format(e.size / 1e9), { page = "library"; openUri(Uri.parse(uri), recents.firstOrNull { it.uri == uri }, true) }) {
                            if (inLib) Text("In library", color = dim, fontSize = 13.sp)
                            else Pill("Add") { addSource(Net.Source(Net.newId(), sv.id, share, path, true, false)); nvNote = "Added ${e.name} to the library." }
                        }
                    }
                    val others = (l?.count { !it.dir } ?: 0) - media.size
                    if (others > 0) Text("$others other file" + (if (others == 1) "" else "s") + " hidden.", color = dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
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
        // the whole row is the switch, not just the knob
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { set(!on) }.padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 20.dp)) { Text(title, fontSize = 16.sp); if (detail.isNotBlank()) Text(detail, color = dim, fontSize = 13.sp) }
            Switch(checked = on, onCheckedChange = set)
        }
    }

    /** A small sample of a control theme in its own colours, shapes and font: a panel with a play button, a seek bar and the name. */
    @Composable
    private fun ThemePreview(style: Int, selected: Boolean, modifier: Modifier = Modifier) {
        val k = skinFor(style)
        Row(modifier.width(300.dp).height(60.dp).skinPanel(k, if (k === Skins[0]) 18.dp else k.radius.coerceAtMost(14.dp)).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (k.words) Text("[PLAY]", color = Color.Black, fontFamily = k.font, fontSize = 18.sp, maxLines = 1, softWrap = false, modifier = Modifier.background(k.fill).padding(horizontal = 4.dp))
            else Box(Modifier.size(34.dp).skinFace(k, PLAY, k === Skins[0] || k.orb), contentAlignment = Alignment.Center) {
                Icon(Ic.play, null, tint = k.accentFg, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(StyleNames.getOrElse(style) { k.name }, color = k.fg, fontFamily = k.font, fontSize = 14.sp * k.fontScale.coerceAtMost(1.2f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                if (k.seek == SeekLook.ASCII) Text("[####------]", fontFamily = k.font, fontSize = 13.sp, color = k.fill, maxLines = 1, softWrap = false)
                else androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(seekHeight(k, false))) { drawSeek(k, 0.4f) }
            }
            if (selected) Text("  ●", color = k.fill, fontSize = 14.sp)
        }
    }

    /** Settings: the control theme, picked from a list of samples. */
    @Composable
    private fun ThemeChoice(s: Settings) {
        var open by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 20.dp)) {
                Text("Theme", fontSize = 16.sp)
                Text("How the player controls look, and the menus too if \"Theme the menus too\" is on.", color = dim, fontSize = 13.sp)
            }
            Box {
                ThemePreview(s.barStyle, false, Modifier.clickable { open = true })
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    StyleNames.indices.forEach { v ->
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                            ThemePreview(v, v == s.barStyle, Modifier.clickable { open = false; applySettings(settings.copy(barStyle = v)) })
                        }
                    }
                }
            }
        }
    }

    /** A setting picked from a list: name and words on the left, the current choice as a button that opens the list. */
    @Composable
    private fun Choice(title: String, detail: String, options: List<Pair<String, String>>, value: String, pick: (String) -> Unit) {
        var open by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 20.dp)) { Text(title, fontSize = 16.sp); Text(detail, color = dim, fontSize = 13.sp) }
            Box {
                Pill((options.firstOrNull { it.first == value }?.second ?: value) + "  ▾") { open = true }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    options.forEach { (v, n) -> DropdownMenuItem(text = { Text((if (v == value) "● " else "") + n, fontSize = 14.sp) }, onClick = { open = false; pick(v) }) }
                }
            }
        }
    }

    @Composable
    private fun SettingsPage() {
        val s = settings
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "Back", below = true) { page = "library" }
                Spacer(Modifier.width(14.dp)); Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                // the version, with a quick update button: checks, or installs when a newer one was found
                val r = update
                Text("ISO Player $VERSION" + (r?.let { "  ·  ${it.version} is out" } ?: ""), color = if (r != null) skin.fill else dim, fontSize = 13.sp)
                Spacer(Modifier.width(8.dp))
                val busyUpdate = updateState == "checking" || updateState.startsWith("downloading") || updateState == "installing"
                if (busyUpdate) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else IconBtn(Ic.update, if (r != null) "Update to ${r.version}" else "Check for updates", 40.dp, if (r != null) ON else NORMAL, below = true) { if (r != null) installUpdate() else checkForUpdate(true) }
            }
            Spacer(Modifier.height(12.dp))
            Toggle("Always resume", "Tapping a movie picks up where you stopped. Off: it starts from the beginning.", s.alwaysResume) { applySettings(s.copy(alwaysResume = it)) }
            Toggle("Keep files opened from other apps", "When you open a movie with ISO Player from the Files app or another app, add it to the library. Off: it plays once and isn't kept.", s.keepOpened) { applySettings(s.copy(keepOpened = it)) }
            Toggle("Gallery view", "Show recent discs as a grid of covers instead of a list.", s.gallery) { applySettings(s.copy(gallery = it)) }
            // default languages: picked automatically from the language each track is labelled with
            Choice("Default audio", "The audio track picked when a disc or file starts. A choice you make during playback still wins for that title.",
                listOf("" to "File's own", "device" to "This device") + Lang.choices, s.prefAudio) { applySettings(settings.copy(prefAudio = it)) }
            Choice("Default subtitles", "Turned on when a disc or file starts, if it has them in this language (in the file, or a subtitle file named like movie.en.srt).",
                listOf("" to "Off", "device" to "This device") + Lang.choices, s.prefSub) { applySettings(settings.copy(prefSub = it)) }
            ThemeChoice(s)
            Toggle("Theme the menus too", "The library and settings wear the same look as the player controls. Off: plain menus, themed player only.", s.themeMenus) { applySettings(s.copy(themeMenus = it)) }
            Toggle("Easy controls", "", s.easyControls) { applySettings(s.copy(easyControls = it)) }
            Column(Modifier.padding(start = 4.dp, bottom = 8.dp)) {
                listOf("Tap the picture: show or hide the controls",
                    "Double tap the middle: play or pause",
                    "Double tap the left or right side: back or forward 10 seconds",
                    "Pinch and drag the picture: move the screen",
                    "Point near a corner of the picture: a handle shows. Pinch it and drag to resize",
                    "Pinch and drag, then pull your hand in or push it out: the screen comes closer or goes further",
                    "Pinch with both hands and pull apart: resize",
                    "When locked, pinch and hold on the picture until the ring fills to unlock",
                    "Recenter: the screen follows your view, pinch anywhere to drop it there",
                    "Follow (the eye): the screen keeps its spot in your view and remembers it for next time",
                    "Two-finger scroll over the control bar: up for a normal screen, down for follow, sideways to skip 10 seconds",
                    "VR video: pinch and drag to turn it, two hands apart or together to zoom",
                    "VR video: tap to bring the controls up just under where you're looking").forEach { Text("·  $it", color = dim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
            }
            Toggle("Left hand pinch for follow", "Look at your left hand and pinch to turn follow on or off. Hand tracking only runs while a movie is playing.", s.handToggle) { applySettings(s.copy(handToggle = it)) }
            Toggle("Mirror the curved picture", "Only if text looks backwards when the screen is curved.", s.meshVariant != 0) { applySettings(s.copy(meshVariant = if (it) 1 else 0), true) }
            Toggle("Show playback stats", "Decode time, dropped frames and placement details in the screen drawer.", s.showStats) { applySettings(s.copy(showStats = it)) }
            Text("Video file renderer", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Auto", 1 to "System", 2 to "App").forEach { (v, n) -> Pill(n, s.fileRenderer == v) { applySettings(s.copy(fileRenderer = v)) } }
            }
            Text("System sends the decoder straight to the screen. App redraws every frame itself, which is what allows anaglyph, swapped eyes, brightness and correct 3D on a curved screen. Auto only uses App where it's needed. If files look wrong, try System.", color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            Text("Decoder", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Auto", 1 to "Single thread", 2 to "Multi-thread").forEach { (v, n) -> Pill(n, s.decoder == v) { applySettings(s.copy(decoder = v)) } }
            }
            Text("Auto starts on one thread and moves to several if the picture stalls.", color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(20.dp))
            // where the library comes from: set up once, so it lives at the bottom, below the everyday settings
            Text("Folders", fontSize = 16.sp, modifier = Modifier.padding(top = 18.dp))
            Text("Every .iso and video file in these folders (and their subfolders) shows up in the library. \"Keep folder structure\" keeps their folders; \"Keep main folder only\" puts every movie from it, from all its subfolders, in one folder named after it.", color = dim, fontSize = 13.sp)
            val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) addFolder(uri) }
            folders.filter { (it in privFolders) == privateView }.forEach { f ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(folderLabel(f), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Pill("Keep folder structure", f in keepFolders) { toggleKeep(f) }
                    Spacer(Modifier.width(6.dp))
                    Pill("Keep main folder only", f in groupFolders) { toggleGroup(f) }
                    TextButton(onClick = { removeFolder(f) }) { Text("Remove") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                Pill("Add folder") { folderPicker.launch(null) }
                Pill("Rescan") { rescan() }
            }
            Text("Network", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Text("Folders and files added from computers on your network, with the same two choices: keep their folders, or one library folder named after each.", color = dim, fontSize = 13.sp)
            netSources.filter { (it.key in privFolders) == privateView }.forEach { src ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(src.label(netServers), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!src.file) {
                        Pill("Keep folder structure", src.keep) { setNetFolders(src, !src.keep, false) }
                        Spacer(Modifier.width(6.dp))
                        Pill("Keep main folder only", src.key in groupFolders) { setNetFolders(src, false, src.key !in groupFolders) }
                    }
                    TextButton(onClick = { removeSource(src) }) { Text("Remove") }
                }
            }
            if (netServers.isNotEmpty()) Text("Computers: " + netServers.values.joinToString(", ") { it.label } + ". Manage them on the network page.", color = dim, fontSize = 13.sp)
            Row(Modifier.padding(vertical = 6.dp)) { Pill("Open the network page") { page = "network" } }
            if (hidden.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${hidden.size} removed from the library", Modifier.weight(1f))
                Pill("Put them back") { hidden = emptySet(); store.putSet("hidden", hidden) }
            }
            Text("Pinch and hold a title in the library to select it, then remove it from the list. The file itself is never touched.", color = dim, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Toggle("Check for updates", "Now and then, ask GitHub whether there's a newer ISO Player and offer it in the library. Nothing about you or your library is sent. Android asks before installing.", s.autoUpdate) { applySettings(s.copy(autoUpdate = it)) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Pill(if (updateState == "checking") "Checking…" else "Check now") { checkForUpdate(true) }
                val r = update
                // a newer release: update from right here, no need to go back to the library
                if (r != null && !updateState.startsWith("downloading") && updateState != "installing") {
                    Pill("Update to ${r.version}") { installUpdate() }
                    Pill("Later") { update = null; updateHidden = true; updateState = "" }
                }
                val shown = when { r != null && updateState.isEmpty() -> "You have $VERSION."; updateState == "checking" -> ""; else -> updateState }
                if (shown.isNotEmpty()) Text(shown, Modifier.weight(1f, fill = false), color = dim, fontSize = 13.sp)
            }
            Spacer(Modifier.height(10.dp))
            Text("ISO Player $VERSION · github.com/qualiaware/iso-player", color = Color(0xFF6F7B87), fontSize = 12.sp)
            Text("For discs you own. Plays unencrypted images only and has no way to decrypt anything.", color = Color(0xFF6F7B87), fontSize = 12.sp)
        }
    }

    // ---- player: one wide bar, with a settings drawer that opens to its right

    @Composable
    private fun PlayerUi(t: Title) {
        LaunchedEffect(pop, popTouch) { if (pop != 0) { delay(10_000); showPop(0) } }       // the little slider puts itself away
        BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.type == PointerEventType.Scroll && !(drawerOpen && !xr.drawerDetached)) e.changes.firstOrNull()?.scrollDelta?.let { onScroll(it.x, it.y) }
                }
            }
        }) {
            if (!controlsShown) return@BoxWithConstraints
            val inWindow = drawerOpen && !xr.drawerDetached
            val popOn = pop != 0 && !inWindow
            val full = maxHeight
            val barH = if (inWindow) maxHeight * (XrScreen.BAR_H.toFloat() / XrScreen.DRAWER_H) else if (popOn) maxHeight * (XrScreen.BAR_H.toFloat() / (XrScreen.BAR_H + XrScreen.POP_H)) else maxHeight
            Column(Modifier.fillMaxSize()) {
                if (popOn) Box(Modifier.fillMaxWidth().height(full - barH), contentAlignment = Alignment.Center) { PopRow(playerSkin) }
                Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.Top) {
                    Box(Modifier.weight(XrScreen.BAR_W.toFloat()).height(barH)) { if (settings.barStyle == 1) TimelineBar(t) else Bar(t, playerSkin) }
                    if (inWindow) Box(Modifier.weight(XrScreen.DRAWER_W.toFloat()).fillMaxHeight().padding(start = 14.dp)) { Drawer() }
                }
            }
            (barNote ?: picProblem)?.let { Text(it, Modifier.align(Alignment.TopCenter).padding(top = 4.dp).background(Color(0xE6000000), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 5.dp), color = Color.White, fontSize = 13.sp, maxLines = 1) }
            // while the screen is being carried, a pinch on the bar drops it too, whatever button is underneath
            if (gazing) Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { stopGazing() })
        }
    }

    /** A small slider that floats just above the seek bar, for the two things worth changing mid-movie. */
    @Composable
    private fun PopRow(k: Skin) {
        val curve = pop == 1; val vol = pop == 3
        val v = if (curve) settings.curve else if (vol) sysVol else settings.roomDim
        Row(Modifier.fillMaxWidth(0.5f).fillMaxHeight(0.88f).skinPanel(k, if (k === Skins[0]) 24.dp else k.radius).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
                Icon(if (curve) Ic.curve else if (vol) Ic.volume else Ic.dim, null, tint = k.fg, modifier = Modifier.size(20.dp))
                Text(if (curve) "Curve" else if (vol) "Volume" else "Dim surroundings", Modifier.padding(start = 8.dp), color = k.fg, fontFamily = k.font, fontSize = 14.sp, maxLines = 1)
                Slider(value = v, onValueChange = { popTouch++; if (vol) writeVolume(it) else applySettings(if (curve) settings.copy(curve = if (it < 0.03f) 0f else it) else settings.copy(roomDim = it), true) },
                    onValueChangeFinished = { xr.placeControls(controlsShown, drawerOpen) }, modifier = Modifier.weight(1f).height(34.dp).padding(horizontal = 12.dp))
                Text(if (curve && v < 0.02f) "Flat" else if (vol && v < 0.01f) "Mute" else if (!curve && !vol && v < 0.02f) "Off" else "%d%%".format((v * 100).toInt()), Modifier.width(48.dp), color = k.fg, fontFamily = k.font, fontSize = 14.sp, maxLines = 1)
                Text("✕", Modifier.clickable { showPop(0) }.padding(8.dp), color = k.fg, fontSize = 15.sp)
            }
        }
    }

    @Composable
    private fun Bar(t: Title, k: Skin) {
        var audioMenu by remember { mutableStateOf(false) }
        var subMenu by remember { mutableStateOf(false) }
        val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) addSubFile(u) }
        val console = k === Skins[0]
        val frac = (positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        @Composable fun Time(ms: Long) = Text(fmtTime(ms), fontSize = 14.sp * k.fontScale, color = if (k.well) k.fill else k.text, fontFamily = k.font)
        @Composable fun Skip(text: String, by: Long) = Text(if (k.words) "[$text]" else text, Modifier.clickable { seekTo(positionMs + by) }.padding(horizontal = 8.dp, vertical = 10.dp), color = k.fg, fontFamily = k.font, fontSize = if (k.words) 22.sp else 15.sp * k.fontScale)
        Box(Modifier.fillMaxSize().skinPanel(k, if (console) 36.dp else k.radius)) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
                Column {
                    TitleBar(k, fileName.ifBlank { discName })
                    if (k.topSeek) SeekBar(frac, t, Modifier.fillMaxWidth().height(22.dp), k) { seekTo((it * t.durationMs).toLong()) }
                    Column(Modifier.weight(1f).padding(horizontal = 22.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                        if (!k.topSeek) Row(if (k.well) Modifier.skinWell(k).padding(horizontal = 12.dp, vertical = 2.dp) else Modifier, verticalAlignment = Alignment.CenterVertically) {
                            Time(positionMs)
                            SeekBar(frac, t, Modifier.weight(1f).padding(horizontal = 14.dp), k) { seekTo((it * t.durationMs).toLong()) }
                            Time(t.durationMs)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconBtn(Ic.center, "Recenter: carry the screen with your view, pinch anywhere to drop it", role = if (gazing) ON else NORMAL) { toggleGaze() }
                                IconBtn(Ic.curve, "Curve", role = if (pop == 1 || settings.curve >= 0.02f) ON else NORMAL) { showPop(if (pop == 1) 0 else 1) }
                                IconBtn(Ic.dim, "Dim surroundings", role = if (pop == 2 || settings.roomDim >= 0.02f) ON else NORMAL) { showPop(if (pop == 2) 0 else 2) }
                                IconBtn(Ic.follow, "Follow: keeps its spot in your view", role = if (following) ON else NORMAL) { if (following) stopFollowing() else startFollowing() }
                                IconBtn(Ic.lock, "Lock hand controls") { lockNow() }
                                if (domeMoved) IconBtn(Ic.resetView, "Reset view", role = ON) { xr.resetDome(); domeMoved = false }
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
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconBtn(Ic.volume, "Volume", role = if (pop == 3) ON else NORMAL) { showPop(if (pop == 3) 0 else 3) }
                                Box {
                                    IconBtn(Ic.audio, "Audio track") { audioMenu = true }
                                    DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                        t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; pbAudio(i) }) }
                                    }
                                }
                                Box {
                                    IconBtn(Ic.subs, "Subtitles", role = if (subIdx >= 0 || extIdx >= 0) ON else NORMAL) { subMenu = true }
                                    DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                        DropdownMenuItem(text = { Text((if (subIdx < 0 && extIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; pbSub(-1); pickSub(-1) })
                                        t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pbSub(i) }) }
                                        extSubs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == extIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pickSub(i) }) }
                                        DropdownMenuItem(text = { Text("Add a subtitle file…") }, onClick = { subMenu = false; subPicker.launch(arrayOf("*/*")) })
                                    }
                                }
                                IconBtn(Ic.screenGear, "More options", role = if (drawerOpen) ON else NORMAL) { drawerOpen = !drawerOpen; xr.placeControls(true, drawerOpen) }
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
        val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) addSubFile(u) }
        val mono = androidx.compose.ui.text.font.FontFamily.Monospace
        @Composable fun Word(text: String, color: Color = Color(0xFFAAB3C0), onClick: () -> Unit) {
            Text(text, Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 12.dp), color = color, fontFamily = mono, fontSize = 14.sp, letterSpacing = 1.sp, maxLines = 1)
        }
        Surface(Modifier.fillMaxSize(), color = Color(0xF0050607), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                SeekBar((positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f), t, Modifier.fillMaxWidth(), TimelineSkin) { seekTo((it * t.durationMs).toLong()) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word(if (isPlaying) "PAUSE" else "PLAY", Color.White) { togglePlay() }
                        Word("◂CH") { seekTo(t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L) }
                        Word("CH▸") { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }
                        Text(fmtTime(positionMs) + " / " + fmtTime(t.durationMs), color = Color.White, fontFamily = mono, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word("RECENTER", if (gazing) Color.White else Color(0xFFAAB3C0)) { toggleGaze() }
                        Word(if (settings.curve < 0.02f) "CURVE OFF" else "CURVE %d%%".format((settings.curve * 100).toInt()), if (pop == 1) Color.White else Color(0xFFAAB3C0)) { showPop(if (pop == 1) 0 else 1) }
                        Word(if (settings.roomDim < 0.02f) "DIM OFF" else "DIM %d%%".format((settings.roomDim * 100).toInt()), if (pop == 2) Color.White else Color(0xFFAAB3C0)) { showPop(if (pop == 2) 0 else 2) }
                        Word("FOLLOW", if (following) Color.White else Color(0xFFAAB3C0)) { if (following) stopFollowing() else startFollowing() }
                        Word("LOCK") { lockNow() }
                        if (domeMoved) Word("RESET VIEW", Color.White) { xr.resetDome(); domeMoved = false }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word("VOL %d%%".format((sysVol * 100).toInt()), if (pop == 3) Color.White else Color(0xFFAAB3C0)) { showPop(if (pop == 3) 0 else 3) }
                        Box {
                            Word("TRACK " + (t.audio.getOrNull(audioIdx)?.lang?.uppercase()?.ifBlank { "1" } ?: "1")) { audioMenu = true }
                            DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; pbAudio(i) }) }
                            }
                        }
                        Box {
                            Word(if (subIdx >= 0) "SUBS " + (t.subs.getOrNull(subIdx)?.lang?.uppercase() ?: "") else if (extIdx >= 0) "SUBS EXT" else "SUBS OFF") { subMenu = true }
                            DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                DropdownMenuItem(text = { Text((if (subIdx < 0 && extIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; pbSub(-1); pickSub(-1) })
                                t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pbSub(i) }) }
                                extSubs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == extIdx) "● " else "") + s.label) }, onClick = { subMenu = false; pickSub(i) }) }
                                DropdownMenuItem(text = { Text("Add a subtitle file…") }, onClick = { subMenu = false; subPicker.launch(arrayOf("*/*")) })
                            }
                        }
                        Word("MORE", if (drawerOpen) Color.White else Color(0xFFAAB3C0)) { drawerOpen = !drawerOpen; xr.placeControls(true, drawerOpen) }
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
                Text("Controls", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Adjust("In front of the screen", s.barForward, Settings().barForward, 0f..1.5f, "%.2f m".format(s.barForward), true) { s.copy(barForward = it) }
                Adjust("Height", -s.barDrop, -Settings().barDrop, -1.2f..1.2f, "%+.2f m".format(-s.barDrop), true) { s.copy(barDrop = -it) }
                Text("This panel", fontSize = 13.sp, color = skin.text)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("By the controls", !s.drawerBeside) { applySettings(s.copy(drawerBeside = false)); xr.placeControls(controlsShown, drawerOpen) }
                    Pill("Beside the screen", s.drawerBeside) { applySettings(s.copy(drawerBeside = true)); xr.placeControls(controlsShown, drawerOpen) }
                }
                Spacer(Modifier.height(8.dp))
                if (fileMode) {
                    // cutout, as DeoVR and 4XVR do: a backdrop colour in the video turns black, which the glasses show as clear,
                    // so the room shows through it. Kept with this video only.
                    val k = fileKey
                    Text("Cutout", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text("See your room through a green or blue backdrop in this video (kept with this video). The room isn't dimmed while it's on.", fontSize = 12.sp, color = dim)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Off", k.mode == 0) { setKey(k.copy(mode = 0)) }; Pill("Auto", k.mode == 4) { autoKey() }; Pill("Green screen", k.mode == 1) { setKey(k.copy(mode = 1)) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Blue screen", k.mode == 2) { setKey(k.copy(mode = 2)) }; Pill("Own colour", k.mode == 3) { setKey(k.copy(mode = 3)) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Pill(if (picking) "Tap the backdrop…" else "Pick from picture", picking) { if (picking) picking = false else startPick() }
                        if (k.mode != 0) Box(Modifier.size(26.dp).background(Color(k.colour[0], k.colour[1], k.colour[2]), CircleShape).border(1.dp, Color.White.copy(alpha = 0.6f), CircleShape))
                    }
                    @Composable fun KeySlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, set: (Float) -> Unit) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f), fontSize = 13.sp, color = skin.text); Text(shown, fontSize = 13.sp, color = dim) }
                        Slider(value = value, onValueChange = set, valueRange = range, modifier = Modifier.height(34.dp))
                    }
                    if (k.mode == 3 || k.mode == 4) {
                        val hsv = FloatArray(3).also { android.graphics.Color.RGBToHSV((k.rgb[0] * 255).toInt(), (k.rgb[1] * 255).toInt(), (k.rgb[2] * 255).toInt(), it) }
                        fun withHsv(h: Float, sat: Float) { val c = android.graphics.Color.HSVToColor(floatArrayOf(h, sat, hsv[2].coerceAtLeast(0.6f))); setKey(k.copy(mode = 3, rgb = listOf(android.graphics.Color.red(c) / 255f, android.graphics.Color.green(c) / 255f, android.graphics.Color.blue(c) / 255f))) }
                        KeySlider("Hue", hsv[0], 0f..360f, "%d°".format(hsv[0].toInt())) { withHsv(it, hsv[1]) }
                        KeySlider("Saturation", hsv[1], 0f..1f, "%d%%".format((hsv[1] * 100).toInt())) { withHsv(hsv[0], it) }
                    }
                    if (k.mode != 0) {
                        KeySlider("Strength", k.tol, 0.02f..0.35f, "%d%%".format((k.tol / 0.35f * 100).toInt())) { setKey(k.copy(tol = it)) }
                        KeySlider("Edge softness", k.soft, 0.01f..0.25f, "%d%%".format((k.soft / 0.25f * 100).toInt())) { setKey(k.copy(soft = it)) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Sound", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(0 to "3D sound", 1 to "Stereo mix").forEach { (v, n) -> Pill(n, s.surround == v) { setSurround(v) } } }
                    AudioDelayRow()
                    Text("3D sound hands 5.1 and 7.1 tracks to the system's spatializer (when it's on and takes them on this output); Stereo mix folds them to two channels in the app. Stereo tracks sound the same either way.", fontSize = 12.sp, color = dim)
                    Spacer(Modifier.height(8.dp))
                    Text("3D format", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(fileInfo, fontSize = 12.sp, color = dim)
                    layoutNames.withIndex().chunked(4).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { row.forEach { (v, n) -> Pill(n, fileLayout == v) { fileLayout = v; saveFileOpts(); applyFileLayout() } } } }
                    if (resolvedLayout() == 9) {
                        Text("Anaglyph glasses it was made for", fontSize = 13.sp, color = skin.text)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Red / cyan", "Green / magenta", "Amber / blue").forEachIndexed { v, n -> Pill(n, s.anaType == v) { applySettings(s.copy(anaType = v)); pushAna() } } }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("Colour", "Line up", "Black and white", "Auto (experimental)").forEachIndexed { v, n -> Pill(n, s.anaMode == v) { applySettings(s.copy(anaMode = v)); pushAna() } }
                        }
                        if (s.anaMode == 1 || s.anaMode == 3) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Line up colour", Modifier.weight(1f), fontSize = 13.sp, color = skin.text)
                                fun nudge(by: Float) { applySettings(s.copy(anaShift = (Math.round((s.anaShift + by) * 100) / 100f).coerceIn(-4f, 4f))); pushAna() }
                                Pill("−") { nudge(-0.05f) }
                                Text("%+.2f%%".format(s.anaShift), Modifier.width(64.dp), fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                Pill("+") { nudge(0.05f) }
                                Text("↺", Modifier.clickable(enabled = s.anaShift != 0f) { applySettings(s.copy(anaShift = 0f)); pushAna() }.padding(horizontal = 8.dp, vertical = 2.dp), fontSize = 16.sp, color = if (s.anaShift != 0f) skin.fill else dim.copy(alpha = 0.3f))
                            }
                            Slider(value = s.anaShift, onValueChange = { applySettings(s.copy(anaShift = Math.round(it * 100) / 100f)); pushAna() }, valueRange = -4f..4f, modifier = Modifier.height(34.dp))
                            Text(if (s.anaMode == 3) "Experimental. Auto finds where each part of the picture sits in the other tint and takes its colour from there. If something far in front or far behind still has coloured edges, nudge Line up toward it."
                                else "Slide until the main subject loses its red and blue edges. Only things at that depth come out clean.", fontSize = 12.sp, color = dim)
                        }
                    }
                    if (xr.domeMode) {
                        Text("Pinch and drag turns the video. Two hands apart pulls it in around you, together shrinks it to a little planet.", fontSize = 12.sp, color = dim)
                        Row { Pill("Reset view") { xr.resetDome() } }
                        Text("How wide the video was shot", fontSize = 13.sp, color = skin.text)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(180f, 190f, 200f, 220f, 360f).forEach { f -> Pill("%d°".format(f.toInt()), s.domeFov == f) { applySettings(s.copy(domeFov = f)); applyFileLayout() } } }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Pill("Equirectangular", !s.fisheye) { applySettings(s.copy(fisheye = false)); applyFileLayout() }
                            Pill("Fisheye", s.fisheye) { applySettings(s.copy(fisheye = true)); applyFileLayout() }
                        }
                    }
                    Text("Shape", fontSize = 13.sp, color = skin.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Auto", "16:9", "1.85", "2.39", "4:3").forEachIndexed { v, n -> Pill(n, fileAspect == v) { fileAspect = v; applyFileLayout() } } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Swap eyes", fileSwap) { fileSwap = !fileSwap; saveFileOpts(); applyFileLayout() } }
                    if (fileApp) Adjust("Brightness", s.brightness, Settings().brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt()), true) { s.copy(brightness = it) }
                    Adjust("Dim surroundings", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                    if (extSubs.isNotEmpty()) SubsControls(s)
                } else {
                Text("Picture", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("3D", s.mode == 0 && !s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = false)) }
                    Pill("Swap eyes", s.mode == 0 && s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = true)) }
                    Pill("2D", s.mode == 1) { applySettings(s.copy(mode = 1)) }
                }
                Adjust("Brightness", s.brightness, Settings().brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt())) { s.copy(brightness = it) }
                Adjust("Dim surroundings", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                Adjust("3D depth shift", s.convergence, Settings().convergence, -2f..2f, "%+.1f%%".format(s.convergence)) { s.copy(convergence = it) }
                Text("Sound", fontSize = 13.sp, color = skin.text)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(0 to "3D sound", 1 to "Stereo mix").forEach { (v, n) -> Pill(n, s.surround == v) { setSurround(v) } } }
                AudioDelayRow()
                Adjust("Zoom", s.zoom, Settings().zoom, 1f..1.35f, "%.2f×".format(s.zoom)) { s.copy(zoom = it) }
                SubsControls(s)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Reset all") { val d = Settings(); applySettings(s.copy(width = d.width, distance = d.distance, height = d.height, curve = d.curve, brightness = d.brightness, roomDim = d.roomDim, convergence = d.convergence, zoom = d.zoom, subDepth = d.subDepth, subScale = d.subScale, subShift = d.subShift, subDelay = 0f), true) }
                    Pill("Stats", s.showStats) { applySettings(s.copy(showStats = !s.showStats)) }
                }
            }
            }
        }
    }

    /** What kind of picture a video track is, in plain words: "Dolby Vision profile 8 (HDR10 compatible)", "HDR10", "SDR". */
    private fun hdrKind(f: androidx.media3.common.Format): String {
        val m = (f.sampleMimeType ?: "") + " " + (f.codecs ?: "")
        return when {
            m.contains("dolby-vision", true) || Regex("dv[ha][e1v]|dav1").containsMatchIn(m) -> {
                val p = Regex("dv[ha][e1v]\\.(\\d+)").find(f.codecs ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: Regex("dav1\\.(\\d+)").find(f.codecs ?: "")?.groupValues?.get(1)?.toIntOrNull()
                "Dolby Vision" + (p?.let { " profile $it" + when (it) { 5 -> " (not HDR10 compatible)"; 8 -> " (HDR10 compatible)"; 7 -> " (two layers, HDR10 compatible)"; 4 -> " (SDR compatible)"; 10 -> " (AV1)"; else -> "" } } ?: "")
            }
            f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
            f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
    }

    /** Brightest the picture gets, from HDR10 static metadata (MaxCLL, else the mastering display), else 1000 nits. */
    private fun hdrPeak(f: androidx.media3.common.Format): Float {
        val b = f.colorInfo?.hdrStaticInfo ?: return 1000f
        if (b.size < 25) return 1000f
        fun u16(i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
        val maxCll = u16(21); val master = u16(17)
        return (if (maxCll in 50..10000) maxCll else if (master in 50..10000) master else 1000).toFloat()
    }

    private fun codecName(f: androidx.media3.common.Format): String {
        val c = f.codecs ?: ""
        return when {
            c.startsWith("dav1") || f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_AV1 -> "AV1"
            c.startsWith("dva") || c.startsWith("avc") || f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H264 -> "H.264"
            c.startsWith("dvh") || c.startsWith("hvc") || c.startsWith("hev") || f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H265 -> "HEVC"
            else -> (f.sampleMimeType ?: "video").substringAfter('/').uppercase()
        }
    }

    /** Dolby Vision decoders this device lets apps use. */
    private val appDvDecoders: List<String> by lazy {
        try { android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals("video/dolby-vision", true) } }.map { it.name } } catch (t: Throwable) { emptyList() }
    }

    private val displayLine: String by lazy {
        try {
            val d = display
            val caps = d?.hdrCapabilities
            val types = caps?.supportedHdrTypes?.toList().orEmpty().mapNotNull { when (it) { 1 -> "Dolby Vision"; 2 -> "HDR10"; 3 -> "HLG"; 4 -> "HDR10+"; else -> null } }
            (if (types.isEmpty()) "SDR" + (caps?.desiredMaxLuminance?.takeIf { it > 1f }?.let { ", up to %.0f nits".format(it) } ?: "") else types.joinToString(", ") + (caps?.desiredMaxLuminance?.takeIf { it > 1f }?.let { " up to %.0f nits".format(it) } ?: "")) +
                (if (d?.isWideColorGamut == true) " · wide colour" else "") + " · HDR video is tone mapped by the system"
        } catch (t: Throwable) { "?" }
    }

    // ---- sound: what's coming in, how it's decoded and mixed, and where it goes

    private val mediaAttrs by lazy { android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build() }

    /** Where media sound is going now: the glasses' speakers, wired or USB headphones, Bluetooth... */
    private fun audioOutput(): String = try {
        val devs = if (android.os.Build.VERSION.SDK_INT >= 33) audio.getAudioDevicesForAttributes(mediaAttrs) else emptyList()
        devs.joinToString(", ") { d ->
            when (d.type) {
                android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "the built-in speakers"
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headphones"
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth (${d.productName})"
                android.media.AudioDeviceInfo.TYPE_BLE_HEADSET, android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE (${d.productName})"
                android.media.AudioDeviceInfo.TYPE_HDMI -> "HDMI"
                else -> "device type ${d.type}"
            }
        }.ifEmpty { "unknown" }
    } catch (t: Throwable) { "unknown" }

    private fun fivePointOne() = android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_5POINT1).build()

    /** The system's spatializer (3D sound from surround), and whether it would take 5.1 now. */
    private fun spatializerLine(): String = try {
        val sp = audio.spatializer
        if (!sp.isAvailable) "spatializer: not available for this output"
        else "spatializer: " + (if (sp.isEnabled) "on" else "off in system settings") + (if (sp.immersiveAudioLevel > 0) ", multichannel" else "") +
            " · would take 5.1 here: " + (if (sp.canBeSpatialized(mediaAttrs, fivePointOne())) "yes" else "no")
    } catch (t: Throwable) { "spatializer: ? ($t)" }

    /** The spatializer is there, switched on, and would take 5.1 on the output in use now. */
    private fun spatialOk(): Boolean = try { audio.spatializer.let { sp -> sp.isAvailable && sp.isEnabled && sp.canBeSpatialized(mediaAttrs, fivePointOne()) } } catch (t: Throwable) { false }

    private fun channelsName(n: Int): String = when (n) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> if (n > 0) "$n channels" else "?" }

    private fun audioRows(): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val f = audFmt
        if (f == null) rows.add("Sound" to "no audio track yet")
        else {
            val codec = when (f.sampleMimeType) {
                androidx.media3.common.MimeTypes.AUDIO_AC3 -> "Dolby Digital"; androidx.media3.common.MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus"
                androidx.media3.common.MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus (Atmos)"; androidx.media3.common.MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
                androidx.media3.common.MimeTypes.AUDIO_DTS -> "DTS"; androidx.media3.common.MimeTypes.AUDIO_DTS_HD -> "DTS-HD"; androidx.media3.common.MimeTypes.AUDIO_DTS_X -> "DTS:X"
                androidx.media3.common.MimeTypes.AUDIO_AAC -> "AAC"; androidx.media3.common.MimeTypes.AUDIO_OPUS -> "Opus"; androidx.media3.common.MimeTypes.AUDIO_FLAC -> "FLAC"
                androidx.media3.common.MimeTypes.AUDIO_RAW -> "PCM"; else -> f.sampleMimeType?.substringAfter('/') ?: "?"
            }
            rows.add("Sound" to listOfNotNull(codec, channelsName(f.channelCount), f.sampleRate.takeIf { it > 0 }?.let { "%.1f kHz".format(it / 1000f).replace(".0 ", " ") },
                f.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kb/s" }, f.language?.let { Lang.name(it).ifEmpty { it } }).joinToString(" · "))
            val ff = audDecoder.startsWith("ffmpeg") || audDecoder.startsWith("Ff")
            rows.add("Audio dec" to (audDecoder.ifEmpty { "starting…" } + if (ff) " (the app's own FFmpeg)" else if (audDecoder.isNotEmpty()) " (the system's)" else ""))
            rows.add("Mixing" to when {
                f.channelCount in 1..2 -> "as it comes (${channelsName(f.channelCount)})"
                surroundOut -> "${channelsName(f.channelCount)} sent as surround to the system's spatializer: 3D sound"
                ff -> "${channelsName(f.channelCount)} mixed down to stereo by the app (centre and dialogue kept)"
                else -> "${channelsName(f.channelCount)} mixed down to stereo before output"
            })
        }
        rows.add("Output" to audioOutput() + " · " + spatializerLine())
        return rows
    }

    /**
     * Every 5 s while a file plays: frames shown and dropped, how far ahead the buffer is, and for a file on a share how fast
     * it's coming in and how much of the time the player's reader sat waiting on the network (near 100% = the network is the limit).
     * Written to the log as "isoplayer perf" and to the stats card.
     */
    private fun perfSample(x: ExoPlayer) {
        val c = x.videoDecoderCounters?.also { it.ensureUpdated() }
        val v = longArrayOf(System.nanoTime(), Net.Meter.bytes.get(), Net.Meter.waitNanos.get(), (c?.renderedOutputBufferCount ?: 0).toLong(), (c?.droppedBufferCount ?: 0).toLong())
        val p = perf; perf = v
        if (p[0] == 0L) return
        val dt = (v[0] - p[0]) / 1e9
        val mbs = (v[1] - p[1]) / dt / 1e6; val wait = (v[2] - p[2]) / 1e9 / dt * 100
        val net = Net.isNet(discUri ?: Uri.EMPTY)
        if (net) netLine = "%.1f MB/s from the share · the reader waited on it %.0f%% of the time".format(mbs, wait.coerceAtMost(100.0))
        android.util.Log.i("isoplayer", "perf: %.1f fps shown, %d dropped, buffer %.1f s, %s, playing %b, state %d, renderer %s".format(
            (v[3] - p[3]) / dt, v[4] - p[4], (x.bufferedPosition - x.currentPosition).coerceAtLeast(0) / 1000f,
            if (net) "net %.1f MB/s, waited %.0f%%".format(mbs, wait) else "local", x.isPlaying, x.playbackState, if (gl != null) "app" else "system"))
    }

    /** The file stats: what the file is and what the player is doing with it, one plain line each. */
    private fun fileStats(): List<Pair<String, String>> {
        val f = vidFmt
        val rows = ArrayList<Pair<String, String>>()
        if (f == null) rows.add("File" to "no video track yet") else {
            val kind = hdrKind(f)
            rows.add("File" to listOfNotNull("${f.width}×${f.height}", f.frameRate.takeIf { it > 1f }?.let { "%.3f fps".format(it).trimEnd('0').trimEnd('.') }, codecName(f), (f.bitrate.takeIf { it > 0 } ?: f.averageBitrate.takeIf { it > 0 })?.let { "%.1f Mb/s".format(it / 1e6) }).joinToString(" · "))
            rows.add("HDR" to kind)
            val dv = kind.startsWith("Dolby Vision")
            rows.add("Decoder" to vidDecoder.ifEmpty { "starting…" } + if (dv) (if (appDvDecoders.isEmpty()) " · no Dolby Vision decoder for apps here" else if (vidDecoder in appDvDecoders) " (Dolby Vision)" else if (vidDecoder.isEmpty()) "" else " · plays the base layer (the Dolby Vision decoder, " + appDvDecoders.joinToString() + ", doesn't take this profile)") else "")
            val g = gl
            rows.add("Picture" to when {
                picProblem != null -> picProblem!!
                g != null && g.dv == 1 -> "app renderer · Dolby Vision applied from each frame's metadata (${DvTap.matched} frames) · " + g.dvStatus.ifEmpty { "starting…" }
                g != null -> "app renderer" + (if (fileKey.mode != 0) " · cutout on" else "") + " · ${g.frames} frames" + (if (g.error.isNotEmpty()) " · " + g.error else "") + if (kind != "SDR") " · $kind shown as SDR, not tone mapped" else ""
                kind != "SDR" -> "system renderer · the system tone maps $kind for the display"
                else -> "system renderer"
            })
        }
        exo?.videoDecoderCounters?.let { c -> c.ensureUpdated(); rows.add("Playback" to "%,d frames shown · %,d dropped · %,d skipped".format(c.renderedOutputBufferCount, c.droppedBufferCount, c.skippedOutputBufferCount)) }
        exo?.let { x -> rows.add("Buffer" to "%.1f s ahead".format((x.bufferedPosition - x.currentPosition).coerceAtLeast(0) / 1000f) + (if (Net.isNet(discUri ?: Uri.EMPTY)) " · over the network" + (if (netLine.isNotEmpty()) " · $netLine" else "") else "") + (if (!x.isCurrentMediaItemSeekable) " · seek index not read yet" else "")) }
        rows.add("3D" to fileInfo)
        rows.addAll(audioRows())
        return rows
    }

    @Composable
    private fun StatsBlock() {
        if (fileMode) {
            statTick
            // one line per row, with room between them, and a little more between the picture, sound and screen groups
            Column(Modifier.fillMaxWidth().background(Color(0x66000000), RoundedCornerShape(8.dp)).padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for ((k, v) in fileStats()) {
                    if (k == "Sound" || k == "3D") Spacer(Modifier.height(4.dp))
                    Row {
                        Text(k, Modifier.width(72.dp), fontSize = 11.sp, lineHeight = 15.sp, color = Color(0xFF8E99A6))
                        Text(v, fontSize = 11.sp, lineHeight = 15.sp, color = Color(0xFFD0D6DE))
                    }
                }
                Spacer(Modifier.height(4.dp))
                StatLines("Display: $displayLine\n" + diag.ifBlank { xr.diagnostics() })
            }
            return
        }
        val o = try { JSONObject(stats.ifBlank { "{}" }) } catch (e: Exception) { JSONObject() }
        val ms = o.optDouble("decodeMs", 0.0)
        val head = "%dx%d %s · decode %.1f ms (needs < 41.7)\nshown %d · late %d · stalls %d · errors %d · audio gaps %d\n%s\n%s".format(
            o.optInt("w"), o.optInt("h"), if (o.optBoolean("stereo")) "stereo" else "mono", ms, o.optLong("shown"), o.optLong("dropped"),
            o.optLong("stalls"), o.optLong("errors"), o.optLong("underruns"), if (escalated || settings.decoder == 2) "multi-thread" else "single thread", o.optString("gl"))
        val discAudio = playingTitle?.audio?.getOrNull(audioIdx)?.let { a -> "sound: " + a.label + " · decoded by the app, " + if (surroundOut) "kept as 7.1 surround for the spatializer (3D sound)" else "mixed down to stereo" } ?: "sound: none"
        Column(Modifier.fillMaxWidth().background(Color(0x66000000), RoundedCornerShape(8.dp)).padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            StatLines(head, if (ms > 38) Color(0xFFFF8A80) else Color(0xFFD0D6DE))
            Spacer(Modifier.height(2.dp))
            StatLines(discAudio + "\noutput: " + audioOutput() + " · " + spatializerLine(), Color(0xFFD0D6DE))
            Spacer(Modifier.height(2.dp))
            StatLines(diag.ifBlank { xr.diagnostics() })
        }
    }

    /** Several lines of stats, each on its own with a little space between, instead of one block of text. */
    @Composable
    private fun StatLines(text: String, colour: Color = Color(0xFF8E99A6)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            text.split('\n').filter { it.isNotBlank() }.forEach { Text(it, fontSize = 11.sp, lineHeight = 15.sp, color = colour) }
        }
    }

}
