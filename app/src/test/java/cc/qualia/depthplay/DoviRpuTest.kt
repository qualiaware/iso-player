package cc.qualia.depthplay

import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * Reads every RPU in the Annex B .hevc files in $DOVI_DIR and writes what it found to $DOVI_DIR/<name>.kt.txt, in the
 * same terms ffprobe -show_frames prints, so the two can be compared. Skipped when DOVI_DIR isn't set.
 */
class DoviRpuTest {
    /** The first RPU of a clip as JSON, for checking the colour maths outside the app. */
    private fun json(r: DoviRpu): String {
        val sc = (1 shl r.blBits) - 1.0
        fun arr(d: DoubleArray) = d.joinToString(",", "[", "]")
        val comps = (0..2).joinToString(",", "[", "]") { c ->
            val pieces = (0 until r.pivots[c].size - 1).joinToString(",", "[", "]") { i ->
                "{\"method\":${r.method[c][i]},\"poly\":${arr(r.poly[c][i])},\"mmrOrder\":${r.mmrOrder[c][i]},\"mmrConst\":${r.mmrConst[c][i]},\"mmr\":${arr(r.mmr[c][i])}}"
            }
            "{\"pivots\":${r.pivots[c].joinToString(",", "[", "]") { (it / sc).toString() }},\"pieces\":$pieces}"
        }
        val d = r.dm!!
        return "{\"comps\":$comps,\"ycc\":${arr(d.yccToRgb)},\"off\":${arr(d.yccOffset)},\"lms\":${arr(d.rgbToLms)},\"l1\":[${d.l1Min},${d.l1Avg},${d.l1Max}],\"srcMax\":${d.sourceMaxPq}}"
    }

    @Test fun parseClips() {
        val dir = System.getenv("DOVI_DIR")?.let(::File)
        Assume.assumeTrue(dir != null && dir.isDirectory)
        for (f in dir!!.listFiles { x -> x.name.endsWith(".hevc") }!!.sorted()) {
            val b = f.readBytes(); val p = DoviRpu.Parser(); val out = StringBuilder()
            var n = 0; var crc = 0; var fail = 0
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 2 < b.size) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts.add(i + 3); i += 3 } else i++ }
            for ((k, s) in starts.withIndex()) {
                if ((b[s].toInt() shr 1) and 0x3f != 62) continue
                var e = if (k + 1 < starts.size) starts[k + 1] - 3 else b.size
                if (e > s && b[e - 1].toInt() == 0) e--
                try {
                    val r = p.parse(b, s, e); n++; if (r.crcOk) crc++
                    if (n == 1) File(dir, f.name + ".rpu.json").writeText(json(r))
                    for (c in 0..2) {
                        out.append("pivots=").append(r.pivots[c].joinToString(" ")).append('\n')
                        for (j in r.method[c].indices) out.append("poly_coef=").append(r.rawPoly[c][j].joinToString(" ")).append('\n')
                    }
                    r.dm?.let { d ->
                        out.append("ycc_to_rgb_matrix=").append(d.rawYcc.joinToString(" ") { "$it/8192" }).append('\n')
                        out.append("ycc_to_rgb_offset=").append(d.rawOffset.joinToString(" ") { "$it/268435456" }).append('\n')
                        out.append("rgb_to_lms_matrix=").append(d.rawLms.joinToString(" ") { "$it/16384" }).append('\n')
                        out.append("source_min_pq=${d.sourceMinPq}\nsource_max_pq=${d.sourceMaxPq}\n")
                        out.append("L1 min/avg/max=${d.l1Min} ${d.l1Avg} ${d.l1Max} L6=${d.l6MaxLum} ${d.l6MinLum} ${d.maxCll} ${d.maxFall}\n")
                    }
                } catch (t: Throwable) { fail++; out.append("FAIL $t\n") }
            }
            File(dir, f.name + ".kt.txt").writeText(out.toString())
            println("${f.name}: $n RPUs, CRC ok $crc, failed $fail")
        }
    }
}
