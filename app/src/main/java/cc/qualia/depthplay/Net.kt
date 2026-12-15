package cc.qualia.depthplay

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Network shares (SMB, the file sharing Windows and macOS have built in). A file on a share is known by a URI of the form
 * smb://<share id>/<path inside the share>, and is read in large cached blocks so the disc reader and the video player
 * see an ordinary, seekable file.
 */
object Net {
    /** A computer (or NAS) and how to log in to it. Remembered, password encrypted, until it's removed. */
    data class Server(val id: String, val host: String, val user: String, val pass: String, val domain: String, val name: String = "") {
        val label: String get() = name.ifBlank { host }
    }
    /** Something added to the library from a server: a whole folder (with or without its folder structure) or one file. */
    data class Source(val id: String, val server: String, val share: String, val path: String, val file: Boolean, val keep: Boolean) {
        val key: String get() = "net:$id"
        fun label(servers: Map<String, Server>) = "\\\\" + (servers[server]?.label ?: "?") + "\\" + share + (if (path.isNotBlank()) "\\" + path.replace('/', '\\') else "")
        val leaf: String get() = path.trim('/').substringAfterLast('/').ifBlank { share }
    }
    /** One entry when browsing: a share, a folder or a file. */
    data class Entry(val name: String, val dir: Boolean, val size: Long, val made: Long = 0)

    private const val TAG = "isoplayer"
    private const val KEY = "isoplayer-shares"

