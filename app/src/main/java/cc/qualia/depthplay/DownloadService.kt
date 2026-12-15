package cc.qualia.depthplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.util.Log
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the queue (Downloads) one file at a time, as a foreground service so it carries on while the headset is off your
 * head or the app is in the background. Plex originals and share files pick up where they stopped (an HTTP range request,
 * or a read from the same spot on the share), after a lost connection, a pause or the app closing. A file Plex converts
 * (a lower quality) starts again if it's interrupted. Plex's subtitle files come after the film. Stops when nothing is left.
 */
class DownloadService : Service() {
    @Volatile private var worker: Thread? = null
    @Volatile private var quit = false
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, note("Getting ready…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (worker?.isAlive != true) {
            quit = false
            worker = Thread({ run() }, "downloads").also { it.start() }
        }
        return START_STICKY
    }

    /** Android's daily limit for this kind of service: stop now, the rest carries on the next time the app starts. */
    override fun onTimeout(startId: Int, fgsType: Int) { quit = true; stopSelf() }

    override fun onDestroy() { quit = true; super.onDestroy() }

    private fun note(text: String, got: Long, size: Long): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("ISO Player downloads")
            .setContentText(text).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .apply { if (size > 0) setProgress(1000, (got * 1000 / size).toInt().coerceIn(0, 1000), false) }.build()
    }

    /**
     * The service keeps the app alive, but not the processor or Wi-Fi: with the glasses off and asleep both would doze and the
     * download would stall. Held while there's something to fetch, let go as soon as the queue is empty or paused.
     */
    private fun <T> awake(f: () -> T): T {
        val wake = try { getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "isoplayer:downloads").apply { setReferenceCounted(false); acquire() } } catch (e: Exception) { null }
        @Suppress("DEPRECATION")
        val wifi = try { (applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)).createWifiLock(
            if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF else android.net.wifi.WifiManager.WIFI_MODE_FULL, "isoplayer:downloads")
            .apply { setReferenceCounted(false); acquire() } } catch (e: Exception) { null }
        Log.i("isoplayer", "downloads: holding the processor ${if (wake != null) "awake" else "(couldn't)"} and Wi-Fi ${if (wifi != null) "on" else "(couldn't)"}")
        try { return f() } finally { try { wifi?.release() } catch (e: Exception) { }; try { wake?.release() } catch (e: Exception) { } }
    }

    private fun run() = awake { runQueue() }

    private fun runQueue() {
        try {
            if (!Plex.loaded) Plex.load(this, packageManager.getPackageInfo(packageName, 0).versionName ?: "0")
            if (Plex.titles.isEmpty()) Plex.loadTitles()
            if (Net.servers.isEmpty()) Net.load(this)
            Downloads.load(this)
            Downloads.checkPlaces(this)
            val tried = HashSet<String>()
            while (!quit && !Downloads.halted) {
                // a title that couldn't be reached is tried once per run; the next start of the app tries again
                val d = Downloads.list.filter { (it.state == "queued" || it.state == "waiting") && it.uri !in tried }.minByOrNull { it.at } ?: break
                tried.add(d.uri)
                // one left "queued" made way for one moved ahead of it: it goes on after
                try { one(d); if (Downloads.of(d.uri)?.state == "queued") tried.remove(d.uri) } catch (e: Exception) { Log.i("isoplayer", "download ${d.uri}: $e"); Downloads.update(d.uri) { it.copy(state = "waiting", err = "Stopped: ${e.message ?: e.javaClass.simpleName}") } }
            }
        } catch (e: Throwable) { Log.i("isoplayer", "downloads: $e") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** A source of bytes: where it starts, how long it is (-1 not known), and the stream from there. */
    private class Src(val from: Long, val size: Long, val input: java.io.InputStream, val close: () -> Unit)

    /** Downloads one title, from where it stopped. */
    private fun one(start: Downloads.Dl) {
        val uri = start.uri
        fun set(f: (Downloads.Dl) -> Downloads.Dl) = Downloads.update(uri, f = f)
        val where = Downloads.placeName(start.place)
        if (!Downloads.isUp(start.place)) { set { it.copy(state = "waiting", err = "$where isn't connected") }; return }
        set { it.copy(state = "going", err = "") }

        val share = start.fromShare
        val converted = !share && start.kbps > 0
        // where the bytes come from
        val url: Uri? = if (share) null else try { if (converted) Plex.downloadConvertUrl(uri, start.kbps) else Plex.playUrl(uri) } catch (e: Exception) { null }
        if (!share && url == null) { set { it.copy(state = "waiting", err = "Couldn't reach the Plex server; it carries on once it can") }; return }
        val remote = if (share) try { Net.remote(Uri.parse(uri)) } catch (e: Exception) { set { it.copy(state = "waiting", err = "Couldn't reach the share: " + Net.plain(e)) }; return } else null
        try {
            var size = if (share) remote!!.size else start.size
            if (share && size != start.size) { val s0 = size; set { it.copy(size = s0) } }
            if (size > 0 && Downloads.freeBytes(this, start.place) < size - start.got + (1L shl 30)) { set { it.copy(state = "failed", err = "Not enough space on $where") }; return }

            val media: Uri = start.media.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }?.takeIf { Downloads.lengthOf(this, it) >= 0 }
                ?: Downloads.newMedia(this, start)?.also { m -> set { it.copy(media = m.toString(), got = 0) } }
                ?: run { set { it.copy(state = "waiting", err = "$where isn't connected") }; return }

            var tries = 0
            while (!quit) {
                var have = if (converted) 0L else Downloads.lengthOf(this, media).coerceAtLeast(0)
                if (!converted && size in 1..have) break
                val src: Src = try {
                    if (share) {
                        val pos = have
                        Src(pos, size, object : java.io.InputStream() {
                            var at = pos
                            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff }
                            // a short read (the file changed while it copied) ends it: the length check below sees it's short
                            override fun read(b: ByteArray, off: Int, len: Int): Int { val n = remote!!.read(at, b, off, len); if (n <= 0) return -1; at += n; return n }
                        }) { }
                    } else {
                        val c = URL(url.toString()).openConnection() as HttpURLConnection
                        c.connectTimeout = 10_000; c.readTimeout = if (converted) 120_000 else 30_000
                        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                        val code = c.responseCode
                        if (code == 416) { c.disconnect(); break }                       // nothing left to fetch
                        if (code !in 200..299) { c.disconnect(); throw java.io.IOException("Plex answered $code") }
                        if (code == 200 && have > 0) have = 0                             // the server sent it all again: start over
                        Src(have, size, c.inputStream) { c.disconnect() }
                    }
                } catch (e: java.io.IOException) {
                    if (++tries > 4) { set { it.copy(state = "waiting", err = "Lost the connection; it carries on later") }; return }
                    Thread.sleep(4000L * tries); continue
                }
                try {
                    val out: OutputStream = contentResolver.openOutputStream(media, if (src.from == 0L) "wt" else "wa") ?: throw java.io.IOException("$where isn't connected")
                    out.use {
                        src.input.use { inp ->
                            val buf = ByteArray(1 shl 20); var got = src.from; var shown = 0L
                            var lastGot = got; var lastAt = System.currentTimeMillis()
                            while (true) {
                                if (quit || Downloads.halted || Downloads.of(uri)?.state.let { it == "paused" || it == null } || Downloads.ahead(uri)) {
                                    if (Downloads.of(uri)?.state == "going") set { it.copy(got = got, state = "queued") }
                                    return
                                }
                                val n = inp.read(buf); if (n < 0) break
                                out.write(buf, 0, n); got += n
                                val now = System.currentTimeMillis()
                                if (now - shown > 700) {
                                    shown = now; tries = 0
                                    val inst = (got - lastGot) * 1000 / (now - lastAt).coerceAtLeast(1)
                                    Downloads.rate = if (Downloads.rate == 0L) inst else (Downloads.rate * 7 + inst * 3) / 10
                                    lastGot = got; lastAt = now
                                    val sz = if (converted) maxOf(size, got) else size
                                    Downloads.update(uri, keep = false) { it.copy(got = got, size = sz) }
                                    nm.notify(ID, note(start.name + " · " + (if (sz > 0) "${got * 100 / sz}%" else "%.1f GB".format(got / 1e9)), got, sz))
                                }
                            }
                            set { it.copy(got = got) }
                        }
                    }
                } catch (e: java.io.IOException) {
                    Log.i("isoplayer", "download $uri: $e")
                    if (++tries > 4) { set { it.copy(state = "waiting", err = if (!Downloads.isUp(start.place)) "$where isn't connected" else "Lost the connection; it carries on later") }; return }
                    Thread.sleep(4000L * tries); continue
                } finally { Downloads.rate = 0L; src.close(); if (converted) Plex.stopTranscode(url?.getQueryParameter("session") ?: "") }
                if (converted || size <= 0) break
            }
            if (quit) return
            val len = Downloads.lengthOf(this, media)
            if (!converted && size > 0 && len < size) { set { it.copy(state = "waiting", err = "Stopped early; it carries on later") }; return }
            if (converted) {
                // a converted file has no size to check against: its length must reach the film's (Plex can end a stream early)
                val want = Plex.titleOf(uri)?.durationMs ?: 0L
                val got = durationOf(media)
                if (want > 0 && got != null && got < want * 0.97 - 5000) { set { it.copy(state = "waiting", got = 0, err = "Plex stopped converting early; it starts again later") }; return }
                size = len
            }
            try { Downloads.publish(this, media) } catch (e: Exception) { Log.i("isoplayer", "download publish: $e") }

            // Plex's subtitle files: one copy kept for the player, one beside the film for other apps (Title (Year).en.srt)
            val subs = ArrayList<String>(); val extra = ArrayList<String>()
            if (!share) {
                val keep = java.io.File(filesDir, "dlsubs/" + uri.substringAfterLast('/'))
                val base = start.file.substringBeforeLast('.')
                val used = HashSet<String>()
                for (s in try { Plex.subtitleFiles(uri, keep) } catch (e: Exception) { emptyList() }) {
                    subs.add(s.label + "\t" + Uri.fromFile(s.file))
                    var nm2 = base + "." + s.lang.ifBlank { "und" } + (if (s.forced) ".forced" else "")
                    var k = 2; while (nm2 in used) nm2 = base + "." + s.lang.ifBlank { "und" } + ".${k++}"
                    used.add(nm2)
                    val ext = s.file.name.substringAfterLast('.')
                    Downloads.beside(this, start, "$nm2.$ext")?.let { b ->
                        try { contentResolver.openOutputStream(b, "wt")?.use { o -> o.write(s.file.readBytes()) }; extra.add(b.toString()) } catch (e: Exception) { }
                    }
                }
            }
            val fin = size
            set { it.copy(state = "done", got = len, size = if (fin > 0) fin else len, err = "", subs = subs, extra = it.extra + extra) }
        } finally { try { remote?.close() } catch (e: Exception) { } }
    }

    /** A video file's length, as Android reads it (null if it can't tell). */
    private fun durationOf(media: Uri): Long? = try {
        val r = android.media.MediaMetadataRetriever()
        try { r.setDataSource(this, media); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } finally { r.release() }
    } catch (e: Exception) { null }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 7
    }
}
