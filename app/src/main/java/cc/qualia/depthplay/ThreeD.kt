package cc.qualia.depthplay

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput

/**
 * MV-HEVC (3D) MP4s as some tools and services write them, made playable:
 *
 * - [StereoFixDataSource]: an MV-HEVC track carries a stereo view box ('eyes', inside 'vexu') whose 'stri' flags say which
 *   eye views are there. Some files leave those flags empty, and Media3 then refuses the whole file ("both eye views must
 *   be marked as available"). The flags are set to "left and right" as the file is read. Only that byte is touched, and
 *   only where an 'eyes' box holds a 'stri' box, within the first part of each read.
 * - [ThreeDExtractors]: a 3D track that also carries Dolby Vision (profile 20, the MV-HEVC kind) is reported by Media3 as
 *   plain Dolby Vision, which would play one eye. It's reported as MV-HEVC instead, so it plays in 3D.
 */
class StereoFixDataSource(private val inner: DataSource) : DataSource {
    private var pos = 0L
    private var scanned = 0L
    private val tail = ByteArray(15)          // the last bytes of the previous read, so a box split across reads is found
    private var tailLen = 0
    private var pendingAt = -1L               // a flag byte that lies in the next read

    override fun addTransferListener(transferListener: TransferListener) = inner.addTransferListener(transferListener)
    override fun open(dataSpec: DataSpec): Long {
        pos = dataSpec.position; scanned = 0; tailLen = 0; pendingAt = -1
        return inner.open(dataSpec)
    }
    override fun getUri(): Uri? = inner.uri
    override fun getResponseHeaders(): Map<String, List<String>> = inner.responseHeaders
    override fun close() = inner.close()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = inner.read(buffer, offset, length)
        if (n <= 0) return n
        if (scanned < SCAN_BYTES) fix(buffer, offset, n)
        pos += n; scanned += n
        return n
    }

    private fun byteAt(i: Int, buffer: ByteArray, offset: Int): Int =        // i counts from the start of tail+buffer
        (if (i < tailLen) tail[i] else buffer[offset + i - tailLen]).toInt() and 0xff

    private fun fix(buffer: ByteArray, offset: Int, n: Int) {
        val start = pos - tailLen                                           // file position of the first byte looked at
        if (pendingAt in pos until pos + n) { patch(buffer, offset + (pendingAt - pos).toInt()); pendingAt = -1 }
        val total = tailLen + n
        fun isAt(i: Int, a: Char, b: Char, c: Char, d: Char) = byteAt(i, buffer, offset) == a.code && byteAt(i + 1, buffer, offset) == b.code &&
            byteAt(i + 2, buffer, offset) == c.code && byteAt(i + 3, buffer, offset) == d.code
        // [size]'eyes' [size]'stri' [version, 3 bytes of flags] [eye view flags]: the flags byte is 8 bytes after 'stri'
        var i = 0
        while (i + 12 <= total) {
            if (byteAt(i, buffer, offset) == 'e'.code && isAt(i, 'e', 'y', 'e', 's') && isAt(i + 8, 's', 't', 'r', 'i')) {
                val flagAt = start + i + 16
                if (flagAt in pos until pos + n) patch(buffer, offset + (flagAt - pos).toInt()) else if (flagAt >= pos + n) pendingAt = flagAt
            }
            i++
        }
        // keep the end of this read for the next one
        val keep = minOf(tail.size, total)
        val merged = ByteArray(keep) { k -> byteAt(total - keep + k, buffer, offset).toByte() }
        merged.copyInto(tail); tailLen = keep
    }

    private fun patch(buffer: ByteArray, at: Int) {
        val b = buffer[at].toInt() and 0xff
        if (b and 0x03 != 0x03) {
            buffer[at] = (b or 0x03).toByte()
            Log.i("isoplayer", "3D file: stereo view flags 0x%02x read as 0x%02x (left and right)".format(b, b or 0x03))
        }
    }

    class Factory(private val inner: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = StereoFixDataSource(inner.createDataSource())
    }

    companion object {
        /** The movie box (with the stereo view box near its start) is read right after an open; past this, it's picture data. */
        const val SCAN_BYTES = 16L shl 20
    }
}

/**
 * The usual extractors, with a Dolby Vision MV-HEVC track reported as MV-HEVC, or, with [fold] and where the stream
 * allows it, folded into a plain HEVC stream ([Fold]) so the app's own renderer gets both eyes and can apply the
 * Dolby Vision colours. Only tracks whose base layer is IPT (the purple and green kind) are folded.
 */
