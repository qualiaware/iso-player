package cc.qualia.depthplay

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Asking a computer which folders it shares. SMB itself has no call for that; Windows, macOS and Samba answer it through
 * a small remote procedure call (NetrShareEnum on the "srvsvc" pipe), done here by hand.
 */
object ShareList {
    private fun uuid(b: ByteBuffer, s: String, major: Int, minor: Int) {
        val h = s.replace("-", "")
        b.putInt(h.substring(0, 8).toLong(16).toInt()); b.putShort(h.substring(8, 12).toInt(16).toShort()); b.putShort(h.substring(12, 16).toInt(16).toShort())
        for (i in 16 until 32 step 2) b.put(h.substring(i, i + 2).toInt(16).toByte())
        b.putShort(major.toShort()); b.putShort(minor.toShort())
    }

    private fun bind(): ByteArray {
        val b = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
        b.put(5).put(0).put(11).put(3).putInt(0x10).putShort(72).putShort(0).putInt(1)
        b.putShort(4280).putShort(4280).putInt(0).putInt(1)
        b.putShort(0).put(1).put(0)
        uuid(b, "4b324fc8-1670-01d3-1278-5a47bf6ee188", 3, 0)       // srvsvc
        uuid(b, "8a885d04-1ceb-11c9-9fe8-08002b104860", 2, 0)       // NDR
        return b.array()
    }

    private fun request(server: String): ByteArray {
        val s = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        val name = "\\\\$server\u0000"
        s.putInt(0x00020000); s.putInt(name.length); s.putInt(0); s.putInt(name.length)
        s.put(name.toByteArray(Charsets.UTF_16LE)); while (s.position() % 4 != 0) s.put(0)
        s.putInt(1); s.putInt(1); s.putInt(0x00020004)      // level 1, union switch 1, pointer to the container
        s.putInt(0); s.putInt(0)                             // empty container
        s.putInt(-1)                                         // no length limit
        s.putInt(0x00020008); s.putInt(0)                    // resume handle
        val stub = s.position()
        val b = ByteBuffer.allocate(24 + stub).order(ByteOrder.LITTLE_ENDIAN)
        b.put(5).put(0).put(0).put(3).putInt(0x10).putShort((24 + stub).toShort()).putShort(0).putInt(2)
        b.putInt(stub).putShort(0).putShort(15)
        b.put(s.array(), 0, stub)
        return b.array()
    }

    private fun wstr(b: ByteBuffer): String {
        b.int; b.int; val n = b.int
        val c = ByteArray(n * 2); b.get(c)
        while (b.position() % 4 != 0) b.get()
        return String(c, Charsets.UTF_16LE).trimEnd('\u0000')
    }

    /** (name, type) for every share. Type 0 is a folder; printers, IPC$ and admin shares have other types. */
    fun list(session: Session, server: String): List<Pair<String, Int>> {
        val ipc = session.connectShare("IPC$") as PipeShare
        try {
            ipc.open("srvsvc", SMB2ImpersonationLevel.Impersonation, EnumSet.of(AccessMask.MAXIMUM_ALLOWED), null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE), SMB2CreateDisposition.FILE_OPEN, null).use { p ->
                val ack = p.transact(bind())
                if (ack.size < 3 || ack[2].toInt() != 12) throw IOException("The computer wouldn't list its shares.")
                val all = ByteArrayOutputStream()
                var frag = p.transact(request(server))
                while (true) {
                    if (frag.size < 24 || frag[2].toInt() != 2) throw IOException("The computer wouldn't list its shares.")
                    val len = ByteBuffer.wrap(frag).order(ByteOrder.LITTLE_ENDIAN).getShort(8).toInt() and 0xffff
                    all.write(frag, 24, minOf(len, frag.size) - 24)
                    if (frag[3].toInt() and 2 != 0) break
                    val more = ByteArray(8192); val n = p.read(more); if (n <= 0) break
                    frag = more.copyOf(n)
                }
                val b = ByteBuffer.wrap(all.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
                b.int; b.int; b.int
                val count = b.int; b.int; b.int
                val types = IntArray(count) { b.int; val t = b.int; b.int; t }
                return (0 until count).map { i -> val name = wstr(b); wstr(b); name to types[i] }
            }
        } finally { try { ipc.close() } catch (e: Exception) { } }
    }
}

