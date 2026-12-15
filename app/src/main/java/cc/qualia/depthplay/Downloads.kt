package cc.qualia.depthplay

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * Titles kept on the headset (or on a drive plugged into it) to watch with no network: Plex films and episodes, and files
 * copied from a share.
 *
 * Files go into an ISO Player folder, named the way media apps expect:
 *   ISO Player/Movies/Title (Year)/Title (Year).mkv
 *   ISO Player/TV Shows/Show/Season 01/Show - S01E02 - Episode title.mkv      (a share's episode keeps its own file name)
 *   ISO Player/Discs/Name.iso
 * with Plex's subtitle files beside the film (Title (Year).en.srt). On the headset that's Movies/ISO Player, written through
 * MediaStore (no storage permission needed); on another drive it's a folder you pick, written through the Storage Access
 * Framework. A downloaded title stays the same library entry (its plex:// or smb:// address) and plays from the copy.
 */
object Downloads {
    /** Where downloads can go: the headset ("" id), or a folder picked on a drive. */
    data class Place(val id: String, val label: String, val tree: String)

    /**
     * One download. [state]: queued, going, paused, waiting (no server or drive: carries on later), failed, done.
     * [place]: the [Place] it's on. [subs]: subtitle files kept for the player, as "label\tfile uri".
     * [extra]: other files written for it (the subtitle copies beside the video), removed with it. [kbps]: 0 the original.
     */
    data class Dl(
        val uri: String, val name: String, val rel: String, val file: String, val size: Long,
        val got: Long = 0, val state: String = "queued", val media: String = "", val err: String = "", val at: Long = System.currentTimeMillis(),
        val place: String = "", val subs: List<String> = emptyList(), val extra: List<String> = emptyList(), val kbps: Int = 0,
    ) {
        val done: Boolean get() = state == "done"
        val active: Boolean get() = state == "queued" || state == "going" || state == "waiting"
        val fraction: Float get() = if (size > 0) (got.toFloat() / size).coerceIn(0f, 1f) else 0f
        val fromShare: Boolean get() = uri.startsWith("smb://")
    }

    private lateinit var p: android.content.SharedPreferences
    /** Every download, newest first. Compose state, so the library and the Downloads page follow along. */
    var list by mutableStateOf(listOf<Dl>()); private set
    /** Drives and folders picked for downloads. */
    var places by mutableStateOf(listOf<Place>()); private set
    /** Which places can be reached right now (the headset always can). */
    var up by mutableStateOf(mapOf<String, Boolean>()); private set
    /** Where new downloads go. */
    var target by mutableStateOf(""); private set
    /** Quality for Plex downloads: 0 the original file, else a bitrate Plex converts to. */
    var kbps by mutableStateOf(0); private set
    /** How fast the one downloading now is coming in, in bytes a second (smoothed); 0 when nothing is. */
    var rate by mutableStateOf(0L)
    /** How finished downloads are listed: 0 recently added, 1 name, 2 size; [sortUp] smallest, A, or oldest first. */
    var sort by mutableStateOf(0); private set
    var sortUp by mutableStateOf(false); private set
    fun chooseSort(k: Int, up: Boolean) { sort = k; sortUp = up; if (loaded) p.edit().putInt("sort", k).putBoolean("sortUp", up).apply() }
    fun sorted(l: List<Dl>): List<Dl> {
        val a = when (sort) { 1 -> l.sortedBy { it.name.lowercase() }; 2 -> l.sortedBy { it.size }; else -> l.sortedBy { it.at } }
        // names read A first by default; dates and sizes newest and biggest first
        val ascending = if (sort == 1) !sortUp else sortUp
        return if (ascending) a else a.reversed()
    }
    /** Offline mode: nothing is fetched until it's off. Kept, so the service knows after the app's been closed. */
    @Volatile var halted = false
        set(v) { field = v; if (loaded) p.edit().putBoolean("halted", v).apply() }

    private val lock = Any()
    val loaded: Boolean get() = ::p.isInitialized

    fun load(ctx: Context) {
        if (loaded) return
        p = ctx.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        fun strs(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }
        list = try {
            JSONArray(p.getString("list", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
                Dl(o.getString("uri"), o.optString("name"), o.optString("rel"), o.optString("file"), o.optLong("size"), o.optLong("got"),
                    o.optString("state", "queued").let { s -> if (s == "going") "queued" else s }, o.optString("media"), o.optString("err"), o.optLong("at"),
                    o.optString("place"), strs(o.optJSONArray("subs")), strs(o.optJSONArray("extra")), o.optInt("kbps")) } }
        } catch (e: Exception) { emptyList() }
        places = try { JSONArray(p.getString("places", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { o -> Place(o.getString("id"), o.optString("label"), o.optString("tree")) } } } catch (e: Exception) { emptyList() }
        target = p.getString("target", "") ?: ""
        if (target.isNotEmpty() && places.none { it.id == target }) target = ""
        kbps = p.getInt("kbps", 0)
        halted = p.getBoolean("halted", false)
        sort = p.getInt("sort", 0); sortUp = p.getBoolean("sortUp", false)
        up = mapOf("" to true) + places.associate { it.id to true }
    }

    private fun save() {
        val a = JSONArray()
        list.forEach { d -> a.put(JSONObject().put("uri", d.uri).put("name", d.name).put("rel", d.rel).put("file", d.file).put("size", d.size).put("got", d.got)
            .put("state", d.state).put("media", d.media).put("err", d.err).put("at", d.at).put("place", d.place)
            .put("subs", JSONArray(d.subs)).put("extra", JSONArray(d.extra)).put("kbps", d.kbps)) }
        val b = JSONArray(); places.forEach { pl -> b.put(JSONObject().put("id", pl.id).put("label", pl.label).put("tree", pl.tree)) }
        p.edit().putString("list", a.toString()).putString("places", b.toString()).putString("target", target).putInt("kbps", kbps).apply()
    }

    /** Changes one download (by its title's address) and keeps the list. */
    fun update(uri: String, keep: Boolean = true, f: (Dl) -> Dl) = synchronized(lock) {
        list = list.map { if (it.uri == uri) f(it) else it }
        if (keep) save()
    }

    fun of(uri: String): Dl? = list.firstOrNull { it.uri == uri }
    fun placeOf(id: String): Place? = places.firstOrNull { it.id == id }
    fun placeName(id: String): String = if (id.isEmpty()) "This headset" else placeOf(id)?.label ?: "A drive"
    fun isUp(id: String): Boolean = id.isEmpty() || up[id] == true
    /** Downloaded, and on a drive that's connected: it can play from here. */
    fun available(uri: String): Boolean = of(uri)?.let { it.done && it.media.isNotEmpty() && isUp(it.place) } == true
    /** The copy to play instead of the server's or the share's. */
    fun localUri(uri: String): Uri? = of(uri)?.takeIf { available(uri) }?.let { Uri.parse(it.media) }

    fun chooseTarget(id: String) { target = id; save() }
    fun chooseQuality(k: Int) { kbps = k; save() }

    private fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().trimEnd('.').take(110).ifBlank { "Untitled" }

    /** A Plex title's download: where it goes and what it's called. */
    fun forPlex(uri: String, t: Plex.Title): Dl {
        val ext = if (kbps > 0) "mkv" else t.file.substringAfterLast('/').substringAfterLast('\\').substringAfterLast('.', "mkv").lowercase().take(5)
        val (rel, file) = if (t.isEpisode) {
            val show = clean(t.show)
            "Movies/ISO Player/TV Shows/$show/Season %02d/".format(t.season) to "$show - S%02dE%02d".format(t.season, t.ep) + (if (t.title.isNotBlank()) " - " + clean(t.title) else "") + ".$ext"
        } else {
            val base = clean(t.title) + (if (t.year > 0) " (${t.year})" else "") + (if (t.edition.isNotBlank()) " {edition-${clean(t.edition)}}" else "")
            "Movies/ISO Player/Movies/$base/" to "$base.$ext"
        }
        val name = if (t.isEpisode) "${t.show} · S${t.season} · E${t.ep}" + (if (t.title.isNotBlank()) " · ${t.title}" else "") else t.title + (if (t.year > 0) " (${t.year})" else "")
        val size = if (kbps > 0 && t.durationMs > 0) kbps * 125L * (t.durationMs / 1000) else t.size
        return Dl(uri, name, rel, file, size, place = target, kbps = kbps)
    }

    /** A file on a share: it keeps its own name; an episode goes under its show and season, a disc under Discs. */
    fun forShare(uri: String, fileName: String, title: String, show: String?, season: Int): Dl {
        val rel = when {
            fileName.endsWith(".iso", true) -> "Movies/ISO Player/Discs/"
            show != null -> "Movies/ISO Player/TV Shows/${clean(show)}/Season %02d/".format(season)
            else -> "Movies/ISO Player/Movies/${clean(fileName.substringBeforeLast('.'))}/"
        }
        return Dl(uri, title, rel, fileName.replace(Regex("[\\\\/:*?\"<>|]"), " "), 0, place = target)
    }

    /** Puts these in the queue (ones already there are left alone, failed or paused ones go again) and starts. Returns how many were new. */
    fun add(ctx: Context, dls: List<Dl>): Int {
        var n = 0
        synchronized(lock) {
            val have = list.map { it.uri }.toSet(); val asked = dls.map { it.uri }.toSet()
            val fresh = dls.distinctBy { it.uri }.filter { it.uri !in have }.map { it.copy(at = System.currentTimeMillis() + n++) }
            list = fresh + list.map { if (it.uri in asked && (it.state == "failed" || it.state == "paused" || it.state == "waiting")) it.copy(state = "queued", err = "") else it }
            save()
        }
        start(ctx)
        return n
    }

    /** What's still to fetch, in the order it will be fetched (the oldest ask first, unless it's been moved). */
    fun queue(): List<Dl> = list.filter { !it.done }.sortedBy { it.at }

    /** Moves a download one place up or down the queue. Moved ahead of the one downloading now, it takes over: that one stops where it is and goes on after. */
    fun move(ctx: Context, uri: String, up: Boolean) {
        synchronized(lock) {
            val q = queue(); val i = q.indexOfFirst { it.uri == uri }; val j = if (up) i - 1 else i + 1
            if (i < 0 || j !in q.indices) return
            val a = q[i]; val b = q[j]
            list = list.map { when (it.uri) { a.uri -> it.copy(at = b.at); b.uri -> it.copy(at = a.at); else -> it } }
            save()
        }
        start(ctx)
    }

    /** Something reachable is waiting ahead of this one in the queue, so it should make way. */
    fun ahead(uri: String): Boolean {
        val me = of(uri) ?: return false
        return list.any { it.uri != uri && it.state == "queued" && it.at < me.at && isUp(it.place) }
    }

    fun pause(uri: String) = update(uri) { if (it.done) it else it.copy(state = "paused") }
    fun resume(ctx: Context, uri: String) { update(uri) { if (it.done) it else it.copy(state = "queued", err = "") }; start(ctx) }

    /** Stops a download and deletes what it wrote. */
    fun remove(ctx: Context, uri: String) {
        val d = of(uri) ?: return
        synchronized(lock) { list = list.filter { it.uri != uri }; save() }
        (listOf(d.media) + d.extra).filter { it.isNotEmpty() }.forEach { delete(ctx, Uri.parse(it)) }
        d.subs.forEach { s -> try { Uri.parse(s.substringAfter('\t')).path?.let { java.io.File(it).delete() } } catch (e: Exception) { } }
    }

    private fun delete(ctx: Context, u: Uri) {
        try { if (DocumentsContract.isDocumentUri(ctx, u)) DocumentsContract.deleteDocument(ctx.contentResolver, u) else ctx.contentResolver.delete(u, null, null) }
        catch (e: Exception) { android.util.Log.i("isoplayer", "download delete $u: $e") }
    }

    /** Starts the download service if anything is waiting (it stops by itself when the queue is empty). */
    fun start(ctx: Context) {
        if (halted || list.none { it.state == "queued" || it.state == "waiting" }) return
        try { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) } catch (e: Exception) { android.util.Log.i("isoplayer", "download service: $e") }
    }

    // ------------------------------------------------------------ places: the headset and picked drives

    /** Adds a folder picked on a drive (it keeps access across restarts). */
    fun addPlace(ctx: Context, tree: Uri): Place {
        try { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: Exception) { }
        places.firstOrNull { it.tree == tree.toString() }?.let { return it }
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val vol = docId.substringBefore(':'); val folder = docId.substringAfter(':', "").substringAfterLast('/')
        val volName = try {
            ctx.getSystemService(StorageManager::class.java).storageVolumes.firstOrNull { v -> (if (v.isPrimary) "primary" else v.uuid) == vol }?.getDescription(ctx)
        } catch (e: Exception) { null } ?: if (tree.authority != "com.android.externalstorage.documents") (try { ctx.packageManager.resolveContentProvider(tree.authority ?: "", 0)?.applicationInfo?.loadLabel(ctx.packageManager)?.toString() } catch (e: Exception) { null } ?: "Another app") else if (vol == "primary") "This headset" else "Drive"
        val pl = Place(java.util.UUID.randomUUID().toString().take(8), volName + if (folder.isNotEmpty()) " › $folder" else "", tree.toString())
        synchronized(lock) { places = places + pl; up = up + (pl.id to true); save() }
        return pl
    }

    /** Forgets a picked folder (only when nothing is downloaded there). */
    fun removePlace(ctx: Context, id: String) {
        if (list.any { it.place == id }) return
        val pl = placeOf(id) ?: return
        try { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(pl.tree), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: Exception) { }
        synchronized(lock) { places = places.filter { it.id != id }; if (target == id) target = ""; save() }
    }

    /** Looks at which picked drives are plugged in. Call off the main thread. */
    fun checkPlaces(ctx: Context) {
        val m = HashMap<String, Boolean>(); m[""] = true
        for (pl in places) m[pl.id] = try {
            val t = Uri.parse(pl.tree)
            ctx.contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
        } catch (e: Exception) { false }
        up = m
    }

    /** Total and free bytes where [id] is. Null when it can't be reached. Call off the main thread. */
    fun space(ctx: Context, id: String): Pair<Long, Long>? {
        if (id.isEmpty()) return try { StatFs(Environment.getExternalStorageDirectory().path).let { it.totalBytes to it.availableBytes } } catch (e: Exception) { null }
        val pl = placeOf(id) ?: return null
        return try {
            val t = Uri.parse(pl.tree)
            val mark = findOrMake(ctx, t, ensureDir(ctx, t, listOf("ISO Player")), ".space", "application/octet-stream")
            ctx.contentResolver.openFileDescriptor(mark, "r")?.use { fd -> android.system.Os.fstatvfs(fd.fileDescriptor).let { s -> s.f_blocks * s.f_frsize to s.f_bavail * s.f_bsize } }
        } catch (e: Exception) { null }
    }
    fun freeBytes(ctx: Context, id: String = target): Long = space(ctx, id)?.second ?: 0L
    /** What downloads take up on [id] (finished ones, and what's there of the rest). */
    fun usedBytes(id: String? = null): Long = list.filter { id == null || it.place == id }.sumOf { if (it.done) it.size else it.got }

    // ------------------------------------------------------------ writing files

    private fun mimeOf(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "mov" -> "video/quicktime"; "ts", "m2ts", "mts" -> "video/mp2t"; "webm" -> "video/webm"; "avi" -> "video/avi"
        "iso" -> "application/x-iso9660-image"; "srt" -> "application/x-subrip"; "vtt" -> "text/vtt"; "ass", "ssa" -> "text/x-ssa"
        else -> "video/x-matroska"
    }

    /** The file for [d] (made if needed): hidden from other apps until it's complete when it's on the headset. Null: its drive isn't there. */
    fun newMedia(ctx: Context, d: Dl): Uri? = makeFile(ctx, d, d.file, mimeOf(d.file), pending = true)

    /** A file next to [d]'s video (a subtitle). */
    fun beside(ctx: Context, d: Dl, name: String): Uri? = try { makeFile(ctx, d, name, mimeOf(name), pending = false) } catch (e: Exception) { android.util.Log.i("isoplayer", "download beside $name: $e"); null }

    private fun makeFile(ctx: Context, d: Dl, name: String, mime: String, pending: Boolean): Uri? {
        if (d.place.isNotEmpty()) {
            val pl = placeOf(d.place) ?: return null
            val t = Uri.parse(pl.tree)
            val dir = ensureDir(ctx, t, d.rel.removePrefix("Movies/").trim('/').split('/'))
            if (!pending) return findOrMake(ctx, t, dir, name, mime)
            // a file of that name already there belongs to something else: this one gets "Name (2).mkv"
            var n = name; var k = 2
            while (true) {
                val have = child(ctx, t, dir, n, false) ?: return DocumentsContract.createDocument(ctx.contentResolver, dir, mime, n)
                if (have.toString() == d.media) return have
                n = name.substringBeforeLast('.') + " ($k)." + name.substringAfterLast('.'); k++
            }
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, d.rel); if (pending) put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val vol = MediaStore.VOLUME_EXTERNAL_PRIMARY
        if (mime.startsWith("video/")) return ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(vol), v)
        // a disc image or a subtitle file: the plain files table; a disc may only be allowed under Download
        return try { ctx.contentResolver.insert(MediaStore.Files.getContentUri(vol), v) }
        catch (e: Exception) {
            if (!name.endsWith(".iso", true)) throw e
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, d.rel.replaceFirst("Movies/", "Download/"))
            ctx.contentResolver.insert(MediaStore.Files.getContentUri(vol), v)
        }
    }

    /** Shows a finished file on the headset to other apps. */
    fun publish(ctx: Context, media: Uri) {
        if (DocumentsContract.isDocumentUri(ctx, media)) return
        ctx.contentResolver.update(media, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    /** How much of a file is there already (-1 if it's gone, or its drive is). */
    fun lengthOf(ctx: Context, media: Uri): Long = try { ctx.contentResolver.openFileDescriptor(media, "r")?.use { it.statSize } ?: -1L } catch (e: Exception) { -1L }

    /** Folders [parts] under the tree's top, made where missing. */
    private fun ensureDir(ctx: Context, tree: Uri, parts: List<String>): Uri {
        var doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (part in parts.filter { it.isNotBlank() }) doc = child(ctx, tree, doc, part, true) ?: DocumentsContract.createDocument(ctx.contentResolver, doc, DocumentsContract.Document.MIME_TYPE_DIR, part)
            ?: throw java.io.IOException("Couldn't make the folder $part")
        return doc
    }

    private fun findOrMake(ctx: Context, tree: Uri, dir: Uri, name: String, mime: String): Uri =
        child(ctx, tree, dir, name, false) ?: DocumentsContract.createDocument(ctx.contentResolver, dir, mime, name) ?: throw java.io.IOException("Couldn't make $name")

    private fun child(ctx: Context, tree: Uri, dir: Uri, name: String, folder: Boolean): Uri? {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
        ctx.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name && (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) == folder) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return null
    }
}
