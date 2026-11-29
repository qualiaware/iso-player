package cc.qualia.depthplay

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val HEAD_TRACKING = "android.permission.HEAD_TRACKING"

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private lateinit var xr: XrScreen
    private var engine = 0L

    // UI state
    private var disc by mutableStateOf<Disc?>(null)
    private var discUri by mutableStateOf<Uri?>(null)
    private var discName by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var playingTitle by mutableStateOf<Title?>(null)
    private var isPlaying by mutableStateOf(false)
    private var positionMs by mutableStateOf(0L)
    private var audioIdx by mutableStateOf(0)
    private var subIdx by mutableStateOf(-1)
    private var settings by mutableStateOf(Settings())
    private var controlsShown by mutableStateOf(true)
    private var settingsOpen by mutableStateOf(false)
    private var stats by mutableStateOf("")
    private var recents by mutableStateOf(listOf<Store.Recent>())
    private var escalated = false
    private var diag by mutableStateOf("")
    private var preview by mutableStateOf(false)
    private var pendingResume: Store.Recent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        settings = store.loadSettings()
        recents = store.recents()
        xr = XrScreen(this) { toggleControls() }
        xr.init()
        xr.onSystemRecenter {
            // The system moved the space: put the screen and the bar back in front of the viewer.
            if (playingTitle != null) lifecycleScope.launch { delay(350); doRecenter() }
        }
        if (checkSelfPermission(HEAD_TRACKING) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(HEAD_TRACKING), 1)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF7BD8F0), surface = Color(0xFF14181D), background = Color(0xFF0D1014))) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, shape = RoundedCornerShape(28.dp)) { Root() }
            }
        }
        intent?.data?.let { openUri(it, null) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        xr.configureTracking()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); intent.data?.let { openUri(it, null) } }

    override fun onStop() {
        super.onStop()
        if (playingTitle != null && isPlaying) { Native.setPlaying(engine, false); isPlaying = false }
        saveResume()
    }

    override fun onDestroy() {
        closeDisc()
        super.onDestroy()
    }

    // ------------------------------------------------------------ disc handling

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        } catch (e: Exception) { }
        return uri.lastPathSegment ?: "Disc image"
    }

    private fun openUri(uri: Uri, resume: Store.Recent?) {
        if (busy) return
        closeDisc()
        busy = true; message = null
        pendingResume = resume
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
                    parseDisc(Native.describe(h))
                } catch (e: Exception) { "Could not open that file: ${e.message}" }
            }
            busy = false
            if (result is Disc) {
                disc = result; discUri = uri; discName = displayName(uri).ifBlank { result.name.ifBlank { "Disc image" } }
                val r = pendingResume
                if (r != null && r.title in result.titles.indices) startTitle(result.titles[r.title], r.positionMs, r.audio, r.sub)
            } else message = result as String
        }
    }

    private fun closeDisc() {
        stopPlayback()
        if (engine != 0L) { val h = engine; engine = 0L; Native.destroy(h) }
        disc = null; discUri = null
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
        if (!xr.available) { message = "This build needs an Android XR device to show the 3D screen."; return }
        audioIdx = if (t.audio.isEmpty()) -1 else audio.coerceIn(0, t.audio.size - 1)
        subIdx = if (sub in t.subs.indices) sub else -1
        escalated = false
        Native.setDecoderThreads(engine, if (settings.decoder == 2) -1 else 0)
        pushRender()
        if (!Native.selectTitle(engine, t.index, audioIdx, subIdx, startMs.coerceIn(0, (t.durationMs - 5000).coerceAtLeast(0)))) {
            message = "Could not start that title."; return
        }
        playingTitle = t; positionMs = startMs; controlsShown = true; settingsOpen = false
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
        saveResume()
        Native.setPlaying(engine, false)
        Native.setSurfaces(engine, null)
        xr.dispose()
        xr.restoreWindow()
        xr.enterHomeSpace()
        playingTitle = null; isPlaying = false; preview = false
    }

    /** Debug: draw the side-by-side picture into the control bar instead of the 3D screen. */
    private fun switchPreview(on: Boolean) {
        preview = on
        if (!on && engine != 0L && playingTitle != null) { Native.setSurfaces(engine, null); Native.setSurfaces(engine, xr.surfaces()) }
        xr.placeControls(true, true)
    }

    private fun doRecenter() {
        if (playingTitle == null) return
        xr.recenter(); applySettings(settings, true); xr.placeControls(controlsShown, settingsOpen)
    }

    private fun toggleControls() {
        if (playingTitle == null) return
        controlsShown = !controlsShown
        xr.placeControls(controlsShown, settingsOpen)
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
                    if (Native.ended(engine)) { store.remember(Store.Recent(discUri.toString(), discName, t.index, 0, audioIdx, subIdx)); playingTitle?.let { stopPlayback() }; break }
                    val js = Native.stats(engine)
                    if (settings.showStats) { stats = js; diag = xr.diagnostics() }
                    if (settings.decoder == 0 && !escalated) {
                        // Auto: start on the well-tested single-thread path, switch to worker threads if the picture stalls.
                        if (JSONObject(js).optLong("stalls") >= 3) { escalated = true; Native.setDecoderThreads(engine, -1) }
                    }
                    if (++tick % 40 == 0) saveResume()
                }
            }
            if (controlsShown) PlayerControls(t) else Handle()
        } else Library()
    }

    /** Small transport symbols: 0 play, 1 pause, 2 previous, 3 next. */
    @Composable
    private fun Glyph(kind: Int, modifier: Modifier, color: Color = Color.White) {
        Canvas(modifier) {
            val w = size.width; val h = size.height
            fun tri(x0: Float, x1: Float) = Path().apply { moveTo(x0, h * 0.14f); lineTo(x1, h * 0.5f); lineTo(x0, h * 0.86f); close() }
            when (kind) {
                0 -> drawPath(tri(w * 0.24f, w * 0.86f), color)
                1 -> { drawRect(color, Offset(w * 0.2f, h * 0.14f), Size(w * 0.22f, h * 0.72f)); drawRect(color, Offset(w * 0.58f, h * 0.14f), Size(w * 0.22f, h * 0.72f)) }
                2 -> { drawRect(color, Offset(w * 0.14f, h * 0.18f), Size(w * 0.12f, h * 0.64f)); drawPath(tri(w * 0.86f, w * 0.32f), color) }
                else -> { drawRect(color, Offset(w * 0.74f, h * 0.18f), Size(w * 0.12f, h * 0.64f)); drawPath(tri(w * 0.14f, w * 0.68f), color) }
            }
        }
    }

    @Composable
    private fun Handle() {
        Box(Modifier.fillMaxSize().clickable { toggleControls() }, contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Show controls", fontSize = 18.sp)
            }
        }
    }

    @Composable
    private fun Library() {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openUri(uri, null) }
        val d = disc
        Column(Modifier.fillMaxSize().padding(28.dp).verticalScroll(rememberScrollState())) {
            Text("ISO Player", fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Text("Plays 3D Blu-ray images (MVC) straight from the .iso — no conversion.", color = Color(0xFF9AA7B4))
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open ISO") }
                if (busy) { Spacer(Modifier.width(16.dp)); CircularProgressIndicator(Modifier.size(26.dp)); Spacer(Modifier.width(10.dp)); Text("Reading disc…") }
            }
            message?.let { Spacer(Modifier.height(12.dp)); Text(it, color = Color(0xFFFF8A80)) }
            if (!xr.available) { Spacer(Modifier.height(12.dp)); Text("No Android XR session on this device, so the 3D screen can't be shown here.", color = Color(0xFFFFCC80)) }
            if (d != null) {
                Spacer(Modifier.height(22.dp))
                Text(discName, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                val ordered = d.titles.sortedWith(compareByDescending<Title> { it.index == d.main }.thenByDescending { it.durationMs })
                ordered.take(12).forEach { t ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable { startTitle(t, 0, 0, -1) }) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(0, Modifier.size(22.dp)); Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text((if (t.index == d.main) "Main feature" else "Playlist %05d".format(t.playlist)) + "  ·  " + fmtTime(t.durationMs), fontWeight = FontWeight.Medium)
                                Text("${t.audio.size} audio · ${t.subs.size} subtitles · ${t.chaptersMs.size} chapters", color = Color(0xFF9AA7B4), fontSize = 13.sp)
                            }
                            AssistChip(onClick = {}, label = { Text(if (t.is3D) "3D" else "2D") })
                        }
                    }
                }
            }
            if (recents.isNotEmpty()) {
                Spacer(Modifier.height(22.dp))
                Text("Recent", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                recents.forEach { r ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { openUri(Uri.parse(r.uri), r) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        
                        Column(Modifier.weight(1f)) {
                            Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (r.positionMs > 0) "Resume at ${fmtTime(r.positionMs)}" else "Start over", color = Color(0xFF9AA7B4), fontSize = 13.sp)
                        }
                        TextButton(onClick = { store.forget(r.uri); recents = store.recents() }) { Text("Remove") }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Text("Works with unencrypted images only (for example a decrypted backup of a disc you own).", color = Color(0xFF6F7B87), fontSize = 12.sp)
        }
    }

    @Composable
    private fun <T> Choice(label: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
        var open by remember { mutableStateOf(false) }
        Box {
            AssistChip(onClick = { open = true }, label = { Text(label + ": " + (options.firstOrNull { it.first == selected }?.second ?: "—"), maxLines = 1) })
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (v, name) -> DropdownMenuItem(text = { Text(name) }, onClick = { open = false; onPick(v) }) }
            }
        }
    }

    @Composable
    private fun PlayerControls(t: Title) {
        var scrub by remember { mutableStateOf<Float?>(null) }
        Column(Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = { isPlaying = !isPlaying; Native.setPlaying(engine, isPlaying) }, modifier = Modifier.size(64.dp)) {
                    Glyph(if (isPlaying) 1 else 0, Modifier.size(30.dp), Color(0xFF0D1014))
                }
                Spacer(Modifier.width(6.dp))
                IconButton(onClick = { val prev = t.chaptersMs.lastOrNull { it < positionMs - 3000 } ?: 0L; seekTo(prev) }) { Glyph(2, Modifier.size(24.dp)) }
                IconButton(onClick = { seekTo(positionMs - 10_000) }) { Text("−10", fontSize = 15.sp, fontWeight = FontWeight.Medium) }
                IconButton(onClick = { seekTo(positionMs + 30_000) }) { Text("+30", fontSize = 15.sp, fontWeight = FontWeight.Medium) }
                IconButton(onClick = { t.chaptersMs.firstOrNull { it > positionMs + 1000 }?.let { seekTo(it) } }) { Glyph(3, Modifier.size(24.dp)) }
                Spacer(Modifier.width(8.dp))
                Text(fmtTime(((scrub ?: (positionMs.toFloat() / t.durationMs.coerceAtLeast(1))) * t.durationMs).toLong()), fontSize = 15.sp)
                Slider(value = scrub ?: (positionMs.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f),
                    onValueChange = { scrub = it }, onValueChangeFinished = { scrub?.let { seekTo((it * t.durationMs).toLong()) }; scrub = null },
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
                Text(fmtTime(t.durationMs), fontSize = 15.sp)
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (t.audio.isNotEmpty()) Choice("Audio", t.audio.mapIndexed { i, a -> i to a.label }, audioIdx) { audioIdx = it; Native.setAudioTrack(engine, it) }
                Choice("Subtitles", listOf(-1 to "Off") + t.subs.mapIndexed { i, s -> i to s.label }, subIdx) { subIdx = it; Native.setSubTrack(engine, it) }
                Choice("Picture", listOf(0 to "3D", 2 to "3D, eyes swapped", 1 to "2D"), if (settings.mode == 1) 1 else if (settings.swapEyes) 2 else 0) {
                    applySettings(settings.copy(mode = if (it == 1) 1 else 0, swapEyes = it == 2))
                }
                Choice("Screen", listOf(0 to "Flat", 1 to "Gentle curve", 2 to "Medium curve", 3 to "Deep curve"), settings.curve) { applySettings(settings.copy(curve = it), true) }
                FilterChip(selected = settingsOpen, onClick = { settingsOpen = !settingsOpen; xr.placeControls(true, settingsOpen) }, label = { Text("More settings") })
                AssistChip(onClick = { doRecenter() }, label = { Text("Recenter") })
                AssistChip(onClick = { toggleControls() }, label = { Text("Hide controls") })
                AssistChip(onClick = { stopPlayback() }, label = { Text("Close movie") })
            }
            if (settings.showStats && stats.isNotBlank()) StatsLine()
            if (settingsOpen) MoreSettings()
        }
    }

    @Composable
    private fun StatsLine() {
        val o = try { JSONObject(stats) } catch (e: Exception) { return }
        val ms = o.optDouble("decodeMs")
        Text("%dx%d %s · decode %.1f ms/frame (needs < 41.7) · shown %d · late %d · stalls %d · errors %d · audio gaps %d · %s".format(
            o.optInt("w"), o.optInt("h"), if (o.optBoolean("stereo")) "stereo" else "mono", ms, o.optLong("shown"), o.optLong("dropped"),
            o.optLong("stalls"), o.optLong("errors"), o.optLong("underruns"), if (escalated || settings.decoder == 2) "multi-thread" else "single thread"),
            fontSize = 12.sp, color = if (ms > 38) Color(0xFFFF8A80) else Color(0xFF9AA7B4), maxLines = 2)
        Text("display: " + o.optString("gl") + "\n" + diag, fontSize = 11.sp, color = Color(0xFFB7C4D1), lineHeight = 14.sp)

    }

    @Composable
    private fun Adjust(label: String, value: Float, range: ClosedFloatingPointRange<Float>, text: String, relayout: Boolean = false, set: (Float) -> Settings) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.width(170.dp), fontSize = 14.sp)
            Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = { applySettings(set(it), relayout) }, valueRange = range, modifier = Modifier.weight(1f))
            Text(text, Modifier.width(86.dp).padding(start = 10.dp), fontSize = 14.sp)
        }
    }

    @Composable
    private fun MoreSettings() {
        val s = settings
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 6.dp)) {
            Adjust("Screen size", s.width, 1f..8f, "%.1f m wide".format(s.width), true) { s.copy(width = it) }
            Adjust("Distance", s.distance, 1.2f..12f, "%.1f m".format(s.distance), true) { s.copy(distance = it) }
            Adjust("Height", s.height, -1.5f..2.5f, "%+.1f m".format(s.height), true) { s.copy(height = it) }
            Adjust("Brightness", s.brightness, 0.1f..1f, "%d%%".format((s.brightness * 100).toInt())) { s.copy(brightness = it) }
            Adjust("Dim the room", s.roomDim, 0f..1f, "%d%%".format((s.roomDim * 100).toInt()), true) { s.copy(roomDim = it) }
            Adjust("3D depth shift", s.convergence, -2f..2f, "%+.1f%%".format(s.convergence)) { s.copy(convergence = it) }
            Adjust("Zoom (fill 2.39:1)", s.zoom, 1f..1.35f, "%.2f×".format(s.zoom)) { s.copy(zoom = it) }
            Adjust("Subtitle depth", s.subDepth, -1f..2f, "%+.1f%%".format(s.subDepth)) { s.copy(subDepth = it) }
            Adjust("Subtitle size", s.subScale, 0.6f..1.6f, "%d%%".format((s.subScale * 100).toInt())) { s.copy(subScale = it) }
            Adjust("Subtitle position", s.subShift, -10f..40f, "%+d%%".format(s.subShift.toInt())) { s.copy(subShift = it) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("Decoder", listOf(0 to "Auto", 1 to "Single thread (safest)", 2 to "Multi-thread (faster, experimental)"), s.decoder) { applySettings(s.copy(decoder = it)) }
                FilterChip(selected = s.showStats, onClick = { applySettings(s.copy(showStats = !s.showStats)); xr.placeControls(true, true) }, label = { Text("Show playback stats") })
                AssistChip(onClick = { val d = Settings(); applySettings(d.copy(decoder = s.decoder, showStats = s.showStats), true) }, label = { Text("Reset picture") })
            }
        }
    }
}
