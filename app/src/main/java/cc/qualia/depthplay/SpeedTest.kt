package cc.qualia.depthplay

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * A quick internet speed test: how fast data comes down, and how long a round trip takes. It reads throwaway data from
 * Cloudflare's public speed test service over four connections for about ten seconds. Nothing about the headset or the
 * library is sent; only the size of the data wanted is in the address.
 */
object SpeedTest {
    private const val DOWN = "https://speed.cloudflare.com/__down?bytes="
    private const val SECONDS = 10.0
    private const val STREAMS = 4

    /** [mbps]: megabits a second down. [pingMs]: the quickest of a few round trips. */
    class Result(val mbps: Double, val pingMs: Int)

    /** Runs the test on the calling (background) thread. [progress] gets the speed so far, in Mbit/s, a few times a second. */
    fun run(progress: (Double) -> Unit): Result {
        val ping = (1..5).mapNotNull { roundTrip() }.minOrNull() ?: -1
        val got = AtomicLong(0)
        val start = System.nanoTime()
        val end = start + (SECONDS * 1e9).toLong()
        val workers = (1..STREAMS).map {
            Thread {
                while (System.nanoTime() < end) {
                    var c: HttpURLConnection? = null
                    try {
                        // Cloudflare turns down asks of 100 MB or more: take it 50 MB at a time
                        c = URL(DOWN + 50_000_000).openConnection() as HttpURLConnection
                        c.connectTimeout = 5000; c.readTimeout = 5000
                        c.inputStream.use { inp ->
                            val buf = ByteArray(1 shl 16)
                            while (System.nanoTime() < end) { val n = inp.read(buf); if (n < 0) break; got.addAndGet(n.toLong()) }
                        }
                    } catch (e: Exception) { android.util.Log.i("isoplayer", "speed test: $e"); Thread.sleep(200) } finally { c?.disconnect() }
                }
            }.also { it.isDaemon = true; it.start() }
        }
        while (System.nanoTime() < end) {
            Thread.sleep(250)
            val s = (System.nanoTime() - start) / 1e9
            progress(got.get() * 8 / 1e6 / s)
        }
        workers.forEach { it.join(6000) }
        val secs = (System.nanoTime() - start) / 1e9
        return Result(got.get() * 8 / 1e6 / secs, ping)
    }

    private fun roundTrip(): Int? = try {
        val t = System.nanoTime()
        val c = URL(DOWN + 0).openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        c.inputStream.use { it.readBytes() }; c.disconnect()
        ((System.nanoTime() - t) / 1_000_000).toInt()
    } catch (e: Exception) { null }

    /** What a speed is enough for, streamed as it is (no converting): the biggest kind of file that fits with some room to spare. */
    fun enoughFor(mbps: Double): String = when {
        mbps >= 300 -> "8K VR180 and anything else, streamed as it is"
        mbps >= 130 -> "4K Blu-ray remuxes and 3D Blu-rays as they are; 8K VR180 may need to download first"
        mbps >= 60 -> "1080p and 3D Blu-rays as they are; 4K remuxes may stall, so download those or pick a lower quality"
        mbps >= 25 -> "compressed 1080p and 4K files; Blu-ray remuxes need a lower quality from Plex, or a download"
        else -> "a lower quality from Plex; for anything bigger, download it first"
    }
}
