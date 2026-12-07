package cc.qualia.depthplay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Track(val lang: String, val codec: String = "", val layout: String = "") {
    val label: String get() = listOf(lang.uppercase().ifBlank { "UND" }, codec, layout).filter { it.isNotBlank() }.joinToString(" · ")
}

data class Title(
    val index: Int, val playlist: Int, val durationMs: Long, val is3D: Boolean,
    val audio: List<Track>, val subs: List<Track>, val chaptersMs: List<Long>,
)

data class Disc(val name: String, val main: Int, val titles: List<Title>)

fun parseDisc(json: String): Disc {
    val o = JSONObject(json)
    val ts = o.getJSONArray("titles")
    val titles = (0 until ts.length()).map { i ->
        val t = ts.getJSONObject(i)
        fun tracks(a: JSONArray) = (0 until a.length()).map { k ->
            val x = a.getJSONObject(k); Track(x.optString("lang"), x.optString("codec"), x.optString("layout"))
        }
        val ch = t.getJSONArray("chaptersMs")
        Title(i, t.getInt("playlist"), t.getLong("durationMs"), t.getBoolean("is3D"),
            tracks(t.getJSONArray("audio")), tracks(t.getJSONArray("subs")), (0 until ch.length()).map { ch.getLong(it) })
    }
    return Disc(o.optString("name"), o.optInt("main", 0), titles)
}

/** What a library entry is, going by its name: 0 disc image, 1 VR video, 2 3D video, 3 ordinary video. */
fun kindOf(name: String): Int = kindMemo.getOrPut(name) {
    // the library asks this for every title each time it redraws, so the answer is kept per name and the patterns built once
    val n = name.lowercase()
    when {
        n.endsWith(".iso") -> 0
        vrWords.containsMatchIn(n) || vrStereo(n) || (vrAngles.containsMatchIn(n) && vrPacking.containsMatchIn(n)) -> 1
        threeDWords.containsMatchIn(n) -> 2
        else -> 3
    }
}
private fun wordsRegex(vararg t: String) = Regex("(^|[^a-z0-9])(" + t.joinToString("|") { Regex.escape(it) } + ")([^a-z0-9]|$)")
// A bare 180 or 360 isn't enough on its own (film names carry numbers: a runtime, a release group); it needs a VR word
// or the way VR files name their eye layout (LR, TB, 3dh) next to it.
private val vrWords = wordsRegex("vr", "vr360", "360x180", "fisheye")
private val vr180Words = wordsRegex("vr180", "180x180", "180sbs", "sbs180", "180lr", "lr180", "180tb", "tb180", "3dh", "3dv", "mkx200", "mkx220")
private val vrAngles = wordsRegex("180", "190", "200", "220", "360")
private val vrPacking = wordsRegex("lr", "rl", "tb", "bt", "3dh", "3dv")
/** A stereo VR180-style video (two eyes on a dome), by its name. */
fun vrStereo(name: String): Boolean { val n = name.lowercase(); return vr180Words.containsMatchIn(n) || (vrAngles.containsMatchIn(n) && !n.contains("360") && vrPacking.containsMatchIn(n)) }
private val threeDWords = wordsRegex("3d", "anaglyph", "sbs", "hsbs", "fsbs", "h-sbs", "ou", "hou", "tab", "mvc", "spatial", "mv-hevc", "mvhevc")
private val kindMemo = java.util.concurrent.ConcurrentHashMap<String, Int>()

fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
}

