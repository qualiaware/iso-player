package cc.qualia.depthplay

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.pow

/**
 * Library thumbnails for Dolby Vision profile 5 files. The system's frame grabber shows them purple and green (it
 * decodes the picture but knows nothing of the RPU), so here one keyframe is decoded to raw 10-bit Y'CbCr and put
 * through the same maths as the player's shader (DoviGl), on the CPU, at thumbnail size.
 */
object DoviThumb {
    /** True when [ex]'s video track is Dolby Vision profile 5. */
    fun isProfile5(ex: MediaExtractor): Boolean = videoTrack(ex)?.let { (_, f) -> dvProfile(f) == 5 } ?: false

    private fun videoTrack(ex: MediaExtractor): Pair<Int, MediaFormat>? =
        (0 until ex.trackCount).map { it to ex.getTrackFormat(it) }.firstOrNull { (_, f) -> f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }

    private fun dvProfile(f: MediaFormat): Int? {
        if (f.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) return null
        val v = try { f.getInteger(MediaFormat.KEY_PROFILE) } catch (e: Exception) { return null }
        return if (v > 0 && v and (v - 1) == 0) Integer.numberOfTrailingZeros(v) else null
    }

    /** A frame from near [atUs], [outW] pixels wide, or null when this isn't a profile 5 file or decoding fails. */
    fun frame(ex: MediaExtractor, atUs: Long, outW: Int): Bitmap? {
        val (track, fmt) = videoTrack(ex) ?: return null
        if (dvProfile(fmt) != 5) return null
        ex.selectTrack(track)
        val buf = ByteBuffer.allocate(fmt.getIntOrNull(MediaFormat.KEY_MAX_INPUT_SIZE)?.coerceAtLeast(1 shl 20) ?: (8 shl 20))
        // the parameter sets may only be in the very first sample (this file's sample entry carries none)
        ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val first = ByteArray(ex.readSampleData(buf, 0).coerceAtLeast(0)).also { buf.position(0); buf.get(it) }
        val params = nals(first).filter { (t, _, _) -> t in 32..34 }.fold(ByteArray(0)) { acc, (_, s, e) -> acc + START + first.copyOfRange(s, e) }
        ex.seekTo(atUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val n = ex.readSampleData(buf, 0); if (n <= 0) return null
        val sample = ByteArray(n).also { buf.position(0); buf.get(it) }
        val ptsUs = ex.sampleTime
        val rpu = nals(sample).firstOrNull { (t, _, _) -> t == 62 }?.let { (_, s, e) -> try { DoviRpu.Parser().parse(sample, s, e) } catch (t: Throwable) { null } } ?: return null
        val annexB = nals(sample).fold(ByteArray(0)) { acc, (_, s, e) -> acc + START + sample.copyOfRange(s, e) }
        val w = fmt.getInteger(MediaFormat.KEY_WIDTH); val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        try {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            codec.configure(f, null, null, 0); codec.start()
            val data = params + annexB
            var queued = false; var eos = false
            val info = MediaCodec.BufferInfo()
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 4000) {
                if (!eos) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        if (!queued) { codec.getInputBuffer(i)!!.apply { clear(); put(data) }; codec.queueInputBuffer(i, 0, data.size, ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME); queued = true }
                        else { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    val img = codec.getOutputImage(o)
                    val bmp = img?.let { convert(it, rpu, outW) }
                    img?.close(); codec.releaseOutputBuffer(o, false)
                    if (bmp != null || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return bmp
                }
            }
            return null
        } catch (t: Throwable) { Log.i("isoplayer", "dv thumb: $t"); return null }
        finally { try { codec.stop() } catch (e: Exception) { }; codec.release() }
    }

    private val START = byteArrayOf(0, 0, 0, 1)

    /** The NAL units of a sample, Annex B or 4-byte length prefixed: (type, start, end) with the header included. */
    private fun nals(b: ByteArray): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        val annexB = b.size > 4 && b[0].toInt() == 0 && b[1].toInt() == 0 && (b[2].toInt() == 1 || (b[2].toInt() == 0 && b[3].toInt() == 1))
        if (annexB) {
            var i = 0; var st = -1
            while (i + 2 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                    if (st >= 0) { var e = i; if (e > st && b[e - 1].toInt() == 0) e--; out.add(Triple((b[st].toInt() shr 1) and 0x3f, st, e)) }
                    i += 3; st = i
                } else i++
            }
            if (st >= 0 && st < b.size) out.add(Triple((b[st].toInt() shr 1) and 0x3f, st, b.size))
        } else {
            var i = 0
            while (i + 4 <= b.size) {
                val n = ((b[i].toInt() and 0xff) shl 24) or ((b[i + 1].toInt() and 0xff) shl 16) or ((b[i + 2].toInt() and 0xff) shl 8) or (b[i + 3].toInt() and 0xff)
                if (n <= 0 || i + 4 + n > b.size) break
                out.add(Triple((b[i + 4].toInt() shr 1) and 0x3f, i + 4, i + 4 + n)); i += 4 + n
            }
        }
        return out
    }

    private fun convert(img: android.media.Image, rpu: DoviRpu, outW: Int): Bitmap? {
        val p = img.planes; if (p.size < 3) return null
        val w = img.width; val h = img.height
        // 10-bit output comes as P010 (16-bit samples, value in the top 10 bits); 8-bit as plain bytes
        val wide = img.format == ImageFormat.YCBCR_P010 || p[0].pixelStride >= 2
        fun sample(pl: android.media.Image.Plane, x: Int, y: Int): Double {
            val bb = pl.buffer; val at = y * pl.rowStride + x * pl.pixelStride
            return if (wide) (((bb.get(at).toInt() and 0xff) or ((bb.get(at + 1).toInt() and 0xff) shl 8)) ushr 6) / 1023.0
            else (bb.get(at).toInt() and 0xff) / 255.0
        }
        val outH = (h.toLong() * outW / w).toInt().coerceAtLeast(1)
        val cpu = DoviCpu(rpu)
        val px = IntArray(outW * outH)
        for (oy in 0 until outH) {
            val y = ((oy + 0.5) * h / outH).toInt().coerceIn(0, h - 1)
            for (ox in 0 until outW) {
                val x = ((ox + 0.5) * w / outW).toInt().coerceIn(0, w - 1)
                px[oy * outW + ox] = cpu.argb(sample(p[0], x, y), sample(p[1], x / 2, y / 2), sample(p[2], x / 2, y / 2))
            }
        }
        return Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private fun MediaFormat.getIntOrNull(k: String): Int? = try { if (containsKey(k)) getInteger(k) else null } catch (e: Exception) { null }
}

