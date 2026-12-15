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
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.draw.drawBehind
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
private const val VERSION = "0.15.2"

/** Player control styles in menu order: index 1 is the bare timeline, the rest are skins of the strip. */
private val StyleNames = listOf("Console strip", "Timeline") + Skins.drop(1).map { it.name }

/** Plex's colour: the Plex tab, its controls and anything that comes from a Plex server. */
private val PlexAmber = Color(0xFFE5A00D)

/** How far the tile being looked at has lifted (0..1), and where on it the gaze or pointer is (-1..1 each way). */
private class Lift(val amount: Float, val x: Float, val y: Float)
private val LocalLift = staticCompositionLocalOf { Lift(0f, 0f, 0f) }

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
    private var netSel by mutableStateOf<String?>(null)                // the Network tab's sub-tab: null all, else a computer's id
    private var localVol by mutableStateOf<String?>(null)              // the Local tab's sub-tab: null all, "" this headset, else a drive's id
    private var volNames by mutableStateOf(mapOf<String, String>())   // drives seen (their id to their name), kept for when they're unplugged
    private var volsUp by mutableStateOf(setOf<String>())             // the drives plugged in now
    private var volRenames by mutableStateOf(mapOf<String, String>()) // names given to sources by hand (pinch and hold a sub-tab)
    private var renamingVol by mutableStateOf<String?>(null)
    private var treeTitles by mutableStateOf(mapOf<String, String>())  // a folder another app hands over: its own name, as that app gives it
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
    // ---- Plex (Plex.kt): titles from a Plex server sit in the library next to the headset's and the network's
    private var plexReady by mutableStateOf(false)                    // the Plex list kept from last time is read and its names checked
    private var plexTick by mutableStateOf(0)                         // bumped when Plex's list changes
    private var plexBusy by mutableStateOf(false)
    private var plexErr by mutableStateOf<String?>(null)
    private var netDown by mutableStateOf(false)                      // the headset has no network at all
    /** Offline mode: on by hand, or by itself with no network. Only what's on the headset (and downloads) shows and plays. */
    private val offlineNow: Boolean get() = settings.offlineMode || netDown
    private var plexOffline by mutableStateOf(false)                  // the Plex server couldn't be reached on the last sync: the Plex tab shows what's downloaded
    private var plexScanning by mutableStateOf(false)                 // the server is looking through its folders for new files
    private var plexPin by mutableStateOf<Plex.Pin?>(null)             // the code shown while linking an account
    private var plexSection by mutableStateOf("")                     // one Plex library picked on the Plex tab ("" all of them)
    private var plexProbe by mutableStateOf(mapOf<String, String>())   // rating key -> what a look at the file found ("3D MVC", "flat")
    private var progress by mutableStateOf(mapOf<String, Store.Progress>())
    private var addedAt by mutableStateOf(mapOf<String, Long>())      // when each file came into the library (ms; 0 unknown), for Recently added
    private var versionsFor by mutableStateOf<List<Item>?>(null)       // the "which version?" card
    private var probeJob: Job? = null
    private var disc3d by mutableStateOf(mapOf<String, String>())     // disc image -> "3D" or "2D" (read from its playlists; "3D!"/"2D!" set by hand)
    private var fileOptsMap by mutableStateOf(mapOf<String, String>()) // video file -> "<layout>,<swap>", the 3D format picked for it
    private var labelFor by mutableStateOf<List<Item>?>(null)
    private var drawerSections by mutableStateOf(setOf("Picture"))     // the More panel's sections that are unfolded
    private var holdMenu by mutableStateOf<Item?>(null)                // pinch-and-hold on a Continue watching film
    private var showOpen by mutableStateOf<String?>(null)              // the TV show whose page is open (its key)          // the "what is it?" card for titles labelled wrong
    private var plexLeft by mutableStateOf(0)                         // Plex titles still to be looked at for 3D
    // covers: decoded once and kept (the library used to read every cover from disk again each time one arrived)
    private val coverCache = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(64 shl 20) {
        override fun sizeOf(key: String, value: androidx.compose.ui.graphics.ImageBitmap) = value.width * value.height * 2
    }
    private val coverOpts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
    /** A cover from disk at no more than about 640 wide (a disc's own cover can be full size). */
    private fun decodeCover(f: java.io.File): androidx.compose.ui.graphics.ImageBitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, b)
        var sample = 1; while (b.outWidth / (sample * 2) >= 640) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = coverOpts.inPreferredConfig; inSampleSize = sample })?.asImageBitmap()
    }
    private val coverWanted = java.util.Collections.synchronizedSet(HashSet<String>())
    private val coverGate = kotlinx.coroutines.sync.Semaphore(3)

    /** Words to compare: lower case, with the dots, underscores and dashes of file names read as spaces. */
    private val wordBreaks = Regex("[._\\-\\[\\]()]+"); private val hayBreaks = Regex("[._\\-\\[\\]()/]+")
    private fun words(t: String) = t.lowercase().replace(wordBreaks, " ").split(' ').filter { it.isNotBlank() }
    private fun matches(it: Item, q: List<String>): Boolean { val hay = (it.title + " " + it.name + " " + it.dir).lowercase().replace(hayBreaks, " "); return q.all { w -> hay.contains(w) } }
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
    /** The video is a Dolby Vision 3D track folded into plain HEVC (see Fold): the eyes come one after the other. */
    private var vidFold = false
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
    private var perf = LongArray(7); private var netLine = ""
    /** The playing file's size in bytes: 0 not known yet, -1 can't be known (Plex converting it as it plays). */
    private var fileBytes by mutableStateOf(0L)
    private var srcRemote = false; private var playingCopy = false    // the file comes over the network; it's a downloaded copy
    private var cpuMs = 0L; private var loadLine = ""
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
        Plex.load(this, VERSION); Downloads.load(this); watchNetwork(); volNames = store.map("volNames"); volRenames = store.map("volRenames"); refreshVolumes(); watchVolumes(); addedAt = store.map("added").mapValues { it.value.toLongOrNull() ?: 0L }; progress = store.progress(); plexProbe = store.map("plexProbe2"); disc3d = store.map("disc3d"); fileOptsMap = store.map("fileOpts")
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
        // the Plex list kept from last time is read, and every title's 3D, episode and version checks are worked out,
        // off the main thread: on a big library that was most of a second of the app starting
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { Plex.loadTitles() }
            withContext(Dispatchers.Default) { warmNames(Plex.titles.map { t -> Item(Plex.uriOf(t), t.name, null) } + recents.map { r -> Item(r.uri, r.name, r, userDir[r.uri] ?: "") }) }
            plexReady = true; plexTick++
            withContext(Dispatchers.IO) { Downloads.checkPlaces(this@MainActivity) }
            Downloads.halted = offlineNow
            Downloads.start(this@MainActivity)
            if (Plex.linked) plexRefresh(false)
        }
        backfillLengths()
    }

    /** Fills the caches behind the library's 3D, episode and version checks. The first pass over a big library is most of the cost of building it, so this runs off the main thread. */
    private fun warmNames(list: List<Item>) { for (it in list) try { kindFor(it); epOf(it); movieWords(it) } catch (e: Exception) { } }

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
        val type = i.type ?: (if (uri.scheme == "http" || uri.scheme == "https") "" else contentResolver.getType(uri)) ?: ""
        if (uri.scheme == "http" || uri.scheme == "https") {
            if (playingTitle != null) stopPlayback()
            privateView = false; libPath = ""; page = "library"; closeDisc(); message = null
            startFile(uri, nm.ifBlank { "Video" }, recents.firstOrNull { it.uri == uri.toString() })
            onceUri = if (settings.keepOpened) null else uri.toString()
            return
        }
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

    override fun onStart() { super.onStart(); xr.watchTracking(true); if (playingTitle == null) xr.revealWindow() }

    override fun onStop() {
        super.onStop()
        xr.watchTracking(false)
        if (upNext != null) { upNextJob?.cancel(); upNext = null; upNextDeclined = true }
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
        when (zone) { 0 -> { togglePlay(); xr.flash(if (isPlaying) 0 else 1, 0) }; -1 -> { seekTo(positionMs - settings.seekTap * 1000L); xr.flash(2, -1) }; else -> { seekTo(positionMs + settings.seekTap * 1000L); xr.flash(3, 1) } }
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
        if (Plex.isPlex(uri)) return Plex.nameOf(uri)
        if (uri.scheme == "http" || uri.scheme == "https") return Uri.decode(uri.lastPathSegment ?: "")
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
        // a file from another app (Paragon for a drive, say) can be slow to answer while it's busy: never on the main thread
        if (uri.scheme == "content") {
            busy = true
            lifecycleScope.launch {
                val (nm, mime) = withContext(Dispatchers.IO) { displayName(uri) to (try { contentResolver.getType(uri) } catch (e: Exception) { null } ?: "") }
                busy = false
                openNamed(uri, nm, mime, resume, autoPlay)
            }
            return
        }
        openNamed(uri, displayName(uri), "", resume, autoPlay)
    }

    private fun openNamed(uri: Uri, nm: String, mime: String, resume: Store.Recent?, autoPlay: Boolean) {
        if (Plex.isPlex(uri)) { closeDisc(); message = null; startPlex(uri, nm, resume); return }
        // a share file copied to the headset plays from the copy (it's still the share's entry: resume points and all)
        val copy = if (Net.isNet(uri)) Downloads.localUri(uri.toString()) else null
        if (Net.isNet(uri) && copy == null && offlineNow) { message = "You're offline, and this one isn't on the headset. Downloaded titles play."; return }
        if (!nm.endsWith(".iso", true) && (store.isVideo(nm) || (!Net.isNet(uri) && mime.startsWith("video/")))) { closeDisc(); message = null; startFile(uri, nm, resume, copy ?: uri); return }
        closeDisc()
        busy = true; message = null; page = "library"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
                    val pfd = try { openFd(copy ?: uri) } catch (e: Exception) { return@withContext if (Net.isNet(uri)) "Couldn't open that over the network: " + Net.plain(e) else if (e is java.io.FileNotFoundException) "Can't find that disc image any more. It may have been moved, renamed or deleted, or its drive isn't connected." else "Could not open that file." } ?: return@withContext "Could not open that file."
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
                noteDisc3d(uri.toString(), result)
                val file = displayName(uri)
                fileName = file
                disc = result; discUri = uri
                discName = if (result.name.isNotBlank() && result.name.any { it.isLowerCase() }) result.name else file.ifBlank { result.name.ifBlank { "Disc image" } }
                val r = resume ?: store.place(uri.toString())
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
        val dates = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val seeding = addedAt.isEmpty()
        lifecycleScope.launch {
            scanned = withContext(Dispatchers.IO) {
                val out = ArrayList<Pair<String, String>>()
                for (f in list) try {
                    val tree = Uri.parse(f)
                    fun walk(docId: String, depth: Int, rel: String) {
                        while (playingTitle != null) Thread.sleep(1000)
                        val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
                        contentResolver.query(kids, arrayOf("document_id", "_display_name", "mime_type", "last_modified"), null, null, null)?.use { c ->
                            while (c.moveToNext() && out.size < 800) {
                                val id = c.getString(0); val name = c.getString(1) ?: ""; val mime = c.getString(2)
                                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) { if (depth < 5) walk(id, depth + 1, "$rel/$name") }
                                else if (name.endsWith(".iso", true) || store.isVideo(name)) {
                                    val u = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
                                    out.add(u to name); c.getLong(3).let { t -> if (t > 0) dates[u] = t }; if (f in priv) fromPriv.add(u); if (f in keep) dirs[u] = rel else if (f in group) dirs[u] = folderLabel(f)
                                }
                            }
                        }
                    }
                    walk(android.provider.DocumentsContract.getTreeDocumentId(tree), 0, folderLabel(f))
                } catch (e: Exception) { }
                warmNames(out.map { (u, n) -> Item(u, n, null, userDir[u] ?: dirs[u] ?: "") })
                out
            }
            scanDirs = dirs.toMap()
            refreshVolumes()
            noteAdded(scanned.map { it.first }, dates, seeding, false)
            // network sources are slower, so local files show first and the network ones are added as they answer
            val srcs = if (offlineNow) emptyList() else Net.sources
            if (srcs.isNotEmpty()) {
                netBusy = true
                val found = withContext(Dispatchers.IO) {
                    srcs.flatMap { s -> Net.scan(s, { n -> n.endsWith(".iso", true) || store.isVideo(n) }, dates = dates).also { l -> if (s.key in priv) l.forEach { fromPriv.add(it.first) } }
                        .map { t -> if (s.key in group && !s.file) Triple(t.first, t.second, s.leaf) else t } }
                }
                scanned = (scanned + found.map { it.first to it.second }).distinctBy { it.first }
                scanDirs = scanDirs + found.filter { it.third.isNotEmpty() }.associate { it.first to it.third }
                noteAdded(found.map { it.first }, dates, seeding, true)
                netBusy = false
            }
            // what turns up in a folder added from the private shelf goes onto the shelf, once; moving a title back sticks
            val seen = store.set("privSeen"); val fresh = fromPriv.toSet() - seen
            if (fresh.isNotEmpty()) { shelf = shelf + fresh; store.putSet("private", shelf); store.putSet("privSeen", seen + fresh) }
            fetchCovers()
        }
    }

    /**
     * Notes when files first turned up, for Recently added. The very first time (nothing noted yet) each gets its own date,
     * so a library that was already there keeps a sensible order; after that a new file is new as of now, except on a share,
     * where the date it was made there is when it was added.
     */
    private fun noteAdded(uris: List<String>, dates: Map<String, Long>, seeding: Boolean, net: Boolean) {
        val old = addedAt; val now = System.currentTimeMillis()
        val new = uris.filter { it !in old }.distinct()
        if (new.isEmpty()) return
        addedAt = old + new.associateWith { u -> val d = dates[u]?.takeIf { it in 1..now } ?: 0L; if (seeding) d else if (net && d > 0) d else now }
        store.putMap("added", addedAt.mapValues { it.value.toString() })
    }

    /** Fills in missing thumbnails in the background: the cover a disc carries, or a frame from somewhere in a video. */
    private fun fetchCovers() {
        thumbJob?.cancel()
        val list = (scanned + recents.map { it.uri to it.name }).filter { !Plex.isPlex(it.first) && !(offlineNow && Net.isNet(it.first)) }.distinctBy { it.first }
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
                // disc images: read once for whether they're 3D (the cover comes with it)
                if (name.endsWith(".iso", true) && u !in disc3d) {
                    val d = try { readDisc(Uri.parse(u), out, tmp) } catch (t: Throwable) { null }
                    withContext(Dispatchers.Main) { if (d != null) noteDisc3d(u, d) else { disc3d = disc3d + (u to "?"); store.putMap("disc3d", disc3d) }; if (out.exists()) coverTick++ }
                    if (d == null && !out.exists()) try { none.createNewFile() } catch (e: Exception) { }
                    continue
                }
                if (out.exists() || none.exists()) continue
                val ok = try { if (name.endsWith(".iso", true)) discCover(Uri.parse(u), out, tmp) else frameCover(Uri.parse(u), name, out) } catch (t: Throwable) { false }
                if (ok) withContext(Dispatchers.Main) { coverTick++ } else try { none.createNewFile() } catch (e: Exception) { }
            }
        }
    }

    private fun noteDisc3d(u: String, d: Disc) {
        val v = if (d.titles.getOrNull(d.main)?.is3D == true || d.titles.any { it.is3D && it.durationMs > 40 * 60_000 }) "3D" else "2D"
        if (disc3d[u]?.endsWith("!") == true) return
        if (disc3d[u] != v) { disc3d = disc3d + (u to v); store.putMap("disc3d", disc3d) }
    }

    /** Opens a disc image once to see whether its film is 3D (MVC), and takes its cover while it's open. */
    private fun readDisc(uri: Uri, out: java.io.File, tmp: java.io.File): Disc? {
        val pfd = openFd(uri) ?: return null
        val h = Native.create()
        try {
            if (!Native.open(h, pfd.detachFd(), tmp.absolutePath)) return null
            if (!out.exists()) try { Native.cover(h)?.let { out.writeBytes(it) } } catch (e: Exception) { }
            return parseDisc(Native.describe(h))
        } finally { Native.destroy(h) }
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

    // ---- Plex

    /** Reads the libraries and their titles again (and the server list with [all]), then brings in Plex's resume points. */
    private var plexAgain = false
    private fun plexRefresh(all: Boolean = true) {
        if (!Plex.linked || offlineNow) return
        if (plexBusy) { plexAgain = true; return }
        plexBusy = true; plexErr = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (all || Plex.servers.isEmpty()) Plex.refreshServers()
                    if (Plex.server != null) {
                        Plex.connect()
                        val pr = progress
                        Plex.settle { u -> pr[u]?.let { Triple(it.pos, it.dur, it.watched) } }   // watched offline: tell the server first
                        Plex.refreshSections(); Plex.refreshTitles()
                    }
                }
                plexOffline = false
                mergePlexProgress()
                Downloads.start(this@MainActivity)        // a download that was waiting for the server can carry on
            } catch (e: Exception) {
                plexOffline = e is Plex.Unreachable || e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException
                plexErr = if (plexOffline) "Can't reach the Plex server" + (if (Downloads.list.any { it.done }) " · showing what's downloaded" else "") else e.message ?: e.javaClass.simpleName
            }
            plexBusy = false; plexTick++
            fetchCovers(); probePlex()
            if (plexAgain) { plexAgain = false; plexRefresh(false) }
        }
    }

    // ---- offline mode

    /** Offline mode comes on by itself when the headset loses its network, and goes off when it's back. */
    private fun watchNetwork() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        netDown = cm.activeNetwork == null
        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: android.net.Network) { runOnUiThread {
                if (netDown) { netDown = false; offlineChanged() }
                else if (!offlineNow) { if (plexOffline && Plex.linked) plexRefresh(false); Downloads.start(this@MainActivity) }
            } }
            override fun onLost(n: android.net.Network) {
                lifecycleScope.launch { delay(1500); if (cm.activeNetwork == null && !netDown) { netDown = true; offlineChanged() } }
            }
        })
    }

    /** After offline mode turns on or off: downloads wait or carry on, and Plex syncs again once it's back. */
    private fun offlineChanged() {
        Downloads.halted = offlineNow
        plexTick++
        if (!offlineNow) {
            Downloads.start(this)
            if (Plex.linked) plexRefresh(false)
        }
    }

    // ---- downloads (Downloads.kt and DownloadService.kt do the work)

    /** Plex titles and files on a share can be downloaded to the headset. */
    private fun downloadable(uri: String) = Plex.isPlex(uri) || Net.isNet(uri)

    /** Queues Plex titles and share files for the headset (or the drive picked in Settings › Downloads), and says so. */
    private fun download(list: List<Item>) {
        if (offlineNow) { message = "Offline mode is on. Turn it off in Settings to download."; return }
        val dls = list.filter { downloadable(it.uri) }.mapNotNull { it ->
            if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri)?.let { t -> Downloads.forPlex(it.uri, t) }
            else { val e = epOf(it); Downloads.forShare(it.uri, it.name, it.title, e?.show, e?.season ?: 0) }
        }
        if (dls.isEmpty()) return
        val size = dls.filter { Downloads.of(it.uri) == null }.sumOf { it.size }
        lifecycleScope.launch {
            val free = withContext(Dispatchers.IO) { Downloads.checkPlaces(this@MainActivity); Downloads.freeBytes(this@MainActivity) }
            val where = (listOf(Downloads.Place("", "", "")) + Downloads.places).firstOrNull { it.id == Downloads.target }?.let { placeLabel(it) } ?: Downloads.placeName(Downloads.target)
            if (!Downloads.isUp(Downloads.target)) { message = "$where isn't connected. Plug it in, or pick another place in Settings › Downloads."; return@launch }
            if (size > free - (1L shl 30)) { message = "Not enough space on $where: that's %.1f GB and %.1f GB is free.".format(size / 1e9, free / 1e9); return@launch }
            val n = Downloads.add(this@MainActivity, dls)
            if (n > 0) note("Downloading " + (if (n == 1) "1 title" else "$n titles") + " to $where · Settings › Downloads")
        }
    }

    /** "35.2 MB/s" (and Mbit/s, the way internet speeds are quoted) */
    private fun speed(bytesPerSec: Long) = "%.1f MB/s (%d Mbit/s)".format(bytesPerSec / 1e6, (bytesPerSec * 8 / 1_000_000))
    private fun timeLeft(sec: Long) = when { sec < 60 -> "under a minute left"; sec < 3600 -> "${sec / 60} min left"; else -> "${sec / 3600} h ${sec % 3600 / 60} min left" }

    /** How far the system rounds the window's corners (read from the window once the 3D space is up). */
    private var winCorner by mutableStateOf(0.dp)
    private var speedLine by mutableStateOf("")
    private var speedNote by mutableStateOf("")
    private var speedRunning by mutableStateOf(false)

    /** Settings → Network: test the internet's speed, and say what that's enough to stream. */
    @Composable
    private fun SpeedTestRow() {
        Text("Internet speed", fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
        Text("Takes about 10 seconds. Shares and Plex at home don't use the internet.", color = dim, fontSize = 13.sp)
        Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(if (speedRunning) "Testing…" else if (speedLine.isEmpty()) "Test speed" else "Test again") { if (!speedRunning) runSpeedTest() }
            if (speedLine.isNotEmpty()) Text(speedLine, fontSize = 14.sp)
        }
        if (speedNote.isNotEmpty()) Text(speedNote, color = dim, fontSize = 13.sp)
    }

    private fun runSpeedTest() {
        speedRunning = true; speedLine = "starting…"; speedNote = ""
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try { SpeedTest.run { m -> lifecycleScope.launch { if (speedRunning) speedLine = "%.0f Mbit/s so far".format(m) } } } catch (e: Exception) { null }
            }
            speedRunning = false
            if (r == null || r.mbps < 0.1) { speedLine = "Couldn't reach the speed test"; speedNote = if (offlineNow) "Offline mode is on, or there's no network." else "Is the headset online?"; return@launch }
            speedLine = "%.0f Mbit/s down (%.1f MB/s)".format(r.mbps, r.mbps / 8) + if (r.pingMs >= 0) " · ${r.pingMs} ms ping" else ""
            speedNote = "Enough for " + SpeedTest.enoughFor(r.mbps) + "."
        }
    }

    /** "33.4 GB" or "812 MB", and the exact bytes for the curious */
    private fun sizeText(b: Long) = gb(b) + " (%,d bytes)".format(b)

    private fun gb(b: Long) = if (b >= 1e9) "%.1f GB".format(b / 1e9) else "%d MB".format(b / 1_000_000)

    /** "3 on the headset, 41.2 GB · 1 downloading" */
    private fun downloadsLine(): String {
        val l = Downloads.list; val done = l.count { it.done }; val going = l.count { it.active }
        if (l.isEmpty()) return "Download from Plex or copy from a share, to watch with no network"
        return listOfNotNull(if (done > 0) "$done downloaded, ${gb(Downloads.usedBytes())}" else null, if (going > 0) "$going downloading" else null,
            l.count { it.state == "paused" }.takeIf { it > 0 }?.let { "$it paused" }).joinToString(" · ")
    }

    /**
     * In the library's header while anything is downloading: how far the current round of downloads has got, as a share of
     * its bytes and as files done of files, with a thin bar under it. Tapping it opens Downloads.
     */
    @Composable
    private fun DownloadsChip() {
        val l = Downloads.list
        val open = l.filter { it.active }
        if (open.isEmpty()) return
        // this round: what's still to come, and what finished since the oldest of those was asked for
        val from = open.minOf { it.at }
        val round = l.filter { it.active || (it.done && it.at >= from) }
        val total = round.sumOf { it.size.coerceAtLeast(0) }
        val got = round.sumOf { if (it.done) it.size.coerceAtLeast(0) else it.got.coerceAtMost(it.size.coerceAtLeast(it.got)) }
        val frac = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else 0f
        val going = open.any { it.state == "going" }
        val done = round.count { it.done }
        val label = (if (going) "${(frac * 100).toInt()}%" else "Waiting") + " · $done/${round.size}"
        Column(Modifier.clip(RoundedCornerShape(10.dp)).clickable { page = "downloads" }.background(PlexAmber.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.download, "Downloads", Modifier.size(16.dp), tint = PlexAmber)
                Spacer(Modifier.width(5.dp))
                Text(label, fontSize = 13.sp, maxLines = 1, softWrap = false)
            }
            Spacer(Modifier.height(4.dp))
            Box(Modifier.width(78.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac.coerceAtLeast(0.02f)).background(PlexAmber))
            }
        }
    }

    /** A folder in Settings: its name, where it is underneath (wrapping, never cut off), its two choices and Remove. */
    @Composable
    private fun FolderRow(name: String, where: String, keep: Boolean, group: Boolean, onKeep: (() -> Unit)?, onGroup: (() -> Unit)?, onRemove: () -> Unit) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.folder, null, Modifier.size(20.dp), tint = dim); Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (where.isNotBlank()) Text(where, color = dim, fontSize = 12.sp)
                }
                TextButton(onClick = onRemove) { Text("Remove") }
            }
            if (onKeep != null && onGroup != null) Row(Modifier.padding(start = 30.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill("Keep folder structure", keep) { onKeep() }
                Pill("Keep main folder only", group) { onGroup() }
            }
        }
    }

    /** A download place's name: its drive's own name in the app when it's been renamed. */
    private fun placeLabel(pl: Downloads.Place): String {
        if (pl.id.isEmpty()) return volName("")
        val v = try { val t = Uri.parse(pl.tree); volOf(android.provider.DocumentsContract.buildDocumentUriUsingTree(t, android.provider.DocumentsContract.getTreeDocumentId(t)).toString()) } catch (e: Exception) { return pl.label }
        val r = volRenames[v]?.takeIf { it.isNotBlank() } ?: return pl.label
        return r + (pl.label.substringAfter(" › ", "").takeIf { it.isNotBlank() }?.let { " › $it" } ?: "")
    }

    /** Every download, by where it is: how much room each drive has, where new ones go, the quality, and each one's state. */
    @Composable
    private fun DownloadsPage() {
        val l = Downloads.list
        val places = listOf(Downloads.Place("", "This headset", "")) + Downloads.places
        var spaces by remember { mutableStateOf(mapOf<String, Pair<Long, Long>>()) }
        val doneCount = l.count { it.done }
        LaunchedEffect(places.size, doneCount) {
            while (true) {
                spaces = withContext(Dispatchers.IO) {
                    Downloads.checkPlaces(this@MainActivity)
                    places.mapNotNull { pl -> Downloads.space(this@MainActivity, pl.id)?.let { pl.id to it } }.toMap()
                }
                delay(10_000)
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) Downloads.chooseTarget(Downloads.addPlace(this@MainActivity, u).id) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(28.dp)) {
            item(key = "head") {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBtn(Ic.back, "Back to Settings", below = true) { page = "settings" }
                        Spacer(Modifier.width(14.dp)); Text("Settings  ›  ", fontSize = 24.sp, color = dim); Text("Downloads", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Text("Films and episodes from Plex, and files from your shares, kept on the headset (or a drive plugged into it) to watch with no network. " +
                        "They stay where they are in the library and play from the copy; where you stop and what you've watched go back to Plex the next time it can be reached. " +
                        "They're in an ISO Player folder (on the headset: Movies/ISO Player), named the way media apps expect, with Plex's subtitle files beside them.",
                        color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))

                    Text("Room", fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp))
                    places.forEach { pl -> SpaceBar(pl, spaces[pl.id]) }
                    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(PlexAmber, CircleShape)); Text("  downloads    ", color = dim, fontSize = 12.sp)
                        Box(Modifier.size(8.dp).background(LocalContentColor.current.copy(alpha = 0.35f), CircleShape)); Text("  everything else    ", color = dim, fontSize = 12.sp)
                        Box(Modifier.size(8.dp).border(1.dp, LocalContentColor.current.copy(alpha = 0.3f), CircleShape)); Text("  free", color = dim, fontSize = 12.sp)
                    }

                    Text("Save new downloads to", fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp))
                    FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        places.forEach { pl ->
                            val up = Downloads.isUp(pl.id)
                            Pill(placeLabel(pl) + if (!up) " (not connected)" else "", Downloads.target == pl.id) { if (up) Downloads.chooseTarget(pl.id) else note("Plug in ${placeLabel(pl)} first") }
                        }
                        Pill("Add a drive or folder…") { picker.launch(null) }
                    }
                    Text("Pick a folder on an SSD or a card to keep downloads there. What's on a drive that isn't plugged in stays listed here, and plays again once it's back.",
                        color = dim, fontSize = 12.sp)

                    Text("Quality for Plex downloads", fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp))
                    Row(Modifier.padding(vertical = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Plex.qualities.forEach { (n, k) -> AmberPill(n, Downloads.kbps == k) { Downloads.chooseQuality(k) } }
                    }
                    Text(if (Downloads.kbps == 0) "The file exactly as it is on the server: 3D stays 3D, the sound stays as it is."
                        else "Plex converts each one to a smaller file. A converted picture has one eye, so Blu-ray 3D (MVC) and MV-HEVC 3D come out 2D; side-by-side and over-under files keep both eyes, since they're in one picture. Dolby Vision comes as its base layer. A converted download starts over if it's interrupted. Files from shares are always copied as they are.",
                        color = dim, fontSize = 12.sp)
                    Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(1.dp).background(LocalContentColor.current.copy(alpha = 0.12f)))
                    if (l.isEmpty()) Text("Nothing downloaded yet. Pinch and hold a Plex film, an episode or a file from a share and pick Download, select a few and tap Download, or open a show and download a season.",
                        color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                }
            }
            val q = Downloads.queue()
            if (q.isNotEmpty()) item(key = "h:queue") {
                Text("Up next · " + (if (q.size == 1) "1 title" else "${q.size} titles") + " · one at a time, top first",
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
            }
            items(q, key = { "q:" + it.uri }) { d ->
                val i = q.indexOf(d)
                DownloadRow(d, Downloads.isUp(d.place), places.firstOrNull { it.id == d.place }) {
                    if (i > 0) IconBtn(Ic.sortUp, "Sooner", 30.dp) { Downloads.move(this@MainActivity, d.uri, true) }
                    if (i < q.size - 1) IconBtn(Ic.sortDown, "Later", 30.dp) { Downloads.move(this@MainActivity, d.uri, false) }
                }
            }
            if (l.any { it.done }) item(key = "sort") {
                val k = Downloads.sort; val up = Downloads.sortUp
                val order = when (k) { 1 -> if (up) "Z to A" else "A to Z"; 2 -> if (up) "Smallest first" else "Biggest first"; else -> if (up) "Oldest first" else "Newest first" }
                Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Downloaded · sort", color = dim, fontSize = 13.sp, modifier = Modifier.padding(end = 4.dp))
                    listOf("Recently added", "Name", "Size").forEachIndexed { i, n -> Pill(n, k == i) { Downloads.chooseSort(i, false) } }
                    Spacer(Modifier.width(4.dp))
                    IconBtn(if (up) Ic.sortUp else Ic.sortDown, order, 34.dp) { Downloads.chooseSort(k, !up) }
                    Text(order, color = dim, fontSize = 13.sp)
                }
            }
            for (pl in places) {
                val mine = Downloads.sorted(l.filter { it.place == pl.id && it.done })
                if (mine.isEmpty()) continue
                val up = Downloads.isUp(pl.id)
                item(key = "h:" + pl.id) {
                    Text(placeLabel(pl) + (if (!up) " · not connected" else "") + " · " + (if (mine.size == 1) "1 title" else "${mine.size} titles") + " · " + gb(Downloads.usedBytes(pl.id)),
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (up) LocalContentColor.current else dim, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                }
                items(mine, key = { "d:" + it.uri }) { d -> DownloadRow(d, up, pl) { } }
            }
        }
    }

    /** One download: its cover, name, how far along or where it's kept, and its buttons; [order] adds the queue arrows. */
    @Composable
    private fun DownloadRow(d: Downloads.Dl, up: Boolean, pl: Downloads.Place?, order: @Composable RowScope.() -> Unit) {
                    val where = pl?.let { placeLabel(it) } ?: "its drive"
                    // a finished one that's reachable plays from here: pinch its picture or name, or Play
                    val canPlay = d.done && up
                    val playIt = { playItem(Item(d.uri, d.file.ifBlank { d.name }, recents.firstOrNull { it.uri == d.uri }, title = d.name)) }
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).alpha(if (up) 1f else 0.55f), verticalAlignment = Alignment.CenterVertically) {
                      Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(enabled = canPlay) { playIt() }, verticalAlignment = Alignment.CenterVertically) {
                        Cover(d.uri, d.name, Modifier.width(112.dp).height(63.dp), lift = false)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(d.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(when {
                                d.done -> gb(d.size) + (if (d.fromShare) " · from a share" else if (d.kbps > 0) " · converted" else "") + (if (d.subs.isNotEmpty()) " · subtitles" else "") + if (up) "" else " · plug in $where to play it"
                                d.state == "paused" -> "Paused · ${gb(d.got)} of ${gb(d.size)}"
                                d.state == "queued" -> "Waiting its turn" + if (d.size > 0) " · ${gb(d.size)}" else ""
                                d.state == "going" -> (if (d.size > 0) "${(d.fraction * 100).toInt()}% · ${gb(d.got)} of ${gb(d.size)}" else gb(d.got)) +
                                    Downloads.rate.takeIf { it > 0 }?.let { r -> " · " + speed(r) + (if (d.size > d.got && d.kbps == 0) " · " + timeLeft((d.size - d.got) / r.coerceAtLeast(1)) else "") }.orEmpty() +
                                    if (d.kbps > 0) " · Plex is converting" else ""
                                else -> d.err.ifBlank { "Stopped" } + " · ${gb(d.got)} of ${gb(d.size)}"
                            }, color = if (d.state == "failed") Color(0xFFFF8A80) else dim, fontSize = 13.sp)
                            if (!d.done) Box(Modifier.padding(top = 5.dp).fillMaxWidth(0.9f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(LocalContentColor.current.copy(alpha = 0.12f))) {
                                Box(Modifier.fillMaxHeight().fillMaxWidth(d.fraction.coerceAtLeast(0.01f)).background(PlexAmber))
                            }
                        }
                      }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            order()
                            when {
                                d.done -> if (canPlay) Pill("Play") { playIt() }
                                d.state == "paused" || d.state == "failed" || d.state == "waiting" -> Pill(if (d.state == "paused") "Carry on" else "Try again") { Downloads.resume(this@MainActivity, d.uri) }
                                else -> Pill("Pause") { Downloads.pause(d.uri) }
                            }
                            Pill(if (d.done) "Remove" else "Cancel") { Downloads.remove(this@MainActivity, d.uri) }
                        }
                    }
    }

    /** One drive's room as a thin bar: downloads, everything else, and what's free. */
    @Composable
    private fun SpaceBar(pl: Downloads.Place, sp: Pair<Long, Long>?) {
        val up = Downloads.isUp(pl.id); val mine = Downloads.usedBytes(pl.id)
        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(placeLabel(pl), fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(when {
                    sp != null -> "${gb(mine)} downloads · ${gb((sp.first - sp.second - mine).coerceAtLeast(0))} else · ${gb(sp.second)} free of ${gb(sp.first)}"
                    !up -> "not connected" + if (mine > 0) " · ${gb(mine)} of downloads on it" else ""
                    else -> "…"
                }, color = dim, fontSize = 12.sp)
                if (pl.id.isNotEmpty() && Downloads.list.none { it.place == pl.id })
                    Text("Forget", Modifier.padding(start = 8.dp).clip(RoundedCornerShape(6.dp)).clickable { Downloads.removePlace(this@MainActivity, pl.id) }.padding(horizontal = 6.dp, vertical = 2.dp), color = skin.fill, fontSize = 12.sp)
            }
            Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(LocalContentColor.current.copy(alpha = 0.08f))) {
                if (sp != null && sp.first > 0) Row(Modifier.fillMaxSize()) {
                    val a = (mine.toFloat() / sp.first).coerceIn(0f, 1f)
                    val b = ((sp.first - sp.second - mine).toFloat() / sp.first).coerceIn(0f, 1f - a)
                    if (mine > 0) Box(Modifier.fillMaxHeight().weight(maxOf(a, 0.006f)).background(PlexAmber))
                    if (b > 0f) Box(Modifier.fillMaxHeight().weight(b).background(LocalContentColor.current.copy(alpha = 0.35f)))
                    val rest = 1f - maxOf(a, if (mine > 0) 0.006f else 0f) - b
                    if (rest > 0.0001f) Spacer(Modifier.weight(rest))
                }
            }
        }
    }

    /** Asks the Plex server to look for new files in the picked libraries, then syncs what it found. */
    private fun plexScan() {
        if (plexBusy || plexScanning) return
        plexScanning = true; plexErr = null
        lifecycleScope.launch {
            val done = try { withContext(Dispatchers.IO) { Plex.scanPicked() } } catch (e: Exception) { plexErr = e.message ?: e.javaClass.simpleName; null }
            plexScanning = false
            if (done != null) plexRefresh(false)
            if (done == false) plexErr = "Plex is still looking through a big library; tap Sync now again in a bit for the rest."
        }
    }

    /** Plex's resume points and watched marks come in where they are newer than the ones kept here. */
    private fun mergePlexProgress() {
        if (!Plex.sync) return
        val m = progress.toMutableMap()
        for (t in Plex.titles) {
            val u = Plex.uriOf(t); val mine = m[u]; val at = t.lastViewedAt * 1000
            if (at <= 0 || (mine != null && mine.at >= at)) continue
            m[u] = Store.Progress(t.viewOffset, t.durationMs, at, t.viewCount > 0 && t.viewOffset == 0L)
        }
        progress = m; store.putProgress(m)
    }

    /** Watched, or not (which also takes a film off Continue watching); Plex films are marked on the server too. */
    private fun markWatched(items: List<Item>, watched: Boolean) {
        var m = progress
        for (it in items) {
            m = m + (it.uri to Store.Progress(0, m[it.uri]?.dur ?: 0, System.currentTimeMillis(), watched))
            if (Plex.isPlex(it.uri) && Plex.sync) { val u = it.uri; lifecycleScope.launch(Dispatchers.IO) { if (watched) Plex.scrobble(u) else Plex.unscrobble(u) } }
        }
        progress = m; store.putProgress(m)
    }

    private fun saveProgress(uri: String, pos: Long, dur: Long, watched: Boolean) {
        val m = progress + (uri to Store.Progress(pos, dur, System.currentTimeMillis(), watched))
        progress = m; store.putProgress(m)
    }

    /**
     * Plex doesn't know which films are 3D, and a MakeMKV rip is often just "Film (2013).mkv". So each Plex title whose name,
     * edition and labels say nothing gets one quick look at the start of its file (half a megabyte), once, and the answer is kept.
     */
    private fun probePlex() {
        if (probeJob?.isActive == true) return
        val todo = Plex.titles.filter { !it.isEpisode && it.clueKind == 3 && probeKey(it) !in plexProbe }
        plexLeft = todo.size
        if (todo.isEmpty()) return
        probeJob = lifecycleScope.launch(Dispatchers.IO) {
            val found = java.util.concurrent.ConcurrentHashMap<String, String>()
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            var flushed = System.currentTimeMillis()
            // results go to the library a batch at a time, so it redraws every few seconds rather than once per film
            suspend fun flush() {
                val add = HashMap(found); found.keys.removeAll(add.keys)
                if (add.isNotEmpty()) withContext(Dispatchers.Main) { plexProbe = plexProbe + add; store.putMap("plexProbe2", plexProbe); plexLeft = (plexLeft - add.size).coerceAtLeast(0) }
            }
            kotlinx.coroutines.coroutineScope {
                for (t in todo) {
                    while (playingTitle != null) delay(2000)
                    gate.acquire()
                    launch { try { Plex.playUrl(Plex.uriOf(t))?.let { u -> found[probeKey(t)] = Plex.probe(u.toString()) } } catch (e: Exception) { } finally { gate.release() } }
                    if (System.currentTimeMillis() - flushed > 2500) { flush(); flushed = System.currentTimeMillis() }
                }
            }
            flush()
            withContext(Dispatchers.Main) { plexLeft = 0 }
        }
    }

    /** A Plex cover, fetched when its tile first shows (not the whole library's at once), three at a time. */
    private fun wantPlexCover(u: String) {
        if (!coverWanted.add(u)) return
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = coverGate.withPermitCompat {
                val out = store.coverFile(u)
                try { Plex.coverUrl(u)?.let { url -> val b = Plex.fetch(url); if (b.size > 256) { out.writeBytes(b); true } else false } ?: false } catch (t: Throwable) { false }
            }
            if (ok) withContext(Dispatchers.Main) { coverTick++ } else coverWanted.remove(u)
        }
    }
    private suspend fun <T> kotlinx.coroutines.sync.Semaphore.withPermitCompat(f: suspend () -> T): T { acquire(); try { return f() } finally { release() } }

    /** Gets a code from plex.tv and waits, until it runs out (15 minutes), for it to be typed in at plex.tv/link. */
    private fun linkPlex() {
        plexErr = null
        lifecycleScope.launch {
            val pin = try { withContext(Dispatchers.IO) { Plex.startPin() } } catch (e: Exception) { plexErr = "Couldn't reach plex.tv (" + (e.message ?: e.javaClass.simpleName) + ")"; return@launch }
            plexPin = pin
            val until = System.currentTimeMillis() + pin.expiresIn * 1000L
            while (plexPin === pin && System.currentTimeMillis() < until) {
                delay(2000)
                val ok = try { withContext(Dispatchers.IO) { Plex.checkPin(pin) } } catch (e: Exception) { false }
                if (ok) { plexPin = null; plexTick++; plexRefresh(true); return@launch }
            }
            if (plexPin === pin) plexPin = null
        }
    }

    private fun startPlex(uri: Uri, name: String, resume: Store.Recent?, forceConvert: Boolean = false, startAt: Long? = null) {
        busy = true
        lifecycleScope.launch {
            val u = uri.toString()
            val at = startAt ?: if (settings.alwaysResume) resume?.positionMs ?: 0L else 0L
            var conv = false; var kbps = 0
            val local = withContext(Dispatchers.IO) { Downloads.localUri(u)?.takeIf { l -> Downloads.lengthOf(this@MainActivity, l) > 0 } }
            val src = if (local != null) local else if (offlineNow) null else withContext(Dispatchers.IO) {
                val orig = Plex.playUrl(u)
                val q = Plex.qualities.getOrNull(Plex.awayQuality)?.second ?: 0
                if (orig != null && (forceConvert || (!Plex.atHome && q > 0))) { kbps = if (forceConvert) 0 else q; Plex.convertUrl(u, at, kbps)?.also { conv = true } ?: orig } else orig
            }
            busy = false
            if (src == null && offlineNow) { message = "You're offline, and this one isn't downloaded. Downloaded titles play."; return@launch }
            if (src == null) { message = "Couldn't reach the Plex server" + (Plex.server?.let { " (${it.name})" } ?: "") + ". Is it on, and on this network?" + (if (Downloads.list.any { it.done }) " Downloaded titles still play." else ""); return@launch }
            convKbps = kbps; convOffset = if (conv) at else 0L
            startFile(uri, name, if (conv) (resume?.copy(positionMs = 0) ?: resume) else resume, src)
            if (conv) note(if (forceConvert) "The original won't play here, so Plex is converting it (in 2D)" else "Plex is converting this to ${Plex.qualities[Plex.awayQuality].first} while you're away")
            launch(Dispatchers.IO) { val m = Plex.markers(u); withContext(Dispatchers.Main) { if (discUri == uri) curMarkers = m } }
        }
    }

    /** The tab a title belongs on: 1 this headset, 2 network shares, 3 Plex. */
    private fun placeOf(uri: String): Int = when { Plex.isPlex(uri) -> 3; Net.isNet(uri) -> 2; else -> 1 }
    private fun placeName(uri: String): String = when (placeOf(uri)) {
        3 -> "Plex · " + (Plex.server?.name ?: "")
        2 -> volName("net:" + srvOf(uri))
        else -> volName(volOf(uri))
    }
    /**
     * The storage a local file is on: "" the headset's own, a drive's id (its UUID, as Android names it), or "app:" and the
     * provider of a folder another app hands over (Paragon for an NTFS or exFAT drive, a cloud app), one tab per app.
     */
    private val volMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val ownStores = setOf("com.android.externalstorage.documents", "media", "com.android.providers.media.documents", "com.android.providers.downloads.documents", "downloads")
    private fun volOf(uri: String): String = volMemo.getOrPut(uri) {
        try {
            val u = Uri.parse(uri)
            when {
                u.scheme != "content" -> ""
                u.authority == "com.android.externalstorage.documents" -> android.provider.DocumentsContract.getDocumentId(u).substringBefore(':').let { if (it == "primary" || it == "home") "" else it }
                u.authority in ownStores -> ""
                else -> {
                    // an app that hands over several drives (Paragon) often starts its ids with the drive's: one tab each then
                    val id = try { android.provider.DocumentsContract.getDocumentId(u) } catch (e: Exception) { "" }
                    val drive = if (id.contains(':')) id.substringBefore(':').takeIf { it.isNotBlank() && it.length <= 64 } else null
                    "app:" + u.authority + (drive?.let { "#$it" } ?: "")
                }
            }
        } catch (e: Exception) { "" }
    }
    /** Where a title is on the headset's side: its drive, or for a download the drive it was saved to. */
    private fun localVolOf(uri: String): String {
        val d = Downloads.of(uri)?.takeIf { it.done } ?: return volOf(uri)
        if (d.place.isEmpty()) return ""
        val pl = Downloads.placeOf(d.place) ?: return ""
        return try { val t = Uri.parse(pl.tree); volOf(android.provider.DocumentsContract.buildDocumentUriUsingTree(t, android.provider.DocumentsContract.getTreeDocumentId(t)).toString()) } catch (e: Exception) { "" }
    }
    /** The computer a share file is on. */
    private fun srvOf(uri: String) = uri.removePrefix("smb://").substringBefore('/')
    /** A source's name: the one given it by hand, else its own (a drive's, an app's, a computer's). */
    private fun volName(v: String): String {
        volRenames[v]?.takeIf { it.isNotBlank() }?.let { return it }
        if (v.startsWith("app:") && v.contains('#')) {
            // named by hand before its drives were told apart: that name, while there's only the one drive
            val base = v.substringBefore('#')
            val many = volNames.keys.count { it.startsWith("$base#") } > 1
            if (!many) volRenames[base]?.takeIf { it.isNotBlank() }?.let { return it }
            return volNames[v] ?: volNames[base] ?: "Another app"
        }
        return when {
            v.isEmpty() -> "This headset"
            v.startsWith("net:") -> netServers[v.removePrefix("net:")]?.label ?: "A computer"
            else -> volNames[v] ?: if (v.startsWith("app:")) "Another app" else "A drive"
        }
    }

    /** Which drives are plugged in, and their names (kept, so an unplugged drive is still called by its name). */
    private fun refreshVolumes() {
        val sm = getSystemService(android.os.storage.StorageManager::class.java)
        val vols = sm.storageVolumes.filter { !it.isPrimary && it.uuid != null }
        val up = vols.filter { it.state == android.os.Environment.MEDIA_MOUNTED || it.state == android.os.Environment.MEDIA_MOUNTED_READ_ONLY }.mapNotNull { it.uuid }.toSet()
        // folders from other apps: named after the app, there when the app's folder still answers
        val trees = folders.map { Uri.parse(it) }.filter { it.authority != null && it.authority !in ownStores }
        fun appLabel(a: String) = try { packageManager.resolveContentProvider(a, 0)?.applicationInfo?.loadLabel(packageManager)?.toString() } catch (e: Exception) { null } ?: a.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { c -> c.uppercase() }
        fun treeKey(t: Uri) = try { volOf(android.provider.DocumentsContract.buildDocumentUriUsingTree(t, android.provider.DocumentsContract.getTreeDocumentId(t)).toString()) } catch (e: Exception) { "app:" + t.authority }
        // each app's drives: "Paragon" for one, "Paragon · drive 1", "· drive 2" when its folders are on several
        val apps = HashMap<String, String>()
        trees.groupBy { it.authority!! }.forEach { (a, ts) ->
            val keys = ts.map { treeKey(it) }.distinct().sorted()
            apps["app:$a"] = appLabel(a)
            keys.forEachIndexed { i, k -> if (k != "app:$a") apps[k] = appLabel(a) + if (keys.size > 1) " · drive ${i + 1}" else "" }
        }
        val names = volNames + vols.associate { it.uuid!! to it.getDescription(this) } + apps
        if (names != volNames) { volNames = names; store.putMap("volNames", names) }
        volsUp = up + volsUp.filter { it.startsWith("app:") }
        if (trees.isNotEmpty()) lifecycleScope.launch {
            val have = scanned.map { volOf(it.first) }.filter { it.startsWith("app:") }.toSet()
            val ok = withContext(Dispatchers.IO) { trees.groupBy { treeKey(it) }.filter { (k, ts) -> k in have || ts.any { t -> try {
                contentResolver.query(android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(t, android.provider.DocumentsContract.getTreeDocumentId(t)), null, null, null, null)?.use { true } == true
            } catch (e: Exception) { false } } }.keys }
            volsUp = up + ok
            treeTitles = withContext(Dispatchers.IO) { trees.mapNotNull { t -> try {
                contentResolver.query(android.provider.DocumentsContract.buildDocumentUriUsingTree(t, android.provider.DocumentsContract.getTreeDocumentId(t)), arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { n -> t.toString() to n } else null }
            } catch (e: Exception) { null } }.toMap() }
        }
    }

    /** A drive plugged in or out: the library and the downloads catch up. */
    private fun watchVolumes() {
        val sm = getSystemService(android.os.storage.StorageManager::class.java)
        sm.registerStorageVolumeCallback(mainExecutor, object : android.os.storage.StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: android.os.storage.StorageVolume) {
                refreshVolumes(); rescan()
                lifecycleScope.launch(Dispatchers.IO) { Downloads.checkPlaces(this@MainActivity); withContext(Dispatchers.Main) { if (!offlineNow) Downloads.start(this@MainActivity) } }
            }
        })
    }

    /** The tab showing; Plex's falls back to All when no account is linked. */
    private val place: Int get() = if (settings.place == 3 && (!Plex.linked || !Plex.showTab)) 0 else settings.place

    /** Disc, VR, 3D or flat (as kindOf): Plex titles also go by their edition, labels, and what a look at the file found. */
    private fun kindFor(it: Item): Int {
        when (pickedLayout(it.uri)) { 0 -> {}; 1 -> return 3; 7, 8 -> return 1; else -> return 2 }
        val t = if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri) else null
        if (t == null) return kindOf(it.name)
        val k = t.clueKind; if (k != 3) return k
        return when (plexProbe[probeKey(t)]?.substringBefore(' ')) { "3D" -> 2; "VR" -> 1; else -> 3 }
    }
    /** What a Plex title's 3D check is filed under: its server and its rating key (rating keys repeat across servers). */
    private fun probeKey(t: Plex.Title) = Plex.serverId + "/" + t.rk

    /** A flat film, or a disc whose film turned out 2D (a disc not read yet counts as 3D: this is a 3D disc player). */
    private fun isFlat(it: Item): Boolean { val k = kindFor(it); return k == 3 || (k == 0 && disc3d[it.uri]?.startsWith("2D") == true) }

    /** A Plex title whose name says nothing, not looked at yet. */
    private fun checking(it: Item): Boolean = Plex.isPlex(it.uri) && Plex.titleOf(it.uri)?.let { t -> t.clueKind == 3 && probeKey(t) !in plexProbe } == true
    /** What a title really is, in a word or two, for the tag on its tile ("3D · MVC", "VR · 180", "2D · DV"). */
    private val tagCache = HashMap<String, String>()
    private fun tagOf(it: Item): String {
        val t = if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri) else null
        val key = it.uri + "|" + it.name + "|" + (t?.let { x -> plexProbe[probeKey(x)] } ?: "") + "|" + (disc3d[it.uri] ?: "") + "|" + pickedLayout(it.uri)
        return tagCache.getOrPut(key) { makeTag(it, t) }
    }
    private fun makeTag(it: Item, t: Plex.Title?): String {
        val clue = (t?.clues ?: it.name).lowercase()
        fun has(vararg w: String) = w.any { x -> Regex("(^|[^a-z0-9])" + Regex.escape(x) + "([^a-z0-9]|$)").containsMatchIn(clue) }
        val k = kindFor(it)
        val detail = when {
            has("mv-hevc", "mvhevc", "spatial") -> "MV-HEVC"
            has("mvc") -> "MVC"
            has("hsbs", "h-sbs", "half-sbs") -> "Half SBS"
            has("sbs", "fsbs") -> "SBS"
            has("hou", "h-ou", "half-ou", "htab") -> "Half OU"
            has("ou", "tab") -> "OU"
            has("vr180", "180") -> "180"
            has("360") -> "360"
            else -> t?.let { x -> plexProbe[probeKey(x)]?.substringAfter(' ', "") } ?: ""
        }
        val dv = if (has("dv", "dovi")) " · DV" else if (has("hdr", "hdr10", "hdr10+", "hdr10plus")) " · HDR" else ""
        if (k == 0) return if (disc3d[it.uri]?.startsWith("3D") == true || ((disc3d[it.uri] == null || disc3d[it.uri] == "?") && has("3d", "mvc"))) "3D · Disc" else "Disc"
        when (pickedLayout(it.uri)) { 1 -> return "2D"; 2 -> return "3D · SBS"; 3 -> return "3D · Half SBS"; 4 -> return "3D · OU"; 5 -> return "3D · Half OU"
            6 -> return "3D · MV-HEVC"; 7 -> return "VR · 180 SBS"; 8 -> return "VR · 180 OU"; 9 -> return "3D · Anaglyph" }
        return when (k) { 1 -> "VR"; 2 -> "3D"; else -> "2D" } + (if (detail.isNotEmpty()) " · $detail" else "") + dv
    }

    /** Where to start a title: the newest resume point known for it (made here, or come from Plex). */
    private fun resumeFor(it: Item): Store.Recent? {
        val p = progress[it.uri] ?: return it.recent
        val r = it.recent
        return Store.Recent(it.uri, it.name, r?.title ?: -1, if (p.watched) 0 else p.pos, r?.audio ?: 0, r?.sub ?: -1)
    }
    private fun playItem(it: Item, fromStart: Boolean = false) {
        val r = resumeFor(it)
        openUri(Uri.parse(it.uri), if (fromStart) r?.copy(positionMs = 0) ?: Store.Recent(it.uri, it.name, 0, 0, 0, -1) else r, true)
    }

    /** A film's name without the release details, so copies of it in different places can be matched up. */
    private val junkWords = setOf("3d", "sbs", "hsbs", "fsbs", "half", "full", "ou", "hou", "tab", "htab", "mvc", "mv", "hevc", "mvhevc", "bluray", "blu", "ray", "bd", "bd3d",
        "remux", "1080p", "2160p", "720p", "4k", "uhd", "x264", "x265", "h264", "h265", "avc", "hdr", "hdr10", "dv", "dovi", "atmos", "truehd", "dts", "hd", "ma", "iso",
        "edition", "vr", "vr180", "180", "360", "proper", "repack", "extended", "imax", "the", "a")
    private val yearRe = Regex("\\b(19[2-9]\\d|20[0-4]\\d)\\b"); private val titleBreaks = Regex("[._\\-\\[\\](){}:,'!]+")
    private val wordsMemo = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private fun movieWords(it: Item): Pair<String, String> {
        val t = if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri) else null
        val raw = if (t != null) t.title + (if (t.year > 0) " ${t.year}" else "") else it.title
        return wordsMemo.getOrPut(raw) {
            val year = yearRe.find(raw)?.value ?: ""
            val words = raw.lowercase().replace(titleBreaks, " ").split(' ').filter { w -> w.isNotBlank() }
                .takeWhile { w -> w != year }.filter { w -> w !in junkWords }
            words.joinToString(" ") to year
        }
    }
    /** Titles grouped by film: one entry per film, its copies (versions) together, in the order the list had them. */
    private fun versionGroups(list: List<Item>): List<List<Item>> {
        class G(var year: String, val items: MutableList<Item>)
        val out = ArrayList<G>(); val byWords = HashMap<String, MutableList<G>>()
        for (it in list) {
            val (w, y) = movieWords(it)
            if (w.isEmpty()) { out.add(G("", mutableListOf(it))); continue }
            // same words; years must agree when both are known
            val same = byWords.getOrPut(w) { mutableListOf() }
            val g = same.firstOrNull { g -> y.isEmpty() || g.year.isEmpty() || g.year == y }
            if (g != null) { g.items.add(it); if (g.year.isEmpty()) g.year = y }
            else G(y, mutableListOf(it)).also { n -> out.add(n); same.add(n) }
        }
        return out.map { it.items }
    }
    /** Plays a film; with copies in more than one place it asks which, or follows the rule set in Settings. */
    private fun playGroup(g: List<Item>) {
        if (g.size == 1) { playItem(g[0]); return }
        when (settings.versionRule) {
            1 -> playItem(g.maxByOrNull { progress[it.uri]?.at ?: 0 } ?: g[0])
            2 -> playItem(g.firstOrNull { placeOf(it.uri) == 1 } ?: g.firstOrNull { placeOf(it.uri) == 2 } ?: g[0])
            3 -> playItem(g.firstOrNull { placeOf(it.uri) == 3 } ?: g[0])
            else -> versionsFor = g
        }
    }

    /** What went wrong when a file won't play, in words (the details stay in the log). */
    private fun plainError(e: PlaybackException, name: String, uri: Uri): String {
        val plex = Plex.isPlex(uri); val net = Net.isNet(uri)
        val missing = generateSequence(e as Throwable) { it.cause }.take(8).any { c -> c is java.io.FileNotFoundException || (c.message ?: "").contains("NOT_FOUND") }
        return when (if (missing) PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND else e.errorCode) {
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "Can't find $name any more. It may have been moved, renamed or deleted" + (if (net) ", or the computer it's on is off." else ", or its drive isn't connected.")
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> if (plex) "The Plex server doesn't have $name where it used to. Sync Plex (tap the sync line on the Plex tab) and try again." else "The server wouldn't hand over $name."
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Couldn't reach " + (if (plex) "the Plex server" else if (net) "the computer $name is on" else "$name") + ". Check the network, and that it's switched on."
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "ISO Player isn't allowed to read $name any more. Add its folder again."
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "$name is in a format this headset can't play."
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "$name looks damaged, or isn't a kind of file the player can read."
            else -> "Couldn't play $name (" + e.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ') + ")."
        }
    }

    /** Lengths for resume points saved before the app kept them, so their covers get a bar (video files; discs get one when next played). */
    private fun backfillLengths() {
        val todo = recents.withIndex().filter { (_, r) -> r.positionMs > 0 && !r.name.endsWith(".iso", true) && !Plex.isPlex(r.uri) && !r.uri.startsWith("http") && (progress[r.uri]?.dur ?: 0L) <= 0 }
        if (todo.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val add = HashMap<String, Store.Progress>()
            for ((i, r) in todo) {
                val dur = try {
                    val m = android.media.MediaMetadataRetriever(); val u = Uri.parse(r.uri)
                    val fd = if (Net.isNet(u)) Net.openFd(this@MainActivity, u) else null
                    try { if (fd != null) m.setDataSource(fd.fileDescriptor) else m.setDataSource(this@MainActivity, u); m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
                    finally { m.release(); try { fd?.close() } catch (e: Exception) { } }
                } catch (t: Throwable) { 0L }
                // older than any real save, in the recents' own order, so a newer resume point from anywhere still wins
                if (dur > 0) add[r.uri] = Store.Progress(r.positionMs, dur, 1L + (recents.size - i))
            }
            if (add.isNotEmpty()) withContext(Dispatchers.Main) { val m = progress + add.filterKeys { k -> (progress[k]?.dur ?: 0L) <= 0 }; progress = m; store.putProgress(m) }
        }
    }

    private fun openWeb(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) } catch (e: Exception) { message = "No web browser here to open $url." }
    }

    private fun fmtLeft(ms: Long): String { val m = (ms / 60_000).coerceAtLeast(1); return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }

    private fun ago(ms: Long): String {
        if (ms <= 0) return "never"
        val m = (System.currentTimeMillis() - ms) / 60_000
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} days ago" }
    }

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
        recents.filter { it.uri !in uris && it.name !in names && !Plex.isPlex(it.uri) }.forEach { out.add(Item(it.uri, it.name, it, userDir[it.uri] ?: "", this.names[it.uri] ?: it.name.substringBeforeLast('.'))) }
        val inList = out.map { it.uri }.toHashSet()
        Downloads.list.filter { it.fromShare && it.done && it.uri !in inList }.forEach { d -> out.add(Item(d.uri, d.file, byUri[d.uri], userDir[d.uri] ?: "", this.names[d.uri] ?: d.file.substringBeforeLast('.'))) }
        // Plex titles from the libraries picked on the Network page
        if (Plex.linked && plexReady && plexTick >= 0) {
            val asFolder = Plex.asFolder; val secName = Plex.sections.associate { it.key to it.title }
            Plex.titles.forEach { t -> val u = Plex.uriOf(t)
                out.add(Item(u, t.name, byUri[u], userDir[u] ?: (if (t.section in asFolder) secName[t.section] ?: "Plex" else ""),
                    this.names[u] ?: if (t.isEpisode) "${t.show} · S${t.season} · E${t.ep} · ${t.title}" else (t.title + if (t.year > 0) " (${t.year})" else ""))) }
        }
        // 3D & VR only keeps flat titles out (search still finds them); Plex ones not looked at yet show once they turn out 3D.
        // Each tab has its own switch; the private shelf goes by where each title lives.
        val q = search.isBlank(); val off = offlineNow; val lv = localVol; val ns = netSel
        val ex = if (settings.extrasWithFilm) extrasIn(out) else Extras(emptyMap(), emptySet())
        extrasNow = ex.byOwner; val exAll = ex.all
        val onlyPlex = Plex.only3D && q; val onlyLocal = settings.only3DLocal && q; val onlyNet = settings.only3DNet && q; val onlyAll = settings.only3DAll && q
        // each title's kind and place are worked out once here (this runs over every title whenever the library changes)
        val st = settings; val tab = place; val hid = hidden; val shf = shelf; val priv = privateView; val sec = plexSection; val prog = progress
        val kindOfIt = HashMap<String, Int>()
        val vis = out.filter {
            if (it.uri in hid || (it.uri in shf) != priv || (q && it.uri in exAll)) return@filter false
            val k = kindFor(it).also { k -> kindOfIt[it.uri] = k }; val pl = placeOf(it.uri)
            val dlHere = !priv && tab == 1 && pl != 1 && st.localDownloads && Downloads.available(it.uri)
            ((st.showMask shr k) and 1) == 1 && (st.watchMask and watchBit(it)) != 0 && (priv || tab == 0 || pl == tab || dlHere) &&
                (!(if (!priv && tab == 0) onlyAll else when (if (dlHere) 1 else pl) { 1 -> onlyLocal; 2 -> onlyNet; 3 -> onlyPlex; else -> false }) ||
                    !(k == 3 || (k == 0 && disc3d[it.uri]?.startsWith("2D") == true)) || isEp(it)) &&
                (pl != 3 || sec.isEmpty() || tab != 3 || priv || Plex.titleOf(it.uri)?.section == sec) &&
                (pl == 1 || Downloads.available(it.uri) || !(off || (pl == 3 && plexOffline) || (tab == pl && st.onlyDownloaded))) &&
                (tab != 1 || priv || lv == null || localVolOf(it.uri) == lv) &&
                (tab != 2 || priv || ns == null || srvOf(it.uri) == ns)
        }
        val uniq = vis.distinctBy { it.uri }
        val low = HashMap<String, String>(uniq.size * 2); uniq.forEach { low[it.uri] = it.name.lowercase() }
        val desc = sortDesc(st)
        // by a date (or other number): titles without one go last whichever way round, ties by name
        fun byKey(key: (Item) -> Long?): List<Item> {
            val k = HashMap<String, Long?>(uniq.size * 2); uniq.forEach { k[it.uri] = key(it) }
            return uniq.sortedWith(Comparator<Item> { a, b -> val x = k[a.uri]; val y = k[b.uri]
                when { x == null && y == null -> 0; x == null -> 1; y == null -> -1; desc -> y.compareTo(x); else -> x.compareTo(y) } }.thenBy { low[it.uri] })
        }
        return when (st.sortBy) {
            1 -> if (desc) uniq.sortedByDescending { it.title.lowercase() } else uniq.sortedBy { it.title.lowercase() }
            2 -> { val c = compareBy<Item> { listOf(0, 2, 1, 3).indexOf(kindOfIt[it.uri] ?: kindFor(it)) }; uniq.sortedWith((if (desc) c.reversed() else c).thenBy { low[it.uri] }) }
            3 -> { val added = addedAt; byKey { addedOf(it, added) } }
            4 -> byKey { releasedOf(it) }
            else -> { val at = HashMap<Store.Recent, Int>(); recents.forEachIndexed { i, r -> at.putIfAbsent(r, i) }
                // the recents list's order first (newest at the top), then when a resume point was last set
                byKey { it.recent?.let { r -> at[r] }?.let { i -> Long.MAX_VALUE - i } ?: prog[it.uri]?.at?.takeIf { a -> a > 0 } } }
        }
    }

    /** The sorts that put the newest first unless turned round: the three Recently ones. */
    private fun sortDesc(s: Settings) = (s.sortBy == 0 || s.sortBy == 3 || s.sortBy == 4) != s.sortFlip

    /** When a title came into the library (ms): Plex's own date for Plex titles, else when the app first found the file. */
    private fun addedOf(it: Item, added: Map<String, Long>): Long? =
        if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri)?.addedAt?.takeIf { a -> a > 0 }?.times(1000) else added[it.uri]?.takeIf { a -> a > 0 }

    /** A title's release as yyyymmdd: Plex's date, else the year in its name (taken as mid-year). */
    private fun releasedOf(it: Item): Long? {
        val t = if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri) else null
        t?.released?.takeIf { r -> r.length >= 10 }?.let { r -> r.take(10).replace("-", "").toLongOrNull()?.let { d -> return d } }
        if (t != null && t.year > 0) return t.year * 10000L + 701
        return movieWords(it).second.toLongOrNull()?.let { y -> y * 10000 + 701 }
    }

    /** 1 new, 2 partly watched, 4 watched: for the library's watched filter. */
    private fun watchBit(it: Item): Int {
        progress[it.uri]?.let { p -> return if (p.pos > 0) 2 else if (p.watched) 4 else 1 }
        return when { it.recent?.let { r -> r.positionMs > 0 } == true -> 2; it.recent != null -> 4; else -> 1 }
    }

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
        val m = if (fileLayout == 0 && !fileSwap) all - u else all + (u to "$fileLayout,${if (fileSwap) 1 else 0}")
        store.putMap("fileOpts", m); fileOptsMap = m
    }

    /** The 3D format picked by hand for a video file (0: none, go by the name). */
    private fun pickedLayout(uri: String): Int = fileOptsMap[uri]?.substringBefore(',')?.toIntOrNull() ?: 0

    /** Sets what titles are, by hand: a 3D format for video files, 3D or 2D for discs (code 0 goes back to working it out). */
    private fun labelAs(items: List<Item>, code: Int) {
        var m = fileOptsMap; var d = disc3d
        for (it in items) {
            if (it.name.endsWith(".iso", true)) { d = when (code) { 0 -> d - it.uri; 2 -> d + (it.uri to "3D!"); else -> d + (it.uri to "2D!") } }
            else { val swap = m[it.uri]?.substringAfter(',', "0") == "1"; m = if (code == 0 && !swap) m - it.uri else m + (it.uri to "$code,${if (swap) 1 else 0}") }
        }
        fileOptsMap = m; store.putMap("fileOpts", m); disc3d = d; store.putMap("disc3d", d)
        labelFor = null; endSelect()
        if (items.any { it.name.endsWith(".iso", true) } && code == 0) fetchCovers()
    }

    private fun resolvedLayout(): Int = if (fileLayout != 0) fileLayout else guessLayout(fileName, vidW, vidH, vidMv)

    private fun guessLayout(name: String, vidW: Int, vidH: Int, vidMv: Boolean): Int {
        val n = name.lowercase()
        fun has(vararg t: String) = t.any { Regex("(^|[^a-z0-9])" + Regex.escape(it) + "([^a-z0-9]|$)").containsMatchIn(n) }
        val shape = if (vidH > 0) vidW.toFloat() / vidH else 0f
        return when {
            has("anaglyph") -> 9
            vrStereo(name) -> if (has("ou", "tab", "3dv", "tb", "bt") || shape in 0.01f..1.2f) 8 else 7
            has("180") && vidH >= 1440 && shape in 1.9f..2.1f -> 7
            has("180") && vidW >= 1440 && shape in 0.9f..1.1f -> 8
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
            6 -> if (vidFold) SurfaceEntity.StereoMode.SIDE_BY_SIDE else if (fileSwap != (settings.curve >= 0.02f && xr.meshCurves)) SurfaceEntity.StereoMode.MULTIVIEW_RIGHT_PRIMARY else SurfaceEntity.StereoMode.MULTIVIEW_LEFT_PRIMARY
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
        xr.appPicture = vidW > 0 && (vidFold || (l != 6 && (keying || settings.fileRenderer == 2)))
        val app = vidW > 0 && (vidFold || l != 6) && (vidFold || keying || vidDv5 || when (settings.fileRenderer) { 1 -> false; 2 -> true; else -> l == 9 || (packed && (custom || fileSwap)) })
        var px: androidx.xr.runtime.math.IntSize2d? = null
        if (app) {
            val g = gl ?: FileGl().takeIf { it.start() }?.also { gl = it }
            if (g != null) {
                // a folded track's eyes are whole pictures of their own: both are shown when the layout is 3D, the left one otherwise
                val two = if (vidFold) l == 6 else packed || l == 9
                val ew = (if (!vidFold && (l == 2 || l == 3 || l == 7)) vidW / 2 else vidW).coerceIn(16, 4096); val eh = (if (!vidFold && (l == 4 || l == 5 || l == 8)) vidH / 2 else vidH).coerceIn(16, 4096)
                g.packing = if (vidFold) 0 else when (l) { 2, 3, 7 -> 1; 4, 5, 8 -> 2; 9 -> 3; else -> 0 }
                g.seq = vidFold
                pushKey(g)
                g.dv = if (vidFold || (vidDv5 && l != 9)) 1 else 0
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

    private fun startFile(uri: Uri, name: String, resume: Store.Recent?, src: Uri = uri) {
        converting = Plex.isPlex(uri) && (src.path ?: "").contains("/transcode/universal/")
        if (!converting) convOffset = 0
        resetNextUp()
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val r = resume ?: store.place(uri.toString(), name)
        if (playingTitle == null) xr.rememberHome()
        // opening a file that was removed from the library puts it back
        if (uri.toString() in hidden) { hidden = hidden - uri.toString(); store.putSet("hidden", hidden) }
        // surround tracks to the system's spatializer (3D sound) when it's on and takes 5.1 on the current output
        surroundOut = settings.surround == 0 && spatialOk()
        val rf = PlayerRenderers(this, surroundOut); renderers = rf
        loadAudioDelay()
        val p = ExoPlayer.Builder(this, rf).apply {
            // MP4s get the 3D fixes (ThreeD.kt): stereo view flags some files leave empty, and Dolby Vision 3D read as MV-HEVC
            val net = Net.isNet(src)
            val web = src.scheme == "http" || src.scheme == "https"
            srcRemote = net || web; playingCopy = src != uri && !net && !web
            val source: androidx.media3.datasource.DataSource.Factory = if (net) Net.Factory() else androidx.media3.datasource.DefaultDataSource.Factory(this@MainActivity)
            val mp4 = listOf(".mp4", ".m4v", ".mov").any { name.endsWith(it, true) }
            setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(if (mp4) StereoFixDataSource.Factory(if (web && !converting) StickySource.Factory(source) else source) else source, ThreeDExtractors(fold = settings.fileRenderer != 1)))
            if (net || web) {
                // a bigger buffer (in bytes) for a share: the default 144 MB is under 5 s of an 8K VR180 file at 240 Mb/s,
                // too little to ride out a Wi-Fi dip. Fits in the large heap the manifest asks for.
                setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder().setTargetBufferBytes(256 shl 20).build())
            }
        }.build()
        exo = p; discUri = uri; fileName = name; discName = name
        fileBytes = 0L
        val sizeSrc = src
        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) {
                when {
                    converting -> -1L
                    Plex.isPlex(uri) && sizeSrc.scheme != "content" && sizeSrc.scheme != "file" -> Plex.titleOf(uri.toString())?.size?.takeIf { it > 0 } ?: -1L
                    Net.isNet(sizeSrc) -> Net.sizeOf(sizeSrc)
                    else -> Downloads.lengthOf(this@MainActivity, sizeSrc)
                }
            }
            if (exo === p) fileBytes = b
        }
        fileAspect = 0; vidW = 0; vidH = 0; vidMv = false; fileAudio = emptyList(); screenReady = false
        vidFmt = null; audFmt = null; vidDecoder = ""; audDecoder = ""; vidDv5 = false; vidFold = false; vidPeak = 1000f; picProblem = null; DvTap.reset(false); langDone = false; pendingSeek = null; resumeTarget = null; wasSeekable = false; fileStart = System.currentTimeMillis(); perf = LongArray(7); netLine = ""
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
                            vidFold = f.label == FOLD_LABEL
                            if (vidFold) vidMv = true
                            if ((vidDv5 || vidFold) != DvTap.active) DvTap.reset(vidDv5 || vidFold)
                            vidPeak = hdrPeak(f)
                            // profile 5 goes to the app's renderer from its first frame (the size would otherwise only come with that frame)
                            if ((vidDv5 || vidFold) && vidW == 0 && f.width > 0) { vidW = (f.width * f.pixelWidthHeightRatio).toInt(); vidH = f.height }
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
                val d = if (converting) Plex.titleOf(uri.toString())?.durationMs ?: p.duration else p.duration
                if (state == Player.STATE_READY && d > 0 && playingTitle?.durationMs != d) playingTitle = playingTitle?.copy(durationMs = d)
                if (state == Player.STATE_ENDED) {
                    store.remember(Store.Recent(uri.toString(), name, 0, 0, 0, -1)); recents = store.recents()
                    // an episode: the next one counts down (unless that's switched off, or it's already counting from the credits)
                    if (upNext == null && !(settings.autoNext && !upNextDeclined && startUpNext())) stopPlayback()
                }
            }
            override fun onPlayerError(e: PlaybackException) {
                android.util.Log.e("isoplayer", "playback error in $name: ${e.errorCodeName}", e)
                if (exo === p) {
                    if (Plex.isPlex(uri) && !converting && Plex.convertOnFail && (e.errorCode / 1000 == 3 || e.errorCode / 1000 == 4)) {
                        val at = p.currentPosition; stopPlayback(); message = null
                        startPlex(uri, name, Store.Recent(uri.toString(), name, 0, at, 0, -1), forceConvert = true, startAt = at)
                    } else { stopPlayback(); message = plainError(e, name, uri) }
                }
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
        p.setMediaItem(MediaItem.fromUri(src)); p.prepare()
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
        xr.barExtra = if (n != 0 || upNext != null || skipIntroAt != null) XrScreen.POP_H else 0
        if (playingTitle != null) xr.placeControls(controlsShown, drawerOpen)
    }

    /** Next-up and Skip intro get the row above the bar (where the little sliders go), so they never sit on the controls. */
    private fun nextUpRoom() {
        val on = upNext != null || skipIntroAt != null
        if (on && drawerOpen && !xr.drawerDetached) drawerOpen = false
        if (on && !controlsShown) controlsShown = true
        xr.barExtra = if (on || pop != 0) XrScreen.POP_H else 0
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

    private fun saveResume(stopped: Boolean = false, finished: Boolean = false) {
        val t = playingTitle ?: return
        val uri = discUri ?: return
        val pos = exo?.currentPosition?.plus(convOffset) ?: if (engine != 0L) Native.position(engine) else positionMs
        store.remember(Store.Recent(uri.toString(), fileName.ifBlank { discName }, t.index, if (pos > t.durationMs - 120_000) 0 else pos, audioIdx, subIdx))
        recents = store.recents()
        // the newer, fuller record: every title, with its length (for the bars on the covers) and when it was made
        val dur = if (converting) Plex.titleOf(uri.toString())?.durationMs?.takeIf { it > 0 } ?: t.durationMs else exo?.duration?.takeIf { it > 0 } ?: t.durationMs
        if (dur > 0) {
            val done = finished || pos > dur - 120_000
            saveProgress(uri.toString(), if (done) 0 else pos, dur, done)
            if (Plex.isPlex(uri)) {
                val u = uri.toString(); val st = if (stopped) "stopped" else if (isPlaying && Plex.nowPlaying) "playing" else "paused"
                if (stopped || Plex.nowPlaying) lifecycleScope.launch(Dispatchers.IO) { Plex.timeline(u, st, pos, dur); if (done && stopped) Plex.scrobble(u) }
            }
        }
    }

    private fun stopPlayback(finished: Boolean = false) {
        if (playingTitle == null) return
        gazing = false; gazeJob?.cancel(); gazeJob = null; xr.onDrop = null
        subJob?.cancel(); subJob = null; extIdx = -1; extSubs = emptyList(); extCues = emptyList(); setCue("")
        xr.setHands(false); xr.resetDome()
        stopFollowing(false)
        pop = 0; xr.barExtra = 0
        saveResume(true, finished)
        if (converting) { val sess = Plex.convertSession; lifecycleScope.launch(Dispatchers.IO) { Plex.stopConvert(sess) } }
        converting = false; convOffset = 0; resetNextUp()
        exo?.let { it.clearVideoSurface(); it.release() }; exo = null; screenReady = false
        StickySource.releaseAll()
        gl?.release(); gl = null; fileApp = false; domeMoved = false
        xr.cutout = false; xr.onPickTap = null; picking = false; pendingSeek = null
        if (engine != 0L) { Native.setPlaying(engine, false); Native.setSurfaces(engine, null) }
        xr.dispose()
        xr.restoreWindow()
        xr.enterHomeSpace()
        lifecycleScope.launch {
            for (t in listOf(150L, 250L, 400L, 700L)) { delay(t); if (playingTitle == null) xr.reHome() }
            if (playingTitle == null) xr.revealWindow()
        }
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
        else if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) { lastScroll = now; seekTo(positionMs + if (dx > 0) settings.seekTap * 1000L else -settings.seekTap * 1000L) }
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
        xr.recenter(asked = true); applySettings(settings, true); xr.placeControls(controlsShown, drawerOpen)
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
        // the player's own length when the one noted at the start isn't known (a file whose details couldn't be read)
        val len = maxOf(t.durationMs, exo?.duration?.takeIf { it > 0 } ?: 0L)
        val target = if (len > 0) ms.coerceIn(0, (len - 2000).coerceAtLeast(0)) else ms.coerceAtLeast(0)
        if (converting) { reconvert(target); return }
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
        androidx.activity.compose.BackHandler(enabled = t == null && (page != "library" || disc != null || showOpen != null || selecting || searchOpen || search.isNotEmpty() || libPath.isNotEmpty() || privateView || fileCard != null || folderDialog != null)) {
            when {
                fileCard != null -> fileCard = null
                folderDialog != null -> folderDialog = null
                page == "library" && showOpen != null -> showOpen = null
                page == "network" -> nvUp()
                page == "plex" -> page = "settings"
                page == "downloads" -> page = "settings"
                page != "library" -> page = "library"
                disc != null -> closeDisc()
                selecting -> endSelect()
                searchOpen || search.isNotEmpty() -> { search = ""; searchOpen = false }
                libPath.isNotEmpty() -> libPath = libPath.substringBeforeLast('/', "")
                privateView -> privateView = false
            }
        }
        // the system rounds the window's corners: the themes' borders follow that curve and their title bars keep clear of it
        LaunchedEffect(Unit) { var n = 0; while (winCorner == 0.dp && n++ < 40) { delay(500); winCorner = xr.windowCornerDp().dp } }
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
                        positionMs = pendingSeek ?: (x.currentPosition + convOffset)
                        // the length can arrive after the file's ready (a Matroska file's duration at its end): the bar needs it
                        if (!converting) x.duration.takeIf { d -> d > 0 }?.let { d -> if (playingTitle != null && playingTitle?.durationMs != d) playingTitle = playingTitle?.copy(durationMs = d) }
                        if (tick % 2 == 0) watchMarkers(positionMs)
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
            val libRound = maxOf(if (plain) 28.dp else k.radius, winCorner)
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(libRound)).skinPanel(if (plain) k.copy(border = Color.Transparent) else k, libRound)) {
                CompositionLocalProvider(LocalContentColor provides k.fg) {
                    Column {
                        TitleBar(k, "", corner = winCorner)
                        ProvideTextStyle(androidx.compose.ui.text.TextStyle(fontFamily = k.font)) {
                            Box(Modifier.weight(1f)) { if (page == "settings") SettingsPage() else if (page == "plex") PlexSettingsPage() else if (page == "downloads") DownloadsPage() else if (page == "network") NetworkPage() else if (disc != null) DiscPage(disc!!) else Library() }
                            loginFor?.let { LoginForm(it) }
                            renaming?.let { RenameForm(it) }
                            renamingVol?.let { VolRenameForm(it) }
                            fileCard?.let { FileCard(it) }
                            versionsFor?.let { VersionsCard(it) }
                            labelFor?.let { LabelCard(it) }
                            holdMenu?.let { HoldMenu(it) }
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
            // tapping the icon swaps between the library and the private shelf; nothing lights up to give it away
            AppIcon(Modifier.size(52.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { privateView = !privateView; endSelect() })
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("ISO Player", fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text(if (privateView) "Private shelf" else "XR Media Player", color = dim, fontSize = 15.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = trailing)
        }
    }

    /** The app's icon in the current theme's colours (each theme has its own, drawn from the launcher icon's pixel art). */
    private fun themeIcon(style: Int): Int = when (StyleNames.getOrNull(style)) {
        "Timeline" -> R.drawable.theme_icon_timeline
        "95 Charcoal" -> R.drawable.theme_icon_95_charcoal
        "System 7" -> R.drawable.theme_icon_system_7
        "Vista Smoke" -> R.drawable.theme_icon_vista_smoke
        "Terminal" -> R.drawable.theme_icon_terminal
        "Mini player" -> R.drawable.theme_icon_mini_player
        "Black glass" -> R.drawable.theme_icon_black_glass
        "Glass taskbar" -> R.drawable.theme_icon_glass_taskbar
        else -> R.drawable.theme_icon_console_strip
    }

    @Composable
    private fun AppIcon(modifier: Modifier) {
        // pixel art: drawn without smoothing so its pixels stay crisp
        Image(androidx.compose.ui.graphics.ImageBitmap.imageResource(themeIcon(settings.barStyle)), "ISO Player", modifier, contentScale = ContentScale.Fit, filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
    }

    @Composable
    private fun Cover(uri: String, name: String, modifier: Modifier, item: Item? = null, versions: Int = 1, lift: Boolean = true) {
        val tick = coverTick
        var bmp by remember(uri, if (Plex.isPlex(uri)) Plex.coverKind else 0) { mutableStateOf(coverCache.get(uri)) }
        LaunchedEffect(uri, tick) {
            if (bmp != null) return@LaunchedEffect
            val f = store.coverFile(uri)
            val b = withContext(Dispatchers.IO) { try { if (f.exists()) decodeCover(f) else null } catch (e: Exception) { null } }
            if (b != null) { coverCache.put(uri, b); bmp = b } else if (Plex.isPlex(uri) || uri.startsWith("show://plex:")) wantPlexCover(uri)
        }
        val l = LocalLift.current
        Box((if (lift) modifier.lifted(l, RoundedCornerShape(12.dp)) else modifier).clip(RoundedCornerShape(12.dp)).background(Color(0xFF1A2130)), contentAlignment = Alignment.Center) {
            val b = bmp
            if (b != null) Image(b, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(name.removeSuffix(".iso").take(28), Modifier.padding(10.dp), color = Color(0xFF8EA0BD), fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (item != null) {
                // what the file really is (nothing for a plain flat film), and how many copies there are
                val k = kindFor(item); val tag = tagOf(item)
                if (settings.coverLabels == 0) Row(Modifier.align(Alignment.TopStart).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (k != 3) Chip(tag, kindColor(k)) else if (tag != "2D") Chip(tag.removePrefix("2D · "))
                    if (versions > 1) Chip("$versions versions")
                    extrasNow[item.uri]?.size?.let { n -> Chip(if (n == 1) "1 extra" else "$n extras") }
                } else if (settings.coverLabels == 1) {
                    // just colours: the kind, then Dolby Vision or HDR, and the number of versions
                    val dots = listOfNotNull(if (k == 3 || tag == "Disc") null else kindColor(k), if (tag.endsWith("DV")) DvColour else if (tag.endsWith("HDR")) HdrColour else null)
                    if (dots.isNotEmpty() || versions > 1) Row(Modifier.align(Alignment.TopStart).padding(6.dp).background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 5.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        dots.forEach { c -> Box(Modifier.size(8.dp).background(c, CircleShape)) }
                        if (versions > 1) Text("$versions", color = Color.White.copy(alpha = 0.9f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                // downloaded to the headset (a small arrow), or how far along the download is
                Downloads.of(item.uri)?.let { d ->
                    // bottom right, just above the watched bar: the top right corner belongs to the details button
                    Row(Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 16.dp).background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(6.dp)).padding(horizontal = 5.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Ic.download, if (d.done) "Downloaded" else "Downloading", tint = if (!d.done) PlexAmber else Color.White.copy(alpha = if (Downloads.isUp(d.place)) 0.92f else 0.35f), modifier = Modifier.size(13.dp))
                        if (!d.done) Text(" " + when (d.state) { "paused" -> "paused"; "failed" -> "!"; "queued" -> "…"; else -> "${(d.fraction * 100).toInt()}%" },
                            color = Color.White.copy(alpha = 0.92f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                // how far in: a thin bar along the bottom
                progress[item.uri]?.takeIf { it.pos > 0 && it.dur > 0 }?.let { p ->
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x55FFFFFF))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth((p.pos.toFloat() / p.dur).coerceIn(0.02f, 1f)).background(if (Plex.isPlex(item.uri)) PlexAmber else skin.fill))
                    }
                }
            }
            // a soft light on the picture where you're looking, and a thin bright edge, while it's lifted
            if (l.amount > 0.01f) {
                Box(Modifier.matchParentSize().drawBehind {
                    drawRect(androidx.compose.ui.graphics.Brush.radialGradient(listOf(Color.White.copy(alpha = 0.16f * l.amount), Color.Transparent),
                        center = androidx.compose.ui.geometry.Offset((l.x + 1f) / 2f * size.width, (l.y + 1f) / 2f * size.height), radius = size.maxDimension * 0.6f))
                }.border(1.dp, Color.White.copy(alpha = 0.22f * l.amount), RoundedCornerShape(12.dp)))
            }
        }
    }

    private fun kindColor(k: Int): Color = when (k) { 1 -> Color(0xFFC3A6FF); 3 -> Color(0xFF9AA7B4); else -> Color(0xFF7BD8F0) }
    private val DvColour = Color(0xFFF06FD8); private val HdrColour = Color(0xFFFF9E5E)

    /** A small see-through label on a cover; [dot] is the kind's colour. */
    @Composable
    private fun Chip(text: String, dot: Color? = null, modifier: Modifier = Modifier) {
        Row(modifier.background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            if (dot != null) { Box(Modifier.size(6.dp).background(dot, CircleShape)); Spacer(Modifier.width(5.dp)) }
            Text(text, color = Color.White.copy(alpha = 0.92f), fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }

    /**
     * A tile whose picture comes toward you a little while you look at it (or point at it), and leans toward the spot you're
     * looking at, with a soft light where your gaze is. The title and the line under it stay put.
     */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun LiftTile(enabled: Boolean = true, onClick: () -> Unit, onLongClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val hovered by src.collectIsHoveredAsState()
        var at by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        val lift by androidx.compose.animation.core.animateFloatAsState(if (hovered && enabled) 1f else 0f, androidx.compose.animation.core.tween(180), label = "lift")
        val ax by androidx.compose.animation.core.animateFloatAsState(if (hovered) at.x else 0f, androidx.compose.animation.core.tween(120), label = "liftX")
        val ay by androidx.compose.animation.core.animateFloatAsState(if (hovered) at.y else 0f, androidx.compose.animation.core.tween(120), label = "liftY")
        val press = remember { MutableInteractionSource() }
        val pressed by press.collectIsPressedAsState()
        val sink by androidx.compose.animation.core.animateFloatAsState(if (pressed) 0.97f else 1f, androidx.compose.animation.core.tween(90), label = "press")
        Box(Modifier.zIndex(lift)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull() ?: continue
                        if (size.width > 0 && size.height > 0) at = androidx.compose.ui.geometry.Offset(
                            (c.position.x / size.width * 2f - 1f).coerceIn(-1f, 1f), (c.position.y / size.height * 2f - 1f).coerceIn(-1f, 1f))
                    }
                }
            }
            .graphicsLayer { scaleX = sink; scaleY = sink }
            .hoverable(src).combinedClickable(interactionSource = press, indication = null, enabled = enabled, onClick = onClick, onLongClick = onLongClick)) {
            CompositionLocalProvider(LocalLift provides Lift(lift, ax, ay)) { content() }
        }
    }

    /** The lift itself, for a tile's picture: closer, a shadow under it, leaning toward the gaze. */
    private fun Modifier.lifted(l: Lift, shape: androidx.compose.ui.graphics.Shape): Modifier = if (l.amount <= 0.001f) this else this.zIndex(1f).graphicsLayer {
        val sc = 1f + 0.06f * l.amount; scaleX = sc; scaleY = sc; translationY = -5.dp.toPx() * l.amount
        rotationY = 7f * l.x * l.amount; rotationX = -6f * l.y * l.amount; cameraDistance = 14f * density
        shadowElevation = 22.dp.toPx() * l.amount; this.shape = shape; clip = false
    }


    @Composable
    private fun FolderTile(name: String, count: Int, mod: Modifier, plex: Boolean = false) {
        val c = if (plex) PlexAmber else skin.fill
        Box(mod.aspectRatio(16f / 9f).background(Color(0xFF12161D), RoundedCornerShape(12.dp)).background(c.copy(alpha = 0.10f), RoundedCornerShape(12.dp)).border(1.dp, c.copy(alpha = 0.3f), RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            Icon(Ic.folder, null, tint = c, modifier = Modifier.size(44.dp))
            Text("$count", Modifier.align(Alignment.BottomEnd).padding(8.dp), color = dim, fontSize = 12.sp)
        }
    }

    @Composable
    private fun AmberPill(text: String, selected: Boolean, onClick: () -> Unit) {
        Box(Modifier.clip(RoundedCornerShape(18.dp)).then(if (selected) Modifier.background(PlexAmber) else Modifier.border(1.dp, PlexAmber, RoundedCornerShape(18.dp))).clickable(onClick = onClick)) {
            Text(text, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), fontSize = 14.sp, color = if (selected) Color.Black else PlexAmber, maxLines = 1)
        }
    }

    /** Plex on the Network page: link an account with a code, pick the server, and pick which libraries come in. */
    @Composable
    private fun PlexSection() {
        val tick = plexTick
        Column(Modifier.fillMaxWidth().padding(bottom = 18.dp).border(1.dp, PlexAmber.copy(alpha = 0.45f), RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Plex", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = PlexAmber)
                if (plexBusy) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = PlexAmber); Spacer(Modifier.width(8.dp)) }
                if (Plex.linked) {
                    Text(Plex.account.ifBlank { "Linked" }, color = dim, fontSize = 13.sp)
                    TextButton(onClick = { Plex.signOut(); plexPin = null; plexSection = ""; plexTick++; if (settings.place == 3) applySettings(settings.copy(place = 0)) }) { Text("Sign out", color = PlexAmber) }
                }
            }
            plexErr?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 13.sp) }
            if (!Plex.linked) {
                val pin = plexPin
                if (pin == null) {
                    Text("Bring in films from a Plex server. They play the original file, never Plex's converted stream, so 3D stays 3D.", color = dim, fontSize = 13.sp)
                    Row { AmberPill("Link a Plex account", true) { linkPlex() } }
                } else {
                    Text("On your phone or computer, go to plex.tv/link and type this code:", fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pin.code.forEach { c -> Box(Modifier.size(50.dp, 60.dp).border(1.5.dp, PlexAmber, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) { Text(c.toString(), fontSize = 30.sp, fontWeight = FontWeight.Bold) } }
                    }
                    Text("Waiting for you… The code lasts ${pin.expiresIn / 60} minutes.", color = dim, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { AmberPill("Open plex.tv/link here", true) { openWeb("https://plex.tv/link") }; Pill("Cancel") { plexPin = null } }
                }
                return@Column
            }
            if (Plex.servers.size > 1) {
                Text("Server", color = dim, fontSize = 13.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Plex.servers.forEach { sv -> AmberPill(sv.name + if (sv.owned) "" else " (shared)", sv.id == Plex.serverId) { Plex.useServer(sv); plexSection = ""; plexTick++; plexRefresh(false) } }
                }
            } else if (Plex.server == null && !plexBusy) Text("No Plex servers on this account yet.", color = dim, fontSize = 13.sp)
            Plex.server?.let { sv ->
                Text(sv.name + (if (Plex.atHome) " · on this network" else ""), fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
                if (Plex.sections.isEmpty() && !plexBusy) Text("No film libraries found on it.", color = dim, fontSize = 13.sp)
                Plex.sections.forEach { sec ->
                    val on = sec.key in Plex.picked
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Ic.folder, null, tint = PlexAmber, modifier = Modifier.size(24.dp)); Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(sec.title)
                            val n3 = Plex.titles.count { t -> t.section == sec.key && kindFor(Item(Plex.uriOf(t), t.name, null)) != 3 }
                            Text("${sec.count} " + (if (sec.type == "show") "shows" else "films") + (if (on) " · in your library" + (if (sec.key in Plex.asFolder) " as a folder" else "") + (if (sec.type == "show") "" else " · $n3 in 3D or VR so far") else ""), color = dim, fontSize = 12.sp)
                        }
                        fun add(folder: Boolean) { Plex.asFolder = if (folder) Plex.asFolder + sec.key else Plex.asFolder - sec.key; Plex.picked = Plex.picked + sec.key; plexTick++; plexRefresh(false) }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (on) {
                                AmberPill("As a folder", sec.key in Plex.asFolder) { Plex.asFolder = if (sec.key in Plex.asFolder) Plex.asFolder - sec.key else Plex.asFolder + sec.key; plexTick++ }
                                AmberPill("Take it out", false) { Plex.picked = Plex.picked - sec.key; plexTick++; plexRefresh(false) }
                            } else {
                                AmberPill("Add as a folder", true) { add(true) }
                                AmberPill(if (sec.type == "show") "Add the shows" else "Add the films", false) { add(false) }
                            }
                        }
                    }
                }
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AmberPill("3D & VR only", Plex.only3D) { Plex.only3D = !Plex.only3D; plexTick++ }
                    Pill(if (plexBusy) "Syncing…" else "Sync now") { plexRefresh(true) }
                    if (sv.owned && Plex.picked.isNotEmpty()) Pill(if (plexScanning) "Plex is looking…" else "Look for new files") { plexScan() }
                    Text(if (plexScanning) "" else if (plexLeft > 0) "Looking for 3D films… $plexLeft to go" else "Synced " + ago(Plex.syncedAt), color = dim, fontSize = 12.sp)
                }
                Text("Look for new files asks the server to go through its folders now, as Scan Library Files does in Plex (only on your own server). Plex doesn't list .iso files or disc folders, so discs stay on your shares. Away from home, Plex may want a Plex Pass or Remote Watch Pass; Plex Relay is never used.", color = dim, fontSize = 12.sp)
            }
        }
    }

    /** Everything about Plex in one place: the account and libraries (as on the Network page), then how it all behaves. */
    @Composable
    private fun PlexSettingsPage() {
        val tick = plexTick
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "Back to Settings", below = true) { page = "settings" }
                Spacer(Modifier.width(14.dp)); Text("Settings  ›  ", fontSize = 24.sp, color = dim); Text("Plex", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = PlexAmber)
            }
            Spacer(Modifier.height(14.dp))
            PlexSection()
            if (!Plex.linked) return@Column
            @Composable fun Head(t: String) = Text(t, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
            @Composable fun Choices(opts: List<String>, sel: Int, pick: (Int) -> Unit) =
                Row(Modifier.padding(vertical = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { opts.forEachIndexed { i, n -> AmberPill(n, sel == i) { pick(i) } } }

            Head("Reaching the server")
            Choices(listOf("Home first, then away", "Home network only", "This address"), Plex.connectMode) { Plex.connectMode = it; plexTick++ }
            if (Plex.connectMode == 2) {
                var typed by remember { mutableStateOf(Plex.address) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(typed, { typed = it }, Modifier.weight(1f), singleLine = true, label = { Text("Server address") }, placeholder = { Text("100.101.102.103:32400") })
                    Spacer(Modifier.width(8.dp)); AmberPill("Use it", true) { Plex.address = typed; plexTick++; plexRefresh(false) }
                }
                Text("A Tailscale address works here: put Tailscale on the server and the headset. Leave off http:// and the port and they're added. For an address out on the internet, type https:// in front so your Plex sign-in isn't sent in the clear.", color = dim, fontSize = 12.sp)
            }
            Text((Plex.using?.let { "Using " + it.substringAfter("://").substringBefore('/') + (if (Plex.atHome) " (home network)" else "") } ?: "Not connected yet.") +
                " Plex Relay is never used: it's too slow for 3D. Away from home, Plex may want a Plex Pass or Remote Watch Pass on the account.", color = dim, fontSize = 12.sp)

            Head("In the library")
            Toggle("Plex tab", "All · This headset · Network · Plex. Off: Plex films still show under All.", Plex.showTab) { Plex.showTab = it; plexTick++ }
            Toggle("3D & VR only in the Plex tab", "Flat films stay out of the Plex tab; search still finds them. The other tabs have their own switch.", Plex.only3D) { Plex.only3D = it; plexTick++ }
            Text("Covers", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            Choices(listOf("Backdrop (wide)", "Poster"), Plex.coverKind) { k ->
                if (k != Plex.coverKind) {
                    Plex.coverKind = k
                    // fetch them again in the new kind, as their tiles show
                    Plex.titles.forEach { t -> val u = Plex.uriOf(t); store.coverFile(u).delete(); coverCache.remove(u) }
                    coverWanted.clear(); coverTick++; plexTick++
                }
            }
            val unknown = Plex.titles.count { it.clueKind == 3 && probeKey(it) !in plexProbe }
            val found = Plex.titles.count { plexProbe[probeKey(it)]?.startsWith("3D") == true }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                Text("3D check: " + (if (plexLeft > 0) "looking, $plexLeft to go" else "${Plex.titles.size - unknown} of ${Plex.titles.size} films known") + (if (found > 0) " · $found found 3D by reading the file" else ""),
                    Modifier.weight(1f), color = dim, fontSize = 13.sp)
                AmberPill("Check again", false) { plexProbe = emptyMap(); store.putMap("plexProbe2", plexProbe); probeJob?.cancel(); probePlex() }
            }

            Head("Watching")
            Toggle("Sync with Plex", "Resume points and watched marks go to the server while you watch and come back from it, so you can switch between the headset and the TV.", Plex.sync) { Plex.sync = it; plexTick++ }
            if (Plex.sync) Toggle("Show it on the server's Now playing", "Off: Plex still hears where you stopped, but not that you're watching.", Plex.nowPlaying) { Plex.nowPlaying = it; plexTick++ }
            TvOptions()
            Text("Intros", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            Choices(listOf("Skip intro button", "Skip them by themselves", "Play them"), when (settings.skipIntro) { 2 -> 1; 0 -> 2; else -> 0 }) { applySettings(settings.copy(skipIntro = when (it) { 1 -> 2; 2 -> 0; else -> 1 })) }
            Text("Where Plex has marked a show's intro.", color = dim, fontSize = 12.sp)

            Head("Quality")
            Text("At home: the original file, always. Nothing is converted, so 3D stays 3D and the sound stays as it is.", color = dim, fontSize = 13.sp)
            Text("Away from home", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            Choices(Plex.qualities.map { it.first }, Plex.awayQuality) { Plex.awayQuality = it; plexTick++ }
            Text("Anything but Original asks Plex to convert it, which plays in 2D (MVC and MV-HEVC lose their second eye, Dolby Vision its colour layer) but needs far less bandwidth.", color = dim, fontSize = 12.sp)
            Toggle("Let Plex convert a file that won't play", "If the original can't play here, ask Plex for a converted version instead of stopping (it plays in 2D).", Plex.convertOnFail) { Plex.convertOnFail = it; plexTick++ }

            Head("Subtitles")
            Toggle("Plex's subtitle files", "Subtitle files the server keeps with a film or episode show up in the player's subtitle list.", Plex.useSubs) { Plex.useSubs = it; plexTick++ }
            Text("A film in more than one place", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.padding(vertical = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Ask me", "Newest resume point", "This headset first", "Plex first").forEachIndexed { i, n -> Pill(n, settings.versionRule == i) { applySettings(settings.copy(versionRule = i)) } }
            }
            Text("Plex films always play the original file. Nothing is converted by the server, so 3D stays 3D and the sound stays as it is.", color = dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }
    }

    /** All / This headset / Network / Plex: where the titles shown come from. Real tabs: words on a line, the one you're on lit. */
    @Composable
    private fun PlaceTabs() {
        val tick = plexTick
        Row(verticalAlignment = Alignment.Bottom) {
            listOf("All", "Local", "Network", "Plex").forEachIndexed { i, n ->
                if (i == 3 && (!Plex.linked || !Plex.showTab)) return@forEachIndexed
                val on = place == i; val c = if (i == 3) PlexAmber else skin.fill
                Column(Modifier.width(IntrinsicSize.Max).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)).clickable { applySettings(settings.copy(place = i)); endSelect() }
                    .padding(horizontal = 14.dp)) {
                    Text(n, Modifier.padding(top = 10.dp, bottom = 9.dp), fontSize = 15.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) (if (i == 3) PlexAmber else LocalContentColor.current) else dim)
                    Box(Modifier.fillMaxWidth().height(2.dp).background(if (on) c else Color.Transparent, RoundedCornerShape(1.dp)))
                }
            }
            if (offlineNow) Text("Offline", Modifier.padding(start = 10.dp, bottom = 9.dp).clip(RoundedCornerShape(8.dp)).background(skin.fill.copy(alpha = 0.18f))
                .clickable { page = "settings" }.padding(horizontal = 10.dp, vertical = 4.dp), color = skin.fill, fontSize = 12.sp)
        }
    }

    /**
     * A row that slides sideways when its contents are wider than the room it has, fading out at an edge that has more
     * beyond it, so it's clear there's something to scroll to.
     */
    @Composable
    private fun SideStrip(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
        val sc = rememberScrollState()
        val bg = if (skin === Skins[0]) Ink else skin.panel
        Box(modifier) {
            Row(Modifier.horizontalScroll(sc), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp), content = content)
            if (sc.canScrollBackward) Box(Modifier.align(Alignment.CenterStart).width(28.dp).height(34.dp).background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(bg, bg.copy(alpha = 0f)))))
            if (sc.canScrollForward) Box(Modifier.align(Alignment.CenterEnd).width(28.dp).height(34.dp).background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(bg.copy(alpha = 0f), bg))))
        }
    }

    /** A quieter choice under the tabs (a Plex library): just the word, lit in Plex's colour when it's the one shown. */
    @Composable
    private fun SubTab(text: String, on: Boolean, colour: Color = PlexAmber, onHold: (() -> Unit)? = null, onClick: () -> Unit) {
        Text(text, Modifier.clip(RoundedCornerShape(6.dp)).combinedClickable(onClick = onClick, onLongClick = onHold).padding(horizontal = 4.dp, vertical = 6.dp), fontSize = 14.sp,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) colour else LocalContentColor.current.copy(alpha = 0.72f), maxLines = 1)
    }

    /** A small on/off with a dot instead of a switch, for a row that should stay light. */
    @Composable
    private fun DotToggle(text: String, on: Boolean, colour: Color = PlexAmber, onClick: () -> Unit) {
        Row(Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).then(if (on) Modifier.background(colour, CircleShape) else Modifier.border(1.5.dp, dim, CircleShape)))
            Spacer(Modifier.width(7.dp)); Text(text, fontSize = 13.sp, color = if (on) LocalContentColor.current else dim)
        }
    }

    private fun details(it: Item) { if (it.name.endsWith(".iso", true)) openUri(Uri.parse(it.uri), it.recent, false) else fileCard = it }

    // ---- TV shows: episodes are titles like any other; the library shows each show once, and its page lists the episodes

    /** A TV episode: its show (a key to group by, and the name to show), season and number, and its own title. */
    private data class Ep(val showKey: String, val show: String, val season: Int, val ep: Int, val title: String)
    private val epMemo = java.util.concurrent.ConcurrentHashMap<String, Any>()     // an Ep, or noEp for a film
    private val noEp = Any()
    private val sxe = Regex("^(.*?)[\\s._\\-\\[(]*[Ss](\\d{1,2})[\\s._\\-]*[Ee](\\d{1,3})(.*)$")
    private val nxn = Regex("^(.*?)[\\s._\\-]+(\\d{1,2})x(\\d{2,3})(?![0-9])(.*)$")
    private val epJunk = Regex("(?i)(^|[\\s._\\-\\[(])(480p|576p|720p|1080p|2160p|4k|x264|x265|h264|h265|hevc|web|webrip|web-dl|hdtv|bluray|brrip|dvdrip|hdrip|aac|ac3|dts|proper|repack|10bit)([\\s._\\-\\])]|$).*$")
    private val dotsRe = Regex("[._]+"); private val spacesRe = Regex("\\s+"); private val showYear = Regex("\\s*\\(?(19|20)\\d{2}\\)?$")

    /** The episode a title is, from Plex, or from a file name like Show.Name.S01E02 or Show Name - 1x02; null for a film. */
    private fun epOf(it: Item): Ep? = epMemo.getOrPut(it.uri) { findEp(it) ?: noEp } as? Ep
    private fun findEp(it: Item): Ep? = run {
        val t = if (Plex.isPlex(it.uri)) Plex.titleOf(it.uri) else null
        when {
            t != null -> if (t.isEpisode) Ep("plex:" + t.showKey, t.show, t.season, t.ep, t.title) else null
            Plex.isPlex(it.uri) || it.name.endsWith(".iso", true) -> null
            else -> {
                val base = it.name.substringBeforeLast('.')
                val m = sxe.find(base) ?: nxn.find(base)
                if (m == null) null else {
                    fun clean(x: String) = x.replace(dotsRe, " ").replace(spacesRe, " ").trim(' ', '-')
                    var show = clean(m.groupValues[1]).replace(showYear, "").trim()
                    if (show.isEmpty()) show = it.dir.substringAfterLast('/').ifBlank { "Unknown show" }
                    Ep("loc:" + show.lowercase(), show, m.groupValues[2].toInt(), m.groupValues[3].toInt(), clean(epJunk.replace(m.groupValues[4], "")))
                }
            }
        }
    }
    private fun isEp(it: Item) = epOf(it) != null

    // ---- extras: trailers, featurettes, deleted scenes and the like, kept with their film (Plex and Jellyfin name them this way)

    /** Where a file is, as a path from its drive or share ("" for files that aren't in a folder the app knows). */
    private val pathMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun pathOf(uri: String): String = pathMemo.getOrPut(uri) {
        try { when {
            Net.isNet(uri) -> Uri.decode(uri.removePrefix("smb://"))
            uri.startsWith("content://") && android.provider.DocumentsContract.isDocumentUri(this, Uri.parse(uri)) ->
                android.provider.DocumentsContract.getDocumentId(Uri.parse(uri)).takeIf { it.contains('/') } ?: ""
            else -> ""
        } } catch (e: Exception) { "" }
    }
    /** Folders that only ever hold extras, and words that do when a film sits next to the folder ("Other" alone could be films). */
    private val extraDirs = setOf("extras", "featurettes", "featurette", "behind the scenes", "behindthescenes", "deleted scenes", "deletedscenes", "trailers",
        "special features", "specialfeatures", "bonus features", "bonus material", "bonus", "samples", "sample", "making of")
    private val maybeExtraDirs = setOf("other", "others", "scenes", "shorts", "interviews", "extra", "trailer", "bts")
    private val extraFile = Regex("(?i)(?:^|[._\\-]|\\s-\\s?)(trailer|teaser|featurette|behindthescenes|behind[ ._-]the[ ._-]scenes|deleted(?:[ ._-]?scene)?|interview|scene|short|other|extra|sample|making[ ._-]of)s?[ ._-]?\\d{0,2}$")
    private fun extraKind(w: String): String { val x = w.lowercase().replace(Regex("[ ._-]+"), " ")
        return when {
            x.startsWith("trailer") || x.startsWith("teaser") -> "Trailers"; x.startsWith("featurette") -> "Featurettes"
            x.startsWith("behind") || x.startsWith("making") || x == "bts" -> "Behind the scenes"; x.startsWith("deleted") -> "Deleted scenes"
            x.startsWith("interview") -> "Interviews"; x.startsWith("scene") -> "Scenes"; x.startsWith("short") -> "Shorts"; x.startsWith("sample") -> "Samples"
            else -> "Extras"
        } }

    /** The extras found in a list, and the film each belongs to (its kind with it). */
    private class Extras(val byOwner: Map<String, List<Pair<Item, String>>>, val all: Set<String>)
    @Volatile private var extrasNow: Map<String, List<Pair<Item, String>>> = emptyMap()

    private fun extrasIn(list: List<Item>): Extras {
        class C(val it: Item, val dir: String, val base: String)
        val cs = list.mapNotNull { val p = pathOf(it.uri); if (p.isEmpty() || isEp(it)) null else C(it, p.substringBeforeLast('/', ""), p.substringAfterLast('/').substringBeforeLast('.')) }
        // each extra: its kind, the folder its film would be in, and whether its name alone settles it
        class X(val c: C, val kind: String, val home: String, val sure: Boolean)
        val xs = ArrayList<X>(); val isX = HashSet<C>()
        for (c in cs) {
            val m = extraFile.find(c.base)
            if (m != null) { xs.add(X(c, extraKind(m.groupValues[1]), c.dir, true)); isX.add(c); continue }
            val parts = c.dir.split('/')
            for (i in parts.indices.reversed()) {
                val w = parts[i].lowercase().replace(Regex("[._-]+"), " ").trim()
                if (w in extraDirs || w in maybeExtraDirs) { xs.add(X(c, extraKind(w), parts.take(i).joinToString("/"), w in extraDirs)); isX.add(c); break }
            }
        }
        if (xs.isEmpty()) return Extras(emptyMap(), emptySet())
        val films = cs.filter { it !in isX }.groupBy { it.dir }
        val by = HashMap<String, MutableList<Pair<Item, String>>>(); val all = HashSet<String>()
        for (x in xs) {
            val near = films[x.home].orEmpty()
            if (near.isEmpty() && !x.sure) continue          // "Other" with no film beside it: a folder of films, not extras
            all.add(x.c.it.uri)
            fun key(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            val xk = key(x.c.base)
            val owner = near.firstOrNull { f -> key(f.base).let { k -> k.isNotEmpty() && (xk.startsWith(k) || xk.startsWith(k.replace(Regex("\\s(19|20)\\d\\d\\b.*$"), ""))) } }
                ?: near.singleOrNull() ?: continue     // several films beside it and no name to go by: it stays an extra of none
            by.getOrPut(owner.it.uri) { mutableListOf() }.add(x.c.it to x.kind)
        }
        return Extras(by.mapValues { (_, l) -> l.sortedWith(compareBy({ it.second }, { it.first.title.lowercase() })) }, all)
    }

    /** A film's extras, by kind: tap one to play it. */
    @Composable
    private fun ExtraFiles(uri: String) {
        val l = extrasNow[uri].orEmpty()
        if (l.isEmpty()) return
        Column(Modifier.padding(top = 12.dp)) {
            Text("Extras", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            l.groupBy { it.second }.forEach { (kind, items) ->
                Text(kind, color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                items.forEach { (x, _) ->
                    val p = progress[x.uri]
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { fileCard = null; playItem(x) }.padding(vertical = 6.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Ic.play, null, Modifier.size(16.dp), tint = skin.fill); Spacer(Modifier.width(10.dp))
                        Text(x.title.replace(extraFile, "").trim(' ', '-', '.', '_').ifBlank { x.title }, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (p?.watched == true) Text("✓", color = skin.fill, fontSize = 14.sp) else if ((p?.pos ?: 0L) > 0) Text(fmtTime(p!!.pos), color = dim, fontSize = 12.sp)
                    }
                }
            }
        }
    }
    private fun isShow(uri: String) = uri.startsWith("show://")
    private fun epOrder(l: List<Item>) = l.groupBy { (epOf(it)?.season ?: 0) to (epOf(it)?.ep ?: 0) }
        .map { (_, copies) -> copies.maxByOrNull { progress[it.uri]?.at ?: 0L } ?: copies[0] }
        .sortedWith(compareBy({ epOf(it)?.season ?: 0 }, { epOf(it)?.ep ?: 0 }))

    /** One library tile standing for a whole show. */
    private fun showItem(key: String, eps: List<Item>): Item = Item("show://$key", epOf(eps[0])!!.show, null, "", epOf(eps[0])!!.show)
    /** The picture for a show's tile: Plex's own picture of the show, or a frame from its first episode. */
    private fun showCover(key: String, eps: List<Item>): String = if (key.startsWith("plex:")) "show://$key" else epOrder(eps).first().let { it.recent?.uri ?: it.uri }

    /** The episode to play next: the one you're partway through, else the one after the last you finished, else the first. */
    private fun nextEpisode(sorted: List<Item>): Item? {
        val latest = sorted.filter { (progress[it.uri]?.at ?: 0L) > 0 }.maxByOrNull { progress[it.uri]!!.at } ?: return sorted.firstOrNull { progress[it.uri]?.watched != true } ?: sorted.firstOrNull()
        val p = progress[latest.uri]!!
        if (p.pos > 0) return latest
        val i = sorted.indexOf(latest)
        return sorted.drop(i + 1).firstOrNull { progress[it.uri]?.watched != true }
    }
    private fun epWatched(v: Item): Boolean = progress[v.uri]?.watched ?: (v.recent != null && v.recent.positionMs == 0L)
    private fun epLength(v: Item): Long = progress[v.uri]?.dur?.takeIf { it > 0 } ?: Plex.titleOf(v.uri)?.durationMs ?: 0L
    private fun showLine(eps: List<Item>): String {
        val seasons = eps.map { epOf(it)!!.season }.distinct().size
        val n = nextEpisode(epOrder(eps))?.let { e -> epOf(e)!!.let { " · next S${it.season} · E${it.ep}" } } ?: ""
        val count = epOrder(eps).size   // an episode in two places counts once
        return (if (seasons > 1) "$seasons seasons · " else "") + "$count episode" + (if (count == 1) "" else "s") + n
    }

    /** A show's page: its seasons as quiet tabs, its episodes as a list, and a button for the one to watch next. */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun ShowPage(key: String, eps: List<Item>) {
        val sorted = epOrder(eps)
        val name = epOf(sorted[0])!!.show
        val seasons = sorted.map { epOf(it)!!.season }.distinct()
        val next = nextEpisode(sorted)
        var picked by remember(key) { mutableStateOf(next?.let { epOf(it)!!.season } ?: seasons.first()) }
        val season = if (picked in seasons) picked else seasons.first()
        val accent = if (key.startsWith("plex:")) PlexAmber else skin.fill
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(28.dp)) {
            item(key = "head") {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBtn(Ic.back, "Back to the library", below = true) { showOpen = null }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(name + (if (seasons.size > 1) "  ›  " + (if (season == 0) "Specials" else "Season $season") else ""), fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(showLine(eps).substringBefore(" · next") + " · " + placeName(sorted[0].uri).substringBefore(" · "), color = dim, fontSize = 14.sp)
                        }
                        if (sorted.any { downloadable(it.uri) }) {
                            val inSeason = sorted.filter { epOf(it)!!.season == season && downloadable(it.uri) }
                            val left = inSeason.filter { Downloads.of(it.uri) == null }
                            val sName = if (season == 0) "Specials" else if (seasons.size > 1) "Season $season" else "the show"
                            if (left.isNotEmpty()) Pill("Download $sName") { download(left) }
                            else if (inSeason.all { Downloads.of(it.uri)?.done == true }) Text("Downloaded", color = dim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 8.dp))
                            Spacer(Modifier.width(10.dp))
                        }
                        next?.let { n ->
                            val e = epOf(n)!!; val p = progress[n.uri]
                            Button(onClick = { playItem(n) }, enabled = !busy) { Text((if ((p?.pos ?: 0L) > 0) "Resume" else "Play") + " S${e.season} · E${e.ep}") }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (seasons.size > 1) SideStrip(Modifier.fillMaxWidth()) {
                        seasons.forEach { s -> SubTab(if (s == 0) "Specials" else "Season $s", s == season, accent) { picked = s } }
                    }
                    Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp).height(1.dp).background(LocalContentColor.current.copy(alpha = 0.12f)))
                }
            }
            items(sorted.filter { epOf(it)!!.season == season }, key = { "e:" + it.uri }) { v ->
                val e = epOf(v)!!; val p = progress[v.uri]
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (v == next) accent.copy(alpha = 0.08f) else Color.Transparent)
                    .combinedClickable(enabled = !busy, onClick = { playItem(v) }, onLongClick = { holdMenu = v }).padding(vertical = 8.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${e.ep}", Modifier.width(36.dp), color = dim, fontSize = 16.sp)
                    Cover(v.recent?.uri ?: v.uri, v.name, Modifier.width(128.dp).height(72.dp), v)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.title.ifBlank { "Episode ${e.ep}" }, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(epLength(v).takeIf { it > 0 }?.let { fmtLeft(it) }, p?.takeIf { it.pos > 0 }?.let { "stopped at " + fmtTime(it.pos) }, if (v == next && (p?.pos ?: 0L) == 0L) "next" else null).joinToString(" · "),
                            color = dim, fontSize = 13.sp)
                    }
                    val d = Downloads.of(v.uri)
                    if (d != null && !d.done) Text(when (d.state) { "paused" -> "Paused"; "failed", "waiting" -> "Waiting"; "queued" -> "Queued"; else -> "${(d.fraction * 100).toInt()}%" },
                        color = accent, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp, end = 14.dp))
                    if (epWatched(v)) Text("✓", color = accent, fontSize = 18.sp, modifier = Modifier.padding(horizontal = 10.dp))
                    // download: the arrow; downloaded, it's lit (pinch it for the choices, Remove among them)
                    if (downloadable(v.uri)) IconBtn(if (d?.done == true) Ic.downloaded else Ic.download, when { d == null -> "Download"; d.done -> "Downloaded · choices"; else -> "Downloading · cancel" }, 40.dp) {
                        when { d == null -> download(listOf(v)); d.done -> holdMenu = v; else -> Downloads.remove(this@MainActivity, v.uri) }
                    }
                    IconBtn(Ic.info, "Details", 40.dp) { details(v) }
                }
            }
        }
    }

    // ---- after an episode: the next one counts down and plays; Plex's intro and credits markers

    private var curMarkers = listOf<Plex.Marker>()
    private var introDone = false
    private var skipIntroAt by mutableStateOf<Long?>(null)          // an intro is on: where it ends (the Skip intro button)
    private var upNext by mutableStateOf<Item?>(null)                // the episode counting down to play next
    private var upNextLeft by mutableStateOf(0)
    private var upNextJob: Job? = null
    private var upNextDeclined = false
    private var converting by mutableStateOf(false)                  // playing a stream Plex converts, not the original file
    private var convOffset = 0L                                       // where that stream started in the film (it counts from 0)
    private var convKbps = 0

    /** The title playing now, as a library entry. */
    private fun currentItem(): Item? { val u = discUri?.toString() ?: return null; return Item(u, fileName, recents.firstOrNull { it.uri == u }, "", fileName) }

    /** The episode after the one playing, in season and episode order. */
    private fun nextAfterCurrent(): Item? {
        val cur = currentItem() ?: return null
        val e = epOf(cur) ?: return null
        val eps = epOrder(items().filter { epOf(it)?.showKey == e.showKey })
        val i = eps.indexOfFirst { epOf(it)?.season == e.season && epOf(it)?.ep == e.ep }
        return if (i >= 0) eps.getOrNull(i + 1) else null
    }

    private fun resetNextUp() { curMarkers = emptyList(); introDone = false; skipIntroAt = null; upNext = null; upNextJob?.cancel(); upNextDeclined = false }

    /** Called a couple of times a second while a file plays: the intro button, and the countdown once the credits start. */
    private fun watchMarkers(pos: Long) {
        val intro = curMarkers.firstOrNull { it.type == "intro" && pos >= it.startMs && pos < it.endMs - 1500 }
        if (intro != null && !introDone) {
            when (settings.skipIntro) {
                2 -> { introDone = true; seekTo(intro.endMs); note("Skipped the intro") }
                1 -> if (skipIntroAt != intro.endMs) { skipIntroAt = intro.endMs; nextUpRoom() }
            }
        } else if (skipIntroAt != null) { skipIntroAt = null; nextUpRoom() }
        val dur = playingTitle?.durationMs ?: 0L
        val credits = curMarkers.lastOrNull { it.type == "credits" }
        if (settings.autoNext && settings.nextAtCredits && credits != null && dur > 0 && credits.startMs > dur * 0.7 && pos >= credits.startMs && upNext == null && !upNextDeclined) { if (!startUpNext()) upNextDeclined = true }   // no next episode: don't look again
    }

    /** The next episode counts down on the controls; it plays when the count reaches 0, or at once with Play now. */
    private fun startUpNext(): Boolean {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return false
        val n = nextAfterCurrent() ?: return false
        upNext = n; upNextLeft = settings.nextCountdown; skipIntroAt = null
        nextUpRoom()
        upNextJob?.cancel()
        upNextJob = lifecycleScope.launch {
            while (upNextLeft > 0) { delay(1000); if (upNext !== n) return@launch; upNextLeft-- }
            if (upNext === n) playUpNext()
        }
        return true
    }

    private fun playUpNext() {
        val n = upNext ?: return
        upNext = null; upNextJob?.cancel()
        stopPlayback(finished = true)      // the credits can be several minutes long; it still counts as watched (and Plex hears so last)
        playItem(n)
    }

    private fun cancelUpNext() {
        upNext = null; upNextJob?.cancel(); upNextDeclined = true
        if (exo?.playbackState == Player.STATE_ENDED) stopPlayback() else nextUpRoom()
    }

    /** A converted stream can't jump on its own: Plex starts converting again from the new spot. */
    private var reconvertJob: Job? = null
    private fun reconvert(ms: Long) {
        val u = discUri?.toString() ?: return
        val p = exo ?: return
        reconvertJob?.cancel()
        reconvertJob = lifecycleScope.launch {
            val src = withContext(Dispatchers.IO) { Plex.convertUrl(u, ms, convKbps) } ?: run { note("Plex didn't answer"); return@launch }
            if (exo !== p) return@launch
            convOffset = ms; positionMs = ms
            p.setMediaItem(MediaItem.fromUri(src)); p.prepare(); p.play()
        }
    }

    /** The row above the bar while the next episode counts down, or while an intro can be skipped. */
    @Composable
    private fun NextUpRow() {
        val k = playerSkin
        Row(Modifier.background(Color(0xE6000000), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val n = upNext
            if (n != null) {
                val e = epOf(n)
                Text("Next: " + (e?.let { "S${it.season} · E${it.ep}" + (if (it.title.isNotBlank()) " · " + it.title else "") } ?: n.title) + " in $upNextLeft s",
                    color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 360.dp))
                HoverPill("Play now", true) { playUpNext() }
                HoverPill("Cancel", false) { cancelUpNext() }
            } else skipIntroAt?.let { end ->
                Text("Intro", color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
                HoverPill("Skip intro", true) { introDone = true; skipIntroAt = null; nextUpRoom(); seekTo(end) }
            }
        }
    }

    /** A button that comes toward you a little and lights its edge while you look at it. */
    @Composable
    private fun HoverPill(text: String, primary: Boolean, onClick: () -> Unit) {
        val k = playerSkin
        val src = remember { MutableInteractionSource() }
        val hov by src.collectIsHoveredAsState()
        val a by androidx.compose.animation.core.animateFloatAsState(if (hov) 1f else 0f, androidx.compose.animation.core.tween(120), label = "hoverPill")
        Box(Modifier.graphicsLayer { val sc = 1f + 0.07f * a; scaleX = sc; scaleY = sc }
            .clip(RoundedCornerShape(20.dp)).background(if (primary) k.fill else Color.White.copy(alpha = 0.10f + 0.14f * a))
            .border(1.5.dp, Color.White.copy(alpha = 0.6f * a), RoundedCornerShape(20.dp))
            .hoverable(src).clickable(interactionSource = src, indication = null, onClick = onClick).padding(horizontal = 16.dp, vertical = 9.dp)) {
            Text(text, color = if (primary) Color.Black else Color.White, fontSize = 14.sp, fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
        }
    }

    /** Pinch and hold on a Continue watching film: take it off the row, mark it watched, or look at its details. */
    @Composable
    /** What can be done with a title: the pinch-and-hold menu, and the same choices on its details card. */
    private fun choicesFor(it: Item, onCard: Boolean): List<Pair<String, () -> Unit>> {
        val c = ArrayList<Pair<String, () -> Unit>>()
        epOf(it)?.let { e -> c.add("Go to the show" to { libPath = ""; search = ""; searchOpen = false; showOpen = e.showKey }) }
        val p = progress[it.uri]
        if (onCard) c.add((if (p?.watched == true) "Mark as not watched" else "Mark as watched") to { markWatched(listOf(it), p?.watched != true) })
        else { c.add("Remove from Continue watching" to { markWatched(listOf(it), false) }); c.add("Mark as watched" to { markWatched(listOf(it), true) }) }
        if (!onCard) c.add("Play from the start" to { playItem(it, true) })
        if (!onCard) extrasNow[it.uri]?.size?.let { n -> c.add((if (n == 1) "The extra" else "The $n extras") to { details(it) }) }
        if (downloadable(it.uri)) Downloads.of(it.uri).let { d ->
            when {
                d == null -> c.add("Download to the headset" to { download(listOf(it)) })
                d.done -> c.add("Remove the download" to { Downloads.remove(this@MainActivity, it.uri) })
                else -> c.add("Cancel the download" to { Downloads.remove(this@MainActivity, it.uri) })
            }
        }
        if (onCard) { c.add("Rename" to { renaming = it }); c.add("Label as…" to { labelFor = listOf(it) }) }
        else c.add("Details" to { details(it) })
        return c
    }

    @Composable
    private fun HoldMenu(it: Item) {
        AlertDialog(onDismissRequest = { holdMenu = null },
            title = { Text(it.title) },
            text = {
                Column {
                    choicesFor(it, false).forEach { (t, act) ->
                        Text(t, Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { holdMenu = null; act() }.padding(horizontal = 10.dp, vertical = 12.dp), fontSize = 15.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { holdMenu = null }) { Text("Close") } })
    }

    /** Says what titles really are when their names got it wrong; video files get a 3D format (also used when they play). */
    @Composable
    private fun LabelCard(items: List<Item>) {
        val discs = items.all { it.name.endsWith(".iso", true) }
        val opts = if (discs) listOf(0 to "Work it out from the disc", 2 to "3D disc", 1 to "2D disc")
            else listOf(0 to "Work it out from the name", 1 to "2D", 2 to "3D side by side", 3 to "3D half side by side", 4 to "3D over-under", 5 to "3D half over-under",
                6 to "3D MV-HEVC", 9 to "3D anaglyph", 7 to "VR180 side by side", 8 to "VR180 over-under")
        val cur = if (items.size == 1) (if (discs) disc3d[items[0].uri]?.let { if (!it.endsWith("!")) 0 else if (it.startsWith("3D")) 2 else 1 } ?: 0 else pickedLayout(items[0].uri)) else -1
        AlertDialog(onDismissRequest = { labelFor = null },
            title = { Text(if (items.size == 1) items[0].title else "${items.size} titles") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(if (discs) "What is it?" else "What is it? This is also the 3D format it plays in." + (if (items.any { it.name.endsWith(".iso", true) }) " Discs in the selection are left as they are." else ""), color = dim, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    opts.forEach { (code, n) ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (code == cur) skin.fill.copy(alpha = 0.16f) else Color.Transparent)
                            .clickable { labelAs(if (discs) items else items.filter { !it.name.endsWith(".iso", true) }, code) }.padding(horizontal = 10.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(n, Modifier.weight(1f), fontSize = 15.sp)
                            if (code == cur) Text("✓", color = skin.fill)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { labelFor = null }) { Text("Close") } })
    }

    /** Which copy of a film to play, when it's in more than one place. */
    @Composable
    private fun VersionsCard(g: List<Item>) {
        val newest = g.maxByOrNull { progress[it.uri]?.at ?: 0L }?.takeIf { (progress[it.uri]?.at ?: 0L) > 0 }
        var always by remember { mutableStateOf(false) }
        fun go(v: Item, fromStart: Boolean) { if (always) applySettings(settings.copy(versionRule = 1)); versionsFor = null; playItem(v, fromStart) }
        AlertDialog(onDismissRequest = { versionsFor = null },
            title = { Text(g.first().title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("In ${g.size} places. Which one?", color = dim, fontSize = 14.sp)
                    g.forEach { v ->
                        val p = progress[v.uri]; val t = if (Plex.isPlex(v.uri)) Plex.titleOf(v.uri) else null
                        val col = if (placeOf(v.uri) == 3) PlexAmber else skin.fill
                        Column(Modifier.fillMaxWidth().border(if (v == newest) 2.dp else 1.dp, if (v == newest) col else Line, RoundedCornerShape(14.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(placeName(v.uri), Modifier.weight(1f), color = col, fontSize = 14.sp)
                                Chip(tagOf(v), kindColor(kindFor(v)))
                            }
                            Text(t?.file?.substringAfterLast('/') ?: v.name, color = dim, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (t != null) Text(listOf(t.resolution.takeIf { it.isNotBlank() }?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() }, t.video.uppercase().ifBlank { null },
                                t.audio.uppercase().ifBlank { null }, t.size.takeIf { it > 0 }?.let { "%.1f GB".format(it / 1e9) }).filterNotNull().joinToString(" · "), fontSize = 13.sp)
                            Text((p?.takeIf { it.pos > 0 }?.let { "Stopped at " + fmtTime(it.pos) } ?: if (p?.watched == true) "Watched" else "Not started") + (if (v == newest) " · the newest" else ""), fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                val resumable = (p?.pos ?: 0L) > 0 && settings.alwaysResume
                                Pill(if (resumable) "Resume at " + fmtTime(p!!.pos) else "Play", true) { go(v, false) }
                                if (resumable) Pill("Start over") { go(v, true) }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { always = !always }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = always, onCheckedChange = null); Spacer(Modifier.width(8.dp))
                        Text("Next time, play the one with the newest resume point without asking. Settings › Plex can change this.", fontSize = 13.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { versionsFor = null }) { Text("Close") } })
    }

    /** What the library shows: built only when something it depends on changes (it read every title again on every redraw before). */
    private class LibModel(val every: List<Item>, val q: List<String>, val subs: java.util.SortedMap<String, List<Item>>, val all: List<Item>, val films: List<Item>,
        val groups: List<List<Item>>, val versionsOf: Map<String, List<Item>>, val showEps: Map<String, List<Item>>, val hasShows: Boolean, val hasFilms: Boolean,
        val kindPick: Int, val shown: List<Item>, val cont: List<Item>)

    private fun libModel(): LibModel {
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
        // the same film in more than one place shows once; picking it asks which (or follows the rule in Settings)
        val films = all.filter { !isEp(it) }
        val groups = versionGroups(films)
        val versionsOf = groups.filter { it.size > 1 }.associate { it.first().uri to it }
        // a show is one tile, standing where its first episode sorts
        val showEps = all.filter { isEp(it) }.groupBy { epOf(it)!!.showKey }
        val filmFirst = groups.map { it.first().uri }.toHashSet()
        val merged = ArrayList<Item>(); val seenShow = HashSet<String>()
        for (it in all) { val e = epOf(it); if (e != null) { if (seenShow.add(e.showKey)) merged.add(showItem(e.showKey, showEps[e.showKey]!!)) } else if (it.uri in filmFirst) merged.add(it) }
        val hasShows = every.any { isEp(it) }; val hasFilms = every.any { !isEp(it) }
        val kindPick = if (hasShows && hasFilms) settings.filmsShows else 0
        val shown = merged.filter { m -> when (kindPick) { 1 -> !isShow(m.uri); 2 -> isShow(m.uri); else -> true } }
        // Continue watching: what was started and not finished, newest first, from the places this tab shows
        val cont = if (libPath.isEmpty() && q.isEmpty() && !selecting && !privateView) {
            val f = versionGroups(every.filter { !isEp(it) && (progress[it.uri]?.pos?.let { p -> p > 0 } ?: ((it.recent?.positionMs ?: 0) > 0)) })
                .map { g -> g.maxByOrNull { progress[it.uri]?.at ?: 0L }!! }.map { it to (progress[it.uri]?.at ?: 0L) }
            val s = every.filter { isEp(it) }.groupBy { epOf(it)!!.showKey }.values.mapNotNull { eps ->
                val sorted = epOrder(eps)
                val latest = sorted.maxByOrNull { progress[it.uri]?.at ?: 0L } ?: return@mapNotNull null
                val at = progress[latest.uri]?.at ?: 0L
                val n = nextEpisode(sorted)
                if (at <= 0L || n == null) null else if ((progress[n.uri]?.pos ?: 0L) > 0 || progress[latest.uri]?.watched == true) n to at else null
            }
            if (kindPick == 1) f.sortedByDescending { it.second }.map { it.first }.take(30)
            else if (kindPick == 2) s.sortedByDescending { it.second }.map { it.first }.take(30)
            else (f + s).sortedByDescending { it.second }.map { it.first }.take(30)
        } else emptyList()
        return LibModel(every, q, subs, all, films, groups, versionsOf, showEps, hasShows, hasFilms, kindPick, shown, cont)
    }

    @OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
    @Composable
    private fun Library() {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openUri(uri, null, true) }
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) addFolder(uri) }
        val model by remember { derivedStateOf { libModel() } }
        val m = model
        val every = m.every; val here = libPath; val q = m.q; val subs = m.subs; val all = m.all; val films = m.films; val groups = m.groups
        val versionsOf = m.versionsOf; val showEps = m.showEps; val hasShows = m.hasShows; val hasFilms = m.hasFilms; val kindPick = m.kindPick
        val shown = m.shown; val cont = m.cont
        // a show's page, when one is open
        showOpen?.let { k ->
            val eps = every.filter { epOf(it)?.showKey == k }
            if (eps.isNotEmpty()) { ShowPage(k, eps); return } else LaunchedEffect(k) { showOpen = null }
        }
        fun epsOf(it: Item) = showEps[it.uri.removePrefix("show://")] ?: emptyList()
        fun play(it: Item) { if (isShow(it.uri)) showOpen = it.uri.removePrefix("show://") else versionsOf[it.uri]?.let { g -> playGroup(g) } ?: playItem(it) }
        fun status(it: Item): String {
            if (isShow(it.uri)) return showLine(epsOf(it))
            val p = progress[it.uri]
            val s = when { p != null && p.pos > 0 -> "Stopped at " + fmtTime(p.pos); p?.watched == true -> "Watched"; p != null -> "New"
                else -> it.recent?.takeIf { r -> r.positionMs > 0 }?.let { r -> "Stopped at " + fmtTime(r.positionMs) } ?: if (it.recent != null) "Watched" else "New" }
            return versionsOf[it.uri]?.let { g -> "$s · ${g.size} versions" } ?: if (place == 0 && !Plex.isPlex(it.uri) && !settings.gallery) "$s · ${tagOf(it)}" else s
        }
        fun uris(it: Item) = if (isShow(it.uri)) epsOf(it).map { v -> v.uri } else versionsOf[it.uri]?.map { v -> v.uri } ?: listOf(it.uri)
        fun picked(it: Item) = uris(it).let { u -> u.isNotEmpty() && u.all { x -> x in selected } }
        fun coverOf(it: Item) = if (isShow(it.uri)) showCover(it.uri.removePrefix("show://"), epsOf(it)) else it.recent?.uri ?: it.uri
        fun tap(it: Item) { if (selecting) selected = if (picked(it)) selected - uris(it).toSet() else selected + uris(it) else play(it) }
        fun hold(it: Item) { selecting = true; selected = selected + uris(it) }
        val open = { name: String -> libPath = if (here.isEmpty()) name else "$here/$name"; endSelect() }
        fun pathOf(name: String) = if (here.isEmpty()) name else "$here/$name"
        fun tapFolder(name: String) { if (selecting) { val f = pathOf(name); selFolders = if (f in selFolders) selFolders - f else selFolders + f } else open(name) }
        fun holdFolder(name: String) { selecting = true; selFolders = selFolders + pathOf(name) }
        @Composable
        fun Checked() = Box(Modifier.fillMaxSize().background(Color(0x66000000), RoundedCornerShape(12.dp)).border(3.dp, skin.fill, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { Text("✓", fontSize = 34.sp, color = Color.White) }

        // only what's on screen is drawn: a big Plex library is hundreds of tiles
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(28.dp)) {
            item(key = "head") {
                Column {
                    Header {
                        if (libPath.isNotEmpty()) IconBtn(Ic.back, "Up a folder", below = true) { libPath = libPath.substringBeforeLast('/', ""); endSelect() }
                        else if (privateView) IconBtn(Ic.back, "Back to the library", below = true) { privateView = false; endSelect() }
                        IconBtn(if (settings.gallery) Ic.list else Ic.grid, if (settings.gallery) "List view" else "Gallery view", below = true) { applySettings(settings.copy(gallery = !settings.gallery)) }
                        IconBtn(Ic.folder, "Add a folder", below = true) { folderPicker.launch(null) }
                        IconBtn(Ic.network, "Network", below = true) { page = "network" }
                        IconBtn(Ic.gear, "Settings", below = true) { page = "settings" }
                        Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open file") }
                        DownloadsChip()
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
                }
            }
            item(key = "tools") {
                Column {
                    if (selecting) Row(Modifier.fillMaxWidth().padding(bottom = 12.dp).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val n = selected.size + selFolders.size
                        Text("$n selected", Modifier.padding(end = 8.dp), fontSize = 15.sp)
                        Pill("New folder") { folderDialog = "new" }
                        if (n > 0) Pill("Move to folder") { folderDialog = "move" }
                        if (selected.isNotEmpty()) Pill("Remove from library") { removeSelected() }
                        if (n > 0) Pill(if (privateView) "Move back to the library" else "Move to private") { shelveSelected() }
                        if (selected.size == 1 && selFolders.isEmpty()) Pill("Rename") { renaming = all.firstOrNull { it.uri in selected } }
                        if (selected.isNotEmpty() && selFolders.isEmpty()) Pill("Label as…") { labelFor = all.filter { it.uri in selected } }
                        if (selected.isNotEmpty() && selFolders.isEmpty()) Pill("Watched") { markWatched(all.filter { it.uri in selected }, true); endSelect() }
                        if (selected.isNotEmpty() && selFolders.isEmpty()) Pill("Not watched") { markWatched(all.filter { it.uri in selected }, false); endSelect() }
                        val dlSel = selected.filter { downloadable(it) }
                        if (dlSel.any { Downloads.of(it) == null }) Pill("Download") { download(all.filter { it.uri in dlSel }); endSelect() }
                        if (dlSel.any { Downloads.of(it) != null }) Pill("Remove download") { dlSel.forEach { Downloads.remove(this@MainActivity, it) }; endSelect() }
                        if (selFolders.size == 1 && selected.isEmpty()) Pill("Rename") { folderDialog = "rename" }
                        if (selFolders.isNotEmpty() && selected.isEmpty() && selFolders.all { it in userPaths() }) Pill("Remove folder") { removeFolders() }
                        Pill("Select all") { selected = all.map { it.uri }.toSet() }
                        Pill("Cancel") { endSelect() }
                    } else Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // where from, then search and filter right beside it; sorting at the far end
                        if (!privateView) Box(Modifier.align(Alignment.Bottom)) { PlaceTabs() }
                        Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
                            if (searchOpen || search.isNotEmpty()) {
                                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                                LaunchedEffect(Unit) { try { focus.requestFocus() } catch (e: Exception) { } }
                                OutlinedTextField(search, { search = it }, Modifier.width(240.dp).focusRequester(focus), singleLine = true,
                                    placeholder = { Text(if (privateView) "Search the shelf" else "Search", fontSize = 14.sp) },
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp),
                                    leadingIcon = { Icon(Ic.search, null, tint = dim, modifier = Modifier.size(20.dp)) },
                                    trailingIcon = { Text("✕", Modifier.clickable { search = ""; searchOpen = false }.padding(10.dp), fontSize = 15.sp, color = dim) })
                            } else IconBtn(Ic.search, "Search", 44.dp, below = true) { searchOpen = true }
                            Spacer(Modifier.width(4.dp))
                            FilterMenu()
                        }
                        Spacer(Modifier.weight(1f))
                        Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SortMenu()
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalContentColor.current.copy(alpha = 0.12f)))
                    }
                    // the other tabs get the same light row, each with its own 3D & VR only
                    if (place != 3 && !selecting && !privateView) Row(Modifier.fillMaxWidth().padding(bottom = 12.dp).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        val on = when (place) { 1 -> settings.only3DLocal; 2 -> settings.only3DNet; else -> settings.only3DAll }
                        DotToggle("3D & VR only", on, skin.fill) {
                            when (place) {
                                1 -> applySettings(settings.copy(only3DLocal = !on))
                                2 -> applySettings(settings.copy(only3DNet = !on))
                                else -> applySettings(settings.copy(only3DAll = !on))
                            }
                        }
                        // Local: this headset and each drive, by name (an unplugged one stays, greyed)
                        if (place == 1) {
                            Spacer(Modifier.width(10.dp))
                            if (Downloads.list.any { it.done }) DotToggle("Include downloads", settings.localDownloads, skin.fill) { applySettings(settings.copy(localDownloads = !settings.localDownloads)) }
                            val dlDrives = if (settings.localDownloads) Downloads.list.filter { it.done }.map { localVolOf(it.uri) } else emptyList()
                            val drives = (dlDrives + folders.map { f -> try { volOf(android.provider.DocumentsContract.buildDocumentUriUsingTree(Uri.parse(f), android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(f))).toString()) } catch (e: Exception) { "" } } +
                                every.filter { placeOf(it.uri) == 1 }.map { volOf(it.uri) }).filter { it.isNotEmpty() }.distinct()
                            if (localVol != null && localVol != "" && localVol !in drives) LaunchedEffect(localVol) { localVol = null }
                            if (drives.isNotEmpty()) {
                                Spacer(Modifier.width(14.dp)); Box(Modifier.width(1.dp).height(18.dp).background(LocalContentColor.current.copy(alpha = 0.15f))); Spacer(Modifier.width(6.dp))
                                SubTab("Everything", localVol == null, skin.fill) { localVol = null }
                                SubTab(volName(""), localVol == "", skin.fill, onHold = { renamingVol = "" }) { localVol = if (localVol == "") null else "" }
                                drives.forEach { v ->
                                    SubTab(volName(v) + if (v in volsUp) "" else " · not connected", localVol == v, if (v in volsUp) skin.fill else dim, onHold = { renamingVol = v }) { localVol = if (localVol == v) null else v }
                                }
                            }
                        }
                        // Network: each computer, by name (pinch and hold to rename)
                        if (place == 2) {
                            val comps = (netSources.map { it.server } + every.filter { placeOf(it.uri) == 2 }.map { srvOf(it.uri) }).distinct()
                            if (netSel != null && netSel !in comps) LaunchedEffect(netSel) { netSel = null }
                            if (comps.isNotEmpty()) {
                                Spacer(Modifier.width(14.dp)); Box(Modifier.width(1.dp).height(18.dp).background(LocalContentColor.current.copy(alpha = 0.15f))); Spacer(Modifier.width(6.dp))
                                if (comps.size > 1) SubTab("Everything", netSel == null, skin.fill) { netSel = null }
                                comps.forEach { c ->
                                    val reach = offlineNow.not() && (netBusy || scanned.any { srvOf(it.first) == c })
                                    SubTab(volName("net:$c") + if (reach || netBusy) "" else " · not reachable", netSel == c, if (reach) skin.fill else dim, onHold = { renamingVol = "net:$c" }) { netSel = if (netSel == c) null else c }
                                }
                            }
                        }
                        if (hasShows && hasFilms) {
                            Spacer(Modifier.width(14.dp))
                            DotToggle("Films", settings.filmsShows == 1, skin.fill) { applySettings(settings.copy(filmsShows = if (settings.filmsShows == 1) 0 else 1)) }
                            DotToggle("Shows", settings.filmsShows == 2, skin.fill) { applySettings(settings.copy(filmsShows = if (settings.filmsShows == 2) 0 else 2)) }
                        }
                    }
                    // the Plex tab's own controls: the server, its libraries, 3D & VR only, and how the sync is going
                    if (place == 3 && !selecting && !privateView) Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text((Plex.server?.name ?: "Pick a server") + "  ▾", Modifier.clip(RoundedCornerShape(6.dp)).clickable { page = "plex" }.padding(horizontal = 4.dp, vertical = 6.dp), color = dim, fontSize = 14.sp)
                        // only libraries with something to show here: one moved wholly to the private shelf (or removed, or all flat
                        // while 3D & VR only is on) gets no pill
                        val showing = Plex.titles.asSequence().filter { t -> val u = Plex.uriOf(t); u !in shelf && u !in hidden }.map { it.section }.toSet()
                        val secs = Plex.sections.filter { it.key in Plex.picked && it.key in showing }
                        if (plexSection.isNotEmpty() && secs.none { it.key == plexSection }) LaunchedEffect(plexSection) { plexSection = "" }
                        // the libraries slide sideways in a strip of their own when there are more than fit; the switches stay put
                        if (secs.size > 1) {
                            Box(Modifier.width(1.dp).height(18.dp).background(LocalContentColor.current.copy(alpha = 0.15f)))
                            SideStrip(Modifier.weight(1f, fill = false)) {
                                SubTab("All libraries", plexSection.isEmpty()) { plexSection = "" }
                                secs.forEach { s -> SubTab(s.title, plexSection == s.key) { plexSection = if (plexSection == s.key) "" else s.key } }
                            }
                        }
                        Box(Modifier.width(1.dp).height(18.dp).background(LocalContentColor.current.copy(alpha = 0.15f)))
                        DotToggle("3D & VR only", Plex.only3D) { Plex.only3D = !Plex.only3D; plexTick++ }
                        if (plexSection.isEmpty() && hasShows && hasFilms) {
                            DotToggle("Films", settings.filmsShows == 1) { applySettings(settings.copy(filmsShows = if (settings.filmsShows == 1) 0 else 1)) }
                            DotToggle("Shows", settings.filmsShows == 2) { applySettings(settings.copy(filmsShows = if (settings.filmsShows == 2) 0 else 2)) }
                        }
                        Text(when { plexScanning -> "Plex is looking for new files…"; plexBusy -> "Syncing…"; plexErr != null -> plexErr!!; Plex.picked.isEmpty() -> "Pick libraries on the Network page"
                                plexLeft > 0 -> "Looking for 3D films… $plexLeft to go"; else -> "Synced " + ago(Plex.syncedAt) + " · tap to sync" },
                            Modifier.clip(RoundedCornerShape(8.dp)).clickable { if (Plex.picked.isEmpty()) page = "network" else plexRefresh(false) }.padding(8.dp),
                            color = if (plexErr != null) Color(0xFFFF8A80) else dim, fontSize = 12.sp)
                    }
                }
            }
            if (cont.isNotEmpty()) item(key = "cont") {
                // its own panel, so it reads apart from the library under it
                Column(Modifier.fillMaxWidth().padding(bottom = 22.dp).background(skin.fill.copy(alpha = 0.05f), RoundedCornerShape(18.dp))
                    .border(1.dp, skin.fill.copy(alpha = 0.14f), RoundedCornerShape(18.dp)).padding(14.dp)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("Continue watching", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(10.dp))
                        Text(when (place) { 1 -> "on this headset"; 2 -> "on the network"; 3 -> ""; else -> "from everywhere" }, color = dim, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val w = (maxWidth - 12.dp * 4) / 5
                    androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        items(cont, key = { c -> "c:" + c.uri }) { it ->
                            Box(Modifier.width(w)) {
                                LiftTile(enabled = !busy, onClick = { playItem(it) }, onLongClick = { holdMenu = it }) {
                                    Column {
                                        Box(Modifier.lifted(LocalLift.current, RoundedCornerShape(12.dp))) {
                                            Cover(it.recent?.uri ?: it.uri, it.name, Modifier.fillMaxWidth().aspectRatio(16f / 9f), it, lift = false)
                                            Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { IconBtn(Ic.info, "Details", 34.dp, OVERLAY) { details(it) } }
                                        }
                                        Spacer(Modifier.height(5.dp))
                                        val e = epOf(it)
                                        Text(e?.show ?: it.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                                        val p = progress[it.uri]
                                        Text((if (e != null) "S${e.season} · E${e.ep} · " else "") + (p?.takeIf { x -> x.dur > 0 && x.pos > 0 }?.let { x -> fmtLeft(x.dur - x.pos) + " left" } ?: if (e != null) "next episode" else status(it)) + (if (place == 0) " · " + placeName(it.uri).substringBefore(" · ") else ""),
                                            color = dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                    }
                }
            }
            if (subs.isNotEmpty()) {
                if (settings.gallery) items(subs.entries.toList().chunked(4), key = { "f:" + it.first().key }) { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { (name, l) ->
                            Box(Modifier.weight(1f)) {
                                LiftTile(onClick = { tapFolder(name) }, onLongClick = { holdFolder(name) }) {
                                    Column {
                                        Box(Modifier.lifted(LocalLift.current, RoundedCornerShape(12.dp))) {
                                            FolderTile(name, l.size, Modifier.fillMaxWidth(), plex = l.isNotEmpty() && l.all { Plex.isPlex(it.uri) })
                                            if (pathOf(name) in selFolders) Box(Modifier.matchParentSize()) { Checked() }
                                        }
                                        Spacer(Modifier.height(6.dp)); Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                        Text(if (l.isNotEmpty() && l.all { Plex.isPlex(it.uri) }) "Plex library" else "Folder", color = dim, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                } else items(subs.entries.toList(), key = { "f:" + it.key }) { (name, l) ->
                    Row(Modifier.fillMaxWidth().background(if (pathOf(name) in selFolders) skin.fill.copy(alpha = 0.22f) else Color.Transparent).combinedClickable(onClick = { tapFolder(name) }, onLongClick = { holdFolder(name) }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FolderTile(name, l.size, Modifier.width(112.dp), plex = l.isNotEmpty() && l.all { Plex.isPlex(it.uri) })
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis); Text("Folder · ${l.size}", color = dim, fontSize = 13.sp) }
                    }
                }
            }
            item(key = "notes") {
                Column {
                    if (q.isNotEmpty()) Text(if (all.isEmpty()) "Nothing matches \"${search.trim()}\"" + (if (filtersOn() > 0) " with these filters." else ".") else "${shown.size} found", color = dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
                    if (all.isEmpty() && (subs.isNotEmpty() || q.isNotEmpty())) { }
                    else if (all.isEmpty()) Text(if (privateView) "Nothing on the private shelf. Pinch and hold a title in the library, then pick Move to private."
                        else if (place == 3 && plexLeft > 0) "Looking through your Plex films for 3D ones. They show up here as they're found."
                        else if (scanned.isEmpty() && recents.isEmpty() && !Plex.linked) "Nothing here yet. Add a folder with the folder button and every .iso and video file in it shows up here, or open a single file."
                        else "Nothing to show with these filters. Filter → Show everything brings it all back.", color = dim)
                }
            }
            if (all.isNotEmpty()) {
                if (settings.gallery) items(shown.chunked(4), key = { "r:" + it.first().uri }) { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { it ->
                            Box(Modifier.weight(1f)) {
                                LiftTile(enabled = !busy, onClick = { tap(it) }, onLongClick = { hold(it) }) {
                                    Column {
                                        val show = isShow(it.uri)
                                        // a show: two card edges peek out above its picture; films leave the same room so rows line up
                                        Column(Modifier.lifted(LocalLift.current, RoundedCornerShape(12.dp))) {
                                            if (show) {
                                                Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)))
                                                Spacer(Modifier.height(1.dp))
                                                Box(Modifier.padding(horizontal = 9.dp).fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.22f), RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)))
                                                Spacer(Modifier.height(1.dp))
                                            } else Spacer(Modifier.height(8.dp))
                                            Box {
                                                Cover(coverOf(it), it.name, Modifier.fillMaxWidth().aspectRatio(16f / 9f), if (show) null else it, versionsOf[it.uri]?.size ?: 1, lift = false)
                                                if (picked(it)) Box(Modifier.matchParentSize()) { Checked() }
                                                if (!selecting) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { IconBtn(Ic.info, if (show) "Episodes" else "Details", 38.dp, OVERLAY) { if (show) play(it) else details(it) } }
                                            }
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(it.title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                            // a Plex film among the others: a small amber dot instead of a label on the picture
                                            if (Plex.isPlex(it.uri) && place != 3) { Spacer(Modifier.width(6.dp)); Box(Modifier.size(7.dp).background(PlexAmber, CircleShape)) }
                                        }
                                        Text(status(it) + if (q.isNotEmpty() && it.dir.isNotEmpty()) " · " + it.dir.replace("/", " › ") else "", color = dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                } else items(shown, key = { "l:" + it.uri }) { it ->
                    Row(Modifier.fillMaxWidth().background(if (picked(it)) skin.fill.copy(alpha = 0.22f) else Color.Transparent).combinedClickable(enabled = !busy, onClick = { tap(it) }, onLongClick = { hold(it) }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Cover(coverOf(it), it.name, Modifier.width(112.dp).height(63.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(it.title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (Plex.isPlex(it.uri) && place != 3) { Spacer(Modifier.width(6.dp)); Box(Modifier.size(7.dp).background(PlexAmber, CircleShape)) }
                            }
                            Text(status(it) + if (q.isNotEmpty() && it.dir.isNotEmpty()) " · " + it.dir.replace("/", " › ") else "", color = dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (!selecting) IconBtn(Ic.info, if (isShow(it.uri)) "Episodes" else "Details", 44.dp) { if (isShow(it.uri)) play(it) else details(it) }
                    }
                }
            }
            item(key = "foot") {
                Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = settings.alwaysResume, onCheckedChange = { applySettings(settings.copy(alwaysResume = it)) })
                    Spacer(Modifier.width(10.dp)); Text("Always resume", fontSize = 15.sp)
                }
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
            val kept = Downloads.of(uri.toString())?.takeIf { it.done }?.subs.orEmpty()
            if (kept.isNotEmpty()) kept.forEach { s -> out.add(SubSrc(s.substringBefore('\t'), s.substringAfter('\t'))) }
            else if (Plex.isPlex(uri) && !offlineNow) Plex.subtitleFiles(uri.toString(), java.io.File(cacheDir, "plexsubs")).forEach { s -> out.add(SubSrc(s.label, Uri.fromFile(s.file).toString())) }
            else if (Net.isNet(uri)) {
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
                val pos = (exo?.currentPosition?.plus(convOffset) ?: if (engine != 0L) Native.position(engine) else positionMs) - (settings.subDelay * 1000).toLong()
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
    private fun filtersOn(): Int = listOf(settings.showMask != 15, settings.watchMask != 7, (place == 2 || place == 3) && settings.onlyDownloaded).count { it }

    /** The Filter button and its menu: kinds, watched state, and where the files are. */
    @Composable
    private fun FilterMenu() {
        val tick = plexTick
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
                // where a title lives is the tabs above the list now
                if (Plex.linked && place == 3) {
                    Text("Plex", Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp), color = PlexAmber, fontSize = 12.sp)
                    DropdownMenuItem(text = { Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = Plex.only3D, onCheckedChange = null); Spacer(Modifier.width(6.dp)); Text("Only titles that are 3D or VR", fontSize = 14.sp) } },
                        onClick = { Plex.only3D = !Plex.only3D; plexTick++ })
                }
                if (place == 2 || place == 3) {
                    if (place == 2) Head("Network")
                    DropdownMenuItem(text = { Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = s.onlyDownloaded, onCheckedChange = null); Spacer(Modifier.width(6.dp)); Text("Only what's downloaded", fontSize = 14.sp) } },
                        onClick = { applySettings(settings.copy(onlyDownloaded = !settings.onlyDownloaded)) })
                }
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(text = { Text("Show everything", fontSize = 14.sp, color = if (n > 0) skin.fill else dim) }, enabled = n > 0,
                    onClick = { applySettings(settings.copy(showMask = 15, watchMask = 7, onlyDownloaded = false)) })
            }
        }
    }

    /** Sort: a list to pick how, and an arrow beside it to turn the order round. */
    @Composable
    private fun SortMenu() {
        var open by remember { mutableStateOf(false) }
        val s = settings
        val opts = listOf(3 to "Recently added", 4 to "Recently released", 0 to "Recently watched", 1 to "Name", 2 to "Type")
        val desc = sortDesc(s)
        Box {
            Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable { open = true }.padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Sort  ", color = dim, fontSize = 13.sp)
                Text(opts.firstOrNull { it.first == s.sortBy }?.second ?: "Recently watched", fontSize = 14.sp)
                Icon(Ic.chevronDown, null, tint = dim, modifier = Modifier.padding(start = 2.dp).size(18.dp))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                opts.forEach { (v, n) ->
                    DropdownMenuItem(text = { Text(n, fontSize = 14.sp, color = if (v == s.sortBy) skin.fill else Color.Unspecified, fontWeight = if (v == s.sortBy) FontWeight.SemiBold else null) },
                        onClick = { open = false; if (v != settings.sortBy) applySettings(settings.copy(sortBy = v, sortFlip = false)) })
                }
            }
        }
        val how = when (s.sortBy) { 1 -> if (desc) "Z to A" else "A to Z"; 2 -> if (desc) "Turned round" else "Discs first"; else -> if (desc) "Newest first" else "Oldest first" }
        IconBtn(if (desc) Ic.sortDown else Ic.sortUp, how, 40.dp, below = true) { applySettings(settings.copy(sortFlip = !settings.sortFlip)) }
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
        val pos = progress[it.uri]?.let { p -> if (p.watched) 0L else p.pos } ?: it.recent?.positionMs ?: 0L
        val uri = Uri.parse(it.uri)
        val net = Net.isNet(uri)
        var info by remember(it.uri) { mutableStateOf<MediaInfo?>(null) }
        var reading by remember(it.uri) { mutableStateOf(true) }
        LaunchedEffect(it.uri) {
            info = withContext(Dispatchers.IO) { try { if (Plex.isPlex(uri)) Plex.details(it.uri) else openFd(uri)?.let { fd -> MediaInfo.read(fd) } } catch (e: Exception) { null } }
            reading = false
        }
        fun play(from: Long) { fileCard = null; openUri(uri, (it.recent ?: Store.Recent(it.uri, it.name, -1, 0, 0, -1)).copy(positionMs = from), true) }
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
                    Line("3D", tagOf(it).takeIf { t -> !t.startsWith("2D") }?.let { t -> m?.threeD ?: (t + (if (pickedLayout(it.uri) != 0) " (set by you)" else if (Plex.isPlex(it.uri) && Plex.titleOf(it.uri)?.clueKind == 3) " (read from the file)" else " (from the name)")) })
                    m?.audio?.forEachIndexed { n, a -> Line(if (n == 0) "Audio" else "", a) }
                    m?.subs?.takeIf { l -> l.isNotEmpty() }?.let { l -> Line("Subtitles", l.joinToString(", ")) }
                    Line("Size", m?.size?.takeIf { b -> b > 0 }?.let { b -> MediaInfo.fmtSize(b) })
                    Line("Bitrate", m?.bitrate?.takeIf { b -> b > 0 }?.let { b -> "%.1f Mb/s".format(b / 1_000_000.0) })
                    Line("File", it.name)
                    Line("Where", placeName(it.uri) + (if (it.dir.isNotBlank()) " · " + it.dir else ""))
                    ExtraFiles(it.uri)
                    FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        choicesFor(it, true).forEach { (t, act) -> Pill(t) { fileCard = null; act() } }
                    }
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

    /**
     * What a disc image holds, as far as its own files say: the main film's length, 3D, chapters, every sound and subtitle
     * track with its language, how many titles there are, and the image file itself (size, date, where it is).
     */
    @Composable
    private fun DiscDetails(d: Disc, main: Title) {
        val u = discUri ?: return
        var size by remember(u) { mutableStateOf(0L) }
        var date by remember(u) { mutableStateOf(0L) }
        LaunchedEffect(u) {
            val (sz, dt) = withContext(Dispatchers.IO) {
                var a = 0L; var b = 0L
                try { contentResolver.query(u, arrayOf(OpenableColumns.SIZE, android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                    if (c.moveToFirst()) { a = c.getLong(0); b = if (c.isNull(1)) 0L else c.getLong(1) } } } catch (e: Exception) { }
                if (a <= 0) try { openFd(u)?.use { a = it.statSize } } catch (e: Exception) { }
                a to b
            }
            size = sz; date = dt
        }
        @Composable fun Line(label: String, value: String?) {
            if (value.isNullOrBlank()) return
            Row(Modifier.padding(vertical = 2.dp)) { Text(label, Modifier.width(130.dp), color = dim, fontSize = 14.sp); Text(value, fontSize = 14.sp) }
        }
        fun track(t: Track) = listOf(Lang.name(t.lang).ifBlank { t.lang.uppercase() }.ifBlank { "Unknown" }, t.codec, t.layout).filter { it.isNotBlank() }.joinToString(" · ")
        Spacer(Modifier.height(16.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(skin.radius.coerceAtMost(18.dp))).background(if (skin === Skins[0]) Card else skin.btn).padding(18.dp)) {
            Text("Details", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
            Line("Disc", d.name.ifBlank { null })
            Line("Length", fmtTime(main.durationMs))
            Line("3D", if (main.is3D) "Yes · Blu-ray 3D (H.264 with an MVC second eye)" else "No · this film plays in 2D")
            Line("Chapters", main.chaptersMs.size.takeIf { it > 0 }?.toString())
            main.audio.forEachIndexed { i, t -> Line(if (i == 0) "Sound" else "", track(t)) }
            Line("Subtitles", main.subs.map { t -> Lang.name(t.lang).ifBlank { t.lang.uppercase() } }.filter { it.isNotBlank() }.distinct().joinToString(", ").ifBlank { null })
            Line("Playlist", "%05d.mpls".format(main.playlist))
            Line("Titles on it", "${d.titles.size}" + d.titles.count { it.is3D }.takeIf { it > 0 }?.let { " ($it in 3D)" }.orEmpty())
            Line("Size", size.takeIf { it > 0 }?.let { MediaInfo.fmtSize(it) })
            Line("Date", date.takeIf { it > 0 }?.let { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(it)) })
            Line("File", displayName(u))
            Line("Where", placeName(u.toString()))
        }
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

    /** A source's own name in the app: a drive, an app's folders (Paragon's long name, say), or this headset. */
    @Composable
    private fun VolRenameForm(v: String) {
        val plain = when { v.isEmpty() -> "This headset"; v.startsWith("net:") -> netServers[v.removePrefix("net:")]?.label ?: "A computer"; else -> volNames[v] ?: volNames[v.substringBefore('#')] ?: "A drive" }
        var t by remember(v) { mutableStateOf(volName(v)) }
        fun done(n: String?) {
            volRenames = if (n.isNullOrBlank() || n.trim() == plain) volRenames - v else volRenames + (v to n.trim())
            store.putMap("volRenames", volRenames); renamingVol = null
        }
        AlertDialog(onDismissRequest = { renamingVol = null },
            title = { Text("Rename") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(t, { t = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("Only the name ISO Player shows for it, on its tab and in Settings. It's called $plain.", color = dim, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { done(t) }) { Text("Save") } },
            dismissButton = { Row { if (v in volRenames) TextButton(onClick = { done(null) }) { Text("Use $plain") }; TextButton(onClick = { renamingVol = null }) { Text("Cancel") } } })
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
                    PlexSection()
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
            DiscDetails(d, main)
            discUri?.let { ExtraFiles(it.toString()) }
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
            // offline mode first: the one to reach for on a plane
            Toggle("Offline mode", "Only what's on the headset and your downloads show and play. Plex and shares wait, and so do downloads. " +
                (if (netDown) "It's on by itself right now: the headset has no network." else "Comes on by itself when the headset has no network."), offlineNow) {
                applySettings(s.copy(offlineMode = it)); offlineChanged()
            }
            // in order of how often people change them: the look first, the set-and-forget things last
            ThemeChoice(s)
            Toggle("Theme the menus too", "The library and settings wear the same look as the player controls. Off: plain menus, themed player only.", s.themeMenus) { applySettings(s.copy(themeMenus = it)) }
            Toggle("Gallery view", "Show recent discs as a grid of covers instead of a list.", s.gallery) { applySettings(s.copy(gallery = it)) }
            Text("Labels on covers", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Words", "Colour dots", "Off").forEachIndexed { i, n -> Pill(n, s.coverLabels == i) { applySettings(settings.copy(coverLabels = i)) } }
            }
            if (s.coverLabels == 1) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                listOf(kindColor(2) to "3D", kindColor(1) to "VR", DvColour to "Dolby Vision", HdrColour to "HDR").forEach { (c, n) ->
                    Box(Modifier.size(9.dp).background(c, CircleShape)); Text(n, color = dim, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
                }
                Text("· a number is how many versions", color = dim, fontSize = 13.sp)
            }
            Text("On the player controls", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Toggle("Time and battery", "Small, at the top of the controls, from the headset's own clock and battery.", s.showStatus) { applySettings(settings.copy(showStatus = it)) }
            if (s.showStatus) {
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Clock", fontSize = 14.sp, modifier = Modifier.padding(end = 6.dp))
                    listOf("Like the headset", "12-hour", "24-hour").forEachIndexed { i, n -> Pill(n, s.clockStyle == i) { applySettings(settings.copy(clockStyle = i)) } }
                }
                Toggle("When it ends", "The time the film or episode will finish, if you keep watching.", s.showEnds) { applySettings(settings.copy(showEnds = it)) }
            }
            // Plex has a page of its own
            val tick = plexTick
            Row(Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, PlexAmber.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                .clickable { page = "plex" }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Plex", color = PlexAmber, fontSize = 16.sp)
                    Text(if (!Plex.linked) "Not linked" else listOfNotNull(Plex.account.ifBlank { null }, Plex.server?.name, if (Plex.only3D) "3D & VR only" else null, if (Plex.sync) "syncing" else "not syncing").joinToString(" · "), color = dim, fontSize = 13.sp)
                }
                Text("›", fontSize = 22.sp, color = PlexAmber)
            }
            if (Plex.linked || Downloads.list.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, LocalContentColor.current.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
                .clickable { page = "downloads" }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.download, null, Modifier.size(20.dp)); Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Downloads", fontSize = 16.sp)
                    Text(downloadsLine(), color = dim, fontSize = 13.sp)
                }
                Text("›", fontSize = 22.sp)
            }
            Toggle("Always resume", "Tapping a movie picks up where you stopped. Off: it starts from the beginning.", s.alwaysResume) { applySettings(s.copy(alwaysResume = it)) }
            Text("TV shows", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            TvOptions()
            Text("When a film is in more than one place", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Text("The same film on the headset, a share and Plex shows once, marked with how many versions it has.", color = dim, fontSize = 13.sp)
            Row(Modifier.padding(vertical = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Ask me", "Newest resume point", "This headset first", "Plex first").forEachIndexed { i, n -> Pill(n, s.versionRule == i) { applySettings(settings.copy(versionRule = i)) } }
            }
            // default languages: picked automatically from the language each track is labelled with
            Choice("Default audio", "The audio track picked when a disc or file starts. A choice you make during playback still wins for that title.",
                listOf("" to "File's own", "device" to "This device") + Lang.choices, s.prefAudio) { applySettings(settings.copy(prefAudio = it)) }
            Choice("Default subtitles", "Turned on when a disc or file starts, if it has them in this language (in the file, or a subtitle file named like movie.en.srt).",
                listOf("" to "Off", "device" to "This device") + Lang.choices, s.prefSub) { applySettings(settings.copy(prefSub = it)) }
            Text("Skipping", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            @Composable fun Amounts(label: String, opts: List<Int>, cur: Int, set: (Int) -> Settings) =
                Row(Modifier.padding(vertical = 4.dp).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(label, fontSize = 14.sp, modifier = Modifier.width(190.dp))
                    opts.forEach { n -> Pill(if (n >= 60) "${n / 60} min" else "$n s", cur == n) { applySettings(set(n)) } }
                }
            Amounts("Back button", listOf(5, 10, 15, 30, 60), s.seekBack) { settings.copy(seekBack = it) }
            Amounts("Forward button", listOf(10, 15, 30, 60, 120), s.seekFwd) { settings.copy(seekFwd = it) }
            Amounts("Double tap and swipe", listOf(5, 10, 15, 30), s.seekTap) { settings.copy(seekTap = it) }
            // how the player is worked, by what you do it with
            Text("Controls", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Column(Modifier.padding(start = 4.dp, bottom = 8.dp)) {
                val skip = "${s.seekTap} seconds"
                listOf(
                    "Hands" to listOf("Tap the picture: show or hide the controls",
                        "Double tap the middle: play or pause. Double tap the left or right side: back or forward $skip",
                        "Pinch the picture and drag: move the screen. Pull your hand in or push it out as you drag: closer or further",
                        "Resize: point near a corner until a handle shows, then pinch it and drag. Or pinch with both hands and pull apart",
                        "Locked: pinch and hold on the picture until the ring fills to unlock"),
                    "Buttons on the bar" to listOf("Recenter: the screen follows your view; pinch anywhere to put it down there",
                        "Follow (the eye): the screen stays in the same spot in your view as you turn, and keeps that spot next time"),
                    "Puck touchpad (two fingers, pointing at the control bar)" to listOf("Swipe up: a normal screen. Swipe down: follow",
                        "Swipe left or right: back or forward $skip"),
                    "VR video" to listOf("Pinch and drag: look around. Both hands apart or together: zoom",
                        "Tap: the controls come up just under where you're looking"),
                ).forEach { (head, lines) ->
                    Text(head, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                    lines.forEach { Text("·  $it", color = dim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
                }
            }
            Toggle("Left hand pinch for follow", "Look at your left hand and pinch to turn follow on or off. Hand tracking only runs while a movie is playing.", s.handToggle) { applySettings(s.copy(handToggle = it)) }
            Toggle("Extras go with their film", "Trailers, featurettes, deleted scenes and the like (in folders like Extras or Featurettes, or named like Film-trailer.mkv) stay off the library and are listed with their film. Search still finds them.", s.extrasWithFilm) { applySettings(s.copy(extrasWithFilm = it)) }
            Toggle("Keep files opened from other apps", "When you open a movie with ISO Player from the Files app or another app, add it to the library. Off: it plays once and isn't kept.", s.keepOpened) { applySettings(s.copy(keepOpened = it)) }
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
                // the folder's own name, and under it where it is, in plain steps ("Samsung T7 › Movies › 3D")
                val tu = Uri.parse(f)
                val tid = try { android.provider.DocumentsContract.getTreeDocumentId(tu) } catch (e: Exception) { "" }
                // a drive Android mounts names its folder "volume:path"; another app's id is often a path of its own (or says nothing)
                val path = if (tu.authority == "com.android.externalstorage.documents") tid.substringAfter(':', "") else Uri.decode(tid).let { if (it.contains(':')) it.substringAfter(':') else it }.takeIf { it.contains('/') } ?: ""
                val parts = path.trim('/').split('/').filter { it.isNotBlank() }
                val vol = try { volOf(android.provider.DocumentsContract.buildDocumentUriUsingTree(tu, tid).toString()) } catch (e: Exception) { "" }
                FolderRow(parts.lastOrNull() ?: treeTitles[f] ?: volName(vol), (listOf(volName(vol)) + parts.dropLast(1)).joinToString("  ›  "),
                    f in keepFolders, f in groupFolders, { toggleKeep(f) }, { toggleGroup(f) }, { removeFolder(f) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                Pill("Add folder") { folderPicker.launch(null) }
                Pill("Rescan") { rescan() }
            }
            Text("Network", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            Text("Folders and files added from computers on your network, with the same two choices: keep their folders, or one library folder named after each.", color = dim, fontSize = 13.sp)
            netSources.filter { (it.key in privFolders) == privateView }.forEach { src ->
                val steps = listOf(netServers[src.server]?.label ?: "?", src.share) + src.path.trim('/').split('/').filter { it.isNotBlank() }
                FolderRow(steps.last(), steps.dropLast(1).joinToString("  ›  "), src.keep, src.key in groupFolders,
                    if (src.file) null else ({ setNetFolders(src, !src.keep, false) }), if (src.file) null else ({ setNetFolders(src, false, src.key !in groupFolders) }), { removeSource(src) })
            }
            if (netServers.isNotEmpty()) Text("Computers: " + netServers.values.joinToString(", ") { it.label } + ". Manage them on the network page.", color = dim, fontSize = 13.sp)
            Row(Modifier.padding(vertical = 6.dp)) { Pill("Open the network page") { page = "network" } }
            SpeedTestRow()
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
            // a small way to say thanks
            Row(Modifier.padding(top = 18.dp, bottom = 10.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF29ABE0)).clickable { openWeb("https://ko-fi.com/qualiaware") }
                .padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                // a little cup, drawn
                androidx.compose.foundation.Canvas(Modifier.size(18.dp, 14.dp)) {
                    val w = size.width; val h = size.height
                    drawRoundRect(Color.White, topLeft = androidx.compose.ui.geometry.Offset(0f, h * 0.15f), size = androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.85f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(h * 0.2f))
                    drawCircle(Color.White, radius = h * 0.26f, center = androidx.compose.ui.geometry.Offset(w * 0.78f, h * 0.48f), style = androidx.compose.ui.graphics.drawscope.Stroke(h * 0.13f))
                    drawCircle(Color(0xFFFF5E5B), radius = h * 0.16f, center = androidx.compose.ui.geometry.Offset(w * 0.36f, h * 0.55f))
                }
                Spacer(Modifier.width(10.dp))
                Text("Support Qualiaware on Ko-fi", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            Text("ISO Player $VERSION · github.com/qualiaware/iso-player", color = Color(0xFF6F7B87), fontSize = 12.sp)
            Text("For discs you own. Plays unencrypted images only and has no way to decrypt anything.", color = Color(0xFF6F7B87), fontSize = 12.sp)
            WhatsNew()
        }
    }

    /** The release notes that came with the app (docs/releases), newest first: version and text. */
    private val releaseNotes: List<Pair<String, String>> by lazy {
        try {
            assets.list("notes").orEmpty().mapNotNull { f -> Regex("v([0-9.]+)\\.md").matchEntire(f)?.groupValues?.get(1)?.let { v -> v to assets.open("notes/$f").bufferedReader().use { it.readText() } } }
                .sortedWith { a, b -> val x = a.first.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.first.split('.').map { it.toIntOrNull() ?: 0 }
                    (0 until maxOf(x.size, y.size)).map { (y.getOrElse(it) { 0 }).compareTo(x.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } ?: 0 }
        } catch (e: Exception) { emptyList() }
    }

    /** What changed: this version's notes in small type, the earlier ones folded away under them. */
    @Composable
    private fun WhatsNew() {
        val notes = releaseNotes
        if (notes.isEmpty()) return
        var earlier by remember { mutableStateOf(false) }
        val small = Color(0xFF8A96A3)
        @Composable fun One(v: String, text: String) {
            Text(if (v == VERSION) "What's new in $v" else v, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp, bottom = 2.dp))
            for (raw in text.lines()) {
                val l = raw.trim().replace("`", "")
                when {
                    l.isEmpty() || l.startsWith("On 0.") || l.contains("adb install") -> {}
                    l.startsWith("**") && l.endsWith("**") -> Text(l.trim('*'), color = small, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                    l.startsWith("- ") -> Row(Modifier.padding(start = 4.dp, top = 1.dp)) {
                        Text("•", color = small, fontSize = 12.sp, modifier = Modifier.width(12.dp)); Text(l.drop(2).replace("**", ""), color = small, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                    else -> Text(l.replace("**", ""), color = small, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
        Column(Modifier.padding(top = 10.dp).widthIn(max = 760.dp)) {
            val (v0, t0) = notes.first()
            One(v0, t0)
            if (notes.size > 1) {
                Text(if (earlier) "Hide earlier versions" else "Earlier versions", Modifier.padding(top = 10.dp).clip(RoundedCornerShape(8.dp)).clickable { earlier = !earlier }.padding(vertical = 6.dp, horizontal = 2.dp),
                    color = skin.fill, fontSize = 12.sp)
                if (earlier) notes.drop(1).forEach { (v, t) -> One(v, t) }
            }
        }
    }

    // ---- player: one wide bar, with a settings drawer that opens to its right

    @Composable
    private fun PlayerUi(t: Title) {
        LaunchedEffect(pop, popTouch) { if (pop != 0) { delay(10_000); showPop(0) } }       // the little slider puts itself away
        LaunchedEffect(settings.showStatus) { while (settings.showStatus) { delay(15_000); statusTick++ } }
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
            val nextOn = upNext != null || skipIntroAt != null
            val popOn = (pop != 0 || nextOn) && !inWindow
            val full = maxHeight
            val barH = if (inWindow) maxHeight * (XrScreen.BAR_H.toFloat() / XrScreen.DRAWER_H) else if (popOn) maxHeight * (XrScreen.BAR_H.toFloat() / (XrScreen.BAR_H + XrScreen.POP_H)) else maxHeight
            Column(Modifier.fillMaxSize()) {
                if (popOn) Box(Modifier.fillMaxWidth().height(full - barH), contentAlignment = Alignment.Center) { if (nextOn) NextUpRow() else PopRow(playerSkin) }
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
        val barRound = maxOf(if (console) 36.dp else k.radius, winCorner)
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(barRound)).skinPanel(k, barRound)) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
                Column {
                    TitleBar(k, fileName.ifBlank { discName }, statusLine(t), corner = winCorner)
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
                                Skip("−${settings.seekBack}", -settings.seekBack * 1000L)
                                IconBtn(if (isPlaying) Ic.pause else Ic.play, "Play or pause", if (k.orb) 72.dp else 64.dp, PLAY) { togglePlay() }
                                Skip("+${settings.seekFwd}", settings.seekFwd * 1000L)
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
    // the zone that catches the pointer reaches well above the line (where a hand comes down from) and a little below it
    private val GRAB_UP = 52.dp
    private val GRAB_DOWN = 22.dp
    private val SEEK_GRAB = GRAB_UP + GRAB_DOWN
    @Composable
    private fun SeekBar(frac: Float, t: Title, modifier: Modifier, k: Skin, onSeek: (Float) -> Unit) {
        var hover by remember { mutableStateOf<Float?>(null) }
        var drag by remember { mutableStateOf<Float?>(null) }
        // how close the pointer is to the bar's line, across the grab zone: 0 at its top or bottom edge, 1 right on the line
        var near by remember { mutableStateOf(0f) }
        var pointerY by remember { mutableStateOf(0.5f) }
        val active = hover != null || drag != null
        val thick by androidx.compose.animation.core.animateDpAsState(seekHeight(k, active), label = "seek")
        // The bar keeps its place in the layout, but the zone that catches the pointer is taller than the bar and spills past it
        // above and below, so an unsteady hand still lands on it. Controls drawn after it (the buttons) still win where they meet.
        BoxWithConstraints(modifier.height(44.dp), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth().requiredHeight(SEEK_GRAB).offset(y = (GRAB_DOWN - GRAB_UP) / 2).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent()
                    val x = (e.changes.first().position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val yr = (e.changes.first().position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val line = GRAB_UP / SEEK_GRAB             // where the bar's line is, as a share of the zone's height
                    pointerY = yr; near = if (drag != null) 1f else (if (yr < line) yr / line else (1f - yr) / (1f - line)).coerceIn(0f, 1f)
                    when (e.type) {
                        PointerEventType.Enter, PointerEventType.Move -> { hover = x; if (drag != null) drag = x }
                        PointerEventType.Exit -> { hover = null }
                        PointerEventType.Press -> { drag = x }
                        PointerEventType.Release -> { drag?.let(onSeek); drag = null }
                    }
                }
            }
            })
            val shown = drag ?: frac
            if (k.seek == SeekLook.ASCII) {
                val n = ((maxWidth - 60.dp) / 9.dp).toInt().coerceIn(8, 160); val f = (shown * n).toInt().coerceIn(0, n)
                Text("[" + "#".repeat(f) + "-".repeat(n - f) + "] %2d%%".format((shown * 100).toInt()), fontFamily = k.font, fontSize = 22.sp, color = k.fill, maxLines = 1, softWrap = false)
            } else androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(thick)) { drawSeek(k, shown) }
            if (active) t.chaptersMs.drop(1).forEach { c ->
                Box(Modifier.offset(x = maxWidth * (c.toFloat() / t.durationMs.coerceAtLeast(1))).width(2.dp).height(thick).background(Color(0x66FFFFFF)))
            }
            // Under the pointer: the stretch you'd jump over lights up, a ring sits where a pinch would land with the time in a
            // bubble over it, and the knob for where you are now swells. All of it eases in and out, so it feels alive to aim at.
            val on by androidx.compose.animation.core.animateFloatAsState(if (active) 1f else 0f, label = "seekOn")
            val aim = drag ?: hover
            val aimKept = remember { floatArrayOf(0f) }        // where the pointer last was, so the bubble can fade out in place
            if (aim != null) aimKept[0] = aim
            val lastAim = aimKept[0]
            val closeness by androidx.compose.animation.core.animateFloatAsState(if (active) near else 0f, androidx.compose.animation.core.tween(90), label = "near")
            if (on > 0.01f && k.seek != SeekLook.ASCII) {
                // The bar reaching for the pointer: a soft bulge around it that swells the nearer the pointer comes to the line, and
                // a dotted tether out to where the pointer really is, strongest at the edge of the grab zone ("I can see you out here").
                val fillC = k.fill; val py = pointerY
                androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().requiredHeight(SEEK_GRAB).offset(y = (GRAB_DOWN - GRAB_UP) / 2)) {
                    val cx = size.width * lastAim; val cy = GRAB_UP.toPx()
                    val base = thick.toPx() / 2f; val swell = 11.dp.toPx() * (0.35f + 0.65f * closeness) * on; val sigma = 18.dp.toPx()
                    val x0 = (cx - sigma * 3f).coerceAtLeast(0f); val x1 = (cx + sigma * 3f).coerceAtMost(size.width)
                    fun bump(x: Float): Float { val d = (x - cx) / sigma; return kotlin.math.exp(-d * d) }
                    fun half(x: Float): Float = base + swell * bump(x)
                    // Only the two curves, one off each edge of the bar: a faint fill between the bar's edge and the curve, and the
                    // curve's line itself fading to nothing where it meets the bar, so nothing is drawn across the bar.
                    for (side in listOf(-1f, 1f)) {
                        val fill = androidx.compose.ui.graphics.Path()
                        fill.moveTo(x0, cy + side * base)
                        var x = x0; while (x <= x1) { fill.lineTo(x, cy + side * half(x)); x += 2f }
                        fill.lineTo(x1, cy + side * base); fill.close()
                        drawPath(fill, Color.White.copy(alpha = (0.10f + 0.18f * closeness) * on))
                        x = x0
                        while (x < x1) {
                            val nx = x + 2f; val g = bump(x + 1f)
                            if (g > 0.04f) drawLine(Color.White.copy(alpha = (0.45f + 0.5f * closeness) * on * g), androidx.compose.ui.geometry.Offset(x, cy + side * half(x)),
                                androidx.compose.ui.geometry.Offset(nx, cy + side * half(nx)), 1.6.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                            x = nx
                        }
                    }
                    // the tether: from the pointer to the edge of the bulge, fading as the pointer reaches the line
                    val pyPx = size.height * py; val edge = if (pyPx < cy) cy - half(cx) else cy + half(cx)
                    val tether = (1f - closeness) * on
                    if (tether > 0.03f && kotlin.math.abs(pyPx - edge) > 3.dp.toPx() && (pyPx - cy) * (edge - cy) > 0f) {
                        drawLine(Color.White.copy(alpha = 0.75f * tether), androidx.compose.ui.geometry.Offset(cx, edge), androidx.compose.ui.geometry.Offset(cx, pyPx), 2.dp.toPx(),
                            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        drawCircle(Color.White.copy(alpha = 0.9f * tether), 3.5.dp.toPx(), androidx.compose.ui.geometry.Offset(cx, pyPx))
                    }
                }
                val knob = 12.dp + 6.dp * on
                Box(Modifier.offset(x = maxWidth * shown - knob / 2).size(knob).alpha(on).background(Color.White, CircleShape).border(2.dp, k.fill, CircleShape))
                // the ring where a pinch would land grows as the pointer closes in
                val ring = 16.dp + 12.dp * closeness
                Box(Modifier.offset(x = maxWidth * lastAim - ring / 2).size(ring).alpha(on).border(2.5.dp, Color.White, CircleShape).background(Color.White.copy(alpha = 0.10f + 0.15f * closeness), CircleShape))
            }
            if (on > 0.01f) Text(fmtTime((lastAim * t.durationMs).toLong()),
                Modifier.offset(x = (maxWidth * lastAim - 32.dp).coerceIn(0.dp, maxWidth - 64.dp), y = -(thick / 2 + 22.dp)).alpha(on)
                    .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(8.dp)).border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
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
        val drawerRound = maxOf(if (k === Skins[0]) 26.dp else k.radius, winCorner)
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(drawerRound)).skinPanel(k, drawerRound)) {
            CompositionLocalProvider(LocalContentColor provides k.fg) {
            Column(Modifier.padding(18.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (s.showStats) StatsBlock()
                PickRow("Look", StyleNames[s.barStyle.coerceIn(0, StyleNames.size - 1)], StyleNames, s.barStyle,
                    lead = { i -> SkinSwatch(skinFor(i)) }, font = { i -> skinFor(i).font }) { applySettings(s.copy(barStyle = it)) }
                DrawerSection("Screen", "%.1f m wide · %.1f m away".format(s.width, s.distance)) {
                Adjust("Size", s.width, Settings().width, 1f..8f, "%.1f m".format(s.width), true) { s.copy(width = it) }
                Adjust("Distance", s.distance, Settings().distance, 1.2f..12f, "%.1f m".format(s.distance), true) { s.copy(distance = it) }
                Adjust("Height", s.height, Settings().height, -1.5f..2.5f, "%+.1f m".format(s.height), true) { s.copy(height = it) }
                Adjust("Curve", s.curve, Settings().curve, 0f..1f, if (s.curve < 0.02f) "Flat" else "%d%%".format((s.curve * 100).toInt()), true) { s.copy(curve = if (it < 0.03f) 0f else it) }
                }
                DrawerSection("Controls") {
                Adjust("In front of the screen", s.barForward, Settings().barForward, 0f..1.5f, "%.2f m".format(s.barForward), true) { s.copy(barForward = it) }
                Adjust("Height", -s.barDrop, -Settings().barDrop, -1.2f..1.2f, "%+.2f m".format(-s.barDrop), true) { s.copy(barDrop = -it) }
                val spots = listOf("Right of the screen", "Left of the screen", "Right of the controls", "Left of the controls")
                val at = (if (s.drawerBeside) 0 else 2) + (if (s.drawerLeft) 1 else 0)
                PickRow("This panel", spots[at], spots, at) {
                    applySettings(s.copy(drawerBeside = it < 2, drawerLeft = it % 2 == 1)); xr.placeControls(controlsShown, drawerOpen)
                }
                }
                if (fileMode) {
                    DrawerSection("Picture", layoutNames.getOrElse(resolvedLayout()) { "" }) {
                    // 3D format (how two eyes are packed for a screen) and VR format (a dome around you) are separate choices
                    val res = resolvedLayout()
                    val flat3d = listOf(0, 1, 2, 3, 4, 5, 6, 9)
                    val names3d = listOf("Auto", "2D (flat)", "Side by side", "Half side by side", "Over-under", "Half over-under", "MV-HEVC", "Anaglyph")
                    val sel3d = if (fileLayout in 7..8) -1 else flat3d.indexOf(fileLayout)
                    PickRow("3D format", when { fileLayout in 7..8 -> "Off (VR)"; fileLayout == 0 -> "Auto · " + (if (res in 7..8) "VR" else names3d[flat3d.indexOf(res).coerceAtLeast(0)]); else -> names3d[sel3d] },
                        names3d, sel3d) { i -> fileLayout = flat3d[i]; saveFileOpts(); applyFileLayout() }
                    val selVr = when { fileLayout == 7 -> 1; fileLayout == 8 -> 2; fileLayout == 0 && res == 7 -> 1; fileLayout == 0 && res == 8 -> 2; else -> 0 }
                    PickRow("VR format", (if (fileLayout == 0 && res in 7..8) "Auto · " else "") + listOf("Off (a screen)", "VR180 side by side", "VR180 over-under")[selVr],
                        listOf("Off (a screen)", "VR180 side by side", "VR180 over-under"), selVr) { i ->
                        // back to a screen keeps the same packing of the two eyes
                        fileLayout = when (i) { 1 -> 7; 2 -> 8; else -> when (res) { 7 -> 2; 8 -> 4; else -> if (fileLayout in 7..8) 0 else fileLayout } }
                        saveFileOpts(); applyFileLayout()
                    }
                    if (fileInfo.isNotBlank() || fileBytes > 0) Text(listOf(fileInfo, if (fileBytes > 0) gb(fileBytes) else "").filter { it.isNotBlank() }.joinToString(" · "), fontSize = 12.sp, color = dim)
                    if (res == 9) {
                        PickRow("Glasses", listOf("Red / cyan", "Green / magenta", "Amber / blue")[s.anaType.coerceIn(0, 2)], listOf("Red / cyan", "Green / magenta", "Amber / blue"), s.anaType) { applySettings(s.copy(anaType = it)); pushAna() }
                        PickRow("Colour", listOf("Colour", "Line up", "Black and white", "Auto (experimental)")[s.anaMode.coerceIn(0, 3)], listOf("Colour", "Line up", "Black and white", "Auto (experimental)"), s.anaMode) { applySettings(s.copy(anaMode = it)); pushAna() }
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
                        val fovs = listOf(180f, 190f, 200f, 220f, 360f)
                        PickRow("How wide it was shot", "%d°".format(s.domeFov.toInt()), fovs.map { "%d°".format(it.toInt()) }, fovs.indexOf(s.domeFov)) { applySettings(s.copy(domeFov = fovs[it])); applyFileLayout() }
                        PickRow("Projection", if (s.fisheye) "Fisheye" else "Equirectangular", listOf("Equirectangular", "Fisheye"), if (s.fisheye) 1 else 0) { applySettings(s.copy(fisheye = it == 1)); applyFileLayout() }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Pinch and drag turns it; two hands apart pulls it around you.", Modifier.weight(1f), fontSize = 12.sp, color = dim)
                            Pill("Reset view") { xr.resetDome() }
                        }
                    }
                    val shapes = listOf("Auto", "16:9", "1.85", "2.39", "4:3")
                    PickRow("Aspect ratio", shapes[fileAspect.coerceIn(0, shapes.size - 1)], shapes, fileAspect) { fileAspect = it; applyFileLayout() }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Swap eyes", fileSwap) { fileSwap = !fileSwap; saveFileOpts(); applyFileLayout() } }
                    if (fileApp) Adjust("Brightness", s.brightness, Settings().brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt()), true) { s.copy(brightness = it) }
                    Adjust("Dim surroundings", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                    }
                    // cutout, as DeoVR and 4XVR do: a backdrop colour in the video turns black, which the glasses show as clear,
                    // so the room shows through it. Kept with this video only.
                    val ko = fileKey
                    val cutModes = listOf(0, 4, 1, 2, 3)
                    val cutNames = listOf("Off", "Auto", "Green screen", "Blue screen", "Own colour")
                    DrawerSection("Cutout", cutNames[cutModes.indexOf(ko.mode).coerceAtLeast(0)]) {
                    PickRow("Cutout", cutNames[cutModes.indexOf(ko.mode).coerceAtLeast(0)], cutNames, cutModes.indexOf(ko.mode),
                        lead = { i -> if (cutModes[i] != 0) Box(Modifier.size(14.dp).background(KeyOpts(cutModes[i], ko.rgb).colour.let { c -> Color(c[0], c[1], c[2]) }, CircleShape)) else Spacer(Modifier.size(14.dp)) }) { i ->
                        when (cutModes[i]) { 4 -> autoKey(); else -> setKey(ko.copy(mode = cutModes[i])) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Pill(if (picking) "Tap the backdrop…" else "Pick from picture", picking) { if (picking) picking = false else startPick() }
                        if (ko.mode != 0) Text("Kept with this video. The room isn't dimmed while it's on.", fontSize = 12.sp, color = dim)
                    }
                    @Composable fun KeySlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, set: (Float) -> Unit) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f), fontSize = 13.sp, color = skin.text); Text(shown, fontSize = 13.sp, color = dim) }
                        Slider(value = value, onValueChange = set, valueRange = range, modifier = Modifier.height(34.dp))
                    }
                    if (ko.mode == 3 || ko.mode == 4) {
                        val hsv = FloatArray(3).also { android.graphics.Color.RGBToHSV((ko.rgb[0] * 255).toInt(), (ko.rgb[1] * 255).toInt(), (ko.rgb[2] * 255).toInt(), it) }
                        fun withHsv(h: Float, sat: Float) { val c = android.graphics.Color.HSVToColor(floatArrayOf(h, sat, hsv[2].coerceAtLeast(0.6f))); setKey(ko.copy(mode = 3, rgb = listOf(android.graphics.Color.red(c) / 255f, android.graphics.Color.green(c) / 255f, android.graphics.Color.blue(c) / 255f))) }
                        KeySlider("Hue", hsv[0], 0f..360f, "%d°".format(hsv[0].toInt())) { withHsv(it, hsv[1]) }
                        KeySlider("Saturation", hsv[1], 0f..1f, "%d%%".format((hsv[1] * 100).toInt())) { withHsv(hsv[0], it) }
                    }
                    if (ko.mode != 0) {
                        KeySlider("Strength", ko.tol, 0.02f..0.35f, "%d%%".format((ko.tol / 0.35f * 100).toInt())) { setKey(ko.copy(tol = it)) }
                        KeySlider("Edge softness", ko.soft, 0.01f..0.25f, "%d%%".format((ko.soft / 0.25f * 100).toInt())) { setKey(ko.copy(soft = it)) }
                    }
                    }
                    DrawerSection("Sound", if (s.surround == 0) "3D sound" else "Stereo mix") {
                    PickRow("Surround tracks", if (s.surround == 0) "3D sound" else "Stereo mix", listOf("3D sound", "Stereo mix"), s.surround) { setSurround(it) }
                    AudioDelayRow()
                    Text("3D sound hands 5.1 and 7.1 to the system's spatializer when it takes them on this output; Stereo mix folds them to two channels.", fontSize = 12.sp, color = dim)
                    }
                    if (extSubs.isNotEmpty()) DrawerSection("Subtitles") { SubsControls(s) }
                } else {
                val pic = if (s.mode == 1) 2 else if (s.swapEyes) 1 else 0
                DrawerSection("Picture", listOf("3D", "3D, eyes swapped", "2D")[pic]) {
                PickRow("Show it as", listOf("3D", "3D, eyes swapped", "2D")[pic], listOf("3D", "3D, eyes swapped", "2D"), pic) { i ->
                    applySettings(when (i) { 0 -> s.copy(mode = 0, swapEyes = false); 1 -> s.copy(mode = 0, swapEyes = true); else -> s.copy(mode = 1) })
                }
                Adjust("Brightness", s.brightness, Settings().brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt())) { s.copy(brightness = it) }
                Adjust("Dim surroundings", s.roomDim, Settings().roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                Adjust("3D depth shift", s.convergence, Settings().convergence, -2f..2f, "%+.1f%%".format(s.convergence)) { s.copy(convergence = it) }
                Adjust("Zoom", s.zoom, Settings().zoom, 1f..1.35f, "%.2f×".format(s.zoom)) { s.copy(zoom = it) }
                }
                DrawerSection("Sound", if (s.surround == 0) "3D sound" else "Stereo mix") {
                PickRow("Surround tracks", if (s.surround == 0) "3D sound" else "Stereo mix", listOf("3D sound", "Stereo mix"), s.surround) { setSurround(it) }
                AudioDelayRow()
                }
                DrawerSection("Subtitles") { SubsControls(s) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Reset all") { val d = Settings(); applySettings(s.copy(width = d.width, distance = d.distance, height = d.height, curve = d.curve, brightness = d.brightness, roomDim = d.roomDim, convergence = d.convergence, zoom = d.zoom, subDepth = d.subDepth, subScale = d.subScale, subShift = d.subShift, subDelay = 0f), true) }
                    Pill("Stats", s.showStats) { applySettings(s.copy(showStats = !s.showStats)) }
                }
            }
            }
        }
    }

    /**
     * A setting picked from a short list, kept small: its name, and the current choice in a button that opens the list right
     * underneath (inside the panel, not a pop-up window, since this panel floats on its own in the room).
     * [lead] draws something before each choice (a look's swatch), [font] gives a choice its own typeface.
     */
    @Composable
    private fun PickRow(label: String, value: String, options: List<String>, selected: Int, lead: (@Composable (Int) -> Unit)? = null,
                        font: ((Int) -> androidx.compose.ui.text.font.FontFamily)? = null, onPick: (Int) -> Unit) {
        var open by remember(label) { mutableStateOf(false) }
        val k = skin
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), fontSize = 14.sp)
                Row(Modifier.background(k.fg.copy(alpha = 0.07f), RoundedCornerShape(10.dp)).border(1.dp, k.fg.copy(alpha = if (open) 0.35f else 0.16f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (lead != null && selected >= 0) { lead(selected); Spacer(Modifier.width(8.dp)) }
                    Text(value, fontSize = 14.sp, maxLines = 1, fontFamily = if (font != null && selected >= 0) font(selected) else null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (open) "▴" else "▾", fontSize = 12.sp, color = dim)
                }
            }
            if (open) Column(Modifier.padding(top = 4.dp).fillMaxWidth().background(k.fg.copy(alpha = 0.05f), RoundedCornerShape(12.dp)).padding(4.dp)) {
                options.forEachIndexed { i, n ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (i == selected) k.fill.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { open = false; onPick(i) }.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (lead != null) { lead(i); Spacer(Modifier.width(10.dp)) }
                        Text(n, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, fontFamily = font?.invoke(i))
                        if (i == selected) Text("✓", fontSize = 14.sp, color = k.fill)
                    }
                }
            }
        }
    }

    /** A look in miniature: its panel, edge, corners and accent colour, the size of a word. */
    @Composable
    private fun SkinSwatch(k: Skin) {
        val r = RoundedCornerShape(minOf(k.radius.value, 6f).dp)
        val panel = k.panelBrush?.let { Modifier.background(androidx.compose.ui.graphics.Brush.verticalGradient(it), r) } ?: Modifier.background(k.panel, r)
        Box(Modifier.size(34.dp, 20.dp).then(panel).border(1.dp, if (k.border == Color.Transparent) k.fg.copy(alpha = 0.25f) else k.border, r).padding(4.dp)) {
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.7f).height(3.dp).background(k.fill, RoundedCornerShape(2.dp)))
            Box(Modifier.align(Alignment.TopEnd).size(5.dp).background(k.fg, CircleShape))
        }
    }

    /** Playing the next episode by itself: on or off, the countdown, and whether it starts with the credits. */
    @Composable
    private fun TvOptions() {
        val s = settings
        Toggle("Play the next episode by itself", "At the end of an episode the next one counts down on the controls, with Play now and Cancel.", s.autoNext) { applySettings(settings.copy(autoNext = it)) }
        if (s.autoNext) {
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Countdown", fontSize = 14.sp, modifier = Modifier.padding(end = 6.dp))
                listOf(5, 10, 20, 30).forEach { n -> Pill("$n s", s.nextCountdown == n) { applySettings(settings.copy(nextCountdown = n)) } }
            }
            Toggle("Start counting at the credits", "When Plex has marked where the credits start. Off: only at the very end.", s.nextAtCredits) { applySettings(settings.copy(nextAtCredits = it)) }
        }
    }

    // ---- the time and battery on the player controls
    private var statusTick by mutableStateOf(0)

    /** "21:42 · battery 68% · ends 23:05", from the headset's own clock and battery; blank when switched off. */
    private fun statusLine(t: Title): String {
        if (!settings.showStatus) return ""
        statusTick.let { }        // read, so the line redraws when the clock ticks
        val now = java.time.LocalTime.now()
        val h24 = when (settings.clockStyle) { 1 -> false; 2 -> true; else -> android.text.format.DateFormat.is24HourFormat(this) }
        val fmt = java.time.format.DateTimeFormatter.ofPattern(if (h24) "H:mm" else "h:mm a")
        val parts = ArrayList<String>()
        parts.add(now.format(fmt))
        battery()?.let { (pct, charging) -> parts.add("battery $pct%" + if (charging) " charging" else "") }
        if (settings.showEnds && t.durationMs > 0 && positionMs < t.durationMs) parts.add("ends " + now.plusSeconds((t.durationMs - positionMs) / 1000).format(fmt))
        return parts.joinToString("  ·  ")
    }

    /** The battery's charge and whether it's charging (the headset's, or the compute unit's it runs on). */
    private fun battery(): Pair<Int, Boolean>? = try {
        val i = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        if (level < 0 || scale <= 0) null else (level * 100 / scale) to (st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL)
    } catch (e: Exception) { null }

    /** A part of the More panel that folds away: its name, a word on what it's set to while folded, and an arrow. */
    @Composable
    private fun DrawerSection(title: String, summary: String = "", content: @Composable () -> Unit) {
        val open = title in drawerSections
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { drawerSections = if (open) drawerSections - title else drawerSections + title }.padding(vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (open) "▾" else "▸", Modifier.width(22.dp), fontSize = 14.sp, color = dim)
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                if (!open && summary.isNotEmpty()) Text(summary, fontSize = 12.sp, color = dim, maxLines = 1)
            }
            if (open) Column(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
            Box(Modifier.fillMaxWidth().height(1.dp).background(skin.fg.copy(alpha = 0.08f)))
        }
    }

    /** What kind of picture a video track is, in plain words: "Dolby Vision profile 8 (HDR10 compatible)", "HDR10", "SDR". */
    private fun hdrKind(f: androidx.media3.common.Format): String {
        val m = (f.sampleMimeType ?: "") + " " + (f.codecs ?: "")
        return when {
            f.label == FOLD_LABEL -> "Dolby Vision profile 20 (3D, both eyes)"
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
        val uid = android.os.Process.myUid()
        val v = longArrayOf(System.nanoTime(), Net.Meter.bytes.get(), Net.Meter.waitNanos.get(), (c?.renderedOutputBufferCount ?: 0).toLong(), (c?.droppedBufferCount ?: 0).toLong(),
            android.net.TrafficStats.getUidRxBytes(uid), android.net.TrafficStats.getUidTxBytes(uid))
        val p = perf; perf = v
        if (p[0] == 0L) return
        val dt = (v[0] - p[0]) / 1e9
        val mbs = (v[1] - p[1]) / dt / 1e6; val wait = (v[2] - p[2]) / 1e9 / dt * 100
        val net = Net.isNet(discUri ?: Uri.EMPTY)
        // how hard the player is working: this app's processor time (the hardware video decoder runs outside the app and isn't
        // in it), and the graphics chip's load for the whole headset where the system lets an app read it
        val cpu = android.os.Process.getElapsedCpuTime(); val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val cpuPct = (cpu - cpuMs) / (dt * 1000) * 100; cpuMs = cpu
        val gpuPct = try { java.io.File("/sys/class/kgsl/kgsl-3d0/gpubusy").readText().trim().split(Regex("\\s+")).let { val b = it[0].toDouble(); val t = it[1].toDouble(); if (t > 0) b / t * 100 else null } } catch (e: Exception) { null }
        loadLine = "app CPU %.0f%% of one core (%.0f%% of all %d)".format(cpuPct, cpuPct / cores, cores) + (gpuPct?.let { " · GPU %.0f%% busy (whole headset)".format(it) } ?: "")
        // the Network row: down and up for the whole app (a running download counts too), against what the file needs
        val down = (v[5] - p[5]) * 8 / dt / 1e6; val up = (v[6] - p[6]) * 8 / dt / 1e6
        val need = vidFmt?.let { f -> (f.bitrate.takeIf { it > 0 } ?: f.averageBitrate.takeIf { it > 0 }) }?.let { it / 1e6 }
        netLine = when {
            playingCopy -> "not used · playing the copy on the headset"
            !srcRemote -> ""
            else -> "down %.1f Mb/s · up %.2f Mb/s".format(down, up) + (need?.let { " · the file needs about %.0f".format(it) } ?: "") +
                (if (net) " · waited on the share %.0f%% of the time".format(wait.coerceAtMost(100.0)) else "") +
                (if (Downloads.list.any { it.state == "going" }) " · a download is running too" else "")
        }
        android.util.Log.i("isoplayer", "perf: %.1f fps shown, %d dropped, buffer %.1f s, %s, playing %b, state %d, renderer %s, ${loadLine.replace("%", "%%")}".format(
            (v[3] - p[3]) / dt, v[4] - p[4], (x.bufferedPosition - x.currentPosition).coerceAtLeast(0) / 1000f,
            if (net) "net %.1f MB/s, waited %.0f%%".format(mbs, wait) else "local", x.isPlaying, x.playbackState, if (gl != null) "app" else "system"))
    }

    /** The file stats: what the file is and what the player is doing with it, one plain line each. */
    private fun fileStats(): List<Pair<String, String>> {
        val f = vidFmt
        val rows = ArrayList<Pair<String, String>>()
        if (fileBytes != 0L) rows.add("Size" to (if (fileBytes > 0) sizeText(fileBytes) else "not known · Plex is converting it as it plays"))
        if (f == null) rows.add("File" to "no video track yet") else {
            val kind = hdrKind(f)
            rows.add("File" to listOfNotNull("${f.width}×${f.height}", f.frameRate.takeIf { it > 1f }?.let { "%.3f fps".format(it).trimEnd('0').trimEnd('.') }, codecName(f), (f.bitrate.takeIf { it > 0 } ?: f.averageBitrate.takeIf { it > 0 })?.let { "%.1f Mb/s".format(it / 1e6) }).joinToString(" · "))
            rows.add("HDR" to kind)
            val dv = kind.startsWith("Dolby Vision")
            rows.add("Decoder" to vidDecoder.ifEmpty { "starting…" } + if (dv) (if (appDvDecoders.isEmpty()) " · no Dolby Vision decoder for apps here" else if (vidDecoder in appDvDecoders) " (Dolby Vision)" else if (vidDecoder.isEmpty()) "" else " · plays the base layer (the Dolby Vision decoder, " + appDvDecoders.joinToString() + ", doesn't take this profile)") else "")
            val g = gl
            // the picture's path in short rows: who draws it, how the eyes get there, the colour, the brightness, the output
            if (picProblem != null) rows.add("Picture" to picProblem!!)
            rows.add("Renderer" to if (g != null) "App" + (if (fileKey.mode != 0) " · cutout on" else "") + (if (g.error.isNotEmpty()) " · " + g.error else "") else "System")
            if (g != null && g.seq) rows.add("Eyes" to "both decoded from one folded stream · %,d pairs".format(g.pairs) + (if (g.lonelyLefts > 0) " · ${g.lonelyLefts} left alone" else ""))
            if (g != null && g.dv == 1) {
                rows.add("Colour" to "Dolby Vision, from each picture's metadata · %,d matched".format(DvTap.matched) + (if (DvTap.missed > 0) " · %,d not matched".format(DvTap.missed) else ""))
                val st = g.dvStatus.ifEmpty { "starting…" }
                rows.add("Brightness" to st.substringBeforeLast(" · "))
                if (st.contains(" · ")) rows.add("Output" to st.substringAfterLast(" · "))
            } else if (g != null) { if (kind != "SDR") rows.add("Brightness" to "$kind shown as SDR, not tone mapped") }
            else if (kind != "SDR") rows.add("Brightness" to "the system tone maps $kind for the display")
        }
        exo?.videoDecoderCounters?.let { c -> c.ensureUpdated(); rows.add("Playback" to "%,d frames shown · %,d dropped · %,d skipped".format(c.renderedOutputBufferCount, c.droppedBufferCount, c.skippedOutputBufferCount)) }
        if (loadLine.isNotEmpty()) rows.add("Load" to loadLine)
        exo?.let { x -> rows.add("Buffer" to "%.1f s ahead".format((x.bufferedPosition - x.currentPosition).coerceAtLeast(0) / 1000f) + (if (!x.isCurrentMediaItemSeekable) " · seek index not read yet" else "")) }
        if (srcRemote || playingCopy) rows.add("Network" to netLine.ifEmpty { if (playingCopy) "not used · playing the copy on the headset" else "measuring…" })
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