/** Everything the viewer can adjust; saved between runs. */
data class Settings(
    val mode: Int = 0,               // 0 = 3D, 1 = 2D
    val swapEyes: Boolean = false,
    val brightness: Float = 1f,
    val roomDim: Float = 0f,         // 0 = see the room, 1 = dark
    val convergence: Float = 0f,     // percent of width
    val zoom: Float = 1f,
    val width: Float = 3.2f,         // metres
    val distance: Float = 3.5f,      // metres
    val height: Float = 0f,          // metres above eye line
    val curve: Float = 0f,           // 0 flat .. 1 fully wrapped
    val subDepth: Float = -1f,       // percent of width; a little in front of the screen keeps them clear of the picture
    val subScale: Float = 1f,
    val subShift: Float = 0f,        // percent of height
    val decoder: Int = 0,            // 0 auto, 1 single thread, 2 multi thread
    val showStats: Boolean = false,
    val alwaysResume: Boolean = true,
    val keepOpened: Boolean = false, // files opened from another app ("Open with") join the library, or just play once
    val gallery: Boolean = true,
    val easyControls: Boolean = true,
    val smoothCurve: Boolean = false,
    val barStyle: Int = 0,           // 0 console strip, 1 timeline, 2.. skins
    val themeMenus: Boolean = true,
    val meshVariant: Int = 0,
    val sortBy: Int = 0,             // 0 recently watched, 1 name, 2 type, 3 recently added, 4 recently released
    val showMask: Int = 15,          // which kinds are listed: 1 discs, 2 VR, 4 3D files, 8 2D files
    val subDelay: Float = 0f,        // seconds, + shows subtitles later
    val domeFov: Float = 180f, val fisheye: Boolean = false,
    val anaType: Int = 0, val anaMode: Int = 0,   // 0 simple colour, 1 line-up, 2 black and white, 3 auto match (experimental)
    val anaShift: Float = 0f,
    val fileRenderer: Int = 0,       // video files: 0 auto, 1 always the system's, 2 always the app's own
    val handToggle: Boolean = true,
    val followDim: Float = 0f,       // dim surroundings while following; follow starts see-through so you can get up and walk  // look at the left hand and pinch: follow on or off
    val hudSet: Boolean = false, val hudX: Float = 0f, val hudY: Float = 0f, val hudZ: Float = -1f, val hudDist: Float = 2f, val hudWidth: Float = 1.6f,
    val prefAudio: String = "",      // audio language picked automatically: "" the file's own choice, "device", or a language code
    val prefSub: String = "",        // subtitle language turned on automatically: "" off, "device", or a language code
    val barForward: Float = 0.08f,   // metres the control bar floats in front of the screen
    val barDrop: Float = 0f,         // metres the control bar hangs lower than right under the screen
    val drawerBeside: Boolean = true,  // More panel beside the screen's edge instead of at the end of the bar
    val autoUpdate: Boolean = true,
    val watchMask: Int = 7,          // library filter by watched state: 1 new, 2 partly watched, 4 watched
    val whereMask: Int = 3,          // library filter by where the file is: 1 on the headset, 2 on the network  // look for a newer release on GitHub now and then (and offer it; Android asks before installing)
    val surround: Int = 0,           // surround tracks: 0 3D sound through the system's spatializer when it can take them, 1 always a stereo mix
    val place: Int = 0,              // the library's tab: 0 all, 1 this headset, 2 network shares, 3 Plex
    val versionRule: Int = 0,        // a movie in more than one place: 0 ask, 1 the newest resume point, 2 this headset first, 3 Plex first
    val only3DLocal: Boolean = false, // 3D & VR only for what's on the headset (Plex keeps its own switch)
    val only3DNet: Boolean = false,   // and for network shares
    val only3DAll: Boolean = false,   // and the All tab's own (each tab keeps its own switch)
    val coverLabels: Int = 0,        // the labels on covers: 0 words ("3D · MVC"), 1 colour dots only, 2 none
    val filmsShows: Int = 0,         // the library shows 0 films and TV shows, 1 films only, 2 shows only
    val autoNext: Boolean = true,    // at the end of an episode, the next one counts down and plays
    val nextCountdown: Int = 10,     // seconds of that countdown
    val nextAtCredits: Boolean = true, // start the countdown when the credits start (Plex marks them), not at the very end
    val skipIntro: Int = 1,          // Plex's marked intros: 0 play them, 1 a Skip intro button, 2 skip them by themselves
    val seekBack: Int = 10,          // seconds the back button jumps
    val seekFwd: Int = 30,           // seconds the forward button jumps
    val seekTap: Int = 10,           // seconds a double tap on a side, or a sideways two-finger scroll, jumps
    val showStatus: Boolean = true,  // the time and battery, small, at the top of the player controls
    val clockStyle: Int = 0,         // that clock: 0 as the headset's own setting, 1 12-hour, 2 24-hour
    val showEnds: Boolean = true,    // and when the film will end
    val sortFlip: Boolean = false,
    val onlyDownloaded: Boolean = false,
    val extrasWithFilm: Boolean = true,
    val drawerLeft: Boolean = false,
    val localDownloads: Boolean = true, // the Local tab shows downloads too (from Plex and shares), under the drive they're on    // the More panel on the left (of the screen, or of the controls) instead of the right // trailers, featurettes and the like go with their film instead of filling the library
    val offlineMode: Boolean = false,    // offline mode switched on by hand (it also comes on by itself with no network) // the Plex tab shows only what's downloaded to the headset   // the other way round from the sort's usual direction (newest first, A to Z)
)