/** DoviGl's per-pixel maths on the CPU (for thumbnails): reshaping, IPT-PQ-c2 -> BT.2020, tone mapping, output. */
class DoviCpu(private val r: DoviRpu) {
    private val dm = r.dm
    private val ycc = dm?.yccToRgb ?: doubleArrayOf(1.0, 0.0975, 0.2052, 1.0, -0.1139, 0.1332, 1.0, 0.0326, -0.6769)
    private val off = dm?.yccOffset ?: doubleArrayOf(0.0, 0.5, 0.5)
    private val lms = dm?.rgbToLms ?: doubleArrayOf(1.0425, -0.0213, -0.0213, -0.0213, 1.0425, -0.0213, -0.0213, -0.0213, 1.0425)
    // thumbnails are ordinary sRGB pictures: BT.709 and the standard white, whatever the player is set to
    private val out = DoviGl.mul(HdrOut.fromBt2020(false), DoviGl.LMS_TO_2020)
    private val scale = (1 shl r.blBits) - 1.0
    private val smin = (if ((dm?.l1Max ?: 0) > 0) dm!!.l1Min else 0) / 4095.0
    private val smax = (if ((dm?.l1Max ?: 0) > 0) dm!!.l1Max else dm?.sourceMaxPq?.takeIf { it > 0 } ?: 3079) / 4095.0
    private val tmax = DoviGl.pqOetf(203 / 10000.0)
    private val gain = 10000.0 / 203

