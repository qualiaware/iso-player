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

/** Dolby and DTS audio in video files, decoded by the bundled FFmpeg because the headset can't. Output is 16-bit stereo. */
class FfDecoder(private val codec: String, format: Format) :
    SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(@Suppress("UNCHECKED_CAST") (arrayOfNulls<DecoderInputBuffer>(16) as Array<DecoderInputBuffer>), @Suppress("UNCHECKED_CAST") (arrayOfNulls<SimpleDecoderOutputBuffer>(16) as Array<SimpleDecoderOutputBuffer>)) {
    private var h = Native.ffaCreate(codec)
    var rate = format.sampleRate.takeIf { it > 0 } ?: 48000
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
        if (n == 0) output.shouldBeSkipped = true
        out.position(0); out.limit(n)
        return null
    }

    override fun release() { super.release(); val x = h; h = 0; if (x != 0L) Native.ffaRelease(x) }

    companion object { const val OUT_BYTES = 768 * 1024 }
}

class FfAudioRenderer(handler: Handler?, listener: AudioRendererEventListener?, sink: AudioSink) : DecoderAudioRenderer<FfDecoder>(handler, listener, sink) {
    override fun getName() = "FfAudioRenderer"

    private fun codecOf(f: Format): String? = when (f.sampleMimeType) {
        MimeTypes.AUDIO_AC3 -> "ac3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X -> "dca"
        MimeTypes.AUDIO_TRUEHD -> "truehd"
        else -> null
    }

    override fun supportsFormatInternal(format: Format): Int = if (codecOf(format) == null) C.FORMAT_UNSUPPORTED_TYPE else C.FORMAT_HANDLED
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): FfDecoder = FfDecoder(codecOf(format) ?: throw DecoderException("unsupported"), format)
    override fun getOutputFormat(decoder: FfDecoder): Format =
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setChannelCount(2).setSampleRate(decoder.rate).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
}

/** The usual renderers, with the software audio decoder as the fallback after the system's own. */
class PlayerRenderers(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
                                     audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>) {
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
        out.add(FfAudioRenderer(eventHandler, eventListener, audioSink))
    }
}