/**
 * Looking for computers that share files on the local network: the ones that announce themselves (Macs and most NAS
 * boxes, over Bonjour), plus every address on this network that answers on the SMB port (which finds Windows PCs).
 * Names come from the announcement, NetBIOS, or the router's DNS, whichever answers.
 */
class NetFind(private val ctx: Context) {
    data class Found(val host: String, val name: String)

    fun scan(onFound: (Found) -> Unit, timeoutMs: Long = 6000) {
        val seen = ConcurrentHashMap<String, Found>()
        fun found(f: Found) {
            val old = seen[f.host]
            if (old == null || (old.name == old.host && f.name != f.host)) { seen[f.host] = f; onFound(f) }
        }
        // Bonjour
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            @Suppress("DEPRECATION")
            override fun onServiceFound(i: NsdServiceInfo) {
                try {
                    nsd.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            val a = r.host as? Inet4Address ?: return
                            found(Found(a.hostAddress ?: return, r.serviceName ?: a.hostAddress ?: ""))
                        }
                    })
                } catch (e: Exception) { }
            }
        }
        try { nsd.discoverServices("_smb._tcp", NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: Exception) { Log.i("isoplayer", "nsd: $e") }
        // every address on this network, on the SMB port
        val pool = Executors.newFixedThreadPool(48)
        for (a in subnet()) pool.execute {
            try {
                Socket().use { s -> s.connect(InetSocketAddress(a, 445), 400) }
                found(Found(a.hostAddress!!, nbName(a) ?: rdns(a) ?: a.hostAddress!!))
            } catch (e: Exception) { }
        }
        pool.shutdown()
        try { pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { }
        pool.shutdownNow()
        try { nsd.stopServiceDiscovery(listener) } catch (e: Exception) { }
    }

    /** This device's own network, capped at about a thousand addresses. */
    private fun subnet(): List<InetAddress> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return emptyList()
        val me = la.address.address
        val prefix = la.prefixLength.coerceIn(22, 30)
        val ip = ((me[0].toInt() and 0xff) shl 24) or ((me[1].toInt() and 0xff) shl 16) or ((me[2].toInt() and 0xff) shl 8) or (me[3].toInt() and 0xff)
        val mask = -1 shl (32 - prefix)
        val base = ip and mask; val count = 1 shl (32 - prefix)
        return (1 until count - 1).map { base + it }.filter { it != ip }.map { v ->
            InetAddress.getByAddress(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
        }
    }

    private fun rdns(a: InetAddress): String? = try { a.canonicalHostName.takeIf { it != a.hostAddress }?.substringBefore('.') } catch (e: Exception) { null }

    /** The computer's NetBIOS name, from a node status query (what Windows answers to). */
    private fun nbName(a: InetAddress): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 500
            val q = ByteBuffer.allocate(50)
            q.putShort(0x4c51).putShort(0).putShort(1).putShort(0).putShort(0).putShort(0)
            q.put(32)
            val star = ByteArray(16); star[0] = '*'.code.toByte()
            for (c in star) { q.put(('A'.code + ((c.toInt() and 0xff) shr 4)).toByte()); q.put(('A'.code + (c.toInt() and 0x0f)).toByte()) }
            q.put(0).putShort(0x21).putShort(1)
            s.send(DatagramPacket(q.array(), q.position(), a, 137))
            val buf = ByteArray(1024); val p = DatagramPacket(buf, buf.size); s.receive(p)
            val b = ByteBuffer.wrap(buf, 0, p.length)
            b.position(12)
            while (true) { val l = b.get().toInt() and 0xff; if (l == 0) break; if (l and 0xc0 == 0xc0) { b.get(); break }; b.position(b.position() + l) }
            b.position(b.position() + 10)
            val n = b.get().toInt() and 0xff
            (0 until n).map {
                val nm = ByteArray(15); b.get(nm); val suffix = b.get().toInt() and 0xff; val flags = b.short.toInt()
                Triple(String(nm, Charsets.US_ASCII).trim(), suffix, flags)
            }.firstOrNull { it.second == 0 && (it.third and 0x8000) == 0 }?.first?.ifBlank { null }
        }
    } catch (e: Exception) { null }
}