    private fun reshape(c: Int, s3: DoubleArray): Double {
        val pv = r.pivots[c]
        val s = s3[c].coerceIn(pv[0] / scale, pv[pv.size - 1] / scale)
        var p = 0
        for (k in 1 until pv.size - 1) if (s >= pv[k] / scale) p = k
        val v = if (r.method[c][p] == 0) r.poly[c][p].let { it[0] + s * (it[1] + s * it[2]) } else {
            val t = doubleArrayOf(s3[0], s3[1], s3[2], s3[0] * s3[1], s3[0] * s3[2], s3[1] * s3[2], s3[0] * s3[1] * s3[2])
            var acc = r.mmrConst[c][p]
            for (o in 0 until r.mmrOrder[c][p]) for (j in 0..6) acc += r.mmr[c][p][o * 7 + j] * t[j].pow(o + 1)
            acc
        }
        return v.coerceIn(0.0, 1.0)
    }

    private fun tone(x: Double): Double {
        if (x < smin) return x
        val maxl = (tmax - smin) / (smax - smin); val ks = 2 * maxl - 1
        var e = (x.coerceAtMost(smax) - smin) / (smax - smin)
        if (ks < 1 && e > ks) {
            val tb = (e - ks) / (1 - ks); val tb2 = tb * tb; val tb3 = tb2 * tb
            e = (2 * tb3 - 3 * tb2 + 1) * ks + (tb3 - 2 * tb2 + tb) * (1 - ks) + (-2 * tb3 + 3 * tb2) * maxl
        }
        return e * (smax - smin) + smin
    }

    fun argb(y: Double, u: Double, v: Double): Int {
        val sig = doubleArrayOf(y, u, v)
        val a = doubleArrayOf(reshape(0, sig) - off[0], reshape(1, sig) - off[1], reshape(2, sig) - off[2])
        val lp = DoubleArray(3) { i -> ycc[i * 3] * a[0] + ycc[i * 3 + 1] * a[1] + ycc[i * 3 + 2] * a[2] }
        val ll = DoubleArray(3) { DoviGl.pqEotf(lp[it]) }
        var l = DoubleArray(3) { i -> lms[i * 3] * ll[0] + lms[i * 3 + 1] * ll[1] + lms[i * 3 + 2] * ll[2] }
        if (smax > tmax) {
            val q = DoubleArray(3) { DoviGl.pqOetf(l[it]) }
            val i0 = 0.4 * q[0] + 0.4 * q[1] + 0.2 * q[2]
            var pp = 4.455 * q[0] - 4.851 * q[1] + 0.396 * q[2]
            var tt = 0.8056 * q[0] + 0.3572 * q[1] - 1.1628 * q[2]
            val i1 = tone(i0)
            val h0 = ((i0 - 6) * i0 + 9) * i0; val h1 = ((i1 - 6) * i1 + 9) * i1
            val k = minOf(if (i1 > 1e-6) i0 / i1 else 1.0, if (h0 > 1e-9) h1 / h0 else 1.0)
            pp *= k; tt *= k
            // IPT -> L'M'S' (inverse of the matrix above)
            val lq = doubleArrayOf(i1 + 0.097569 * pp + 0.205226 * tt, i1 - 0.113876 * pp + 0.133217 * tt, i1 + 0.032615 * pp - 0.676887 * tt)
            l = DoubleArray(3) { DoviGl.pqEotf(lq[it]) }
        }
        var rgb = 0
        for (i in 0..2) {
            val c = ((out[i * 3] * l[0] + out[i * 3 + 1] * l[1] + out[i * 3 + 2] * l[2]) * gain).coerceIn(0.0, 1.0).pow(1 / 2.4)
            rgb = (rgb shl 8) or (c * 255 + 0.5).toInt().coerceIn(0, 255)
        }
        return (0xff shl 24) or rgb
    }
}
