package cc.qualia.depthplay

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.DataReader
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * An MV-HEVC clip (made with macOS's MV-HEVC encoder, like an iPhone spatial video) read by Media3's own MP4 parser: as
 * made, with its stereo view flags blanked (the way some 3D files come), and blanked but read through [StereoFixDataSource].
 */
class ThreeDTest {
    companion object {
        /** Media3 asks android.os.Build whether it runs in a test; on the desktop that field is empty, so give it one. */
        @JvmStatic @org.junit.BeforeClass fun fakeBuild() {
            val f = android.os.Build::class.java.getField("FINGERPRINT")
            val uc = Class.forName("sun.misc.Unsafe")
            val u = uc.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val base = uc.getMethod("staticFieldBase", java.lang.reflect.Field::class.java).invoke(u, f)
            val off = uc.getMethod("staticFieldOffset", java.lang.reflect.Field::class.java).invoke(u, f) as Long
            uc.getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java).invoke(u, base, off, "robolectric")
        }
    }

    private val clip: ByteArray = javaClass.classLoader!!.getResourceAsStream("mvhevc-640x360.mov")!!.readBytes()

    /** The flags byte of the 'stri' box inside 'eyes'. */
    private fun striFlagsAt(d: ByteArray): Int {
        for (i in 0 until d.size - 12) if (String(d, i, 4, Charsets.ISO_8859_1) == "eyes" && String(d, i + 8, 4, Charsets.ISO_8859_1) == "stri") return i + 16
        error("no eyes/stri in the clip")
    }

    /** Hands the bytes out in small pieces, so boxes fall across reads. */
    private class Bytes(private val d: ByteArray, private val piece: Int) : DataSource {
        private var p = 0
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long = d.size.toLong()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (p >= d.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, piece, d.size - p); System.arraycopy(d, p, buffer, offset, n); p += n; return n
        }
        override fun getUri() = null
        override fun close() {}
    }

    /** The video format Media3's MP4 parser reports for [d], read through [reader]. */
    private fun videoFormat(d: ByteArray, reader: DataReader): Format? {
        var found: Format? = null
        val out = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                override fun format(format: Format) { if (type == C.TRACK_TYPE_VIDEO) found = format }
                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int = input.read(ByteArray(length), 0, length)
                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
            }
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }
        val e: Extractor = Mp4Extractor(androidx.media3.extractor.text.SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES_H265.inv() and 0)
        e.init(out)
        var input = DefaultExtractorInput(reader, 0, d.size.toLong())
        val pos = PositionHolder()
        repeat(10_000) {
            if (found != null) return found
            when (e.read(input, pos)) {
                Extractor.RESULT_END_OF_INPUT -> return found
                Extractor.RESULT_SEEK -> {
                    // the parser wants to go elsewhere in the file: start reading from there
                    val at = pos.position.toInt()
                    input = DefaultExtractorInput(Bytes(d.copyOfRange(at, d.size), 4096), at.toLong(), d.size.toLong())
                }
            }
        }
        return found
    }

    @Test fun asMadeItIsMvHevc() {
        assertEquals(3, clip[striFlagsAt(clip)].toInt())
        assertEquals(MimeTypes.VIDEO_MV_HEVC, videoFormat(clip, Bytes(clip, 4096))?.sampleMimeType)
    }

    @Test fun blankFlagsAreRefusedWithoutTheFix() {
        val broken = clip.copyOf().also { it[striFlagsAt(it)] = 0 }
        try { videoFormat(broken, Bytes(broken, 4096)); fail("expected Media3 to refuse it") }
        catch (e: ParserException) { assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("both eye views")) }
    }

    @Test fun blankFlagsPlayWithTheFix() {
        val broken = clip.copyOf().also { it[striFlagsAt(it)] = 0 }
        // pieces of 7 bytes: the boxes and the flags byte fall across reads
        for (piece in listOf(4096, 7)) {
            val f = videoFormat(broken, StereoFixDataSource(Bytes(broken, piece)))
            assertEquals("piece $piece", MimeTypes.VIDEO_MV_HEVC, f?.sampleMimeType)
        }
    }

    @Test fun dolbyVision3dReadsAsMvHevc() {
        val dv20 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvh1.20.06").build()
        assertEquals(MimeTypes.VIDEO_MV_HEVC, ThreeDExtractors.fix(dv20, dvDecoder = false).sampleMimeType)
        val dv8 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvh1.08.06").build()
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, ThreeDExtractors.fix(dv8, dvDecoder = false).sampleMimeType)
        // a device whose own Dolby Vision decoder takes profile 20 gets the track as Dolby Vision, colours and all
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, ThreeDExtractors.fix(dv20, dvDecoder = true).sampleMimeType)
    }
}