/**
 * A video's cutout (chroma key), kept with that video only: 0 off, 1 green screen, 2 blue screen, 3 a colour of its own
 * ([rgb], picked from the picture or set by hue and saturation), 4 auto (the colour found round the picture's edges, in [rgb]).
 * [tol]: how far from the key colour still counts as backdrop; [soft]: how gradually the edge goes from cut out to kept.
 */
data class KeyOpts(val mode: Int = 0, val rgb: List<Float> = listOf(0.1f, 0.8f, 0.2f), val tol: Float = 0.12f, val soft: Float = 0.08f) {
    val colour: List<Float> get() = when (mode) { 1 -> listOf(0.1f, 0.8f, 0.2f); 2 -> listOf(0.1f, 0.25f, 0.75f); else -> rgb }
    fun save(): String = listOf(mode, rgb[0], rgb[1], rgb[2], tol, soft).joinToString(",")
    companion object {
        fun load(s: String?): KeyOpts = try {
            val p = s!!.split(','); KeyOpts(p[0].toInt(), listOf(p[1].toFloat(), p[2].toFloat(), p[3].toFloat()), p[4].toFloat(), p[5].toFloat())
        } catch (e: Exception) { KeyOpts() }
    }
}

/** Language codes as discs and files give them (eng, en, en-US, ger, deu...) brought to one form to compare. */
object Lang {
    val choices = listOf("en" to "English", "ja" to "Japanese", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
        "ko" to "Korean", "zh" to "Chinese", "pt" to "Portuguese", "ru" to "Russian", "nl" to "Dutch", "sv" to "Swedish")
    private val old = mapOf("ger" to "de", "deu" to "de", "fre" to "fr", "fra" to "fr", "chi" to "zh", "zho" to "zh", "dut" to "nl", "nld" to "nl",
        "cze" to "cs", "ces" to "cs", "gre" to "el", "ell" to "el", "per" to "fa", "fas" to "fa", "rum" to "ro", "ron" to "ro", "slo" to "sk", "slk" to "sk")
    private val iso3 by lazy { java.util.Locale.getISOLanguages().associateBy { c -> try { java.util.Locale(c).isO3Language } catch (e: Exception) { c } } }
    fun key(code: String?): String {
        val c = code?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_') ?: return ""
        if (c.isEmpty() || c == "und") return ""
        return if (c.length == 3) old[c] ?: iso3[c] ?: c else c
    }
    /** The language a preference stands for ("device" is the headset's own). */
    fun wanted(pref: String): String = if (pref == "device") java.util.Locale.getDefault().language else key(pref)
    /** A language code as a name people read ("eng" -> English). */
    fun name(code: String): String = when (code) { "" -> ""; "device" -> "This device (${java.util.Locale.getDefault().displayLanguage})"
        else -> key(code).let { k -> choices.firstOrNull { it.first == k }?.second ?: try { java.util.Locale(k).displayLanguage.ifBlank { code } } catch (e: Exception) { code } } }
}

class Store(private val ctx: Context) {
    /** Where a disc's cover picture is cached, keyed by the file it came from. */
    fun isVideo(name: String) = listOf(".mkv", ".mp4", ".m4v", ".mov", ".webm").any { name.endsWith(it, true) }
    fun coverFile(uri: String): java.io.File = java.io.File(java.io.File(ctx.filesDir, "covers").apply { mkdirs() }, Integer.toHexString(uri.hashCode()) + ".jpg")

