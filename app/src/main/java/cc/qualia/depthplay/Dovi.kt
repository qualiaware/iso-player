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

    /** After a seek: what was read for the old place is dropped (it would crowd out the new place's metadata). */
    fun flush() = synchronized(lock) { byTime.clear(); byRelease.clear(); keys.clear(); lastPts = -1; lastKey = false }

    /** Profile 5 needs the tap from its first sample on (the renderer calls this as soon as it sees the format). The system's
     *  Dolby Vision decoder does profile 8 itself, so its metadata isn't read here. */
    fun format(f: Format?) {
        // a folded Dolby Vision 3D track too: both its eyes are IPT pictures with an RPU each
        val dv = (f?.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && Regex("dv[h][e1]\\.0?5\\b").containsMatchIn(f?.codecs ?: "")) || f?.label == FOLD_LABEL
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
                    // The decoder takes samples in well ahead of the picture on screen (seconds, with a full buffer), so the
                    // table is trimmed by what has been shown, not by how much it holds.
                    val shown = lastPts
                    if (shown >= 0) while (byTime.isNotEmpty() && byTime.firstKey() < shown - 2_000_000) byTime.pollFirstEntry()
                    while (byTime.size > 4000) byTime.pollFirstEntry()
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

/**
 * A decoder whose pictures come out in the order they are stored and are handed on in the order they are shown.
 * A folded 3D stream (see [Fold]) has to be decoded that way round: its left and right pictures are numbered apart from each
 * other, so the decoder can't be left to sort them itself. [depth] pictures are held back to sort among.
 */
class SortedCodec(private val c: androidx.media3.exoplayer.mediacodec.MediaCodecAdapter, private val depth: Int) : androidx.media3.exoplayer.mediacodec.MediaCodecAdapter by c {
    private class Held(val index: Int, val info: android.media.MediaCodec.BufferInfo)
    private val held = ArrayList<Held>()
    private var ending: Held? = null
    private var lastNew = 0L
    private var forced = 0

    override fun dequeueOutputBufferIndex(bufferInfo: android.media.MediaCodec.BufferInfo): Int {
        var other = android.media.MediaCodec.INFO_TRY_AGAIN_LATER
        while (ending == null && held.size <= depth) {
            val i = android.media.MediaCodec.BufferInfo()
            val n = c.dequeueOutputBufferIndex(i)
            if (n < 0) { other = n; break }
            lastNew = android.os.SystemClock.elapsedRealtime()
            if (i.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ending = Held(n, i) else held.add(Held(n, i))
        }
        if (other != android.media.MediaCodec.INFO_TRY_AGAIN_LATER) return other          // a format change goes straight through
        // the decoder has stopped handing pictures out while some are held here: it may have run out of buffers, so one goes on
        val stuck = held.isNotEmpty() && held.size <= depth && ending == null && android.os.SystemClock.elapsedRealtime() - lastNew > 250
        if (stuck && forced++ < 5) Log.i("isoplayer", "3D fold: decoder gave no new picture for 250 ms with ${held.size} held (of $depth), passing one on")
        val h = when {
            held.isNotEmpty() && (held.size > depth || ending != null || stuck) -> held.minByOrNull { it.info.presentationTimeUs }!!.also { held.remove(it) }
            ending != null -> ending!!.also { ending = null }
            else -> return android.media.MediaCodec.INFO_TRY_AGAIN_LATER
        }
        if (stuck) lastNew = android.os.SystemClock.elapsedRealtime()
        bufferInfo.set(h.info.offset, h.info.size, h.info.presentationTimeUs, h.info.flags)
        return h.index
    }

    override fun flush() { held.clear(); ending = null; lastNew = android.os.SystemClock.elapsedRealtime(); c.flush() }
}

/** The ordinary video renderer, with each sample shown to [DvTap] on its way to the decoder. */
class DvVideoRenderer(context: Context, selector: MediaCodecSelector, joiningMs: Long, fallback: Boolean, handler: Handler?, listener: VideoRendererEventListener?,
                      private val dvAsHevc: Boolean) :
    MediaCodecVideoRenderer(context, androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory { cfg ->
        val a = androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory(context).createAdapter(cfg)
        if (cfg.format.label == FOLD_LABEL) SortedCodec(a, 2 * foldReorder) else a
    }, selector, joiningMs, fallback, handler, listener, 50) {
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
    // a folded 3D track sends three pictures for each frame of the film (left, a copy that isn't shown, right): the decoder is told so
    override fun getMediaFormat(format: Format, codecMimeType: String, codecMaxValues: CodecMaxValues, codecOperatingRate: Float, deviceNeedsNoPostProcessWorkaround: Boolean, tunnelingAudioSessionId: Int): android.media.MediaFormat =
        super.getMediaFormat(format, codecMimeType, codecMaxValues, codecOperatingRate, deviceNeedsNoPostProcessWorkaround, tunnelingAudioSessionId).also {
            if (format.label == FOLD_LABEL) it.setFloat(android.media.MediaFormat.KEY_FRAME_RATE, (if (format.frameRate > 1f) format.frameRate else 24f) * 3f)
        }
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        DvTap.flush()
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
    }
    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        super.onQueueInputBuffer(buffer)
        if (!buffer.isEndOfStream) buffer.data?.let { DvTap.scan(it, buffer.timeUs - streamOffsetUs, buffer.isKeyFrame) }   // same clock as the frame listener
    }
}
