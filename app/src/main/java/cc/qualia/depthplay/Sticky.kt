package cc.qualia.depthplay

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * A reader for MP4s on a web server that doesn't reconnect for every hop around the file.
 *
 * Some MP4s keep all their subtitle tracks in one place at the start, far from the picture and sound. The player then
 * hops there and back several times a second, and each hop is a new connection: the film loads slower than it plays.
 * Here the connection that streams the film stays open across a hop and is picked up again where it was, and the
 * small pieces read in between come from blocks kept in memory. Reading on past [PROMOTE] bytes after a hop makes that
 * place the new stream (a seek).
 *
 * Needs the server to say how long the file is; without that every open goes straight to the server, as before.
 */
class StickySource(private val make: () -> DataSource) : DataSource {
    private val listeners = ArrayList<TransferListener>()
    private var spec: DataSpec? = null
    private var main: DataSource? = null
    private var mainPos = 0L
    private var total = -1L
    private var mode = 0                       // 0 closed, 1 streaming from [main], 2 from blocks
    private var pos = 0L; private var limit = Long.MAX_VALUE; private var served = 0L
    private val blocks = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > BLOCKS
    }
    private var headers: Map<String, List<String>> = emptyMap()
    private var opens = 0; private var resumes = 0; private var fetched = 0; private var logged = 0L
    private val skip = ByteArray(16384)

    init { synchronized(live) { live.add(this) } }

    override fun addTransferListener(transferListener: TransferListener) { listeners.add(transferListener); main?.addTransferListener(transferListener) }
    override fun getUri(): Uri? = spec?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = headers

    private fun source(): DataSource = make().also { s -> for (l in listeners) s.addTransferListener(l) }

    private fun openMain(at: Long) {
        val s0 = spec ?: throw java.io.IOException("not open")
        try { main?.close() } catch (e: Exception) { }
        main = null
        val m = source()
        val len = m.open(s0.buildUpon().setPosition(at).setLength(C.LENGTH_UNSET.toLong()).build())
        main = m; mainPos = at; headers = m.responseHeaders; opens++
        if (len != C.LENGTH_UNSET.toLong()) total = at + len
    }

    override fun open(dataSpec: DataSpec): Long {
        val old = spec
        if (old == null || old.uri != dataSpec.uri) { release(); total = -1; blocks.clear() }
        spec = dataSpec
        pos = dataSpec.position; served = 0
        limit = if (dataSpec.length != C.LENGTH_UNSET.toLong()) pos + dataSpec.length else Long.MAX_VALUE
        val m = main
        if (m != null && pos >= mainPos && pos - mainPos <= NEAR) {
            var left = pos - mainPos                                   // a short way ahead: read up to it
            while (left > 0) { val r = m.read(skip, 0, minOf(left, skip.size.toLong()).toInt()); if (r <= 0) break; left -= r; mainPos += r }
            if (left == 0L) { mode = 1; resumes++ } else { openMain(pos); mode = 1 }
        } else if (total >= 0) mode = 2
        else { openMain(pos); mode = 1 }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - logged > 30_000) { logged = now; Log.i("isoplayer", "sticky: $opens connections, $resumes hops back onto the open one, $fetched blocks fetched (${blocks.size} kept)") }
        return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else if (total >= 0) total - pos else C.LENGTH_UNSET.toLong()
    }

    private fun block(i: Long): ByteArray {
        blocks[i]?.let { return it }
        val s0 = spec ?: throw java.io.IOException("not open")
        val at = i * BLOCK; val want = minOf(BLOCK.toLong(), total - at).toInt()
        val b = ByteArray(want); var n = 0
        val s = source()
        try {
            s.open(s0.buildUpon().setPosition(at).setLength(want.toLong()).build())
            while (n < want) { val r = s.read(b, n, want - n); if (r <= 0) break; n += r }
        } finally { try { s.close() } catch (e: Exception) { } }
        if (n < want) throw java.io.IOException("short read at $at ($n of $want)")
        fetched++
        blocks[i] = b
        return b
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (pos >= limit) return C.RESULT_END_OF_INPUT
        val n = minOf(length.toLong(), limit - pos).toInt()
        if (mode == 2) {
            if (pos >= total) return C.RESULT_END_OF_INPUT
            if (served >= PROMOTE) { openMain(pos); mode = 1 }          // reading on and on: this is where the film is streamed from now
            else {
                val b = block(pos / BLOCK); val o = (pos % BLOCK).toInt()
                val r = minOf(n, b.size - o)
                if (r <= 0) return C.RESULT_END_OF_INPUT
                System.arraycopy(b, o, buffer, offset, r); pos += r; served += r
                return r
            }
        }
        val m = main ?: throw java.io.IOException("not open")
        val r = m.read(buffer, offset, n)
        if (r > 0) { pos += r; mainPos += r }
        return r
    }

    /** The stream's connection stays open (see [release]): the next open is most likely a hop back to it. */
    override fun close() { mode = 0 }

    fun release() { try { main?.close() } catch (e: Exception) { }; main = null }

    class Factory(private val inner: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = StickySource { inner.createDataSource() }
    }

    companion object {
        const val BLOCK = 512 shl 10
        const val BLOCKS = 48
        const val NEAR = 256L shl 10
        const val PROMOTE = 1L shl 20
        private val live = java.util.Collections.newSetFromMap(java.util.WeakHashMap<StickySource, Boolean>())
        /** Closes the connections kept open by readers of a player that has been let go. */
        fun releaseAll() { val l = synchronized(live) { live.toList().also { live.clear() } }; Thread { for (s in l) s.release() }.start() }
    }
}