    // ------------------------------------------------------------ saved servers and sources (passwords kept encrypted by the system keystore)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return g.generateKey()
    }

    private fun seal(s: String): String {
        if (s.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    private fun open(s: String): String = try {
        if (s.isEmpty()) "" else {
            val (iv, body) = s.split(":", limit = 2)
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(c.doFinal(Base64.decode(body, Base64.NO_WRAP)))
        }
    } catch (e: Exception) { "" }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("isoplayer", Context.MODE_PRIVATE)
    fun newId() = java.util.UUID.randomUUID().toString().take(8)

    @Volatile var servers: Map<String, Server> = emptyMap(); private set
    @Volatile var sources: List<Source> = emptyList(); private set
    // shares saved by 0.12.0 had their own id in the address (smb://<id>/<path>); this keeps those addresses working
    @Volatile private var legacy: Map<String, Pair<String, String>> = emptyMap()

    fun load(ctx: Context) {
        val p = prefs(ctx)
        try {
            val a = JSONArray(p.getString("netServers", "[]"))
            servers = (0 until a.length()).map { a.getJSONObject(it) }.map {
                Server(it.getString("id"), it.getString("host"), it.optString("user"), open(it.optString("pass")), it.optString("domain"), it.optString("name"))
            }.associateBy { it.id }
            val b = JSONArray(p.getString("netSources", "[]"))
            sources = (0 until b.length()).map { b.getJSONObject(it) }.map {
                Source(it.getString("id"), it.getString("server"), it.getString("share"), it.optString("path"), it.optBoolean("file"), it.optBoolean("keep"))
            }
            val l = JSONObject(p.getString("netLegacy", "{}"))
            legacy = l.keys().asSequence().associateWith { k -> l.getJSONArray(k).let { it.getString(0) to it.getString(1) } }
        } catch (e: Exception) { Log.i(TAG, "net load: $e") }
        // move shares from 0.12.0 over: one server per computer and login, one folder source per share
        val old = try { JSONArray(p.getString("shares", "[]")) } catch (e: Exception) { JSONArray() }
        if (old.length() > 0) {
            val sv = servers.toMutableMap(); val src = sources.toMutableList(); val leg = legacy.toMutableMap()
            for (k in 0 until old.length()) {
                val o = old.getJSONObject(k)
                val host = o.getString("host"); val user = o.optString("user")
                val server = sv.values.firstOrNull { it.host == host && it.user == user }
                    ?: Server(newId(), host, user, open(o.optString("pass")), o.optString("domain")).also { sv[it.id] = it }
                val id = o.getString("id")
                src.add(Source(id, server.id, o.getString("share"), o.optString("folder"), false, false))
                leg[id] = server.id to o.getString("share")
            }
            servers = sv; sources = src; legacy = leg
            save(ctx)
            p.edit().remove("shares").apply()
        }
    }

    @Synchronized
    fun save(ctx: Context) {
        val a = JSONArray(); servers.values.forEach { a.put(JSONObject().put("id", it.id).put("host", it.host).put("user", it.user).put("pass", seal(it.pass)).put("domain", it.domain).put("name", it.name)) }
        val b = JSONArray(); sources.forEach { b.put(JSONObject().put("id", it.id).put("server", it.server).put("share", it.share).put("path", it.path).put("file", it.file).put("keep", it.keep)) }
        val l = JSONObject(); legacy.forEach { (k, v) -> l.put(k, JSONArray().put(v.first).put(v.second)) }
        prefs(ctx).edit().putString("netServers", a.toString()).putString("netSources", b.toString()).putString("netLegacy", l.toString()).apply()
    }

    fun putServer(ctx: Context, s: Server) { servers = servers + (s.id to s); save(ctx) }
    fun removeServer(ctx: Context, id: String) { servers = servers - id; sources = sources.filter { it.server != id }; dropLive(id); save(ctx) }
    fun putSource(ctx: Context, s: Source) { sources = sources.filter { it.id != s.id } + s; save(ctx) }
    fun removeSource(ctx: Context, id: String) { sources = sources.filter { it.id != id }; save(ctx) }

    fun isNet(uri: Uri) = uri.scheme == "smb"
    fun isNet(uri: String) = uri.startsWith("smb://")
    /** smb://<server id>/<share>/<path inside the share> */
    fun uriFor(server: String, share: String, path: String): String = "smb://$server/" + Uri.encode(share) + "/" + Uri.encode(path.trim('/'), "/")
    private fun split(uri: Uri): Triple<Server, String, String> {
        val id = uri.host ?: ""
        val segs = uri.pathSegments
        legacy[id]?.let { (sv, share) -> return Triple(servers[sv] ?: gone(), share, segs.joinToString("\\")) }
        // smb://<computer's address>/<share>/... (a link from another app) works when that computer is set up here
        val s = servers[id] ?: servers.values.firstOrNull { it.host.equals(id, true) || it.host.substringBeforeLast(':').equals(id, true) } ?: gone()
        return Triple(s, segs.firstOrNull() ?: "", segs.drop(1).joinToString("\\"))
    }
    private fun gone(): Nothing = throw IOException("That computer isn't set up in the app any more.")
    fun nameOf(uri: Uri): String = uri.lastPathSegment?.ifBlank { null } ?: "Network file"

    // ------------------------------------------------------------ connections: one session per server, one tree per share

    private val client by lazy {
        SMBClient(SmbConfig.builder().withSecurityProvider(BCSecurityProvider()).withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS).withReadBufferSize(4 shl 20).withDfsEnabled(false).build())
    }
    private class Live(val conn: Connection, val session: Session, val disks: HashMap<String, DiskShare> = HashMap())
    private val live = HashMap<String, Live>()

    @Synchronized private fun dropLive(id: String) { live.remove(id)?.let { try { it.conn.close(true) } catch (e: Exception) { } } }

    @Synchronized
    private fun session(s: Server, fresh: Boolean): Live {
        live[s.id]?.let { l -> if (!fresh && l.conn.isConnected) return l; try { l.conn.close(true) } catch (e: Exception) { } }
        live.remove(s.id)
        // "pc:4450" for a server on another port
        val port = s.host.substringAfterLast(':', "").toIntOrNull()
        val conn = if (port != null) client.connect(s.host.substringBeforeLast(':'), port) else client.connect(s.host)
        val auth = if (s.user.isBlank()) AuthenticationContext.guest() else AuthenticationContext(s.user, s.pass.toCharArray(), s.domain.ifBlank { null })
        return Live(conn, conn.authenticate(auth)).also { live[s.id] = it }
    }

    @Synchronized
    private fun disk(s: Server, share: String, fresh: Boolean): DiskShare {
        val l = session(s, fresh)
        l.disks[share.lowercase()]?.let { if (!fresh && it.isConnected) return it }
        val d = l.session.connectShare(share) as? DiskShare ?: throw IOException("$share isn't a shared folder.")
        l.disks[share.lowercase()] = d
        return d
    }

    private fun <T> withDisk(s: Server, share: String, f: (DiskShare) -> T): T = try { f(disk(s, share, false)) } catch (e: Exception) { f(disk(s, share, true)) }

    fun plain(e: Throwable): String {
        val m = (e.message ?: e.toString())
        return when {
            m.contains("STATUS_LOGON_FAILURE") -> "The user name or password wasn't accepted."
            m.contains("STATUS_BAD_NETWORK_NAME") -> "There's no shared folder by that name on that computer."
            m.contains("STATUS_OBJECT_NAME_NOT_FOUND") || m.contains("STATUS_OBJECT_PATH_NOT_FOUND") -> "That folder isn't there."
            m.contains("STATUS_ACCESS_DENIED") -> "That account isn't allowed in."
            e is java.net.UnknownHostException -> "Couldn't find that computer. Try its IP address instead of its name."
            e is java.net.ConnectException || e is java.net.SocketTimeoutException || m.contains("timed out", true) -> "Couldn't reach that computer. Is it on, and is file sharing turned on?"
            else -> m.take(120)
        }
    }

    /** Logs in and lists the computer's shared folders. Hidden ones (ending in $) and printers are left out. */
    fun shares(s: Server): List<String> {
        fun go(fresh: Boolean): List<String> {
            val l = session(s, fresh)
            return ShareList.list(l.session, s.host.substringBeforeLast(':').ifBlank { s.host })
                .filter { (name, type) -> !name.endsWith("$") && (type and 0xff) == 0 }.map { it.first }.sortedBy { it.lowercase() }
        }
        return try { go(false) } catch (e: Exception) { go(true) }
    }

    /** What's in one folder of a share, folders first. */
    fun list(s: Server, share: String, path: String): List<Entry> = withDisk(s, share) { d ->
        d.list(path.replace('/', '\\').trim('\\')).filter { val n = it.fileName; n != "." && n != ".." && !n.startsWith(".") && !n.startsWith("$") }
            .map { Entry(it.fileName, it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L, it.endOfFile, try { it.creationTime.toEpochMillis() } catch (e: Exception) { 0L }) }
            .sortedWith(compareBy<Entry>({ !it.dir }, { it.name.lowercase() }))
    }

    /**
     * Every disc image and video file in a source, as (address, name, folder path). The folder path starts with the
     * source folder's own name and is only filled in when the source keeps its folder structure.
     */
    fun scan(src: Source, isMedia: (String) -> Boolean, limit: Int = 800, dates: MutableMap<String, Long>? = null): List<Triple<String, String, String>> {
        val s = servers[src.server] ?: return emptyList()
        if (src.file) return listOf(Triple(uriFor(s.id, src.share, src.path), src.leaf, ""))
        val out = ArrayList<Triple<String, String, String>>()
        fun walk(dir: String, rel: String, depth: Int) {
            val l = try { list(s, src.share, dir) } catch (e: Exception) { Log.i(TAG, "smb list $dir: $e"); return }
            for (f in l) {
                if (out.size >= limit) return
                val path = if (dir.isEmpty()) f.name else "$dir/${f.name}"
                if (f.dir) { if (depth < 6) walk(path, "$rel/${f.name}", depth + 1) }
                else if (isMedia(f.name)) { val u = uriFor(s.id, src.share, path); out.add(Triple(u, f.name, if (src.keep) rel else "")); if (f.made > 0) dates?.put(u, f.made) }
            }
        }
        walk(src.path.trim('/'), src.leaf, 0)
        return out
    }

    // ------------------------------------------------------------ reading: big blocks, a few of them cached

    /** What reading from shares has cost since the app started: bytes fetched, and how long the video player sat waiting for them. */
    object Meter {
        val bytes = AtomicLong(); val waitNanos = AtomicLong(); val opens = AtomicLong()
    }

    /**
     * One open file on a share. Reads come out of 1 MB blocks; the last 32 blocks stay around for the two streams of a 3D disc.
     * When a stream reads on in order, the next blocks are asked for ahead of time on a few worker threads, so several
     * requests are on the network at once instead of one round trip per megabyte (that alone held Wi-Fi reads to ~20 MB/s,
     * less than an 8K VR180 file at 150-240 Mb/s needs).
     */
    class Remote(private val server: Server, private val share: String, private val path: String) {
        @Volatile private var file = openFile().also { Meter.opens.incrementAndGet() }
        val size: Long = file.fileInformation.standardInformation.endOfFile
        private val cache = object : LinkedHashMap<Long, ByteArray>(48, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ByteArray>?) = size > 32
        }
        // blocks asked for ahead of time, and the last block each stream read (two streams for a 3D disc, plus a spare)
        private val coming = HashMap<Long, Future<ByteArray>>()
        private val heads = longArrayOf(-9, -9, -9); private var nextHead = 0
        @Volatile private var closed = false

        private fun openFile() = withDisk(server, share) { d ->
            d.openFile(path, setOf(AccessMask.GENERIC_READ), null, setOf(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, null)
        }

        private fun want(i: Long) = minOf(BLOCK.toLong(), size - i * BLOCK).toInt().coerceAtLeast(0)

        /** One block straight off the share, no retry (worker threads). */
        private fun fetch(i: Long, f: com.hierynomus.smbj.share.File): ByteArray {
            val want = want(i); val b = ByteArray(want); var got = 0
            while (got < want) { val n = f.read(b, i * BLOCK + got, got, want - got); if (n <= 0) break; got += n }
            Meter.bytes.addAndGet(got.toLong())
            return if (got == want) b else b.copyOf(got)
        }

        private fun block(i: Long): ByteArray {
            cache[i]?.let { return it }
            coming.remove(i)?.let { f -> try { return f.get().also { cache[i] = it } } catch (e: Exception) { } }   // failed ahead: read it here, with a retry
            val start = i * BLOCK
            val want = want(i)
            val b = ByteArray(want)
            var got = 0; var retried = false
            while (got < want) {
                val n = try { file.read(b, start + got, got, want - got) } catch (e: Exception) {
                    if (retried) throw IOException(e); retried = true
                    try { file = openFile() } catch (e2: Exception) { throw IOException(e2) }
                    continue
                }
                if (n <= 0) break
                got += n
            }
            Meter.bytes.addAndGet(got.toLong())
            val r = if (got == want) b else b.copyOf(got)
            cache[i] = r
            return r
        }

        /** Block [i] is about to be read: if that carries a stream on in order, ask for the blocks after it. */
        private fun ahead(i: Long) {
            val h = heads.indexOfFirst { it == i - 1 || it == i }
            if (h < 0) { heads[nextHead] = i; nextHead = (nextHead + 1) % heads.size; return }
            heads[h] = i
            // after a seek, drop requests nobody is reading towards any more (a head's own block is about to be read: keep it)
            coming.entries.removeAll { (k, f) -> heads.none { k >= it && k <= it + AHEAD }.also { if (it) f.cancel(false) } }
            val f = file
            for (k in i + 1..i + AHEAD) {
                if (k * BLOCK >= size) break
                if (cache.containsKey(k) || coming.containsKey(k)) continue
                coming[k] = pool.submit(Callable { if (closed) throw IOException("closed"); fetch(k, f) })
            }
        }

        @Synchronized
        fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (pos >= size) return -1
            var done = 0
            while (done < len && pos + done < size) {
                val p = pos + done; val i = p / BLOCK
                if (p == i * BLOCK || done == 0) ahead(i)
                val b = block(i)
                val inb = (p - i * BLOCK).toInt()
                if (inb >= b.size) break
                val n = minOf(len - done, b.size - inb)
                System.arraycopy(b, inb, dst, off + done, n)
                done += n
            }
            return done
        }

        fun close() {
            closed = true
            synchronized(this) { coming.values.forEach { it.cancel(false) }; coming.clear(); cache.clear() }
            try { file.close() } catch (e: Exception) { }
        }
    }

    /** Blocks asked for ahead of a stream, and the worker threads that fetch them (shared by every open file). */
    private const val AHEAD = 8
    private val pool by lazy {
        Executors.newFixedThreadPool(6) { r -> Thread(r, "smb-ahead").apply { isDaemon = true } }
    }
    private val closer by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "smb-close").apply { isDaemon = true } } }

    private const val BLOCK = 1 shl 20

    /** A file's size on a share, from its folder's listing (opens nothing that stays open); -1 if it can't be read. */
    fun sizeOf(uri: Uri): Long = try {
        val (s, sh, p) = split(uri)
        val name = p.substringAfterLast('/')
        list(s, sh, p.substringBeforeLast('/', "")).firstOrNull { it.name == name }?.size ?: -1L
    } catch (e: Exception) { -1L }

    fun remote(uri: Uri): Remote { val (s, sh, p) = split(uri); return Remote(s, sh, p) }

    private val fdThread by lazy { HandlerThread("smb-fd").apply { start() } }

    /** A plain file descriptor for a file on a share, for the disc reader and the thumbnail grabber. */
    fun openFd(ctx: Context, uri: Uri): ParcelFileDescriptor {
        val r = remote(uri)
        val sm = ctx.getSystemService(StorageManager::class.java)
        return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = r.size
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try { r.read(offset, data, 0, size).coerceAtLeast(0) } catch (e: Exception) { throw ErrnoException("read", OsConstants.EIO) }
            override fun onRelease() = r.close()
        }, Handler(fdThread.looper))
    }

    /**
     * For the video player. The player closes and reopens its source each time it jumps within the file (to the index,
     * between tracks, on a seek); the open file and its cached blocks are kept for a few seconds so that doesn't start over.
     */
    class Reader : BaseDataSource(true) {
        private var r: Remote? = null; private var rUri: Uri? = null; private var uri: Uri? = null; private var pos = 0L; private var left = 0L
        private var closing: ScheduledFuture<*>? = null; private var gen = 0
        override fun open(spec: DataSpec): Long {
            transferInitializing(spec)
            val rr = synchronized(this) {
                closing?.cancel(false); closing = null; gen++
                r?.takeIf { rUri == spec.uri } ?: run { r?.close(); remote(spec.uri).also { r = it; rUri = spec.uri } }
            }
            uri = spec.uri
            pos = spec.position
            if (pos > rr.size) throw androidx.media3.datasource.DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            left = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else rr.size - pos
            transferStarted(spec)
            return left
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val t0 = System.nanoTime()
            val n = r!!.read(pos, buffer, offset, minOf(length.toLong(), left).toInt())
            Meter.waitNanos.addAndGet(System.nanoTime() - t0)
            if (n <= 0) return C.RESULT_END_OF_INPUT
            pos += n; left -= n; bytesTransferred(n)
            return n
        }
        override fun getUri(): Uri? = uri
        override fun close() {
            if (uri != null) { uri = null; transferEnded() }
            synchronized(this) {
                val rr = r ?: return
                closing?.cancel(false)
                val g = ++gen
                closing = closer.schedule({ synchronized(this) { if (gen == g && r === rr) { r = null; rUri = null; rr.close() } } }, 4, TimeUnit.SECONDS)
            }
        }
    }

    class Factory : DataSource.Factory { override fun createDataSource(): DataSource = Reader() }
}
