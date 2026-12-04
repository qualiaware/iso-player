package cc.qualia.depthplay

/**
 * A Dolby Vision RPU (the metadata NAL, HEVC type 62), read far enough to undo profile 5's reshaping and colour
 * matrices. Written from the RPU syntax as libdovi (MIT) and FFmpeg's dovi_rpudec read it; nothing is copied from either.
 * Plain Kotlin with no Android imports, so it can be tested on a desktop JVM.
 */
class DoviRpu(
    /** Base layer bit depth (10 for profile 5). */
    val blBits: Int,
    /** Per component (Y, Cb, Cr): the pivots in base-layer code values, ascending, first and last included. */
    val pivots: Array<IntArray>,
    /** Per component and piece: 0 polynomial, 1 MMR. */
    val method: Array<IntArray>,
    /** Per component and piece: polynomial coefficients c0, c1, c2 (unused ones 0), already scaled to real numbers. */
    val poly: Array<Array<DoubleArray>>,
    /** Per component and piece: MMR order 1..3 (0 for polynomial pieces). */
    val mmrOrder: Array<IntArray>,
    val mmrConst: Array<DoubleArray>,
    /** Per component and piece: up to 3 orders x 7 terms (Y, Cb, Cr, YCb, YCr, CbCr, YCbCr), flattened. */
    val mmr: Array<Array<DoubleArray>>,
    val dm: Dm?,
    /** Raw fixed-point values as the RPU holds them, for checking against ffprobe. */
    val rawPoly: Array<Array<LongArray>>,
    val denom: Int,
    val crcOk: Boolean,
) {
    class Dm(
        val yccToRgb: DoubleArray, val yccOffset: DoubleArray, val rgbToLms: DoubleArray,
        val rawYcc: IntArray, val rawOffset: LongArray, val rawLms: IntArray,
        val sourceMinPq: Int, val sourceMaxPq: Int, val sceneRefresh: Int,
        /** Level 1: this scene's min, average and max, as 12-bit PQ codes; -1 when absent. */
        val l1Min: Int, val l1Avg: Int, val l1Max: Int,
        /** Level 6: mastering display max/min (cd/m², min in 0.0001), MaxCLL, MaxFALL; 0 when absent. */
        val l6MaxLum: Int, val l6MinLum: Int, val maxCll: Int, val maxFall: Int,
    )

    class Bad(msg: String) : Exception(msg)

    /** Remembers the mappings and DM data that later RPUs may refer back to ("use previous"). */
    class Parser {
        private val mappings = HashMap<Int, DoviRpu>()
        private var lastDm: Dm? = null
        private var last: DoviRpu? = null

        /** [nal] is the whole NAL unit, header included, still with its emulation prevention bytes. */
        fun parse(nal: ByteArray, from: Int = 0, to: Int = nal.size): DoviRpu {
            val d = unescape(nal, from + 2, to)
            if (d.isEmpty() || (d[0].toInt() and 0xff) != 0x19) throw Bad("no RPU prefix")
            // the RPU ends with a CRC-32 and a 0x80 byte; trailing zero bytes may follow
            var end = d.size
            while (end > 0 && d[end - 1].toInt() == 0) end--
            if (end < 6 || (d[end - 1].toInt() and 0xff) != 0x80) throw Bad("no RPU end byte")
            val crcAt = end - 5
            val crc = ((d[crcAt].toLong() and 0xff) shl 24) or ((d[crcAt + 1].toLong() and 0xff) shl 16) or ((d[crcAt + 2].toLong() and 0xff) shl 8) or (d[crcAt + 3].toLong() and 0xff)
            val crcOk = crc32(d, 1, crcAt) == crc
            val r = Bits(d, 1, crcAt)
            val rpuType = r.u(6); val rpuFormat = r.u(11)
            if (rpuType != 2) throw Bad("rpu type $rpuType")
            r.u(4); r.u(4)                                     // vdr_rpu_profile, vdr_rpu_level
            val prev = last
            var blBits = prev?.blBits ?: 10; var denom = prev?.denom ?: 23; var dataType = 0; var disableResidual = true
            if (r.flag()) {                                    // vdr_seq_info_present_flag
                r.flag()                                       // chroma_resampling_explicit_filter_flag
                dataType = r.u(2)
                if (dataType == 0) denom = r.ue() else denom = 32
                r.u(2); r.flag()                               // vdr_rpu_normalized_idc, bl_video_full_range_flag
                if (rpuFormat and 0x700 == 0) {
                    blBits = r.ue() + 8; r.ue(); r.ue()        // bl, el, vdr bit depths (minus 8)
                    r.flag(); r.u(3); r.flag()                 // spatial resampling, reserved, el spatial resampling
                    disableResidual = r.flag()
                }
            } else if (prev == null) throw Bad("no sequence info yet")
            if (dataType != 0) throw Bad("floating point coefficients")
            val dmPresent = r.flag()
            val base: DoviRpu
            if (r.flag()) {                                    // use_prev_vdr_rpu_flag
                val id = r.ue()
                base = mappings[id] ?: throw Bad("unknown previous RPU $id")
            } else {
                val id = r.ue()
                r.ue(); r.ue()                                 // mapping_color_space, mapping_chroma_format_idc
                val piv = Array(3) {
                    val n = r.ue() + 2
                    if (n > 9) throw Bad("$n pivots")
                    val p = IntArray(n); var acc = 0
                    for (i in 0 until n) { acc += r.u(blBits); p[i] = acc }
                    p
                }
                if (rpuFormat and 0x700 == 0 && !disableResidual) throw Bad("enhancement layer (not profile 5)")
                if (r.ue() != 0 || r.ue() != 0) throw Bad("partitions")
                val scale = 1.0 / (1L shl denom)
                fun coef(): Long { val i = r.se().toLong(); val f = r.u(denom).toLong(); return (i shl denom) + f }
                val method = Array(3) { IntArray(piv[it].size - 1) }
                val poly = Array(3) { c -> Array(piv[c].size - 1) { DoubleArray(3) } }
                val rawPoly = Array(3) { c -> Array(piv[c].size - 1) { LongArray(3) } }
                val mmrOrder = Array(3) { IntArray(piv[it].size - 1) }
                val mmrConst = Array(3) { DoubleArray(piv[it].size - 1) }
                val mmr = Array(3) { c -> Array(piv[c].size - 1) { DoubleArray(21) } }
                for (c in 0..2) for (i in 0 until piv[c].size - 1) {
                    val m = r.ue(); method[c][i] = m
                    when (m) {
                        0 -> {
                            val orderMinus1 = r.ue()
                            if (orderMinus1 > 1) throw Bad("poly order ${orderMinus1 + 1}")
                            if (orderMinus1 == 0 && r.flag()) throw Bad("linear interpolation")
                            for (k in 0..orderMinus1 + 1) { val v = coef(); rawPoly[c][i][k] = v; poly[c][i][k] = v * scale }
                        }
                        1 -> {
                            val order = r.u(2) + 1
                            if (order > 3) throw Bad("mmr order $order")
                            mmrOrder[c][i] = order
                            mmrConst[c][i] = coef() * scale
                            for (o in 0 until order) for (j in 0..6) mmr[c][i][o * 7 + j] = coef() * scale
                        }
                        else -> throw Bad("mapping method $m")
                    }
                }
                base = DoviRpu(blBits, piv, method, poly, mmrOrder, mmrConst, mmr, null, rawPoly, denom, true)
                mappings[id] = base
            }
            val dm = if (dmPresent) readDm(r, d, crcAt) else lastDm
            if (dm != null) lastDm = dm
            val out = DoviRpu(base.blBits, base.pivots, base.method, base.poly, base.mmrOrder, base.mmrConst, base.mmr, dm, base.rawPoly, base.denom, crcOk)
            last = out
            return out
        }

        private fun readDm(r: Bits, d: ByteArray, end: Int): Dm {
            r.ue(); r.ue()                                     // affected and current dm_metadata_id
            val refresh = r.ue()
            val rawYcc = IntArray(9) { r.s(16) }
            val rawOff = LongArray(3) { r.u32() }
            val rawLms = IntArray(9) { r.s(16) }
            r.u(16); r.u(16); r.u(16); r.u32()                 // signal_eotf and its parameters
            r.u(5); r.u(2); r.u(2); r.u(2)                     // signal bit depth, colour space, chroma format, full range
            val minPq = r.u(12); val maxPq = r.u(12); r.u(10)  // source min/max PQ, diagonal
            var l1 = intArrayOf(-1, -1, -1); val l6 = IntArray(4)
            // extension blocks: the CM v2.9 set, then (when there's room before the CRC) the CM v4.0 set
            for (set in 0..1) {
                if (set == 1 && end * 8 - r.pos < 8) break
                val n = r.ue()
                if (n == 0) continue
                r.align()
                repeat(n) {
                    val len = r.ue(); val level = r.u(8); val start = r.pos
                    when (level) {
                        1 -> { val mn = r.u(12); val mx = r.u(12); val av = r.u(12); l1 = intArrayOf(mn, av, mx) }   // stored min, max, avg
                        6 -> for (k in 0..3) l6[k] = r.u(16)
                    }
                    r.pos = start + len * 8
                }
            }
            return Dm(DoubleArray(9) { rawYcc[it] / 8192.0 }, DoubleArray(3) { rawOff[it] / 268435456.0 }, DoubleArray(9) { rawLms[it] / 16384.0 },
                rawYcc, rawOff, rawLms, minPq, maxPq, refresh, l1[0], l1[1], l1[2], l6[0], l6[1], l6[2], l6[3])
        }
    }

    private class Bits(val d: ByteArray, from: Int, val end: Int) {
        var pos = from * 8
        fun bit(): Int { if (pos >= end * 8) throw Bad("RPU ran out"); val b = (d[pos ushr 3].toInt() shr (7 - (pos and 7))) and 1; pos++; return b }
        fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bit() }; return v }
        fun u32(): Long { var v = 0L; repeat(32) { v = (v shl 1) or bit().toLong() }; return v }
        fun s(n: Int): Int { val v = u(n); return if (v and (1 shl (n - 1)) != 0) v - (1 shl n) else v }
        fun flag() = bit() == 1
        fun ue(): Int { var z = 0; while (bit() == 0) { z++; if (z > 31) throw Bad("bad exp-golomb") }; return ((1L shl z) - 1 + u(z)).toInt() }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
        fun align() { pos = (pos + 7) and 7.inv() }
    }

    companion object {
        /** Drops the 0x03 in every 00 00 03 (HEVC emulation prevention). */
        fun unescape(b: ByteArray, from: Int, to: Int): ByteArray {
            val out = ByteArray(to - from); var n = 0; var zeros = 0
            for (i in from until to) {
                val v = b[i].toInt() and 0xff
                if (zeros >= 2 && v == 3) { zeros = 0; continue }
                zeros = if (v == 0) zeros + 1 else 0
                out[n++] = b[i]
            }
            return out.copyOf(n)
        }

        /** CRC-32/MPEG-2 (polynomial 0x04C11DB7, no reflection, initial value all ones). */
        fun crc32(b: ByteArray, from: Int, to: Int): Long {
            var c = 0xffffffffL
            for (i in from until to) {
                c = c xor ((b[i].toLong() and 0xff) shl 24)
                repeat(8) { c = if (c and 0x80000000L != 0L) ((c shl 1) xor 0x04C11DB7L) and 0xffffffffL else (c shl 1) and 0xffffffffL }
            }
            return c
        }
    }
}