    private val p = ctx.getSharedPreferences("depthplay", Context.MODE_PRIVATE)

    fun loadSettings(): Settings {
        val s = p.getString("settings", null) ?: return Settings()
        return try {
            val o = JSONObject(s); val d = Settings()
            Settings(o.optInt("mode", d.mode), o.optBoolean("swap2", d.swapEyes), o.optDouble("bright", 1.0).toFloat(),
                o.optDouble("dim", 0.0).toFloat(), o.optDouble("conv", 0.0).toFloat(), o.optDouble("zoom", 1.0).toFloat(),
                o.optDouble("width", d.width.toDouble()).toFloat(), o.optDouble("dist", d.distance.toDouble()).toFloat(),
                o.optDouble("height", 0.0).toFloat(), o.optDouble("curveAmt", 0.0).toFloat(), o.optDouble("subDepthV2", d.subDepth.toDouble()).toFloat(),
                o.optDouble("subScale", 1.0).toFloat(), o.optDouble("subShift", 0.0).toFloat(), o.optInt("decoder", 0), o.optBoolean("stats", false),
                o.optBoolean("alwaysResume", true), o.optBoolean("keepOpened", false), o.optBoolean("galleryView", true), true /* easy controls: always on now, no switch */, o.optBoolean("smoothCurve", false), o.optInt("barStyle", 0), o.optBoolean("themeMenus", true), o.optInt("curveMirror", 0),
                o.optInt("sortBy", 0), o.optInt("showMask", 15), o.optDouble("subDelay", 0.0).toFloat(), o.optDouble("domeFov", 180.0).toFloat(), o.optBoolean("fisheye", false), o.optInt("anaType", 0), o.optInt("anaMode2", 0), o.optDouble("anaShift", 0.0).toFloat(), o.optInt("fileRenderer", 0), o.optBoolean("handToggle", true), o.optDouble("followDim", 0.0).toFloat(),
                o.optBoolean("hudSet", false), o.optDouble("hudX", 0.0).toFloat(), o.optDouble("hudY", 0.0).toFloat(), o.optDouble("hudZ", -1.0).toFloat(),
                o.optDouble("hudDist", 2.0).toFloat(), o.optDouble("hudWidth", 1.6).toFloat())
                .copy(prefAudio = o.optString("prefAudio", ""), prefSub = o.optString("prefSub", ""),
                    barForward = o.optDouble("barForward", d.barForward.toDouble()).toFloat(), barDrop = o.optDouble("barDrop", 0.0).toFloat(), drawerBeside = o.optBoolean("drawerBeside", true), surround = o.optInt("surround", 0), autoUpdate = o.optBoolean("autoUpdate", true), watchMask = o.optInt("watchMask", 7), whereMask = o.optInt("whereMask", 3), place = o.optInt("place", 0), versionRule = o.optInt("versionRule", 0), only3DLocal = o.optBoolean("only3DLocal", false), only3DNet = o.optBoolean("only3DNet", false), only3DAll = o.optBoolean("only3DAll", o.optBoolean("only3DLocal", false) && o.optBoolean("only3DNet", false)), coverLabels = o.optInt("coverLabels", 0), filmsShows = o.optInt("filmsShows", 0), autoNext = o.optBoolean("autoNext", true), nextCountdown = o.optInt("nextCountdown", 10), nextAtCredits = o.optBoolean("nextAtCredits", true), skipIntro = o.optInt("skipIntro", 1), seekBack = o.optInt("seekBack", 10), seekFwd = o.optInt("seekFwd", 30), seekTap = o.optInt("seekTap", 10), showStatus = o.optBoolean("showStatus", true), clockStyle = o.optInt("clockStyle", 0), showEnds = o.optBoolean("showEnds", true), sortFlip = o.optBoolean("sortFlip", false), onlyDownloaded = o.optBoolean("onlyDownloaded", false), extrasWithFilm = o.optBoolean("extrasWithFilm", true), drawerLeft = o.optBoolean("drawerLeft", false), localDownloads = o.optBoolean("localDownloads", true), offlineMode = o.optBoolean("offlineMode", false))
        } catch (e: Exception) { Settings() }
    }

