package cc.qualia.depthplay

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Subtitle files that sit next to a movie: SubRip (.srt), WebVTT (.vtt), SubStation (.ass, .ssa) and MicroDVD (.sub).
 * Each becomes a plain list of timed lines; styling is dropped apart from line breaks.
 */
object SubText {
    data class Cue(val start: Long, val end: Long, val text: String)

    val exts = listOf("srt", "vtt", "ass", "ssa", "sub")
    fun isSub(name: String) = name.substringAfterLast('.', "").lowercase() in exts

    /** Reads the text whatever it was saved as: UTF-8 or UTF-16 (with a marker), plain UTF-8, or else the usual Windows encoding. */
    fun decode(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) { String(b, Charset.forName("windows-1252")) }
    }

    /** Throws with a readable message for files it can't use (picture subtitles, empty files). */
    fun parse(bytes: ByteArray, name: String, fps: Double = 23.976): List<Cue> {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "sub" && bytes.take(4096).count { it.toInt() == 0 } > 8) throw IllegalArgumentException("This .sub holds pictures (VobSub). Only text subtitles can be loaded for now.")
        val t = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
        val cues = when {
            ext == "ass" || ext == "ssa" || t.contains("[Events]") -> ass(t)
            ext == "sub" || Regex("""^\s*\{\d+\}\{\d*\}""").containsMatchIn(t) -> microdvd(t, fps)
            else -> srt(t)      // .srt and .vtt share the same shape
        }
        if (cues.isEmpty()) throw IllegalArgumentException("No subtitle lines found in $name.")
        return cues.sortedBy { it.start }
    }

    private val timeRe = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[,.](\d{1,3})""")
    private fun ms(m: MatchResult): Long {
        val (h, mi, s, f) = m.destructured
        val frac = f.padEnd(3, '0').take(3).toLong()
        return ((h.ifEmpty { "0" }.toLong() * 60 + mi.toLong()) * 60 + s.toLong()) * 1000 + frac
    }

    private fun clean(s: String) = s.replace(Regex("""<[^>]*>"""), "").replace(Regex("""\{\\[^}]*\}"""), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trim()

    private fun srt(t: String): List<Cue> {
        val out = ArrayList<Cue>()
        val lines = t.split('\n')
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if ("-->" in l) {
                val times = timeRe.findAll(l).toList()
                if (times.size >= 2) {
                    val sb = StringBuilder(); i++
                    while (i < lines.size && lines[i].isNotBlank()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(lines[i]); i++ }
                    val text = clean(sb.toString())
                    if (text.isNotEmpty()) out.add(Cue(ms(times[0]), ms(times[1]), text))
                    continue
                }
            }
            i++
        }
        return out
    }

    private fun ass(t: String): List<Cue> {
        val out = ArrayList<Cue>()
        var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        val assTime = Regex("""(\d+):(\d{2}):(\d{2})[.:](\d{1,3})""")
        fun tms(s: String): Long? = assTime.find(s)?.let { val (h, m, sec, cs) = it.destructured; ((h.toLong() * 60 + m.toLong()) * 60 + sec.toLong()) * 1000 + (if (cs.length == 2) cs.toLong() * 10 else cs.padEnd(3, '0').take(3).toLong()) }
        for (raw in t.split('\n')) {
            val l = raw.trim()
            if (l.startsWith("[")) { inEvents = l.equals("[Events]", true); continue }
            if (!inEvents) continue
            if (l.startsWith("Format:", true)) { fields = l.substringAfter(':').split(',').map { it.trim().lowercase() }; continue }
            if (!l.startsWith("Dialogue:", true)) continue
            val parts = l.substringAfter(':').split(',', limit = fields.size)
            if (parts.size < fields.size) continue
            val start = tms(parts[fields.indexOf("start")]) ?: continue
            val end = tms(parts[fields.indexOf("end")]) ?: continue
            val text = parts[fields.indexOf("text").takeIf { it >= 0 } ?: (fields.size - 1)]
                .replace(Regex("""\{[^}]*\}"""), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim()
            if (text.isNotEmpty()) out.add(Cue(start, end, text))
        }
        return out
    }

    private fun microdvd(t: String, videoFps: Double): List<Cue> {
        val re = Regex("""^\{(\d+)\}\{(\d*)\}(.*)$""")
        val rows = t.split('\n').mapNotNull { re.find(it.trim()) }
        var fps = videoFps
        // many files say their own frame rate in a first line like {1}{1}23.976
        rows.firstOrNull()?.let { m -> m.groupValues[3].trim().toDoubleOrNull()?.takeIf { it in 10.0..120.0 }?.let { fps = it } }
        return rows.mapNotNull { m ->
            val text = m.groupValues[3].replace(Regex("""\{[^}]*\}"""), "").replace('|', '\n').trim()
            if (text.isEmpty() || text.toDoubleOrNull() != null) null
            else {
                val a = m.groupValues[1].toLong(); val b = m.groupValues[2].toLongOrNull() ?: (a + (fps * 3).toLong())
                Cue((a * 1000 / fps).toLong(), (b * 1000 / fps).toLong(), text)
            }
        }
    }

    /** All lines on screen at this moment, newest last. */
    fun at(cues: List<Cue>, pos: Long): String {
        if (cues.isEmpty()) return ""
        var lo = 0; var hi = cues.size
        while (lo < hi) { val mid = (lo + hi) / 2; if (cues[mid].start <= pos) lo = mid + 1 else hi = mid }
        val sb = StringBuilder()
        var i = lo - 1; var looked = 0
        // cues are sorted by start; the ones still showing are among the last few that started
        while (i >= 0 && looked < 12) {
            val c = cues[i]; if (pos < c.end) { if (sb.isNotEmpty()) sb.insert(0, '\n'); sb.insert(0, c.text) }
            i--; looked++
        }
        return sb.toString()
    }

    /** "Movie.en.forced.srt" next to "Movie.mkv" gives "en forced". */
    fun label(subName: String, videoName: String): String {
        val base = videoName.substringBeforeLast('.')
        val s = subName.substringBeforeLast('.')
        val extra = if (s.startsWith(base, true)) s.drop(base.length).trim('.', ' ', '_', '-') else s
        return (extra.replace('.', ' ').replace('_', ' ').ifBlank { "External" }) + " (" + subName.substringAfterLast('.').lowercase() + ")"
    }
}