class ThreeDExtractors(private val fold: Boolean = false) : ExtractorsFactory {
    private val inner = DefaultExtractorsFactory()
    override fun createExtractors(): Array<Extractor> = inner.createExtractors().map { wrap(it) }.toTypedArray()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        inner.createExtractors(uri, responseHeaders).map { wrap(it) }.toTypedArray()

    private fun wrap(e: Extractor): Extractor = object : Extractor {
        private var output: Output? = null
        override fun sniff(input: ExtractorInput) = e.sniff(input)
        override fun init(output: ExtractorOutput) { val o = Output(output, fold); this.output = o; e.init(o) }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = e.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) { output?.seek(); e.seek(position, timeUs) }
        override fun release() = e.release()
        override fun getUnderlyingImplementation(): Extractor = e.underlyingImplementation
    }

    private class Output(private val out: ExtractorOutput, private val fold: Boolean) : ExtractorOutput {
        private val tracks = ArrayList<Track>()
        override fun track(id: Int, type: Int): TrackOutput = Track(out.track(id, type), fold && type == C.TRACK_TYPE_VIDEO).also { tracks.add(it) }
        override fun endTracks() = out.endTracks()
        override fun seekMap(seekMap: SeekMap) = out.seekMap(seekMap)
        fun seek() { for (t in tracks) t.seek() }
    }

    private class Track(private val out: TrackOutput, private val mayFold: Boolean) : TrackOutput {
        private var folder: Fold? = null          // set while a track is being looked at, or is being folded
        private var pending: Format? = null       // a candidate's format, held back until its first sample shows whether it folds
        private var buf = ByteArray(1 shl 20); private var n = 0
        private var halfUs = 20_000L
        private var errors = 0

        override fun format(format: Format) {
            if (folder != null && pending == null) return          // already folding: the format was announced
            if (mayFold && pending == null && candidate(format)) {
                val f = Fold()
                try { for (csd in format.initializationData) f.addParams(csd) } catch (t: Throwable) { Log.i("isoplayer", "3D fold: header not usable ($t)"); out.format(fix(format)); return }
                folder = f; pending = format
                if (format.frameRate > 1f) halfUs = (500_000f / format.frameRate).toLong()
                try { if (f.ready()) decide(null, 0, 0L, 0, null) } catch (t: Throwable) { giveUp(t.toString()) }
                return
            }
            out.format(fix(format))
        }

        private fun giveUp(why: String) {
            Log.i("isoplayer", "3D fold: not folding this track ($why), the system plays it as MV-HEVC")
            val f = pending; pending = null; folder = null
            if (f != null) out.format(fix(f))
        }

        /** With the parameter sets known (from the header, or the first sample [s]): fold, or leave the track as it was. */
        private fun decide(s: ByteArray?, size: Int, timeUs: Long, flags: Int, crypto: TrackOutput.CryptoData?) {
            val f = folder ?: return; val fmt = pending ?: return
            val pics = if (s != null) try { f.fold(s, size) } catch (t: Throwable) { giveUp(t.toString()); pass(s, size, timeUs, flags, crypto); return } else null
            if (s != null && (pics.isNullOrEmpty() || !f.ready())) { giveUp("no pictures or parameter sets in the first sample"); pass(s, size, timeUs, flags, crypto); return }
            if (!f.ready()) return                                   // header alone wasn't enough: wait for the first sample
            if (f.matrix != 15) { giveUp("colour matrix ${f.matrix}, not IPT"); if (s != null) pass(s, size, timeUs, flags, crypto); return }
            pending = null
            foldReorder = f.reorder.coerceIn(0, 8)
            Log.i("isoplayer", "3D fold: Dolby Vision 3D track ${fmt.codecs} ${f.width}x${f.height} folded into plain HEVC (left, copy, right), B-frame depth ${f.reorder}")
            out.format(fmt.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).setInitializationData(listOf(f.header())).setLabel(FOLD_LABEL)
                .setStereoMode(Format.NO_VALUE).setMaxInputSize(if (fmt.maxInputSize > 0) fmt.maxInputSize + 8192 else Format.NO_VALUE).build())
            if (pics != null) emit(pics, timeUs, flags, crypto)
        }

        private fun pass(s: ByteArray, size: Int, timeUs: Long, flags: Int, crypto: TrackOutput.CryptoData?) {
            out.sampleData(ParsableByteArray(s, size), size); out.sampleMetadata(timeUs, flags, size, 0, crypto)
        }

        // left at the sample's time, right half a frame later: two pictures given the same moment would be released for the
        // same screen refresh, and the player skips the second of those. The time's last two bits say which picture it is.
        private fun emit(pics: List<Fold.Pic>, timeUs: Long, flags: Int, crypto: TrackOutput.CryptoData?) {
            val base = timeUs and 3L.inv()
            for (p in pics) {
                val t = when (p.kind) { 0 -> base; 1 -> base + 1; else -> ((base + halfUs) and 3L.inv()) + 2 }
                out.sampleData(ParsableByteArray(p.data), p.data.size)
                out.sampleMetadata(t, if (p.kind == 0) flags else flags and C.BUFFER_FLAG_KEY_FRAME.inv(), p.data.size, 0, crypto)
            }
        }

        private fun room(more: Int) { if (n + more > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + more)) }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            if (folder == null) return out.sampleData(input, length, allowEndOfInput, sampleDataPart)
            room(length)
            val r = input.read(buf, n, length)
            if (r == C.RESULT_END_OF_INPUT) { if (allowEndOfInput) return C.RESULT_END_OF_INPUT; throw java.io.EOFException() }
            n += r; return r
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (folder == null) { out.sampleData(data, length, sampleDataPart); return }
            room(length); data.readBytes(buf, n, length); n += length
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val f = folder
            if (f == null) { out.sampleMetadata(timeUs, flags, size, offset, cryptoData); return }
            val start = n - offset - size
            if (start < 0) { n = 0; return }
            val s = buf.copyOfRange(start, start + size)
            System.arraycopy(buf, n - offset, buf, 0, offset); n = offset
            if (pending != null) { decide(s, size, timeUs, flags, cryptoData); return }
            try { emit(f.fold(s, size), timeUs, flags, cryptoData) }
            catch (t: Throwable) { if (errors++ < 5) Log.i("isoplayer", "3D fold: a sample at ${timeUs / 1000} ms couldn't be folded and was left out ($t)") }
        }
        override fun durationUs(durationUs: Long) = out.durationUs(durationUs)
        fun seek() { n = 0; folder?.reset() }
    }

    companion object {
        /**
         * A Dolby Vision decoder on this device that takes profile 20 (3D). None does today (the Aura has no Dolby Vision
         * decoder at all); if a system update brings one, it does the colours itself, so the track is left as Dolby Vision.
         * Android's Dolby Vision profile constants are one bit per profile number.
         */
        val dvDecoderFor3d: Boolean by lazy {
            try {
                android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.orEmpty().any { ci ->
                    !ci.isEncoder && ci.supportedTypes.any { t -> t.equals(MimeTypes.VIDEO_DOLBY_VISION, true) &&
                        ci.getCapabilitiesForType(t).profileLevels.any { it.profile == 1 shl 20 } }
                }.also { if (it) Log.i("isoplayer", "3D file: this device has a Dolby Vision decoder for profile 20") }
            } catch (t: Throwable) { false }
        }

        /**
         * A track worth looking into for folding: Dolby Vision 3D as below, or any MV-HEVC track (a Dolby Vision 3D file's track
         * is often announced as plain MV-HEVC). Whether it is folded is settled by its first sample: only pictures in Dolby
         * Vision's own colours (IPT) are, so ordinary MV-HEVC and Apple's spatial videos go on to the system as before.
         */
        fun candidate(f: Format, dvDecoder: Boolean = dvDecoderFor3d): Boolean = f.sampleMimeType == MimeTypes.VIDEO_MV_HEVC || dvStereo(f, dvDecoder)

        /** Dolby Vision profile 20 (MV-HEVC), or a Dolby Vision track the file marks as stereo, with no decoder here that does it. */
        fun dvStereo(f: Format, dvDecoder: Boolean = dvDecoderFor3d): Boolean {
            if (f.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION || dvDecoder) return false
            val p20 = Regex("dv[a-z0-9]{2}\\.0?20\\b").containsMatchIn(f.codecs ?: "")
            val stereo = f.stereoMode == C.STEREO_MODE_INTERLEAVED_LEFT_PRIMARY || f.stereoMode == C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY
            return p20 || stereo
        }

        /** Such a track is read as MV-HEVC. */
        fun fix(f: Format, dvDecoder: Boolean = dvDecoderFor3d): Format {
            if (!dvStereo(f, dvDecoder)) return f
            Log.i("isoplayer", "3D file: Dolby Vision track ${f.codecs} (stereo mode ${f.stereoMode}) read as MV-HEVC")
            return f.buildUpon().setSampleMimeType(MimeTypes.VIDEO_MV_HEVC).setCodecs(null).build()
        }
    }
}