    fun saveSettings(s: Settings) {
        val o = JSONObject().put("mode", s.mode).put("swap2", s.swapEyes).put("bright", s.brightness.toDouble()).put("dim", s.roomDim.toDouble())
            .put("conv", s.convergence.toDouble()).put("zoom", s.zoom.toDouble()).put("width", s.width.toDouble()).put("dist", s.distance.toDouble())
            .put("height", s.height.toDouble()).put("curveAmt", s.curve.toDouble()).put("subDepthV2", s.subDepth.toDouble()).put("subScale", s.subScale.toDouble())
            .put("subShift", s.subShift.toDouble()).put("decoder", s.decoder).put("stats", s.showStats)
            .put("alwaysResume", s.alwaysResume).put("keepOpened", s.keepOpened).put("galleryView", s.gallery).put("easy", s.easyControls).put("smoothCurve", s.smoothCurve).put("barStyle", s.barStyle).put("themeMenus", s.themeMenus).put("curveMirror", s.meshVariant)
            .put("sortBy", s.sortBy).put("showMask", s.showMask).put("subDelay", s.subDelay.toDouble()).put("domeFov", s.domeFov.toDouble()).put("fisheye", s.fisheye).put("handToggle", s.handToggle).put("followDim", s.followDim.toDouble()).put("anaType", s.anaType).put("anaMode2", s.anaMode).put("anaShift", s.anaShift.toDouble()).put("fileRenderer", s.fileRenderer)
            .put("hudSet", s.hudSet).put("hudX", s.hudX.toDouble()).put("hudY", s.hudY.toDouble()).put("hudZ", s.hudZ.toDouble()).put("hudDist", s.hudDist.toDouble()).put("hudWidth", s.hudWidth.toDouble())
            .put("prefAudio", s.prefAudio).put("prefSub", s.prefSub).put("barForward", s.barForward.toDouble()).put("barDrop", s.barDrop.toDouble()).put("drawerBeside", s.drawerBeside).put("surround", s.surround).put("autoUpdate", s.autoUpdate).put("watchMask", s.watchMask).put("whereMask", s.whereMask).put("place", s.place).put("versionRule", s.versionRule).put("only3DLocal", s.only3DLocal).put("only3DNet", s.only3DNet).put("only3DAll", s.only3DAll).put("coverLabels", s.coverLabels).put("filmsShows", s.filmsShows).put("autoNext", s.autoNext).put("nextCountdown", s.nextCountdown).put("nextAtCredits", s.nextAtCredits).put("skipIntro", s.skipIntro).put("seekBack", s.seekBack).put("seekFwd", s.seekFwd).put("seekTap", s.seekTap).put("showStatus", s.showStatus).put("clockStyle", s.clockStyle).put("showEnds", s.showEnds).put("sortFlip", s.sortFlip).put("onlyDownloaded", s.onlyDownloaded).put("extrasWithFilm", s.extrasWithFilm).put("drawerLeft", s.drawerLeft).put("localDownloads", s.localDownloads).put("offlineMode", s.offlineMode)
        p.edit().putString("settings", o.toString()).apply()
    }

    data class Recent(val uri: String, val name: String, val title: Int, val positionMs: Long, val audio: Int, val sub: Int)

    fun recents(): List<Recent> = try {
        val a = JSONArray(p.getString("recents", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it)
            Recent(o.getString("uri"), o.getString("name"), o.optInt("title", -1), o.optLong("pos", 0), o.optInt("audio", 0), o.optInt("sub", -1)) }
    } catch (e: Exception) { emptyList() }

