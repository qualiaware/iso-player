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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val HEAD_TRACKING = "android.permission.HEAD_TRACKING"
private const val VERSION = "0.7.0"

private val Ink = Color(0xFF0D1014)
private val Card = Color(0xFF12161D)
private val Line = Color(0xFF262C38)
private val Chip = Color(0xFF1D222C)
private val Accent = Color(0xFF7BD8F0)
private val Dim = Color(0xFF9AA7B4)

class MainActivity : ComponentActivity(), ScreenEvents {
    private lateinit var store: Store
    private lateinit var xr: XrScreen
    private var engine = 0L

    private var page by mutableStateOf("library")
    private var disc by mutableStateOf<Disc?>(null)
    private var discUri by mutableStateOf<Uri?>(null)
    private var discName by mutableStateOf("")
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
    private var followJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        settings = store.loadSettings()
        recents = store.recents()
        xr = XrScreen(this, this)
        xr.init()
        xr.onSystemRecenter { if (playingTitle != null) lifecycleScope.launch { delay(350); doRecenter() } }
        if (checkSelfPermission(HEAD_TRACKING) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(HEAD_TRACKING), 1)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(0))      // the player bar and its drawer are separate shapes on a clear window
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, surface = Card, background = Ink)) { Root() }
        }
        intent?.data?.let { openUri(it, null, false) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        xr.configureTracking()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); intent.data?.let { openUri(it, null, false) } }

    override fun onStop() {
        super.onStop()
        if (playingTitle != null && isPlaying) { Native.setPlaying(engine, false); isPlaying = false }
        saveResume()
    }

    override fun onDestroy() { closeDisc(); super.onDestroy() }

    // ------------------------------------------------------------ gestures coming from the screen

    override fun settings(): Settings = settings
    override fun locked(): Boolean = locked

    override fun onTap() {
        if (following) { stopFollowing(); return }
        toggleControls()
    }

    override fun onDoubleTap(zone: Int) {
        if (playingTitle == null) return
        when (zone) { 0 -> togglePlay(); -1 -> seekTo(positionMs - 10_000); else -> seekTo(positionMs + 10_000) }
    }

    override fun onPlaced(distance: Float?, width: Float?, final: Boolean) {
        var n = settings
        if (distance != null) n = n.copy(distance = distance, height = 0f)
        if (width != null) n = n.copy(width = width)
        if (n != settings) { settings = n; xr.layout(n) }
        if (final) { store.saveSettings(settings); xr.placeControls(controlsShown, drawerOpen) }
    }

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
                disc = result; discUri = uri
                discName = if (result.name.isNotBlank() && result.name.any { it.isLowerCase() }) result.name else file.ifBlank { result.name.ifBlank { "Disc image" } }
                val r = resume ?: store.recents().firstOrNull { it.uri == uri.toString() }
                resumeInfo = r?.takeIf { it.title in result.titles.indices && it.positionMs > 0 }
                if (autoPlay && r != null && r.title in result.titles.indices) startTitle(result.titles[r.title], r.positionMs, r.audio, r.sub)
            } else message = result as String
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
        Native.setRenderParams(engine, if (s.mode == 1) 1 else 0, s.swapEyes, s.brightness, s.convergence / 100f,
            s.subDepth / 100f, s.subScale, s.subShift / 100f, s.zoom)
    }

    private fun applySettings(n: Settings, relayout: Boolean = false) {
        val decoderChanged = n.decoder != settings.decoder
        settings = n
        store.saveSettings(n)
        pushRender()
        if (decoderChanged && engine != 0L) { escalated = false; Native.setDecoderThreads(engine, if (n.decoder == 2) -1 else 0) }
        if (relayout && playingTitle != null) {
            if (xr.needsRebuild(n)) Native.setSurfaces(engine, null)     // release the old surfaces before they go away
            xr.layout(n)?.let { Native.setSurfaces(engine, it) }
        }
    }

    private fun startTitle(t: Title, startMs: Long, audio: Int, sub: Int) {
        if (engine == 0L) return
        if (!xr.available) { message = "This needs an Android XR device to show the 3D screen."; return }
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
        val pos = if (engine != 0L) Native.position(engine) else positionMs
        store.remember(Store.Recent(uri.toString(), discName, t.index, if (pos > t.durationMs - 120_000) 0 else pos, audioIdx, subIdx))
        recents = store.recents()
    }

    private fun stopPlayback() {
        if (playingTitle == null) return
        stopFollowing(false)
        saveResume()
        Native.setPlaying(engine, false)
        Native.setSurfaces(engine, null)
        xr.dispose()
        xr.restoreWindow()
        xr.enterHomeSpace()
        resumeInfo = store.recents().firstOrNull { it.uri == discUri.toString() }?.takeIf { it.positionMs > 0 }
        playingTitle = null; isPlaying = false; locked = false
    }

    private fun togglePlay() { if (playingTitle == null) return; isPlaying = !isPlaying; Native.setPlaying(engine, isPlaying) }

    private fun toggleControls() {
        if (playingTitle == null) return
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
        following = true; controlsShown = false
        xr.placeControls(false, drawerOpen)
        followJob = lifecycleScope.launch {
            while (following) { xr.recenter(); xr.layout(settings); delay(50) }
        }
    }

    private fun stopFollowing(showControls: Boolean = true) {
        if (!following) return
        following = false; followJob?.cancel(); followJob = null
        if (showControls && playingTitle != null) { controlsShown = true; xr.placeControls(true, drawerOpen) }
    }

    private fun seekTo(ms: Long) {
        val t = playingTitle ?: return
        val target = ms.coerceIn(0, (t.durationMs - 2000).coerceAtLeast(0))
        Native.seek(engine, target); positionMs = target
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
                    if (engine == 0L) break
                    positionMs = Native.position(engine)
                    if (Native.ended(engine)) { store.remember(Store.Recent(discUri.toString(), discName, t.index, 0, audioIdx, subIdx)); recents = store.recents(); stopPlayback(); break }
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
            Surface(Modifier.fillMaxSize(), color = Ink, shape = RoundedCornerShape(28.dp)) {
                if (page == "settings") SettingsPage() else if (disc != null) DiscPage(disc!!) else Library()
            }
        }
    }

    @Composable
    private fun IconBtn(icon: ImageVector, label: String, size: Dp = 52.dp, bg: Color = Chip, fg: Color = Color(0xFFE9EDF3), onClick: () -> Unit) {
        Surface(onClick = onClick, shape = CircleShape, color = bg, modifier = Modifier.size(size)) {
            Box(contentAlignment = Alignment.Center) { Icon(icon, label, tint = fg, modifier = Modifier.size(size * 0.46f)) }
        }
    }

    @Composable
    private fun Pill(text: String, selected: Boolean = false, onClick: () -> Unit) {
        Surface(onClick = onClick, shape = RoundedCornerShape(50), color = if (selected) Accent else Chip) {
            Text(text, Modifier.padding(horizontal = 14.dp, vertical = 9.dp), fontSize = 14.sp, color = if (selected) Ink else Color(0xFFE9EDF3), maxLines = 1)
        }
    }

    // ---- library

    @Composable
    private fun Header(trailing: @Composable RowScope.() -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("ISO Player", fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text("MVC 3D .iso Player", color = Dim, fontSize = 15.sp)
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
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openUri(uri, null, false) }
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Header {
                IconBtn(if (settings.gallery) Ic.list else Ic.grid, if (settings.gallery) "List view" else "Gallery view") { applySettings(settings.copy(gallery = !settings.gallery)) }
                IconBtn(Ic.gear, "Settings") { page = "settings" }
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open ISO") }
            }
            if (busy) { Spacer(Modifier.height(16.dp)); Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(10.dp)); Text("Reading disc…") } }
            message?.let { Spacer(Modifier.height(12.dp)); Text(it, color = Color(0xFFFF8A80)) }
            if (!xr.available) { Spacer(Modifier.height(12.dp)); Text("No Android XR session on this device, so the 3D screen can't be shown here.", color = Color(0xFFFFCC80)) }
            Spacer(Modifier.height(22.dp))
            if (recents.isEmpty()) Text("Nothing here yet. Open a 3D Blu-ray .iso to get started.", color = Dim)
            else if (settings.gallery) {
                recents.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { r ->
                            Column(Modifier.weight(1f).clickable(enabled = !busy) { openUri(Uri.parse(r.uri), r, settings.alwaysResume) }) {
                                Cover(r.uri, r.name, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                                Spacer(Modifier.height(6.dp))
                                Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                Text(if (r.positionMs > 0) fmtTime(r.positionMs) else "Not started", color = Dim, fontSize = 12.sp)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else {
                recents.forEach { r ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { openUri(Uri.parse(r.uri), r, settings.alwaysResume) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Cover(r.uri, r.name, Modifier.width(112.dp).height(63.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (r.positionMs > 0) "Stopped at ${fmtTime(r.positionMs)}" else "Not started", color = Dim, fontSize = 13.sp)
                        }
                        TextButton(onClick = { store.forget(r.uri); recents = store.recents() }) { Text("Remove") }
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
                IconBtn(Ic.back, "Back to library") { closeDisc() }
                Spacer(Modifier.width(14.dp))
                Text(discName, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            message?.let { Spacer(Modifier.height(10.dp)); Text(it, color = Color(0xFFFF8A80)) }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Card).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(discUri.toString(), discName, Modifier.width(240.dp).height(135.dp))
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text("Main feature", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Text("${fmtTime(main.durationMs)} · ${if (main.is3D) "3D" else "2D"} · ${main.chaptersMs.size} chapters", color = Dim)
                    Text("${main.audio.size} audio tracks · ${main.subs.size} subtitle tracks", color = Dim, fontSize = 13.sp)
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
                    Text((if (showOthers) "Hide" else "Show") + " everything else on this disc (${extras.size + shorts.size})", color = Accent)
                }
                if (showOthers) {
                    @Composable fun Item(t: Title) {
                        Row(Modifier.fillMaxWidth().clickable { startTitle(t, 0, 0, -1) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Ic.play, null, tint = Dim, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp))
                            Text(fmtTime(t.durationMs), Modifier.width(90.dp))
                            Text(listOf(if (t.is3D) "3D" else "2D", "${t.chaptersMs.size} ch", "${t.audio.size} audio", "playlist %05d".format(t.playlist)).joinToString(" · "), color = Dim, fontSize = 13.sp)
                        }
                    }
                    if (extras.isNotEmpty()) { Text("Extras", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp)); extras.forEach { Item(it) } }
                    if (shorts.isNotEmpty()) {
                        Text((if (showShort) "Hide" else "Show") + " ${shorts.size} short clips (logos, warnings, menu loops)", color = Accent, modifier = Modifier.clickable { showShort = !showShort }.padding(vertical = 10.dp))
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
            Column(Modifier.weight(1f)) { Text(title, fontSize = 16.sp); if (detail.isNotBlank()) Text(detail, color = Dim, fontSize = 13.sp) }
            Switch(checked = on, onCheckedChange = set)
        }
    }

    @Composable
    private fun SettingsPage() {
        val s = settings
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "Back") { page = "library" }
                Spacer(Modifier.width(14.dp)); Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(12.dp))
            Toggle("Always resume", "Picking a recent disc goes straight back to where you stopped. Off: you get the disc page first.", s.alwaysResume) { applySettings(s.copy(alwaysResume = it)) }
            Toggle("Gallery view", "Show recent discs as a grid of covers instead of a list.", s.gallery) { applySettings(s.copy(gallery = it)) }
            Text("Player controls", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Console strip", 1 to "Timeline").forEach { (v, n) -> Pill(n, s.barStyle == v) { applySettings(s.copy(barStyle = v)) } }
            }
            Toggle("Easy controls", "", s.easyControls) { applySettings(s.copy(easyControls = it)) }
            Column(Modifier.padding(start = 4.dp, bottom = 8.dp)) {
                listOf("Tap the picture: show or hide the controls",
                    "Double tap the middle: play or pause",
                    "Double tap the left or right side: back or forward 10 seconds",
                    "Pinch and drag the picture: move the screen",
                    "Pinch with both hands and pull apart: resize (experimental)",
                    "When locked, pinch and hold on the picture until the ring fills to unlock").forEach { Text("·  $it", color = Dim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
            }
            Toggle("Smooth curve (experimental)", "Bend the curved screen as one sheet instead of flat strips. If the picture looks doubled or upside down, turn this off and tell me.", s.smoothCurve) { applySettings(s.copy(smoothCurve = it), true) }
            Toggle("Show playback stats", "Decode time, dropped frames and placement details in the screen drawer.", s.showStats) { applySettings(s.copy(showStats = it)) }
            Text("Decoder", fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Auto", 1 to "Single thread", 2 to "Multi-thread").forEach { (v, n) -> Pill(n, s.decoder == v) { applySettings(s.copy(decoder = v)) } }
            }
            Text("Auto starts on one thread and moves to several if the picture stalls.", color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(20.dp))
            Text("ISO Player $VERSION · github.com/qualiaware/iso-player", color = Color(0xFF6F7B87), fontSize = 12.sp)
            Text("Unencrypted images only.", color = Color(0xFF6F7B87), fontSize = 12.sp)
        }
    }

    // ---- player: one wide bar, with a settings drawer that opens to its right

    @Composable
    private fun PlayerUi(t: Title) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (!controlsShown) return@BoxWithConstraints
            val barH = if (drawerOpen) maxHeight * (XrScreen.BAR_H.toFloat() / XrScreen.DRAWER_H) else maxHeight
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.weight(XrScreen.BAR_W.toFloat()).height(barH)) { if (settings.barStyle == 1) TimelineBar(t) else Bar(t) }
                if (drawerOpen) Box(Modifier.weight(XrScreen.DRAWER_W.toFloat()).fillMaxHeight().padding(start = 14.dp)) { Drawer() }
            }
        }
    }

    @Composable
    private fun Bar(t: Title) {
        var audioMenu by remember { mutableStateOf(false) }
        var subMenu by remember { mutableStateOf(false) }
        Surface(Modifier.fillMaxSize(), color = Card, shape = RoundedCornerShape(36.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Line)) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 10.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val frac = (positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
                    Text(fmtTime(positionMs), fontSize = 14.sp, color = Color(0xFFC5CCD8))
                    SeekBar(frac, t, Modifier.weight(1f).padding(horizontal = 14.dp), Accent) { seekTo((it * t.durationMs).toLong()) }
                    Text(fmtTime(t.durationMs), fontSize = 14.sp, color = Color(0xFFC5CCD8))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconBtn(Ic.center, "Recenter") { doRecenter() }
                        IconBtn(Ic.curve, "Curve", bg = if (settings.curve > 0) Color(0xFF2B3A55) else Chip) { applySettings(settings.copy(curve = (settings.curve + 1) % 4), true) }
                        IconBtn(Ic.follow, "Follow my view") { startFollowing() }
                        IconBtn(Ic.lock, "Lock hand controls") { locked = true; controlsShown = false; xr.placeControls(false, drawerOpen) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconBtn(Ic.prev, "Previous chapter", 46.dp, Color.Transparent) { seekTo(t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L) }
                        TextButton(onClick = { seekTo(positionMs - 10_000) }) { Text("−10", color = Color(0xFFE9EDF3)) }
                        IconBtn(if (isPlaying) Ic.pause else Ic.play, "Play or pause", 64.dp, Accent, Ink) { togglePlay() }
                        TextButton(onClick = { seekTo(positionMs + 30_000) }) { Text("+30", color = Color(0xFFE9EDF3)) }
                        IconBtn(Ic.next, "Next chapter", 46.dp, Color.Transparent) { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            IconBtn(Ic.audio, "Audio track") { audioMenu = true }
                            DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; audioIdx = i; Native.setAudioTrack(engine, i) }) }
                            }
                        }
                        Box {
                            IconBtn(Ic.subs, "Subtitles", bg = if (subIdx >= 0) Color(0xFF2B3A55) else Chip) { subMenu = true }
                            DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                DropdownMenuItem(text = { Text((if (subIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; subIdx = -1; Native.setSubTrack(engine, -1) })
                                t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; subIdx = i; Native.setSubTrack(engine, i) }) }
                            }
                        }
                        IconBtn(Ic.screen, "Screen settings", bg = if (drawerOpen) Accent else Color(0xFF2B3A55), fg = if (drawerOpen) Ink else Color(0xFFE9EDF3)) { drawerOpen = !drawerOpen; xr.placeControls(true, drawerOpen) }
                        IconBtn(Ic.close, "Close movie", bg = Color(0xFF3A1F24), fg = Color(0xFFFF9AA5)) { stopPlayback() }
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
    private fun SeekBar(frac: Float, t: Title, modifier: Modifier, fill: Color, onSeek: (Float) -> Unit) {
        var hover by remember { mutableStateOf<Float?>(null) }
        var drag by remember { mutableStateOf<Float?>(null) }
        val active = hover != null || drag != null
        val thick by androidx.compose.animation.core.animateDpAsState(if (active) 14.dp else 5.dp, label = "seek")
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
            Box(Modifier.fillMaxWidth().height(thick).clip(RoundedCornerShape(50)).background(Color(0xFF2A303C))) {
                Box(Modifier.fillMaxWidth(shown.coerceIn(0f, 1f)).fillMaxHeight().background(fill))
            }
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
                SeekBar((positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f), t, Modifier.fillMaxWidth(), Color(0xFFE9EDF3)) { seekTo((it * t.durationMs).toLong()) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word(if (isPlaying) "PAUSE" else "PLAY", Color.White) { togglePlay() }
                        Word("◂CH") { seekTo(t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L) }
                        Word("CH▸") { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }
                        Text(fmtTime(positionMs) + " / " + fmtTime(t.durationMs), color = Color.White, fontFamily = mono, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word("RECENTER") { doRecenter() }
                        Word("CURVE " + listOf("OFF", "1", "2", "3")[settings.curve.coerceIn(0, 3)]) { applySettings(settings.copy(curve = (settings.curve + 1) % 4), true) }
                        Word("FOLLOW") { startFollowing() }
                        Word("LOCK") { locked = true; controlsShown = false; xr.placeControls(false, drawerOpen) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            Word(t.audio.getOrNull(audioIdx)?.lang?.uppercase()?.ifBlank { "AUDIO" } ?: "AUDIO") { audioMenu = true }
                            DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                t.audio.forEachIndexed { i, a -> DropdownMenuItem(text = { Text((if (i == audioIdx) "● " else "") + a.label) }, onClick = { audioMenu = false; audioIdx = i; Native.setAudioTrack(engine, i) }) }
                            }
                        }
                        Box {
                            Word(if (subIdx >= 0) "SUBS " + (t.subs.getOrNull(subIdx)?.lang?.uppercase() ?: "") else "SUBS OFF") { subMenu = true }
                            DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                                DropdownMenuItem(text = { Text((if (subIdx < 0) "● " else "") + "Off") }, onClick = { subMenu = false; subIdx = -1; Native.setSubTrack(engine, -1) })
                                t.subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text((if (i == subIdx) "● " else "") + s.label) }, onClick = { subMenu = false; subIdx = i; Native.setSubTrack(engine, i) }) }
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
    private fun Adjust(label: String, value: Float, range: ClosedFloatingPointRange<Float>, text: String, relayout: Boolean = false, set: (Float) -> Settings) {
        Column {
            Row { Text(label, Modifier.weight(1f), fontSize = 13.sp, color = Color(0xFFC5CCD8)); Text(text, fontSize = 13.sp, color = Dim) }
            Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = { applySettings(set(it), relayout) }, valueRange = range, modifier = Modifier.height(34.dp))
        }
    }

    @Composable
    private fun Drawer() {
        val s = settings
        Surface(Modifier.fillMaxSize(), color = Card, shape = RoundedCornerShape(26.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Line)) {
            Column(Modifier.padding(18.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Screen", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Adjust("Size", s.width, 1f..8f, "%.1f m".format(s.width), true) { s.copy(width = it) }
                Adjust("Distance", s.distance, 1.2f..12f, "%.1f m".format(s.distance), true) { s.copy(distance = it) }
                Adjust("Height", s.height, -1.5f..2.5f, "%+.1f m".format(s.height), true) { s.copy(height = it) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "Flat", 1 to "Gentle", 2 to "Medium", 3 to "Deep").forEach { (v, n) -> Pill(n, s.curve == v) { applySettings(s.copy(curve = v), true) } }
                }
                Spacer(Modifier.height(8.dp))
                Text("Picture", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("3D", s.mode == 0 && !s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = false)) }
                    Pill("Swap eyes", s.mode == 0 && s.swapEyes) { applySettings(s.copy(mode = 0, swapEyes = true)) }
                    Pill("2D", s.mode == 1) { applySettings(s.copy(mode = 1)) }
                }
                Adjust("Brightness", s.brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt())) { s.copy(brightness = it) }
                Adjust("Dim the room", s.roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
                Adjust("3D depth shift", s.convergence, -2f..2f, "%+.1f%%".format(s.convergence)) { s.copy(convergence = it) }
                Adjust("Zoom", s.zoom, 1f..1.35f, "%.2f×".format(s.zoom)) { s.copy(zoom = it) }
                Spacer(Modifier.height(8.dp))
                Text("Subtitles", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Adjust("Depth", s.subDepth, -1f..2f, "%+.1f%%".format(s.subDepth)) { s.copy(subDepth = it) }
                Adjust("Size", s.subScale, 0.6f..1.6f, "%d%%".format((s.subScale * 100).toInt())) { s.copy(subScale = it) }
                Adjust("Position", s.subShift, -10f..40f, "%+d%%".format(s.subShift.toInt())) { s.copy(subShift = it) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Reset") { val d = Settings(); applySettings(s.copy(width = d.width, distance = d.distance, height = d.height, curve = d.curve, brightness = d.brightness, roomDim = d.roomDim, convergence = d.convergence, zoom = d.zoom, subDepth = d.subDepth, subScale = d.subScale, subShift = d.subShift), true) }
                    Pill("Stats", s.showStats) { applySettings(s.copy(showStats = !s.showStats)) }
                }
                if (s.showStats && stats.isNotBlank()) StatsBlock()
            }
        }
    }

    @Composable
    private fun StatsBlock() {
        val o = try { JSONObject(stats) } catch (e: Exception) { return }
        val ms = o.optDouble("decodeMs")
        Text("%dx%d %s · decode %.1f ms (needs < 41.7) · shown %d · late %d · stalls %d · errors %d · audio gaps %d · %s\n%s\n%s".format(
            o.optInt("w"), o.optInt("h"), if (o.optBoolean("stereo")) "stereo" else "mono", ms, o.optLong("shown"), o.optLong("dropped"),
            o.optLong("stalls"), o.optLong("errors"), o.optLong("underruns"), if (escalated || settings.decoder == 2) "multi-thread" else "single thread",
            o.optString("gl"), diag),
            fontSize = 11.sp, lineHeight = 14.sp, color = if (ms > 38) Color(0xFFFF8A80) else Dim)
    }
}
