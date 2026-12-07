package cc.qualia.depthplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from the project's GitHub releases. The app asks GitHub which release is the latest (nothing about you or
 * your library is sent), and when there's a newer one it can download its APK and hand it to Android's installer.
 * Android always asks before installing; the first time it also asks you to let ISO Player install apps.
 * Every release is signed with the same key, so an update keeps the library and settings.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/qualiaware/iso-player/releases/latest"
    private const val TAG = "isoplayer"
    const val ACTION_STATUS = "cc.qualia.depthplay.UPDATE_STATUS"

    data class Release(val version: String, val apkUrl: String, val apkSize: Long, val notes: String, val page: String)

    /** "0.13.1" is newer than "0.13.0"; anything after a dash ("-pico.1", "-beta") is ignored. */
    fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** The latest release on GitHub, or null when there's none or it can't be reached. Call off the main thread. */
    fun latest(current: String): Release? = try {
        val c = (URL(LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ISO-Player/$current")
        }
        try {
            if (c.responseCode != 200) { Log.i(TAG, "update check: GitHub said ${c.responseCode}"); null } else {
                val o = JSONObject(c.inputStream.bufferedReader().readText())
                val a = o.getJSONArray("assets")
                val apk = (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk", true) }
                if (apk == null || o.optBoolean("draft") || o.optBoolean("prerelease")) null
                else Release(o.getString("tag_name").removePrefix("v"), apk.getString("browser_download_url"), apk.optLong("size"), o.optString("body"), o.optString("html_url"))
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { Log.i(TAG, "update check: $e"); null }

    /** Downloads the release's APK into the app's cache; [progress] gets 0..1. Call off the main thread. */
    fun download(ctx: Context, r: Release, progress: (Float) -> Unit): File {
        val out = File(ctx.cacheDir, "update.apk")
        val c = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 30000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ISO-Player")
        }
        try {
            if (c.responseCode != 200) throw java.io.IOException("GitHub said ${c.responseCode}")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: r.apkSize
            c.inputStream.use { inp -> out.outputStream().use { o ->
                val buf = ByteArray(256 * 1024); var got = 0L
                while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); got += n; if (total > 0) progress((got.toFloat() / total).coerceIn(0f, 1f)) }
            } }
        } finally { c.disconnect() }
        return out
    }

    /** True when Android lets the app install updates; otherwise the person has to allow it once in Settings. */
    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Opens the system page where the person allows ISO Player to install apps. */
    fun askToAllow(ctx: Context) {
        ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * Hands the APK to Android's installer. Android shows its own "Update" confirmation; [status] hears how it went
     * (null when installed, else a message). The app is restarted by the update itself.
     */
    fun install(ctx: Context, apk: File, status: (String?) -> Unit) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { inp -> s.openWrite("iso-player.apk", 0, apk.length()).use { o -> inp.copyTo(o); s.fsync(o) } }
            val rx = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            // Android's own confirmation
                            @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            confirm?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                        PackageInstaller.STATUS_SUCCESS -> { try { c.unregisterReceiver(this) } catch (e: Exception) { }; status(null) }
                        else -> {
                            try { c.unregisterReceiver(this) } catch (e: Exception) { }
                            val m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $st"
                            Log.i(TAG, "update install: $m"); status(if (st == PackageInstaller.STATUS_FAILURE_ABORTED) "Update cancelled." else "The update didn't install ($m).")
                        }
                    }
                }
            }
            ctx.registerReceiver(rx, IntentFilter(ACTION_STATUS), Context.RECEIVER_NOT_EXPORTED)
            val intent = Intent(ACTION_STATUS).setPackage(ctx.packageName)
            val sender = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            s.commit(sender.intentSender)
        }
    }
}
