package cc.qualia.depthplay

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import java.util.Locale

/** What's inside a video file, read from its headers without playing it. */
class MediaInfo(
    val size: Long,
    val durationMs: Long,
    val video: String?,          // "HEVC · 3840×2160 · 23.976 fps"
    val hdr: String?,            // "Dolby Vision profile 8 (HDR10 compatible)", "HDR10", "HLG"
    val threeD: String?,         // "MV-HEVC (3D)" when the file says so
    val bitrate: Long,
    val audio: List<String>,     // "English · E-AC-3 Atmos · 5.1"
    val subs: List<String>,      // "English", "Spanish (forced)"
) {
    companion object {
        /** Reads a file's tracks. The descriptor must be seekable; it is closed afterwards. Null if nothing could be read. */
        fun read(pfd: ParcelFileDescriptor): MediaInfo? = pfd.use { fd ->
            val size = fd.statSize
            val ex = MediaExtractor()
            try {
                ex.setDataSource(fd.fileDescriptor)
                var video: String? = null; var hdr: String? = null; var threeD: String? = null; var dur = 0L
                val audio = ArrayList<String>(); val subs = ArrayList<String>()
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (f.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, f.getLong(MediaFormat.KEY_DURATION) / 1000)
                    when {
                        mime.startsWith("video/") -> {
                            if (video != null && mime != "video/dolby-vision") continue
                            val w = f.int(MediaFormat.KEY_WIDTH); val h = f.int(MediaFormat.KEY_HEIGHT)
                            val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) try { f.getFloat(MediaFormat.KEY_FRAME_RATE) } catch (e: Exception) { f.int(MediaFormat.KEY_FRAME_RATE).toFloat() } else 0f
                            val codec = if (mime == "video/dolby-vision") "HEVC" else codecName(mime)
                            video = listOfNotNull(codec, if (w > 0 && h > 0) "$w×$h" else null, if (fps > 1f) fmtFps(fps) + " fps" else null).joinToString(" · ")
                            val transfer = f.int(MediaFormat.KEY_COLOR_TRANSFER)
                            hdr = when {
                                mime == "video/dolby-vision" -> "Dolby Vision" + (dvProfile(f.int(MediaFormat.KEY_PROFILE))?.let { p -> " profile $p" + when (p) { 8 -> " (HDR10 compatible)"; 7 -> " (two layers, HDR10 compatible)"; 5 -> " (not HDR10 compatible)"; 4 -> " (SDR compatible)"; else -> "" } } ?: "")
                                transfer == MediaFormat.COLOR_TRANSFER_ST2084 -> hdr ?: "HDR10"
                                transfer == MediaFormat.COLOR_TRANSFER_HLG -> hdr ?: "HLG"
                                else -> hdr
                            }
                            if (mime.contains("mv-hevc", true)) threeD = "MV-HEVC (3D)"
                        }
                        mime.startsWith("audio/") -> {
                            val ch = f.int(MediaFormat.KEY_CHANNEL_COUNT)
                            audio.add(listOfNotNull(lang(f), codecName(mime), channels(ch)).joinToString(" · "))
                        }
                        mime.startsWith("text/") || mime.contains("subrip") || mime.contains("pgs") || mime.contains("vobsub") || mime.contains("x-ssa") ->
                            subs.add((lang(f) ?: "Unknown language") + (if (f.int(MediaFormat.KEY_IS_FORCED_SUBTITLE) == 1) " (forced)" else ""))
                    }
                }
                var bitrate = 0L
                try {
                    MediaMetadataRetriever().apply {
                        setDataSource(fd.fileDescriptor)
                        if (dur == 0L) dur = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        bitrate = extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
                        release()
                    }
                } catch (e: Exception) { }
                if (bitrate == 0L && dur > 0 && size > 0) bitrate = size * 8 * 1000 / dur
                MediaInfo(size, dur, video, hdr, threeD, bitrate, audio, subs)
            } catch (e: Exception) { null } finally { ex.release() }
        }

        private fun MediaFormat.int(k: String) = try { if (containsKey(k)) getInteger(k) else 0 } catch (e: Exception) { 0 }

        private fun lang(f: MediaFormat): String? = f.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }?.let {
            Locale.forLanguageTag(it).getDisplayLanguage(Locale.getDefault()).ifBlank { it }
        }

        private fun codecName(mime: String) = when (mime.lowercase()) {
            "video/avc" -> "H.264"; "video/hevc" -> "HEVC"; "video/av01" -> "AV1"; "video/x-vnd.on2.vp9" -> "VP9"; "video/mpeg2" -> "MPEG-2"
            "audio/ac3" -> "Dolby Digital"; "audio/eac3" -> "Dolby Digital Plus"; "audio/eac3-joc" -> "Dolby Digital Plus Atmos"; "audio/true-hd" -> "TrueHD"
            "audio/vnd.dts" -> "DTS"; "audio/vnd.dts.hd" -> "DTS-HD"; "audio/mp4a-latm" -> "AAC"; "audio/opus" -> "Opus"; "audio/flac" -> "FLAC"
            "audio/mpeg" -> "MP3"; "audio/raw" -> "PCM"; "audio/vorbis" -> "Vorbis"
            else -> mime.substringAfter('/').uppercase()
        }

        private fun channels(n: Int) = when (n) { 0 -> null; 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n ch" }

        // MediaCodecInfo's Dolby Vision profile constants are powers of two, one bit per profile number
        private fun dvProfile(v: Int): Int? = if (v > 0 && v and (v - 1) == 0) Integer.numberOfTrailingZeros(v) else null

        private fun fmtFps(f: Float) = if (kotlin.math.abs(f - Math.round(f)) < 0.01f) Math.round(f).toString() else String.format(Locale.US, "%.3f", f)

        fun fmtSize(b: Long): String = when {
            b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / (1024.0 * 1024 * 1024))
            b >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", b / (1024.0 * 1024))
            else -> String.format(Locale.US, "%.0f KB", b / 1024.0)
        }
    }
}
