package cc.qualia.depthplay

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

/**
 * Dolby Vision metadata (the RPU, HEVC NAL type 62) taken out of each video sample before it goes to the decoder,
 * kept by presentation time so the renderer can find the one that belongs to the frame it is drawing.
 */
object DvTap {
    @Volatile var samples = 0L; private set
    @Volatile var rpus = 0L; private set
    @Volatile var bad = 0L; private set
    @Volatile var lastError = ""; private set
    @Volatile var matched = 0L; private set
    @Volatile var missed = 0L; private set
    /** Only profile 5 files need their RPUs read; everything else is just passed through. */
    @Volatile var active = false
    /** Presentation time of the frame [forFrame] last found, and whether it was a keyframe. */
    @Volatile var lastPts = -1L; private set
    @Volatile var lastKey = false; private set
    private val keys = java.util.TreeSet<Long>()
    private var parser = DoviRpu.Parser()
    private val byTime = java.util.TreeMap<Long, DoviRpu>()       // presentation time (stream offset taken off) -> RPU
    private val byRelease = java.util.TreeMap<Long, Long>()       // release time handed to the decoder (ns) -> presentation time
    private var logged = 0
    private var lastMatched: DoviRpu? = null
    private var missLogged = 0
    private val lock = Any()

    fun reset(on: Boolean) = synchronized(lock) {
        active = on; samples = 0; rpus = 0; bad = 0; matched = 0; missed = 0; lastError = ""; logged = 0
        parser = DoviRpu.Parser(); byTime.clear(); byRelease.clear(); keys.clear(); lastPts = -1; lastKey = false; lastMatched = null; missLogged = 0
    }

    /** Profile 5 needs the tap from its first sample on (the renderer calls this as soon as it sees the format). The system's
     *  Dolby Vision decoder does profile 8 itself, so its metadata isn't read here. */
    fun format(f: Format?) {
        val dv = f?.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && Regex("dv[h][e1]\\.0?5\\b").containsMatchIn(f?.codecs ?: "")
        if (dv != active) reset(dv)
    }

    /** Called just before a frame is released to the screen (ExoPlayer's VideoFrameMetadataListener). */
    val frameListener = androidx.media3.exoplayer.video.VideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, _, _ ->
        if (!active) return@VideoFrameMetadataListener
        synchronized(lock) {
            byRelease[releaseTimeNs] = presentationTimeUs
            while (byRelease.size > 64) byRelease.pollFirstEntry()
            if (logged in 3..5) { logged++; Log.i("isoplayer", "dv tap: frame pts=$presentationTimeUs release=$releaseTimeNs have rpu=${byTime.containsKey(presentationTimeUs)}") }
        }
    }

    /** The RPU for the frame the SurfaceTexture just latched ([timestampNs] = its getTimestamp()). */
    fun forFrame(timestampNs: Long): DoviRpu? = synchronized(lock) {
        val pts = byRelease[timestampNs] ?: byRelease.floorEntry(timestampNs + 1_000_000)?.takeIf { timestampNs - it.key < 20_000_000 }?.value
        val r = pts?.let { byTime[it] }
        if (r != null) { matched++; lastMatched = r } else {
            missed++
            if (missLogged < 6) { missLogged++; Log.i("isoplayer", "dv tap: miss ts=$timestampNs pts=$pts releases near: ${byRelease.floorKey(timestampNs)}/${byRelease.ceilingKey(timestampNs)} rpus ${byTime.firstEntry()?.key}..${byTime.lastEntry()?.key}") }
        }
        lastPts = pts ?: -1; lastKey = pts != null && keys.contains(pts)
        if ((matched + missed) % 600 == 1L) Log.i("isoplayer", "dv tap: $samples samples, $rpus RPUs ($bad unreadable${if (lastError.isNotEmpty()) ": $lastError" else ""}), frames matched $matched missed $missed")
        // no exact match: the last frame that had one is the closest (the newest RPU may already be the next scene)
        r ?: lastMatched ?: byTime.firstEntry()?.value
    }

    /** Looks through one sample (Annex B start codes, or 4-byte lengths) for an RPU NAL and reads it. */
    fun scan(data: ByteBuffer, timeUs: Long, key: Boolean = false) {
        if (!active) return
        samples++
        if (key) synchronized(lock) { keys.add(timeUs); while (keys.size > 32) keys.pollFirst() }
        val b = data.duplicate()
        val start = b.position(); val end = b.limit()
        if (end - start < 6) return
        val annexB = b.get(start).toInt() == 0 && b.get(start + 1).toInt() == 0 && (b.get(start + 2).toInt() == 1 || (b.get(start + 2).toInt() == 0 && b.get(start + 3).toInt() == 1))
        fun nal(from: Int, to: Int) {
            if (to - from < 2 || (b.get(from).toInt() shr 1) and 0x3f != 62) return
            rpus++
            val bytes = ByteArray(to - from); b.position(from); b.get(bytes)
            synchronized(lock) {
                try {
                    byTime[timeUs] = parser.parse(bytes)
                    while (byTime.size > 96) byTime.pollFirstEntry()
                } catch (t: Throwable) { bad++; lastError = t.message ?: t.toString() }
                if (logged < 3) { logged++; Log.i("isoplayer", "dv tap: sample t=$timeUs rpu ${bytes.size}B " + (byTime[timeUs]?.let { r -> "crc=${r.crcOk} pivots=${r.pivots[0].size}/${r.pivots[1].size} L1=${r.dm?.l1Min}/${r.dm?.l1Avg}/${r.dm?.l1Max}" } ?: lastError)) }
            }
        }
        if (annexB) {
            var i = start; var nalStart = -1
            while (i + 2 < end) {
                if (b.get(i).toInt() == 0 && b.get(i + 1).toInt() == 0 && b.get(i + 2).toInt() == 1) {
                    if (nalStart >= 0) { var e = i; if (e > nalStart && b.get(e - 1).toInt() == 0) e--; nal(nalStart, e) }
                    i += 3; nalStart = i
                } else i++
            }
            if (nalStart >= 0) nal(nalStart, end)
        } else {
            var i = start
            while (i + 4 <= end) {
                val n = b.getInt(i); if (n <= 0 || i + 4 + n > end) break
                nal(i + 4, i + 4 + n); i += 4 + n
            }
        }
    }
}

/** The ordinary video renderer, with each sample shown to [DvTap] on its way to the decoder. */
class DvVideoRenderer(context: Context, selector: MediaCodecSelector, joiningMs: Long, fallback: Boolean, handler: Handler?, listener: VideoRendererEventListener?,
                      private val dvAsHevc: Boolean) :
    MediaCodecVideoRenderer(context, selector, joiningMs, fallback, handler, listener, 50) {
    override fun getName() = "DvVideoRenderer"

    override fun onInputFormatChanged(formatHolder: androidx.media3.exoplayer.FormatHolder): androidx.media3.exoplayer.DecoderReuseEvaluation? {
        DvTap.format(formatHolder.format)
        return super.onInputFormatChanged(formatHolder)
    }

    // With no Dolby Vision decoder, a Dolby Vision track is judged as the HEVC Main 10 stream it is underneath
    // (ExoPlayer would otherwise check the Dolby Vision profile against the HEVC decoder and call it too much for it).
    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int =
        if (dvAsHevc && format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION)
            super.supportsFormat(selector, format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build())
        else super.supportsFormat(selector, format)
    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        super.onQueueInputBuffer(buffer)
        if (!buffer.isEndOfStream) buffer.data?.let { DvTap.scan(it, buffer.timeUs - streamOffsetUs, buffer.isKeyFrame) }   // same clock as the frame listener
    }
}