    fun remember(r: Recent) {
        val list = (listOf(r) + recents().filter { it.uri != r.uri }).take(12)
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("uri", it.uri).put("name", it.name).put("title", it.title).put("pos", it.positionMs).put("audio", it.audio).put("sub", it.sub)) }
        p.edit().putString("recents", a.toString()).apply()
        // The list above is the short "recently opened" one. The place itself (title on the disc, position, sound and
        // subtitle track) is also kept for every file, so it's still there after a dozen other things have been opened.
        try {
            val o = JSONObject(p.getString("places", "{}")!!)
            o.put(r.uri, JSONObject().put("name", r.name).put("title", r.title).put("pos", r.positionMs).put("audio", r.audio).put("sub", r.sub).put("at", System.currentTimeMillis()))
            if (o.length() > 3000) o.keys().asSequence().toList().sortedBy { o.optJSONObject(it)?.optLong("at") ?: 0L }.take(o.length() - 2500).forEach { o.remove(it) }
            p.edit().putString("places", o.toString()).apply()
        } catch (e: Exception) { }
    }

    /** Where the viewer was in this file: from the recents, else from the place kept for every file (by address, or by [name]). */
    fun place(uri: String, name: String? = null): Recent? {
        val rs = recents()
        rs.firstOrNull { it.uri == uri }?.let { return it }
        try {
            val o = JSONObject(p.getString("places", "{}")!!)
            o.optJSONObject(uri)?.let { return Recent(uri, it.optString("name"), it.optInt("title", -1), it.optLong("pos", 0), it.optInt("audio", 0), it.optInt("sub", -1)) }
            if (name != null) {
                rs.firstOrNull { it.name == name }?.let { return it }
                var best: Recent? = null; var at = -1L
                for (k in o.keys()) { val v = o.optJSONObject(k) ?: continue; if (v.optString("name") == name && v.optLong("at") > at) { at = v.optLong("at"); best = Recent(k, name, v.optInt("title", -1), v.optLong("pos", 0), v.optInt("audio", 0), v.optInt("sub", -1)) } }
                return best
            }
        } catch (e: Exception) { }
        return if (name != null) rs.firstOrNull { it.name == name } else null
    }

    /**
     * How far into each title the viewer got, for every title (the recents list keeps only the last few): position and length
     * in ms and when it was saved, so a resume point from Plex can be compared with one made here and the newer one used.
     */
    data class Progress(val pos: Long, val dur: Long, val at: Long, val watched: Boolean = false)
    fun progress(): Map<String, Progress> = map("progress").mapNotNull { (k, v) -> v.split(',').let { f -> f[0].toLongOrNull()?.let { pos -> k to Progress(pos, f.getOrNull(1)?.toLongOrNull() ?: 0, f.getOrNull(2)?.toLongOrNull() ?: 0, f.getOrNull(3) == "1") } } }.toMap()
    fun putProgress(m: Map<String, Progress>) = putMap("progress", m.mapValues { (_, v) -> "${v.pos},${v.dur},${v.at},${if (v.watched) 1 else 0}" })

    /** Things taken off the library, and things kept on the private shelf. Both are just lists of files; nothing is locked away. */
    /** Small per-file notes kept as JSON: library names the person chose, and each video file's 3D layout and eye order. */
    fun map(key: String): Map<String, String> = try { val o = org.json.JSONObject(p.getString(key, "{}")!!); o.keys().asSequence().associateWith { o.getString(it) } } catch (e: Exception) { emptyMap() }
    fun putMap(key: String, m: Map<String, String>) { val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k, v) }; p.edit().putString(key, o.toString()).apply() }
    fun set(key: String): Set<String> = p.getStringSet(key, emptySet())?.toSet() ?: emptySet()
    fun putSet(key: String, v: Set<String>) { p.edit().putStringSet(key, v).apply() }
    fun noCover(uri: String): java.io.File = java.io.File(coverFile(uri).path + ".none")

    /** Folders the library scans for .iso files (tree URIs the user picked). */
    fun folders(): List<String> = try { val a = JSONArray(p.getString("folders", "[]")); (0 until a.length()).map { a.getString(it) } } catch (e: Exception) { emptyList() }
    fun setFolders(l: List<String>) { p.edit().putString("folders", JSONArray(l).toString()).apply() }

    fun forget(uri: String) {
        val a = JSONArray()
        recents().filter { it.uri != uri }.forEach { a.put(JSONObject().put("uri", it.uri).put("name", it.name).put("title", it.title).put("pos", it.positionMs).put("audio", it.audio).put("sub", it.sub)) }
        p.edit().putString("recents", a.toString()).apply()
        try { val o = JSONObject(p.getString("places", "{}")!!); if (o.has(uri)) { o.remove(uri); p.edit().putString("places", o.toString()).apply() } } catch (e: Exception) { }
    }
}
