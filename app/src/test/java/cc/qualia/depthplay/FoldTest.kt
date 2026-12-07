package cc.qualia.depthplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * [Fold] against the reference script it was ported from (which was itself checked bit for bit against FFmpeg's MV-HEVC
 * decoder). Needs two files that aren't in the repository, so it only runs where they are:
 * MVFOLD_SRC an MV-HEVC elementary stream (Annex B), MVFOLD_REF the same stream folded by the script.
 */
class FoldTest {
    @Test fun sameBytesAsTheReference() {
        val src = System.getenv("MVFOLD_SRC")?.let { File(it) }; val ref = System.getenv("MVFOLD_REF")?.let { File(it) }
        assumeTrue(src != null && ref != null && src.exists() && ref.exists())
        val d = src!!.readBytes()
        // access units: a new one starts at a parameter set, AUD or prefix SEI, or at a base layer picture's first slice, once the current one holds a picture
        val starts = ArrayList<Int>(); var i = 0
        while (i + 3 < d.size) { if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) { starts.add(i); i += 3 } else i++ }
        val units = ArrayList<ByteArray>(); var unitAt = 0; var hasVcl = false
        for (s in starts) {
            val t = (d[s + 3].toInt() shr 1) and 63; val layer = ((d[s + 3].toInt() and 1) shl 5) or ((d[s + 4].toInt() and 0xff) shr 3)
            val begins = t in 32..35 || t == 39 || (t < 32 && layer == 0 && (d[s + 5].toInt() and 0x80) != 0)
            if (hasVcl && begins) { units.add(d.copyOfRange(unitAt, s)); unitAt = s; hasVcl = false }
            if (t < 32) hasVcl = true
        }
        units.add(d.copyOfRange(unitAt, d.size))
        val f = Fold(); val out = ByteArrayOutputStream(); var pics = 0
        for (u in units) for (p in f.fold(u, u.size)) { out.write(p.data); pics++ }
        val want = ref!!.readBytes(); val got = out.toByteArray()
        println("fold test: ${units.size} access units -> $pics pictures, ${got.size} bytes (reference ${want.size}), matrix ${f.matrix}, ${f.width}x${f.height}")
        assertEquals(want.size, got.size)
        assertArrayEquals(want, got)
        assertEquals(0L, f.motionFromLeft)
    }
}
