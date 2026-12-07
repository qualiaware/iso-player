package cc.qualia.depthplay

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Plex, as a place titles come from. The app talks to a Plex Media Server the way any Plex client does, but it never asks
 * Plex to convert anything: it plays the original file straight off the server (the part's file URL, read with HTTP ranges),
 * so MVC, MV-HEVC and Dolby Vision arrive as they are.
 *
 * - Linking: a PIN from plex.tv. The panel shows a 4-character code and the person types it at plex.tv/link on a phone.
 * - Servers: plex.tv lists the account's servers and their addresses. A local address is tried first; Plex Relay never.
 * - Titles: the movie libraries the person picks, kept in a small cache so the library shows them without waiting.
 * - Sync: resume points and watched marks go to the server while a title plays (timeline, scrobble) and come back from it
 *   on every refresh; the newer of the two wins.
 *
 * Library entries from Plex have the uri plex://<server id>/<rating key>.
 */
object Plex {
    data class Server(val id: String, val name: String, val token: String, val owned: Boolean, val urls: List<String>, val local: List<Boolean>)
    data class Section(val key: String, val title: String, val type: String, val count: Int = 0)
    data class Title(
        val rk: String, val title: String, val year: Int, val file: String, val part: String, val size: Long, val durationMs: Long,
        val viewOffset: Long, val viewCount: Int, val lastViewedAt: Long, val thumb: String, val art: String, val section: String,
        val edition: String, val labels: List<String>, val video: String, val audio: String, val resolution: String,
        // a TV episode: its show (name and key), season and number, and the show's own picture
        val kind: String = "movie", val show: String = "", val showKey: String = "", val season: Int = 0, val ep: Int = 0, val showArt: String = "",
        val addedAt: Long = 0,          // when it came into the Plex library (seconds)
        val released: String = "",     // its release (or air) date, yyyy-mm-dd
    ) {
        val isEpisode: Boolean get() = kind == "episode"
        val name: String get() = file.substringAfterLast('/').substringAfterLast('\\')
        /** Disc, VR, 3D or flat by name alone (kindOf), worked out once. */
        val clueKind: Int by lazy { kindOf(clues) }
        /** What the app goes by to tell 3D, VR and flat apart: the file name, plus the edition and labels people give in Plex. */
        val clues: String get() = listOf(name, edition, labels.joinToString(" ")).joinToString(" ")
    }

    private const val PRODUCT = "ISO Player"
    private lateinit var p: android.content.SharedPreferences
    var version = "0"

    @Volatile var titles: List<Title> = emptyList()
        private set(v) { field = v; byRk = v.associateBy { it.rk } }
    @Volatile private var byRk: Map<String, Title> = emptyMap()
    @Volatile var sections: List<Section> = emptyList(); private set
    @Volatile var servers: List<Server> = emptyList(); private set
    @Volatile private var base: String? = null          // the address of the chosen server that answered
    @Volatile private var baseOk = 0L                   // when it last answered

    /** The server couldn't be reached on any of its addresses (no network, or it's off). */
    class Unreachable(msg: String) : IllegalStateException(msg)

    val loaded: Boolean get() = ::p.isInitialized

    fun load(ctx: Context, appVersion: String) {
        p = ctx.getSharedPreferences("plex", Context.MODE_PRIVATE)
        version = appVersion
        if (p.getString("client", null) == null) p.edit().putString("client", java.util.UUID.randomUUID().toString()).apply()
        servers = try { JSONArray(p.getString("servers", "[]")).let { a -> (0 until a.length()).map { serverFrom(a.getJSONObject(it)) } } } catch (e: Exception) { emptyList() }
        sections = try { JSONArray(p.getString("sections", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> Section(o.getString("key"), o.getString("title"), o.optString("type"), o.optInt("count")) } } } } catch (e: Exception) { emptyList() }
        base = p.getString("base", null)
    }

    @Volatile private var fresh = false     // the titles came from the server in this run

    /** The titles kept from the last sync. A big library takes a moment to read, so this runs off the main thread, after [load]. */
    fun loadTitles() {
        val l = try { JSONArray(p.getString("titles", "[]")).let { a -> (0 until a.length()).map { titleFrom(a.getJSONObject(it), "") } } } catch (e: Exception) { emptyList() }
        if (!fresh && titles.isEmpty()) titles = l
    }

    val linked: Boolean get() = !token.isNullOrEmpty()
    private val token: String? get() = p.getString("token", null)
    val account: String get() = p.getString("account", "") ?: ""
    val serverId: String get() = p.getString("server", "") ?: ""
    val server: Server? get() = servers.firstOrNull { it.id == serverId }
    /** Library sections whose titles come into the app. */
    var picked: Set<String>
        get() = p.getStringSet("picked", emptySet())?.toSet() ?: emptySet()
        set(v) { p.edit().putStringSet("picked", v).apply() }
    /** Library sections shown as one library folder each (named after the section) instead of loose films. */
    var asFolder: Set<String>
        get() = p.getStringSet("asFolder", emptySet())?.toSet() ?: emptySet()
        set(v) { p.edit().putStringSet("asFolder", v).apply() }
    /** How to reach the server: 0 home network first, then away; 1 home network only; 2 only the address typed in [address]. */
    var connectMode: Int
        get() = p.getInt("connectMode", 0)
        set(v) { p.edit().putInt("connectMode", v).remove("base").apply(); base = null }
    /** An address of the server's own, e.g. its Tailscale address: http://100.101.102.103:32400 */
    var address: String
        get() = p.getString("address", "") ?: ""
        set(v) { p.edit().putString("address", v.trim()).remove("base").apply(); base = null }
    /** The address as typed, made whole: http:// in front and Plex's port at the end when they're left out. */
    fun fullAddress(a: String = address): String {
        var u = a.trim().trimEnd('/'); if (u.isEmpty()) return ""
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        if (!Regex(":\\d+$").containsMatchIn(u.substringAfter("://"))) u += ":32400"
        return u
    }
    /** The Plex tab next to All / This headset / Network. */
    var showTab: Boolean
        get() = p.getBoolean("showTab", true)
        set(v) { p.edit().putBoolean("showTab", v).apply() }
    /** Show the server what's playing as it plays (its Now playing); off, it still hears where you stopped. */
    var nowPlaying: Boolean
        get() = p.getBoolean("nowPlaying", true)
        set(v) { p.edit().putBoolean("nowPlaying", v).apply() }
    /** Covers from Plex: 0 the backdrop (wide, like the tiles), 1 the poster. */
    var coverKind: Int
        get() = p.getInt("coverKind", 0)
        set(v) { p.edit().putInt("coverKind", v).apply() }
    var only3D: Boolean
        get() = p.getBoolean("only3D", true)
        set(v) { p.edit().putBoolean("only3D", v).apply() }
    var sync: Boolean
        get() = p.getBoolean("sync", true)
        set(v) { p.edit().putBoolean("sync", v).apply() }
    var syncedAt: Long
        get() = p.getLong("syncedAt", 0L)
        private set(v) { p.edit().putLong("syncedAt", v).apply() }

    fun isPlex(uri: Uri) = uri.scheme == "plex"
    fun isPlex(uri: String) = uri.startsWith("plex://")
    fun uriOf(t: Title) = "plex://$serverId/${t.rk}"
    fun titleOf(uri: String): Title? = byRk[uri.substringAfterLast('/')]
    fun nameOf(uri: Uri): String = titleOf(uri.toString())?.name ?: "Plex title"

    // ------------------------------------------------------------ HTTP

    private fun headers(c: HttpURLConnection, tok: String?) {
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("X-Plex-Product", PRODUCT)
        c.setRequestProperty("X-Plex-Version", version)
        c.setRequestProperty("X-Plex-Client-Identifier", p.getString("client", "") ?: "")
        c.setRequestProperty("X-Plex-Platform", "Android")
        c.setRequestProperty("X-Plex-Device", "Android XR")
        c.setRequestProperty("X-Plex-Device-Name", PRODUCT)
        c.setRequestProperty("X-Plex-Provides", "player")
        if (tok != null) c.setRequestProperty("X-Plex-Token", tok)
    }

    private fun call(url: String, method: String = "GET", tok: String? = token, timeout: Int = 12_000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = timeout; c.readTimeout = timeout * 2
            headers(c, tok)
            if (method == "POST") { c.doOutput = true; c.outputStream.close() }
            val code = c.responseCode
            if (code == 401) throw IllegalStateException("Plex said no (401). Link your account again.")
            if (code !in 200..299) throw IllegalStateException("Plex answered $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ------------------------------------------------------------ linking

    data class Pin(val id: Long, val code: String, val expiresIn: Int)

    /** A fresh code to type at plex.tv/link. */
    fun startPin(): Pin {
        val o = JSONObject(call("https://plex.tv/api/v2/pins?strong=false", "POST", null))
        return Pin(o.getLong("id"), o.getString("code"), o.optInt("expiresIn", 900))
    }

    /** True once the code has been typed in; the account's token is then kept. */
    fun checkPin(pin: Pin): Boolean {
        val o = JSONObject(call("https://plex.tv/api/v2/pins/${pin.id}", tok = null))
        val t = o.optString("authToken").takeIf { it.isNotBlank() && it != "null" } ?: return false
        p.edit().putString("token", t).apply()
        try { val u = JSONObject(call("https://plex.tv/api/v2/user")); p.edit().putString("account", u.optString("username").ifBlank { u.optString("title") }).apply() } catch (e: Exception) { }
        return true
    }

    fun signOut() {
        p.edit().remove("token").remove("account").remove("server").remove("servers").remove("sections").remove("titles").remove("picked").remove("base").remove("syncedAt").apply()
        titles = emptyList(); sections = emptyList(); servers = emptyList(); base = null
    }

    // ------------------------------------------------------------ servers

    private fun serverFrom(o: JSONObject): Server {
        val u = o.optJSONArray("urls") ?: JSONArray(); val l = o.optJSONArray("local") ?: JSONArray()
        return Server(o.getString("id"), o.getString("name"), o.getString("token"), o.optBoolean("owned"),
            (0 until u.length()).map { u.getString(it) }, (0 until l.length()).map { l.getBoolean(it) })
    }

    /** The account's servers, from plex.tv. Relay addresses are left out: they are far too slow for a 3D film. */
    fun refreshServers(): List<Server> {
        val a = JSONArray(call("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=0&includeIPv6=0"))
        val out = ArrayList<Server>()
        for (i in 0 until a.length()) {
            val r = a.getJSONObject(i)
            if (!r.optString("provides").contains("server")) continue
            val cs = r.optJSONArray("connections") ?: JSONArray()
            val conns = (0 until cs.length()).map { cs.getJSONObject(it) }.filter { !it.optBoolean("relay") }
                .sortedBy { if (it.optBoolean("local")) 0 else 1 }
            out.add(Server(r.getString("clientIdentifier"), r.optString("name"), r.optString("accessToken").ifBlank { token ?: "" }, r.optBoolean("owned"),
                conns.map { it.getString("uri") }, conns.map { it.optBoolean("local") }))
        }
        servers = out
        val a2 = JSONArray(); out.forEach { s -> a2.put(JSONObject().put("id", s.id).put("name", s.name).put("token", s.token).put("owned", s.owned).put("urls", JSONArray(s.urls)).put("local", JSONArray(s.local))) }
        p.edit().putString("servers", a2.toString()).apply()
        if (server == null) out.firstOrNull { it.owned }?.let { useServer(it) } ?: out.firstOrNull()?.let { useServer(it) }
        return out
    }

    fun useServer(s: Server) {
        if (s.id != serverId) { p.edit().putString("server", s.id).remove("sections").remove("titles").remove("picked").remove("base").apply(); titles = emptyList(); sections = emptyList(); base = null }
    }

    /** The first of the server's addresses that answers, home-network ones first. */
    fun connect(): String {
        val s = server ?: throw IllegalStateException("No Plex server picked yet.")
        val urls = when (connectMode) {
            2 -> listOf(fullAddress()).filter { it.isNotEmpty() }
            1 -> s.urls.filterIndexed { i, _ -> s.local.getOrNull(i) == true }
            else -> s.urls
        }
        base?.let { b -> if (urls.contains(b) && (System.currentTimeMillis() - baseOk < 60_000 || answers(b, s.token))) { baseOk = System.currentTimeMillis(); return b } }
        for (u in urls) if (answers(u, s.token)) { base = u; baseOk = System.currentTimeMillis(); p.edit().putString("base", u).apply(); return u }
        throw Unreachable(when (connectMode) {
            2 -> "Couldn't reach ${s.name} at ${fullAddress().ifEmpty { "the address in Settings › Plex (none typed yet)" }}."
            1 -> "Couldn't reach ${s.name} on this network. Settings › Plex can let it try from away too."
            else -> "Couldn't reach ${s.name}. Is it on, and on this network?" })
    }

    private fun answers(u: String, tok: String): Boolean = try { call("$u/identity", tok = tok, timeout = 2500); true } catch (e: Exception) { false }

    /** True while the server answered on a home-network address. */
    val atHome: Boolean get() = server?.let { s -> base?.let { b -> s.local.getOrNull(s.urls.indexOf(b)) } } ?: false
    /** The address in use now, if one has answered. */
    val using: String? get() = base

    // ------------------------------------------------------------ libraries and titles

    fun refreshSections(): List<Section> {
        val b = connect(); val tok = server!!.token
        val d = JSONObject(call("$b/library/sections", tok = tok)).getJSONObject("MediaContainer").optJSONArray("Directory") ?: JSONArray()
        val out = (0 until d.length()).map { d.getJSONObject(it) }.filter { it.optString("type") == "movie" || it.optString("type") == "show" }.map { o ->
            val ty = if (o.optString("type") == "show") 2 else 1   // films, or shows
            val n = try { JSONObject(call("$b/library/sections/${o.getString("key")}/all?type=$ty&X-Plex-Container-Start=0&X-Plex-Container-Size=0", tok = tok)).getJSONObject("MediaContainer").optInt("totalSize") } catch (e: Exception) { 0 }
            Section(o.getString("key"), o.optString("title"), o.optString("type"), n)
        }
        sections = out
        val a = JSONArray(); out.forEach { s -> a.put(JSONObject().put("key", s.key).put("title", s.title).put("type", s.type).put("count", s.count)) }
        p.edit().putString("sections", a.toString()).apply()
        return out
    }

    private fun titleFrom(o: JSONObject, section: String): Title {
        val media = o.optJSONArray("Media")?.optJSONObject(0)
        val part = media?.optJSONArray("Part")?.optJSONObject(0)
        val labels = o.optJSONArray("Label")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("tag") } } ?: emptyList()
        return Title(o.getString("ratingKey"), o.optString("title"), o.optInt("year"),
            part?.optString("file") ?: o.optString("file"), part?.optString("key") ?: o.optString("part"), part?.optLong("size") ?: o.optLong("size"),
            o.optLong("duration"), o.optLong("viewOffset"), o.optInt("viewCount"), o.optLong("lastViewedAt"),
            o.optString("thumb"), o.optString("art"), o.optString("librarySectionID", section).ifBlank { section },
            o.optString("editionTitle"), labels,
            media?.optString("videoCodec") ?: o.optString("video"), media?.optString("audioCodec")?.let { c -> c + (media.optInt("audioChannels").takeIf { it > 0 }?.let { " ${it}ch" } ?: "") } ?: o.optString("audio"),
            media?.optString("videoResolution") ?: o.optString("resolution"),
            o.optString("type", "movie").ifBlank { "movie" }, o.optString("grandparentTitle"), o.optString("grandparentRatingKey"),
            o.optInt("parentIndex"), o.optInt("index"), o.optString("grandparentArt").ifBlank { o.optString("grandparentThumb") }.ifBlank { o.optString("showArt") },
            o.optLong("addedAt"), o.optString("originallyAvailableAt"))
    }

    private fun saveTitles(l: List<Title>) {
        val a = JSONArray()
        l.forEach { t -> a.put(JSONObject().put("ratingKey", t.rk).put("title", t.title).put("year", t.year).put("file", t.file).put("part", t.part).put("size", t.size)
            .put("duration", t.durationMs).put("viewOffset", t.viewOffset).put("viewCount", t.viewCount).put("lastViewedAt", t.lastViewedAt).put("thumb", t.thumb).put("art", t.art)
            .put("librarySectionID", t.section).put("editionTitle", t.edition).put("Label", JSONArray(t.labels.map { JSONObject().put("tag", it) }))
            .put("video", t.video).put("audio", t.audio).put("resolution", t.resolution)
            .put("type", t.kind).put("grandparentTitle", t.show).put("grandparentRatingKey", t.showKey).put("parentIndex", t.season).put("index", t.ep).put("showArt", t.showArt).put("addedAt", t.addedAt).put("originallyAvailableAt", t.released)) }
        p.edit().putString("titles", a.toString()).apply()
    }

    /**
     * Asks the server to look through the picked libraries' folders for new or changed files (what Plex calls a library scan),
     * then waits until it has finished, up to 3 minutes. Only the server's owner may ask; false if it was still going.
     */
    fun scanPicked(): Boolean {
        val s = server ?: throw IllegalStateException("No Plex server picked yet.")
        if (!s.owned) throw IllegalStateException("Only the owner of ${s.name} can ask it to look for new files.")
        val b = connect(); val keys = picked
        for (k in keys) call("$b/library/sections/$k/refresh", tok = s.token)
        val until = System.currentTimeMillis() + 180_000
        Thread.sleep(1500)
        while (System.currentTimeMillis() < until) {
            val d = JSONObject(call("$b/library/sections", tok = s.token)).getJSONObject("MediaContainer").optJSONArray("Directory") ?: JSONArray()
            if ((0 until d.length()).map { d.getJSONObject(it) }.none { it.optString("key") in keys && it.optBoolean("refreshing") }) return true
            Thread.sleep(2000)
        }
        return false
    }

    /** Every movie in the picked libraries, read again from the server. Big libraries come in pages. */
    fun refreshTitles(): List<Title> {
        val b = connect(); val tok = server!!.token
        val forServer = serverId; val forPicked = picked
        val out = ArrayList<Title>()
        for (key in forPicked) {
            // a TV library is read as its episodes (each knows its show and season), a film library as its films
            val ty = if (sections.firstOrNull { it.key == key }?.type == "show") 4 else 1
            var start = 0
            while (true) {
                val mc = JSONObject(call("$b/library/sections/$key/all?type=$ty&X-Plex-Container-Start=$start&X-Plex-Container-Size=300", tok = tok)).getJSONObject("MediaContainer")
                val m = mc.optJSONArray("Metadata") ?: JSONArray()
                for (i in 0 until m.length()) out.add(titleFrom(m.getJSONObject(i), key))
                start += m.length()
                if (m.length() == 0 || start >= mc.optInt("totalSize", start)) break
            }
        }
        // the server or the libraries changed while this was reading: what it read is stale, keep what's there
        if (serverId != forServer || picked != forPicked) return titles
        titles = out; fresh = true; saveTitles(out); syncedAt = System.currentTimeMillis()
        return out
    }

    // ------------------------------------------------------------ playing

    /** The address the original file plays from. */
    fun playUrl(uri: String): Uri? {
        val t = titleOf(uri) ?: return null
        val b = try { connect() } catch (e: Exception) { return null }
        return Uri.parse("$b${t.part}?X-Plex-Token=${enc(server!!.token)}")
    }

    /** A picture for the library tile: the backdrop if there is one (it's wide, like the tiles), else the poster. */
    fun coverUrl(uri: String): String? {
        val pic: String
        if (uri.startsWith("show://plex:")) {
            val k = uri.removePrefix("show://plex:")
            pic = titles.firstOrNull { it.showKey == k && it.showArt.isNotBlank() }?.showArt ?: return null
        } else {
            val t = titleOf(uri) ?: return null
            pic = (if (t.isEpisode) t.thumb.ifBlank { t.showArt } else if (coverKind == 1) t.thumb.ifBlank { t.art } else t.art.ifBlank { t.thumb }).ifBlank { return null }
        }
        val b = base ?: return null
        return "$b/photo/:/transcode?width=640&height=360&minSize=1&upscale=1&url=${enc(pic)}&X-Plex-Token=${enc(server!!.token)}"
    }

    fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        try { c.connectTimeout = 8000; c.readTimeout = 15000; headers(c, null); return c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
    }

    /** Tells the server where playback is, so the Plex app on the TV can carry on from here (and shows Now playing). */
    fun timeline(uri: String, state: String, timeMs: Long, durationMs: Long) {
        if (!sync) return
        val t = titleOf(uri) ?: return
        try {
            val b = connect()
            call("$b/:/timeline?ratingKey=${t.rk}&key=${enc("/library/metadata/${t.rk}")}&state=$state&time=$timeMs&duration=$durationMs&playbackTime=$timeMs", tok = server!!.token, timeout = 5000)
            if (state == "stopped") owe(uri, false)
        } catch (e: Exception) { android.util.Log.i("isoplayer", "plex timeline: ${e.message}"); if (state == "stopped") owe(uri, true) }
    }

    /**
     * Titles whose resume point or watched mark changed while the server couldn't be told (watching a download offline).
     * They're sent with the next sync: see [settle].
     */
    fun owed(): Set<String> = if (loaded) p.getStringSet("owed", emptySet())?.toSet() ?: emptySet() else emptySet()
    @Synchronized private fun owe(uri: String, on: Boolean) {
        val s = owed(); if ((uri in s) == on) return
        p.edit().putStringSet("owed", if (on) s + uri else s - uri).apply()
    }

    /** Sends what [owed] holds: [local] gives each title's resume point, length and watched mark as kept on the headset. */
    fun settle(local: (String) -> Triple<Long, Long, Boolean>?) {
        if (!sync) return
        for (u in owed()) {
            val (pos, dur, watched) = local(u) ?: run { owe(u, false); null } ?: continue
            when { watched -> scrobble(u); pos > 0 -> timeline(u, "stopped", pos, dur); else -> unscrobble(u) }
        }
    }

    /**
     * One quick look at the start of a file (a quarter of a megabyte) for signs of 3D that a name doesn't give away: Matroska's
     * StereoMode, an MVC or MV-HEVC track, Apple's stereo view box. Returns "3D MVC", "3D MV-HEVC", "3D SBS", "3D OU" or "flat".
     */
    fun probe(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        val b: ByteArray
        try {
            c.connectTimeout = 6000; c.readTimeout = 15000; headers(c, null)
            c.setRequestProperty("Range", "bytes=0-262143")
            b = c.inputStream.use { s -> val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(65536); var n = 0
                while (out.size() < 262144) { val r = s.read(buf); if (r < 0) break; out.write(buf, 0, r); n += r }; out.toByteArray() }
        } finally { c.disconnect() }
        return look3d(b)
    }

    /**
     * What a file's first bytes say about 3D. Matroska is read properly: down to its track list, each video track's codec,
     * StereoMode and block-addition type (MVC rips carry 'mvcC' there), so nothing in the picture data can be mistaken for a
     * flag. Other files (MP4) are searched for the boxes 3D tracks carry: 'mvcC', 'lhvC' (MV-HEVC), 'vexu' (stereo view).
     */
    fun look3d(b: ByteArray): String {
        if (b.size > 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()) return mkv3d(b)
        val txt = String(b, Charsets.ISO_8859_1)
        if (txt.contains("mvcC")) return "3D MVC"
        if (txt.contains("lhvC") || txt.contains("vexu")) return "3D MV-HEVC"
        return "flat"
    }

    /** An EBML number at [i]: its value (with the length marker kept for IDs, taken off for sizes) and how many bytes it took. */
    private fun vint(b: ByteArray, i: Int, id: Boolean): Pair<Long, Int>? {
        if (i >= b.size) return null
        val first = b[i].toInt() and 0xFF
        var len = 1; var mask = 0x80
        while (len <= 8 && first and mask == 0) { mask = mask shr 1; len++ }
        if (len > 8 || i + len > b.size) return null
        var v = (if (id) first else first and (mask - 1)).toLong()
        for (k in 1 until len) v = (v shl 8) or (b[i + k].toLong() and 0xFF)
        if (!id && v == (1L shl (7 * len)) - 1) v = -1   // "unknown size": runs to the end of what's here
        return v to len
    }

    private fun mkv3d(b: ByteArray): String {
        var found = "flat"
        fun uint(i: Int, n: Int): Long { var v = 0L; for (k in 0 until n) v = (v shl 8) or (b[i + k].toLong() and 0xFF); return v }
        // walk the elements between [from] and [to]; step into the ones on the way to a video track's 3D details
        fun walk(from: Int, to: Int, depth: Int) {
            var i = from
            while (i < to && found == "flat") {
                val (id, il) = vint(b, i, true) ?: return
                val (sz, sl) = vint(b, i + il, false) ?: return
                val start = i + il + sl
                val end = if (sz < 0) to else minOf(to.toLong(), start + sz).toInt()
                if (start > b.size) return
                when (id) {
                    0x18538067L, 0x1654AE6BL, 0xAEL, 0xE0L, 0x41E4L -> walk(start, minOf(end, b.size), depth + 1)   // Segment, Tracks, TrackEntry, Video, BlockAdditionMapping
                    0x86L -> if (end <= b.size && String(b, start, end - start, Charsets.ISO_8859_1).startsWith("V_MPEG4/ISO/MVC")) found = "3D MVC"   // CodecID
                    0x53B8L -> if (end <= b.size && sz in 1..8) when (uint(start, sz.toInt()).toInt()) { 1, 11 -> found = "3D SBS"; 2, 3 -> found = "3D OU"; 13, 14 -> found = "3D MVC" }   // StereoMode
                    0x41E7L -> if (end <= b.size && sz in 1..8 && uint(start, sz.toInt()) == 0x6D766343L) found = "3D MVC"   // BlockAddIDType 'mvcC'
                    0x1F43B675L -> return   // the first Cluster: past the header, nothing more to learn
                }
                if (sz < 0) return
                i = end
            }
        }
        walk(0, b.size, 0)
        return found
    }

    /**
     * What's inside a Plex film, from the server's own reading of it (Plex has already opened the file): picture, HDR, sound
     * and subtitle tracks, size and bitrate, for the details card.
     */
    fun details(uri: String): MediaInfo? {
        val t = titleOf(uri) ?: return null
        val b = connect(); val tok = server!!.token
        val m = JSONObject(call("$b/library/metadata/${t.rk}", tok = tok)).getJSONObject("MediaContainer").optJSONArray("Metadata")?.optJSONObject(0) ?: return null
        val media = m.optJSONArray("Media")?.optJSONObject(0) ?: return null
        val part = media.optJSONArray("Part")?.optJSONObject(0)
        val streams = part?.optJSONArray("Stream") ?: JSONArray()
        var video: String? = null; var hdr: String? = null
        val audio = ArrayList<String>(); val subs = ArrayList<String>()
        for (i in 0 until streams.length()) {
            val st = streams.getJSONObject(i)
            when (st.optInt("streamType")) {
                1 -> if (video == null) {
                    val fps = st.optDouble("frameRate", 0.0)
                    video = listOfNotNull(st.optString("codec").uppercase().replace("H264", "H.264").replace("HEVC", "HEVC").ifBlank { null },
                        if (st.optInt("width") > 0) "${st.optInt("width")}×${st.optInt("height")}" else null,
                        if (fps > 1) (if (kotlin.math.abs(fps - Math.round(fps)) < 0.01) "${Math.round(fps)} fps" else "%.3f fps".format(fps)) else null).joinToString(" · ")
                    hdr = when {
                        st.optBoolean("DOVIPresent") || st.has("DOVIProfile") -> "Dolby Vision" + (st.optInt("DOVIProfile").takeIf { it > 0 }?.let { " profile $it" } ?: "")
                        st.optString("colorTrc") == "smpte2084" -> "HDR10"
                        st.optString("colorTrc") == "arib-std-b67" -> "HLG"
                        else -> "SDR"
                    }
                }
                2 -> audio.add(st.optString("displayTitle").ifBlank { st.optString("codec").uppercase() })
                3 -> subs.add(st.optString("displayTitle").ifBlank { st.optString("language") })
            }
        }
        if (video == null) video = listOfNotNull(media.optString("videoCodec").uppercase().ifBlank { null }, media.optString("videoResolution").ifBlank { null }?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() }).joinToString(" · ")
        return MediaInfo(part?.optLong("size") ?: t.size, m.optLong("duration", t.durationMs), video, hdr, null, media.optLong("bitrate") * 1000, audio, subs)
    }

    // ------------------------------------------------------------ quality, converting, markers, subtitle files

    /** Quality away from home: "Original" plays the file as it is; the others ask Plex to convert to that bitrate. */
    val qualities = listOf("Original" to 0, "20 Mb/s · 1080p" to 20000, "12 Mb/s · 1080p" to 12000, "8 Mb/s · 1080p" to 8000, "4 Mb/s · 720p" to 4000, "2 Mb/s · 720p" to 2000)
    var awayQuality: Int
        get() = p.getInt("awayQuality", 0)
        set(v) { p.edit().putInt("awayQuality", v).apply() }
    /** When the original file won't play here, ask Plex to convert it instead of giving up. */
    var convertOnFail: Boolean
        get() = p.getBoolean("convertOnFail", true)
        set(v) { p.edit().putBoolean("convertOnFail", v).apply() }
    /** Subtitle files the server has next to a film or episode, offered in the player. */
    var useSubs: Boolean
        get() = p.getBoolean("useSubs", true)
        set(v) { p.edit().putBoolean("useSubs", v).apply() }

    @Volatile var convertSession: String? = null; private set

    /**
     * The address of a converted stream (HLS) starting at [startMs]: Plex keeps the picture as it is when it can and converts
     * what it must. [kbps] 0 means as good as the file allows. A converted stream is always one picture, so MVC and MV-HEVC
     * play in 2D and Dolby Vision comes as its base layer.
     */
    fun convertUrl(uri: String, startMs: Long, kbps: Int): Uri? {
        val t = titleOf(uri) ?: return null
        val b = try { connect() } catch (e: Exception) { return null }
        stopConvert()
        val s = java.util.UUID.randomUUID().toString(); convertSession = s
        val q = if (kbps <= 0) "&maxVideoBitrate=40000&videoResolution=3840x2160" else "&maxVideoBitrate=$kbps&videoResolution=" + (if (kbps >= 8000) "1920x1080" else "1280x720")
        return Uri.parse("$b/video/:/transcode/universal/start.m3u8?path=${enc("/library/metadata/${t.rk}")}&mediaIndex=0&partIndex=0&protocol=hls&fastSeek=1" +
            "&directPlay=0&directStream=1&directStreamAudio=1&subtitles=none&location=${if (atHome) "lan" else "wan"}$q&videoQuality=100&offset=${startMs / 1000}" +
            "&session=$s&X-Plex-Session-Identifier=$s&X-Plex-Client-Identifier=${enc(p.getString("client", "") ?: "")}&X-Plex-Product=${enc(PRODUCT)}" +
            "&X-Plex-Version=${enc(version)}&X-Plex-Platform=Android&X-Plex-Device=${enc("Android XR")}&X-Plex-Token=${enc(server!!.token)}")
    }

    /**
     * The address of a title converted by Plex as one Matroska file, for downloading at a lower quality. It comes as Plex
     * makes it, so it can't pick up in the middle: an interrupted one starts again. One picture only, like any converted
     * stream (MVC and MV-HEVC lose their second eye; side by side and over-under keep both, being one picture).
     */
    fun downloadConvertUrl(uri: String, kbps: Int): Uri? {
        val t = titleOf(uri) ?: return null
        val b = try { connect() } catch (e: Exception) { return null }
        val s = java.util.UUID.randomUUID().toString()
        val res = if (kbps >= 8000) "1920x1080" else "1280x720"
        return Uri.parse("$b/video/:/transcode/universal/start.mkv?path=${enc("/library/metadata/${t.rk}")}&mediaIndex=0&partIndex=0&protocol=http&container=mkv&fastSeek=0" +
            "&directPlay=0&directStream=1&directStreamAudio=1&subtitles=none&location=${if (atHome) "lan" else "wan"}&maxVideoBitrate=$kbps&videoResolution=$res&videoQuality=100&offset=0" +
            "&session=$s&X-Plex-Session-Identifier=$s&X-Plex-Client-Identifier=${enc(p.getString("client", "") ?: "")}&X-Plex-Product=${enc(PRODUCT)}" +
            "&X-Plex-Version=${enc(version)}&X-Plex-Platform=Android&X-Plex-Device=${enc("Android XR")}&X-Plex-Token=${enc(server!!.token)}")
    }

    /** Stops one conversion by its session (a lower-quality download that stopped or was cancelled). */
    fun stopTranscode(session: String) {
        if (session.isBlank()) return
        try { val b = connect(); call("$b/video/:/transcode/universal/stop?session=${enc(session)}", tok = server!!.token, timeout = 4000) } catch (e: Exception) { }
    }

    /** Tells the server to stop converting (it would otherwise go on for a while). */
    fun stopConvert(session: String? = convertSession) {
        val s = session ?: return
        if (convertSession == s) convertSession = null
        try { val b = connect(); call("$b/video/:/transcode/universal/stop?session=$s", tok = server!!.token, timeout = 4000) } catch (e: Exception) { }
    }

    /** A stretch of a title Plex has marked: an intro or the credits. */
    data class Marker(val type: String, val startMs: Long, val endMs: Long)

    fun markers(uri: String): List<Marker> {
        val t = titleOf(uri) ?: return emptyList()
        return try {
            val b = connect()
            val m = JSONObject(call("$b/library/metadata/${t.rk}?includeMarkers=1", tok = server!!.token)).getJSONObject("MediaContainer").optJSONArray("Metadata")?.optJSONObject(0)
            val a = m?.optJSONArray("Marker") ?: JSONArray()
            (0 until a.length()).map { a.getJSONObject(it) }.map { o -> Marker(o.optString("type"), o.optLong("startTimeOffset"), o.optLong("endTimeOffset")) }
        } catch (e: Exception) { emptyList() }
    }

    /** A subtitle file fetched from the server: what it's called in the player, the file, its language code ("en") and whether it's forced. */
    data class Sub(val label: String, val file: java.io.File, val lang: String, val forced: Boolean)

    /** The subtitle files the server keeps next to a title (text ones: SRT, ASS, VTT), fetched into [dir]. */
    fun subtitleFiles(uri: String, dir: java.io.File): List<Sub> {
        if (!useSubs) return emptyList()
        val t = titleOf(uri) ?: return emptyList()
        return try {
            val b = connect(); val tok = server!!.token
            val m = JSONObject(call("$b/library/metadata/${t.rk}", tok = tok)).getJSONObject("MediaContainer").optJSONArray("Metadata")?.optJSONObject(0) ?: return emptyList()
            val streams = m.optJSONArray("Media")?.optJSONObject(0)?.optJSONArray("Part")?.optJSONObject(0)?.optJSONArray("Stream") ?: return emptyList()
            dir.mkdirs()
            (0 until streams.length()).map { streams.getJSONObject(it) }
                .filter { it.optInt("streamType") == 3 && it.optString("key").isNotBlank() && it.optString("codec").lowercase() in setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt") }
                .mapNotNull { st ->
                    val ext = when (st.optString("codec").lowercase()) { "ass" -> "ass"; "ssa" -> "ssa"; "vtt", "webvtt" -> "vtt"; else -> "srt" }
                    val f = java.io.File(dir, "plex-${t.rk}-${st.optString("id")}.$ext")
                    try { if (!f.exists()) f.writeBytes(fetch("$b${st.optString("key")}?X-Plex-Token=${enc(tok)}")) } catch (e: Exception) { return@mapNotNull null }
                    Sub(st.optString("displayTitle").ifBlank { st.optString("language").ifBlank { "Subtitles" } } + " (Plex)", f,
                        st.optString("languageTag").ifBlank { st.optString("languageCode") }.take(8), st.optInt("forced") == 1 || st.optBoolean("forced"))
                }
        } catch (e: Exception) { emptyList() }
    }

    /** Marks a title not watched on the server, which also takes it off Plex's Continue watching. */
    fun unscrobble(uri: String) {
        val t = titleOf(uri) ?: return
        try { val b = connect(); call("$b/:/unscrobble?identifier=com.plexapp.plugins.library&key=${t.rk}", tok = server!!.token, timeout = 5000); owe(uri, false) }
        catch (e: Exception) { android.util.Log.i("isoplayer", "plex unscrobble: ${e.message}"); owe(uri, true) }
    }

    /** Marks a title watched on the server. */
    fun scrobble(uri: String) {
        if (!sync) return
        val t = titleOf(uri) ?: return
        try { val b = connect(); call("$b/:/scrobble?identifier=com.plexapp.plugins.library&key=${t.rk}", tok = server!!.token, timeout = 5000); owe(uri, false) }
        catch (e: Exception) { android.util.Log.i("isoplayer", "plex scrobble: ${e.message}"); owe(uri, true) }
    }
}
