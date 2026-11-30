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
import java.util.concurrent.TimeUnit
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
    data class Share(val id: String, val host: String, val share: String, val folder: String, val user: String, val pass: String, val domain: String) {
        val label: String get() = "\\\\$host\\$share" + (if (folder.isNotBlank()) "\\" + folder.replace('/', '\\') else "")
        val key: String get() = "smbshare:$id"
    }

    private const val TAG = "isoplayer"
    private const val KEY = "isoplayer-shares"

    // ------------------------------------------------------------ saved shares (passwords kept encrypted by the system keystore)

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

    fun shares(ctx: Context): List<Share> = try {
        val a = JSONArray(ctx.getSharedPreferences("isoplayer", Context.MODE_PRIVATE).getString("shares", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Share(it.getString("id"), it.getString("host"), it.getString("share"), it.optString("folder"), it.optString("user"), open(it.optString("pass")), it.optString("domain"))
        }
    } catch (e: Exception) { emptyList() }

    fun saveShares(ctx: Context, l: List<Share>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("host", it.host).put("share", it.share).put("folder", it.folder).put("user", it.user).put("pass", seal(it.pass)).put("domain", it.domain)) }
        ctx.getSharedPreferences("isoplayer", Context.MODE_PRIVATE).edit().putString("shares", a.toString()).apply()
        synchronized(this) { known = l.associateBy { it.id } }
    }

    @Volatile private var known: Map<String, Share> = emptyMap()
    fun load(ctx: Context) { known = shares(ctx).associateBy { it.id } }

    fun isNet(uri: Uri) = uri.scheme == "smb"
    fun isNet(uri: String) = uri.startsWith("smb://")
    fun uriFor(s: Share, path: String): String = "smb://${s.id}/" + Uri.encode(path, "/")
    private fun split(uri: Uri): Pair<Share, String> {
        val s = known[uri.host ?: ""] ?: throw IOException("That network share isn't set up any more.")
        return s to (uri.path ?: "").trimStart('/').replace('/', '\\')
    }
    fun nameOf(uri: Uri): String = (uri.path ?: "").substringAfterLast('/').ifBlank { "Network file" }

    // ------------------------------------------------------------ connections, one per share, reopened when they drop

    private val client by lazy {
        SMBClient(SmbConfig.builder().withSecurityProvider(BCSecurityProvider()).withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS).withReadBufferSize(4 shl 20).withDfsEnabled(false).build())
    }
    private class Live(val conn: Connection, val session: Session, val disk: DiskShare)
    private val live = HashMap<String, Live>()

    @Synchronized
    private fun disk(s: Share, fresh: Boolean = false): DiskShare {
        live[s.id]?.let { l -> if (!fresh && l.conn.isConnected) return l.disk; try { l.conn.close(true) } catch (e: Exception) { } }
        live.remove(s.id)
        // "pc:4450" for a server on another port
        val port = s.host.substringAfterLast(':', "").toIntOrNull()
        val conn = if (port != null) client.connect(s.host.substringBeforeLast(':'), port) else client.connect(s.host)
        val auth = if (s.user.isBlank()) AuthenticationContext.guest() else AuthenticationContext(s.user, s.pass.toCharArray(), s.domain.ifBlank { null })
        val session = conn.authenticate(auth)
        val d = session.connectShare(s.share) as? DiskShare ?: throw IOException("${s.share} isn't a shared folder.")
        live[s.id] = Live(conn, session, d)
        return d
    }

    private fun <T> withDisk(s: Share, f: (DiskShare) -> T): T = try { f(disk(s)) } catch (e: Exception) { f(disk(s, true)) }

    /** Connects and looks at the folder, for the "test" step when a share is added. Returns null when it works, or what went wrong. */
    fun test(s: Share): String? = try {
        known = known + (s.id to s)
        withDisk(s) { d -> d.list(s.folder.replace('/', '\\')) }; null
    } catch (e: Exception) { Log.i(TAG, "smb test: $e"); plain(e) }

    fun plain(e: Throwable): String {
        val m = (e.message ?: e.toString())
        return when {
            m.contains("STATUS_LOGON_FAILURE") -> "The user name or password wasn't accepted."
            m.contains("STATUS_BAD_NETWORK_NAME") -> "There's no shared folder by that name on that computer."
            m.contains("STATUS_OBJECT_NAME_NOT_FOUND") || m.contains("STATUS_OBJECT_PATH_NOT_FOUND") -> "That folder isn't in the share."
            m.contains("STATUS_ACCESS_DENIED") -> "That account isn't allowed in."
            e is java.net.UnknownHostException -> "Couldn't find that computer. Try its IP address instead of its name."
            e is java.net.ConnectException || e is java.net.SocketTimeoutException || m.contains("timed out", true) -> "Couldn't reach that computer. Is it on, and is file sharing turned on?"
            else -> m.take(120)
        }
    }

    /** Every disc image and video file in the share's folder and a few levels below it. */
    fun scan(s: Share, isMedia: (String) -> Boolean, limit: Int = 500): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun walk(dir: String, depth: Int) {
            val list = try { withDisk(s) { it.list(dir) } } catch (e: Exception) { Log.i(TAG, "smb list $dir: $e"); return }
            for (f in list) {
                if (out.size >= limit) return
                val n = f.fileName
                if (n == "." || n == ".." || n.startsWith(".") || n.startsWith("$")) continue
                val path = if (dir.isEmpty()) n else "$dir\\$n"
                if (f.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L) { if (depth < 4) walk(path, depth + 1) }
                else if (isMedia(n)) out.add(uriFor(s, path.replace('\\', '/')) to n)
            }
        }
        walk(s.folder.replace('/', '\\').trim('\\'), 0)
        return out
    }

    // ------------------------------------------------------------ reading: big blocks, a few of them cached

    /** One open file on a share. Reads come out of 1 MB blocks; the last 24 blocks stay around for the two streams of a 3D disc. */
    class Remote(private val share: Share, private val path: String) {
        private var file = openFile()
        val size: Long = file.fileInformation.standardInformation.endOfFile
        private val cache = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ByteArray>?) = size > 24
        }

        private fun openFile() = withDisk(share) { d ->
            d.openFile(path, setOf(AccessMask.GENERIC_READ), null, setOf(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, null)
        }

        private fun block(i: Long): ByteArray {
            cache[i]?.let { return it }
            val start = i * BLOCK
            val want = minOf(BLOCK.toLong(), size - start).toInt().coerceAtLeast(0)
            val b = ByteArray(want)
            var got = 0; var retried = false
            while (got < want) {
                val n = try { file.read(b, start + got, got, want - got) } catch (e: Exception) {
                    if (retried) throw IOException(e); retried = true
                    try { file = withDisk(share) { d -> d.openFile(path, setOf(AccessMask.GENERIC_READ), null, setOf(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, null) } } catch (e2: Exception) { throw IOException(e2) }
                    continue
                }
                if (n <= 0) break
                got += n
            }
            val r = if (got == want) b else b.copyOf(got)
            cache[i] = r
            return r
        }

        @Synchronized
        fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (pos >= size) return -1
            var done = 0
            while (done < len && pos + done < size) {
                val p = pos + done; val i = p / BLOCK; val b = block(i)
                val inb = (p - i * BLOCK).toInt()
                if (inb >= b.size) break
                val n = minOf(len - done, b.size - inb)
                System.arraycopy(b, inb, dst, off + done, n)
                done += n
            }
            return done
        }

        fun close() { try { file.close() } catch (e: Exception) { } }
    }

    private const val BLOCK = 1 shl 20

    fun remote(uri: Uri): Remote { val (s, p) = split(uri); return Remote(s, p) }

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

    /** For the video player. */
    class Source : BaseDataSource(true) {
        private var r: Remote? = null; private var uri: Uri? = null; private var pos = 0L; private var left = 0L
        override fun open(spec: DataSpec): Long {
            transferInitializing(spec)
            uri = spec.uri
            val rr = (if (r != null && uri == spec.uri) r else null) ?: remote(spec.uri).also { r = it }
            pos = spec.position
            if (pos > rr.size) throw androidx.media3.datasource.DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            left = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else rr.size - pos
            transferStarted(spec)
            return left
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val n = r!!.read(pos, buffer, offset, minOf(length.toLong(), left).toInt())
            if (n <= 0) return C.RESULT_END_OF_INPUT
            pos += n; left -= n; bytesTransferred(n)
            return n
        }
        override fun getUri(): Uri? = uri
        override fun close() { if (uri != null) { uri = null; transferEnded() }; r?.close(); r = null }
    }

    class Factory : DataSource.Factory { override fun createDataSource(): DataSource = Source() }
}
