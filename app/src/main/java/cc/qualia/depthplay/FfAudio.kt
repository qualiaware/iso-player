package cc.qualia.depthplay

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/** Dolby and DTS audio in video files, decoded by the bundled FFmpeg because the headset can't. Output is 16-bit stereo, or
 *  5.1 / 7.1 when [maxChannels] allows it (the system's spatializer turns that into 3D sound). */
class FfDecoder(private val codec: String, format: Format, maxChannels: Int = 2) :
    SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(@Suppress("UNCHECKED_CAST") (arrayOfNulls<DecoderInputBuffer>(16) as Array<DecoderInputBuffer>), @Suppress("UNCHECKED_CAST") (arrayOfNulls<SimpleDecoderOutputBuffer>(16) as Array<SimpleDecoderOutputBuffer>)) {
    private var h = Native.ffaCreate(codec, maxChannels)
    var rate = format.sampleRate.takeIf { it > 0 } ?: 48000
        private set
    var channels = 2
        private set

    init {
        if (h == 0L) throw DecoderException("no decoder for $codec")
        setInitialInputBufferSize(format.maxInputSize.takeIf { it > 0 } ?: 96 * 1024)
    }

    override fun getName() = "ffmpeg-$codec"
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer() = SimpleDecoderOutputBuffer { releaseOutputBuffer(it) }
    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("Unexpected decode error", error)

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): DecoderException? {
        if (reset) Native.ffaReset(h)
        val data = input.data ?: return null
        val out = output.init(input.timeUs, OUT_BYTES)
        val n = Native.ffaDecode(h, data, data.position(), data.remaining(), out)
        if (n < 0) return DecoderException("decode failed")
        Native.ffaRate(h).let { if (it > 0) rate = it }
        channels = Native.ffaChannels(h)
        if (n == 0) output.shouldBeSkipped = true
        out.position(0); out.limit(n)
        return null
    }

    override fun release() { super.release(); val x = h; h = 0; if (x != 0L) Native.ffaRelease(x) }

    companion object { const val OUT_BYTES = 768 * 1024 }
}

class FfAudioRenderer(handler: Handler?, listener: AudioRendererEventListener?, sink: AudioSink, private val maxChannels: () -> Int = { 2 }) : DecoderAudioRenderer<FfDecoder>(handler, listener, sink) {
    override fun getName() = "FfAudioRenderer"

    private fun codecOf(f: Format): String? = when (f.sampleMimeType) {
        MimeTypes.AUDIO_AC3 -> "ac3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X -> "dca"
        MimeTypes.AUDIO_TRUEHD -> "truehd"
        else -> null
    }

    override fun supportsFormatInternal(format: Format): Int = if (codecOf(format) == null) C.FORMAT_UNSUPPORTED_TYPE else C.FORMAT_HANDLED
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): FfDecoder = FfDecoder(codecOf(format) ?: throw DecoderException("unsupported"), format, maxChannels())
    override fun getOutputFormat(decoder: FfDecoder): Format =
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setChannelCount(decoder.channels).setSampleRate(decoder.rate).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
}

/**
 * The app's own decoder goes first for Dolby and DTS, so those are always mixed down to stereo properly (dialogue included)
 * whatever the device's decoders would have done. Everything else is decoded by the system, and anything with more than
 * two channels is mixed down before it reaches the speakers.
 */
/**
 * [surround]: surround tracks go out as surround (5.1 / 7.1) for the system's spatializer to turn into 3D sound, instead of
 * being mixed down to stereo here.
 */
class PlayerRenderers(context: Context, surround: Boolean = false) : DefaultRenderersFactory(context) {
    /** Can change while playing; takes effect when the audio track is next opened (the player reopens it to switch). */
    @Volatile var surround = surround
        set(v) { field = v; mixer?.let { setMix(it, v) } }
    private var mixer: androidx.media3.common.audio.ChannelMixingAudioProcessor? = null
    /** Microseconds the sound is held back against the picture (+) or brought forward (-), for wireless headphones. The
     *  sound's clock drives the picture, so shifting what it reports moves the picture against the sound instead. */
    @Volatile var audioDelayUs = 0L

    init {
        // Dolby Vision files carry an HDR10 (or SDR) base layer that any HEVC decoder can show. The system's Dolby Vision
        // decoder doesn't take every profile (profile 7, the two-layer kind in Blu-ray remuxes, plays black), so the ordinary
        // HEVC decoders are offered after it: a file the Dolby Vision decoder can't do plays its base layer instead.
        setMediaCodecSelector { mime, secure, tunneling ->
            val l = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (mime != MimeTypes.VIDEO_DOLBY_VISION) l
            else l + MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265, secure, tunneling).filter { h -> l.none { it.name == h.name } }
        }
        setEnableDecoderFallback(true)
    }

    // The video renderer shows each sample to DvTap first, which takes out the Dolby Vision metadata (profile 5 only).
    override fun buildVideoRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
                                     eventHandler: Handler, eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>) {
        out.add(DvVideoRenderer(context, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener, false))
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
    }

    override fun buildAudioRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
                                     audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>) {
        out.add(FfAudioRenderer(eventHandler, eventListener, audioSink) { if (surround) 8 else 2 })
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
        val mix = androidx.media3.common.audio.ChannelMixingAudioProcessor()
        try { setMix(mix, surround) } catch (t: Throwable) { return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)!! }
        mixer = mix
        val sink = androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<androidx.media3.common.audio.AudioProcessor>(mix)).build()
        return object : androidx.media3.exoplayer.audio.ForwardingAudioSink(sink) {
            override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                val p = super.getCurrentPositionUs(sourceEnded)
                return if (p == AudioSink.CURRENT_POSITION_NOT_SET) p else (p - audioDelayUs).coerceAtLeast(0)
            }
        }
    }

    /** Surround: every channel goes out as it is, for the spatializer. Otherwise 3 to 8 channels are folded into stereo. */
    private fun setMix(mix: androidx.media3.common.audio.ChannelMixingAudioProcessor, surround: Boolean) {
        // Which speaker each channel is, in Android's order, for 1 to 8 channels: L R C LFE and the backs and sides.
        val c = 0.5f; val s = 0.5f; val m = 0.7f
        fun mat(n: Int, vararg rows: Pair<Float, Float>) = androidx.media3.common.audio.ChannelMixingMatrix(n, 2, rows.flatMap { listOf(it.first, it.second) }.toFloatArray())
        val l = m to 0f; val r = 0f to m; val ctr = c to c; val lfe = 0f to 0f; val bl = s to 0f; val br = 0f to s; val bc = s * 0.7f to s * 0.7f
        mix.putChannelMixingMatrix(mat(1, 1f to 1f))
        mix.putChannelMixingMatrix(mat(2, 1f to 0f, 0f to 1f))
        // only 5.1 and 7.1 go out as surround: other counts (3, 4, 5, 7) aren't layouts the audio output reliably opens
        // (an 8K VR file failed to open its sound that way), so those are always folded to stereo
        mix.putChannelMixingMatrix(mat(3, l, r, ctr))
        mix.putChannelMixingMatrix(mat(4, l, r, bl, br))
        mix.putChannelMixingMatrix(mat(5, l, r, ctr, bl, br))
        mix.putChannelMixingMatrix(if (surround) androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(6, 6) else mat(6, l, r, ctr, lfe, bl, br))
        mix.putChannelMixingMatrix(mat(7, l, r, ctr, lfe, bc, bl, br))
        mix.putChannelMixingMatrix(if (surround) androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(8, 8) else mat(8, l, r, ctr, lfe, bl, br, bl, br))
    }
}
