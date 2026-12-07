package cc.qualia.depthplay

import java.io.ByteArrayOutputStream

/** The label a folded track's format carries, so the player knows its pictures come left, right, left, right. */
const val FOLD_LABEL = "dv3d-fold"
/** The B-frame depth of the folded track now playing: the decoder hands a folded stream's pictures back in the order they are
 *  stored, and [SortedCodec] puts them in the order they are shown. */
@Volatile var foldReorder = 2

/**
 * "Folding": a two-layer MV-HEVC stream (left eye in the base layer, right eye in layer 1) rewritten as one plain HEVC
 * stream, so the ordinary hardware HEVC decoder hands the app both eyes as normal pictures. Nothing is re-encoded: only
 * the parameter sets and the slice headers are written again, the picture data is copied byte for byte.
 *
 * MV-HEVC changes nothing below the slice header. The right eye's picture is coded with the usual HEVC tools and takes
 * the left picture of the same moment as one more reference, marked long-term while it is used. So each access unit
 * becomes up to three pictures:
 *   left   the base layer picture as it was, picture order count p
 *   copy   a made-up P picture in which every block is skipped, so it comes out as an exact copy of left. It isn't
 *          shown. It exists because plain HEVC can never turn a long-term reference back into a short-term one, and
 *          later left pictures still need "left" as a short-term reference. Count p + K
 *   right  the layer 1 picture, with "copy" as its long-term reference where the inter-layer one was. Count p + 2K
 * Counts within one eye keep their differences, which is all the decoding process looks at.
 *
 * Checked against FFmpeg's MV-HEVC decoder (bit-identical, both eyes) and on the Aura's hardware decoder.
 * Not handled, and refused with [Unsupported]: more than two layers, layers coded with different tools, long-term
 * references in the source, colour planes coded apart, POC resets.
 */
class Fold(private val level: Int = 183) {
    class Unsupported(msg: String) : Exception(msg)
    /** [kind] 0 left, 1 copy, 2 right. */
    class Pic(val data: ByteArray, val kind: Int)

    // ------------------------------------------------------------ bits
    private class Rec(val name: String, val kind: Int, val n: Int, val v: Long, val group: String?)
    private class BR(val d: ByteArray, val rec: ArrayList<Rec>? = null) {
        var p = 0; var group: String? = null
        fun raw(n: Int): Long { var v = 0L; repeat(n) { if (p shr 3 >= d.size) throw Unsupported("ran off the end of a header"); v = (v shl 1) or ((d[p shr 3].toInt() shr (7 - (p and 7))) and 1).toLong(); p++ }; return v }
        fun u(n: Int, name: String = "?"): Int { val v = raw(n); rec?.add(Rec(name, 0, n, v, group)); return v.toInt() }
        fun ul(n: Int, name: String = "?"): Long { val v = raw(n); rec?.add(Rec(name, 0, n, v, group)); return v }
        private fun code(): Long { var z = 0; while (raw(1) == 0L) { z++; if (z > 32) throw Unsupported("bad exp-golomb code") }; return (1L shl z) - 1 + (if (z > 0) raw(z) else 0) }
        fun ue(name: String = "?"): Int { val v = code(); rec?.add(Rec(name, 1, 0, v, group)); return v.toInt() }
        fun se(name: String = "?"): Int { val k = code(); val v = if (k and 1L == 1L) (k + 1) / 2 else -(k / 2); rec?.add(Rec(name, 2, 0, v, group)); return v.toInt() }
        val aligned get() = p and 7 == 0
    }
    private class BW {
        private var b = ByteArray(256); var n = 0; private set
        fun bit(x: Int) { if (n shr 3 >= b.size) b = b.copyOf(b.size * 2); if (x != 0) b[n shr 3] = (b[n shr 3].toInt() or (0x80 shr (n and 7))).toByte(); n++ }
        fun u(bits: Int, v: Long) { for (i in bits - 1 downTo 0) bit(((v shr i) and 1).toInt()) }
        fun u(bits: Int, v: Int) = u(bits, v.toLong())
        fun ue(v0: Long) { val v = v0 + 1; val len = 64 - java.lang.Long.numberOfLeadingZeros(v); u(len - 1, 0L); u(len, v) }
        fun ue(v: Int) = ue(v.toLong())
        fun se(v: Long) = ue(if (v > 0) 2 * v - 1 else -2 * v)
        fun se(v: Int) = se(v.toLong())
        fun put(r: Rec, v: Long = r.v) { when (r.kind) { 0 -> u(r.n, v); 1 -> ue(v); else -> se(v) } }
        fun copy(src: ByteArray, fromBit: Int, bits: Int) { for (i in fromBit until fromBit + bits) bit((src[i shr 3].toInt() shr (7 - (i and 7))) and 1) }
        fun trailing() { bit(1); while (n and 7 != 0) bit(0) }
        fun bytes(): ByteArray = b.copyOf(n shr 3)
    }

    private companion object {
        const val K = 4096
        const val POC_BITS = 16
        const val PPS_R = 16
        const val PPS_C = 40
        val SC = byteArrayOf(0, 0, 0, 1)
        fun clog2(n: Int) = if (n <= 1) 0 else 32 - Integer.numberOfLeadingZeros(n - 1)
        fun hdr(type: Int, tid: Int) = byteArrayOf((type shl 1).toByte(), (tid + 1).toByte())
        fun irap(t: Int) = t in 16..23

        /** [limit]: how many bytes of the NAL to look at. Returns the bytes without emulation prevention, and where those were. */
        fun unescape(b: ByteArray, from: Int, to: Int, limit: Int = Int.MAX_VALUE): Pair<ByteArray, IntArray> {
            val end = minOf(to, from + limit.coerceAtMost(to - from))
            val out = ByteArray(end - from); var o = 0; var z = 0; val epb = ArrayList<Int>()
            for (i in from until end) {
                val x = b[i].toInt() and 0xff
                if (z >= 2 && x == 3) { epb.add(i - from); z = 0; continue }
                out[o++] = b[i]; z = if (x == 0) z + 1 else 0
            }
            return out.copyOf(o) to epb.toIntArray()
        }
        fun escape(r: ByteArray, out: ByteArrayOutputStream) {
            var z = 0
            for (x in r) { val v = x.toInt() and 0xff; if (z >= 2 && v <= 3) { out.write(3); z = 0 }; out.write(v); z = if (v == 0) z + 1 else 0 }
        }
        /** The NAL units of an Annex B buffer as (start, end) pairs, start codes and trailing zeros left out. */
        fun nals(d: ByteArray, len: Int): List<IntArray> {
            val out = ArrayList<IntArray>(); var i = 0; var start = -1
            while (i + 2 < len) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    if (start >= 0) { var e = i; while (e > start && d[e - 1].toInt() == 0) e--; if (e - start >= 2) out.add(intArrayOf(start, e)) }
                    i += 3; start = i
                } else i++
            }
            if (start >= 0) { var e = len; while (e > start && d[e - 1].toInt() == 0) e--; if (e - start >= 2) out.add(intArrayOf(start, e)) }
            return out
        }
        // The arithmetic coder's tables from the HEVC standard (9.3.4.3): the LPS range per state and range quarter, and the state after an LPS.
        val LPS = "128,176,208,240,128,167,197,227,128,158,187,216,123,150,178,205,116,142,169,195,111,135,160,185,105,128,152,175,100,122,144,166,95,116,137,158,90,110,130,150,85,104,123,142,81,99,117,135,77,94,111,128,73,89,105,122,69,85,100,116,66,80,95,110,62,76,90,104,59,72,86,99,56,69,81,94,53,65,77,89,51,62,73,85,48,59,69,80,46,56,66,76,43,53,63,72,41,50,59,69,39,48,56,65,37,45,54,62,35,43,51,59,33,41,48,56,32,39,46,53,30,37,43,50,29,35,41,48,27,33,39,45,26,31,37,43,24,30,35,41,23,28,33,39,22,27,32,37,21,26,30,35,20,24,29,33,19,23,27,31,18,22,26,30,17,21,25,28,16,20,23,27,15,19,22,25,14,18,21,24,14,17,20,23,13,16,19,22,12,15,18,21,12,14,17,20,11,14,16,19,11,13,15,18,10,12,15,17,10,12,14,16,9,11,13,15,9,11,12,14,8,10,12,14,8,9,11,13,7,9,11,12,7,9,10,12,7,8,10,11,6,8,9,11,6,7,9,10,6,7,8,9,2,2,2,2".split(',').map { it.toInt() }.toIntArray()
        val NEXT_LPS = "0,0,1,2,2,4,4,5,6,7,8,9,9,11,11,12,13,13,15,15,16,16,18,18,19,19,21,21,22,22,23,24,24,25,26,26,27,27,28,29,29,30,30,30,31,32,32,33,33,33,34,34,35,35,35,36,36,36,37,37,37,38,38,63".split(',').map { it.toInt() }.toIntArray()
    }

    // ------------------------------------------------------------ parameter sets
    private class Vps(val rec: ArrayList<Rec>, val extAt: Int, val defaultRefLayersActive: Int)
    private class Sps(val rec: ArrayList<Rec>) {
        var vuiAt = 0; var id = 0; var multilayer = false; var chroma = 1; var sep = 0; var w = 0; var h = 0; var pocBits = 8
        var minCb = 3; var ctb = 6; var sao = 0; var tmvp = 0; var sets = ArrayList<List<IntArray>>(); var blk = ArrayList<Int>(); var scaling = ""; var matrix = -1; var reorder = 0
    }
    private class Pps(val rec: ArrayList<Rec>) {
        var id = 0; var sps = 0; var dep = 0; var out = 0; var extra = 0; var cabacInit = 0; var l0 = 1; var l1 = 1; var chromaQp = 0; var wp = 0; var wbp = 0
        var tiles = 0; var wpp = 0; var lfSlices = 0; var dbfOverride = 0; var dbfDisabled = 0; var lmp = 0; var extHdr = 0; var v1End = 0
    }
    private var vps: Vps? = null
    private val spsById = HashMap<Int, Sps>()
    private var sps0: Sps? = null
    private var sps1: Sps? = null
    private val ppsById = java.util.TreeMap<Int, Pps>()
    private var params: ByteArray? = null
    private var copyData = ByteArray(0)
    /** The colour matrix the base layer declares (15 = IPT-C2, the Dolby Vision kind with no ordinary colours underneath); -1 before it is known. */
    val matrix: Int get() = sps0?.matrix ?: -1
    /** How many pictures of the film can come before a picture in the stream and after it on screen (its B-frame depth). */
    val reorder: Int get() = sps0?.reorder ?: 0
    val width: Int get() = sps0?.w ?: 0
    val height: Int get() = sps0?.h ?: 0

    private fun ptl(r: BR, profilePresent: Boolean, maxSub: Int) {
        if (profilePresent) { r.u(2, "general_profile_space"); r.u(1, "general_tier_flag"); r.u(5, "general_profile_idc"); r.ul(32, "compat"); r.u(4, "source_flags"); r.ul(32, "rsv_a"); r.u(11, "rsv_b"); r.u(1, "inbld") }
        r.u(8, "general_level_idc")
        val pp = IntArray(maxSub); val lp = IntArray(maxSub)
        for (i in 0 until maxSub) { pp[i] = r.u(1, "slp"); lp[i] = r.u(1, "sll") }
        if (maxSub > 0) for (i in maxSub until 8) r.u(2, "rsv2")
        for (i in 0 until maxSub) { if (pp[i] != 0) { r.ul(32, "sl_a"); r.ul(32, "sl_b"); r.u(24, "sl_c") }; if (lp[i] != 0) r.u(8, "sl_level") }
    }
    private fun scalingListData(r: BR) {
        for (sizeId in 0..3) { var m = 0; while (m < 6) {
            if (r.u(1, "sl_pred_mode") == 0) r.ue("sl_pred_delta")
            else { if (sizeId > 1) r.se("sl_dc"); repeat(minOf(64, 1 shl (4 + (sizeId shl 1)))) { r.se("sl_coef") } }
            m += if (sizeId == 3) 3 else 1 } }
    }
    /** A short-term reference picture set as (delta POC, used by this picture) in coded order: before the picture nearest first, then after it. */
    private fun stRps(r: BR, idx: Int, numSets: Int, sets: List<List<IntArray>>): List<IntArray> {
        val inter = if (idx != 0) r.u(1, "inter_rps") else 0
        if (inter != 0) {
            val didx = if (idx == numSets) r.ue("delta_idx_minus1") + 1 else 1
            val ref = sets[idx - didx]
            val sign = r.u(1, "delta_rps_sign"); val drps = (1 - 2 * sign) * (r.ue("abs_delta_rps_minus1") + 1)
            val used = IntArray(ref.size + 1); val useDelta = IntArray(ref.size + 1)
            for (j in 0..ref.size) { used[j] = r.u(1, "used"); useDelta[j] = if (used[j] == 0) r.u(1, "use_delta") else 1 }
            val rneg = ref.filter { it[0] < 0 }; val rpos = ref.filter { it[0] > 0 }; val nn = rneg.size; val all = ref.size
            val neg = ArrayList<IntArray>(); val pos = ArrayList<IntArray>()
            for (j in rpos.indices.reversed()) { val d = rpos[j][0] + drps; if (d < 0 && useDelta[nn + j] != 0) neg.add(intArrayOf(d, used[nn + j])) }
            if (drps < 0 && useDelta[all] != 0) neg.add(intArrayOf(drps, used[all]))
            for (j in rneg.indices) { val d = rneg[j][0] + drps; if (d < 0 && useDelta[j] != 0) neg.add(intArrayOf(d, used[j])) }
            for (j in rneg.indices.reversed()) { val d = rneg[j][0] + drps; if (d > 0 && useDelta[j] != 0) pos.add(intArrayOf(d, used[j])) }
            if (drps > 0 && useDelta[all] != 0) pos.add(intArrayOf(drps, used[all]))
            for (j in rpos.indices) { val d = rpos[j][0] + drps; if (d > 0 && useDelta[nn + j] != 0) pos.add(intArrayOf(d, used[nn + j])) }
            return neg + pos
        }
        val nn = r.ue("num_negative_pics"); val np = r.ue("num_positive_pics")
        val out = ArrayList<IntArray>(); var d = 0
        repeat(nn) { d -= r.ue("d0") + 1; out.add(intArrayOf(d, r.u(1, "u0"))) }
        d = 0
        repeat(np) { d += r.ue("d1") + 1; out.add(intArrayOf(d, r.u(1, "u1"))) }
        return out
    }

    private fun parseVps(rbsp: ByteArray): Vps {
        val rec = ArrayList<Rec>(); val r = BR(rbsp, rec); r.p = 16
        r.u(4, "id"); val baseInternal = r.u(1, "base_internal"); r.u(1, "base_avail")
        val maxLayers = r.u(6, "vps_max_layers_minus1"); val msl = r.u(3, "msl"); r.u(1, "nest"); r.u(16, "rsv")
        ptl(r, true, msl)
        val present = r.u(1, "ord")
        for (i in (if (present != 0) 0 else msl)..msl) { r.ue("vps_max_dec_pic_buffering_minus1"); r.ue("vps_max_num_reorder_pics"); r.ue("vps_max_latency_increase_plus1") }
        val maxLayerId = r.u(6, "vps_max_layer_id"); val nls = r.ue("vps_num_layer_sets_minus1")
        r.group = "sets"
        for (i in 1..nls) for (j in 0..maxLayerId) r.u(1, "inc")
        r.group = null
        if (r.u(1, "timing") != 0) { r.ul(32, "nu"); r.ul(32, "ts"); if (r.u(1, "pp") != 0) r.ue("ppn"); if (r.ue("nhrd") != 0) throw Unsupported("VPS HRD parameters") }
        val extAt = rec.size
        if (r.u(1) == 0 || maxLayers == 0) throw Unsupported("one layer only")
        while (!r.aligned) r.u(1)
        if (minOf(62, maxLayers) != 1) throw Unsupported("more than two layers")
        if (baseInternal != 0) ptl(r, false, msl)
        val splitting = r.u(1)
        var nt = 0; repeat(16) { nt += r.u(1) }
        val dlen = IntArray(nt - splitting) { r.u(3) + 1 }
        val idp = r.u(1)
        if (idp != 0) r.u(6)
        if (splitting == 0) for (j in 0 until nt) r.u(dlen[j])
        val vlen = r.u(4)
        if (vlen != 0) repeat(2) { r.u(vlen) }
        if (r.u(1) == 0) throw Unsupported("layer 1 doesn't depend on layer 0")
        if (r.u(1) != 0) repeat(2) { r.u(3) }
        if (r.u(1) != 0) r.u(3)
        return Vps(rec, extAt, r.u(1))
    }

    private fun parseSps(rbsp: ByteArray, layer: Int): Sps {
        val rec = ArrayList<Rec>(); val r = BR(rbsp, rec); r.p = 16
        val s = Sps(rec)
        r.u(4, "sps_video_parameter_set_id")
        val msl = r.u(3, "sps_max_sub_layers_minus1")
        val ml = layer != 0 && msl == 7; s.multilayer = ml
        if (!ml) { r.u(1, "sps_temporal_id_nesting_flag"); ptl(r, true, msl) }
        s.id = r.ue("sps_seq_parameter_set_id")
        if (ml) { if (r.u(1, "update_rep_format_flag") != 0) r.u(8, "sps_rep_format_idx") }
        else {
            s.chroma = r.ue("chroma_format_idc"); s.sep = if (s.chroma == 3) r.u(1, "separate_colour_plane_flag") else 0
            s.w = r.ue("pic_width_in_luma_samples"); s.h = r.ue("pic_height_in_luma_samples")
            if (r.u(1, "conformance_window_flag") != 0) repeat(4) { r.ue("conf_win") }
            r.ue("bit_depth_luma_minus8"); r.ue("bit_depth_chroma_minus8")
        }
        s.pocBits = r.ue("log2_max_pic_order_cnt_lsb_minus4") + 4
        if (!ml) {
            val present = r.u(1, "sps_sub_layer_ordering_info_present_flag")
            for (i in (if (present != 0) 0 else msl)..msl) { r.ue("sps_max_dec_pic_buffering_minus1"); s.reorder = maxOf(s.reorder, r.ue("sps_max_num_reorder_pics")); r.ue("sps_max_latency_increase_plus1") }
        }
        s.minCb = r.ue("log2_min_luma_coding_block_size_minus3") + 3
        s.ctb = s.minCb + r.ue("log2_diff_max_min_luma_coding_block_size")
        s.blk.addAll(listOf(s.minCb, s.ctb, r.ue("log2_min_tb"), r.ue("log2_diff_tb"), r.ue("th_inter"), r.ue("th_intra")))
        val sl = r.u(1, "scaling_list_enabled_flag"); s.blk.add(sl)
        if (sl != 0) {
            val infer = if (ml) r.u(1, "sps_infer_scaling_list_flag") else 0
            if (infer != 0) { r.u(6, "sps_scaling_list_ref_layer_id"); s.scaling = "infer" }
            else if (r.u(1, "sps_scaling_list_data_present_flag") != 0) {
                val a = r.p; scalingListData(r); val b = r.p
                val k = StringBuilder("data"); for (i in a until b) k.append((rbsp[i shr 3].toInt() shr (7 - (i and 7))) and 1); s.scaling = k.toString()
            } else s.scaling = "default"
        }
        s.blk.add(r.u(1, "amp_enabled_flag"))
        s.sao = r.u(1, "sample_adaptive_offset_enabled_flag"); s.blk.add(s.sao)
        val pcm = r.u(1, "pcm_enabled_flag"); s.blk.add(pcm)
        if (pcm != 0) s.blk.addAll(listOf(r.u(4, "pcm_bd_l"), r.u(4, "pcm_bd_c"), r.ue("pcm_min"), r.ue("pcm_diff"), r.u(1, "pcm_lf")))
        val n = r.ue("num_short_term_ref_pic_sets")
        r.group = "strps"
        for (i in 0 until n) s.sets.add(stRps(r, i, n, s.sets))
        r.group = null
        if (r.u(1, "long_term_ref_pics_present_flag") != 0) throw Unsupported("long-term reference pictures in the source")
        s.tmvp = r.u(1, "sps_temporal_mvp_enabled_flag"); s.blk.add(s.tmvp)
        s.blk.add(r.u(1, "strong_intra_smoothing_enabled_flag"))
        s.vuiAt = rec.size
        try {
            if (r.u(1) != 0) {
                if (r.u(1) != 0 && r.u(8) == 255) r.ul(32)
                if (r.u(1) != 0) r.u(1)
                if (r.u(1) != 0) { r.u(4); if (r.u(1) != 0) { r.u(16); s.matrix = r.u(8) } }
            }
        } catch (e: Unsupported) { }
        return s
    }

    private fun parsePps(rbsp: ByteArray): Pps {
        val rec = ArrayList<Rec>(); val r = BR(rbsp, rec); r.p = 16
        val p = Pps(rec)
        p.id = r.ue("pps_pic_parameter_set_id"); p.sps = r.ue("pps_seq_parameter_set_id")
        p.dep = r.u(1, "dep"); p.out = r.u(1, "output_flag_present_flag")
        p.extra = r.u(3, "num_extra_slice_header_bits"); r.u(1, "sign_hiding")
        p.cabacInit = r.u(1, "cabac_init_present_flag")
        p.l0 = r.ue("l0") + 1; p.l1 = r.ue("l1") + 1
        r.se("init_qp"); r.u(1, "cip"); r.u(1, "ts")
        if (r.u(1, "cu_qp_delta") != 0) r.ue("diff_cu_qp_delta_depth")
        r.se("cb"); r.se("cr")
        p.chromaQp = r.u(1, "slice_chroma_qp"); p.wp = r.u(1, "wp"); p.wbp = r.u(1, "wbp"); r.u(1, "tqb")
        p.tiles = r.u(1, "tiles"); p.wpp = r.u(1, "wpp")
        if (p.tiles != 0) {
            val c = r.ue("cols"); val rw = r.ue("rows")
            if (r.u(1, "uniform") == 0) { repeat(c) { r.ue("cw") }; repeat(rw) { r.ue("rh") } }
            r.u(1, "lf_tiles")
        }
        p.lfSlices = r.u(1, "lf_slices")
        if (r.u(1, "dbf_control") != 0) {
            p.dbfOverride = r.u(1, "dbf_override"); p.dbfDisabled = r.u(1, "dbf_disabled")
            if (p.dbfDisabled == 0) { r.se("beta"); r.se("tc") }
        }
        if (r.u(1, "pps_scaling") != 0) scalingListData(r)
        p.lmp = r.u(1, "lists_modification_present_flag")
        r.ue("merge_level")
        p.extHdr = r.u(1, "slice_segment_header_extension_present_flag")
        p.v1End = rec.size
        if (r.u(1) != 0) {
            val rng = r.u(1); val mlx = r.u(1); r.u(1); r.u(1); r.u(4)
            if (rng != 0) throw Unsupported("PPS range extension")
            if (mlx != 0 && r.u(1) != 0) throw Unsupported("POC reset")
        }
        return p
    }

    private fun nal(type: Int, w: BW): ByteArray { val o = ByteArrayOutputStream(); o.write(SC); o.write(hdr(type, 0)); escape(w.bytes(), o); return o.toByteArray() }

    private fun emitVps(v: Vps): ByteArray {
        val w = BW()
        for (r in v.rec.subList(0, v.extAt)) {
            if (r.group == "sets") continue
            w.put(r, when (r.name) {
                "vps_max_layers_minus1", "vps_max_layer_id", "vps_num_layer_sets_minus1", "vps_max_num_reorder_pics", "vps_max_latency_increase_plus1" -> 0L
                "vps_max_dec_pic_buffering_minus1" -> 15L
                "general_level_idc" -> level.toLong()
                else -> r.v })
        }
        w.u(1, 0); w.trailing()
        return nal(32, w)
    }
    private fun emitSps(s: Sps): ByteArray {
        val w = BW()
        for (r in s.rec.subList(0, s.vuiAt)) {
            if (r.group == "strps") continue
            if (r.name == "long_term_ref_pics_present_flag") { w.u(1, 1); w.ue(0); continue }   // long-term references on, none listed here
            w.put(r, when (r.name) {
                "general_level_idc" -> level.toLong()
                "log2_max_pic_order_cnt_lsb_minus4" -> (POC_BITS - 4).toLong()
                "sps_max_dec_pic_buffering_minus1" -> 15L
                "sps_max_num_reorder_pics", "sps_max_latency_increase_plus1", "num_short_term_ref_pic_sets" -> 0L
                else -> r.v })
        }
        w.u(1, 0); w.u(1, 0); w.trailing()      // no VUI, no extension
        return nal(33, w)
    }
    private fun emitPps(p: Pps, newId: Int, lmp: Int): ByteArray {
        val w = BW()
        for (r in p.rec.subList(0, p.v1End)) w.put(r, when (r.name) {
            "pps_pic_parameter_set_id" -> newId.toLong()
            "pps_seq_parameter_set_id", "num_extra_slice_header_bits", "slice_segment_header_extension_present_flag" -> 0L
            "lists_modification_present_flag" -> lmp.toLong()
            else -> r.v })
        w.u(1, 0); w.trailing()
        return nal(34, w)
    }
    /** The copy pictures' own PPS: no deblocking, no tiles or wavefronts, and the flag that lets a picture say it isn't shown. */
    private fun emitPpsCopy(): ByteArray {
        val w = BW()
        w.ue(PPS_C); w.ue(0)
        w.u(1, 0); w.u(1, 1); w.u(3, 0); w.u(1, 0); w.u(1, 0)
        w.ue(0); w.ue(0); w.se(0)
        w.u(1, 0); w.u(1, 0); w.u(1, 0)
        w.se(0); w.se(0); w.u(1, 0)
        w.u(1, 0); w.u(1, 0); w.u(1, 0)
        w.u(1, 0); w.u(1, 0)
        w.u(1, 0)
        w.u(1, 1); w.u(1, 0); w.u(1, 1)
        w.u(1, 0); w.u(1, 0); w.ue(0); w.u(1, 0); w.u(1, 0)
        w.trailing()
        return nal(34, w)
    }

    /** Takes a VPS, SPS or PPS NAL unit (no start code). The first of each is kept. */
    private fun param(d: ByteArray, from: Int, to: Int) {
        val t = (d[from].toInt() shr 1) and 63; val layer = ((d[from].toInt() and 1) shl 5) or ((d[from + 1].toInt() and 0xff) shr 3)
        val rbsp = unescape(d, from, to).first
        when (t) {
            32 -> if (vps == null) vps = parseVps(rbsp)
            33 -> { val s = parseSps(rbsp, layer); if (!spsById.containsKey(s.id)) spsById[s.id] = s; if (layer == 0 && sps0 == null) sps0 = s; if (layer == 1 && sps1 == null) sps1 = s }
            34 -> { val p = parsePps(rbsp); if (!ppsById.containsKey(p.id)) ppsById[p.id] = p }
        }
    }

    /** Parameter sets from the file's header (Annex B). */
    fun addParams(d: ByteArray) { for (n in nals(d, d.size)) param(d, n[0], n[1]) }

    /** True once both layers' parameter sets are known and can be folded; throws [Unsupported] when they can't. */
    fun ready(): Boolean {
        if (params != null) return true
        val a = sps0 ?: return false; val b = sps1 ?: return false; vps ?: return false
        if (ppsById.isEmpty()) return false
        if (a.sep != 0) throw Unsupported("colour planes coded apart")
        if (a.blk != b.blk) throw Unsupported("the two eyes are coded with different tools")
        if (b.scaling != "infer" && a.scaling != b.scaling) throw Unsupported("the two eyes use different scaling lists")
        val o = ByteArrayOutputStream()
        o.write(emitVps(vps!!)); o.write(emitSps(a))
        for ((id, p) in ppsById) { o.write(emitPps(p, id, p.lmp)); o.write(emitPps(p, id + PPS_R, 1)) }
        o.write(emitPpsCopy())
        params = o.toByteArray(); copyData = copySliceData(a)
        return true
    }
    /** The folded stream's parameter sets, for the decoder's setup. */
    fun header(): ByteArray = params ?: ByteArray(0)

    // ------------------------------------------------------------ slice headers
    private class H {
        var type = 0; var layer = 0; var tid = 0; var first = 0; var noOutputPrior = 0; var ppsId = 0; lateinit var pps: Pps; lateinit var sps: Sps
        var dependent = 0; var addrBits = 0; var addr = 0; var sliceType = 2; var picOutput = 1; var pocLsb = 0; var rps: List<IntArray> = emptyList(); var tmvp = 0; var il = 0
        var saoL = 0; var saoC = 0; var nl0 = 0; var nl1 = 0; var mod = arrayOfNulls<IntArray>(2); var ncur = 0; var override = 0; var mvdL1Zero = 0; var cabacInit = 0
        var colL0 = 1; var colIdx = 0; var pwtAt = 0; var pwtBits = 0; var merge = 0; var qp = 0; var cb = 0; var cr = 0; var dbfOverride = 0; var dbfDisabled = 0; var beta = 0; var tc = 0
        var lf = -1; var entryLen = -1; var entries: IntArray = IntArray(0); lateinit var rbsp: ByteArray; var dataAt = 0; var dataEnd = 0
    }

    private fun parseSlice(d: ByteArray, from: Int, to: Int): H {
        val h = H()
        h.type = (d[from].toInt() shr 1) and 63; h.layer = ((d[from].toInt() and 1) shl 5) or ((d[from + 1].toInt() and 0xff) shr 3); h.tid = (d[from + 1].toInt() and 7) - 1
        val (rbsp, epb) = unescape(d, from, to, 1 shl 14)
        h.rbsp = rbsp
        val r = BR(rbsp); r.p = 16
        h.first = r.u(1)
        if (irap(h.type)) h.noOutputPrior = r.u(1)
        h.ppsId = r.ue()
        val pps = ppsById[h.ppsId] ?: throw Unsupported("slice refers to a PPS that wasn't sent"); val sps = spsById[pps.sps] ?: throw Unsupported("PPS refers to an SPS that wasn't sent")
        val s0 = sps0 ?: throw Unsupported("no base layer SPS")
        h.pps = pps; h.sps = sps
        val ctbs = ((s0.w + (1 shl s0.ctb) - 1) shr s0.ctb) * ((s0.h + (1 shl s0.ctb) - 1) shr s0.ctb)
        h.addrBits = clog2(ctbs)
        if (h.first == 0) { if (pps.dep != 0) h.dependent = r.u(1); h.addr = r.u(h.addrBits) }
        if (h.dependent == 0) {
            r.u(pps.extra)
            h.sliceType = r.ue()
            if (pps.out != 0) h.picOutput = r.u(1)
            val idr = h.type == 19 || h.type == 20
            if (h.layer > 0 || !idr) h.pocLsb = r.u(sps.pocBits)
            if (!idr) {
                if (r.u(1) == 0) h.rps = stRps(r, sps.sets.size, sps.sets.size, sps.sets)
                else { val n = sps.sets.size; h.rps = sps.sets[if (n > 1) r.u(clog2(n)) else 0] }
                if (sps.tmvp != 0) h.tmvp = r.u(1)
            }
            if (h.layer > 0) h.il = if (vps!!.defaultRefLayersActive != 0) 1 else r.u(1)
            if (sps.sao != 0) { h.saoL = r.u(1); if (s0.chroma != 0) h.saoC = r.u(1) }
            h.ncur = h.rps.count { it[1] != 0 } + h.il
            if (h.sliceType != 2) {
                h.nl0 = pps.l0; h.nl1 = if (h.sliceType == 0) pps.l1 else 0
                h.override = r.u(1)
                if (h.override != 0) { h.nl0 = r.ue() + 1; if (h.sliceType == 0) h.nl1 = r.ue() + 1 }
                if (pps.lmp != 0 && h.ncur > 1) {
                    val eb = clog2(h.ncur)
                    if (r.u(1) != 0) h.mod[0] = IntArray(h.nl0) { r.u(eb) }
                    if (h.sliceType == 0 && r.u(1) != 0) h.mod[1] = IntArray(h.nl1) { r.u(eb) }
                }
                if (h.sliceType == 0) h.mvdL1Zero = r.u(1)
                if (pps.cabacInit != 0) h.cabacInit = r.u(1)
                if (h.tmvp != 0) {
                    if (h.sliceType == 0) h.colL0 = r.u(1)
                    if ((h.colL0 != 0 && h.nl0 > 1) || (h.colL0 == 0 && h.nl1 > 1)) h.colIdx = r.ue()
                }
                if ((pps.wp != 0 && h.sliceType == 1) || (pps.wbp != 0 && h.sliceType == 0)) {
                    h.pwtAt = r.p; val ch = s0.chroma != 0
                    r.ue(); if (ch) r.se()
                    for (cnt in if (h.sliceType == 0) intArrayOf(h.nl0, h.nl1) else intArrayOf(h.nl0)) {
                        val lf = IntArray(cnt) { r.u(1) }; val cf = IntArray(cnt) { if (ch) r.u(1) else 0 }
                        for (i in 0 until cnt) { if (lf[i] != 0) { r.se(); r.se() }; if (cf[i] != 0) repeat(4) { r.se() } }
                    }
                    h.pwtBits = r.p - h.pwtAt
                }
                h.merge = r.ue()
            }
            h.qp = r.se()
            if (pps.chromaQp != 0) { h.cb = r.se(); h.cr = r.se() }
            if (pps.dbfOverride != 0) h.dbfOverride = r.u(1)
            h.dbfDisabled = pps.dbfDisabled
            if (h.dbfOverride != 0) { h.dbfDisabled = r.u(1); if (h.dbfDisabled == 0) { h.beta = r.se(); h.tc = r.se() } }
            if (pps.lfSlices != 0 && (h.saoL != 0 || h.saoC != 0 || h.dbfDisabled == 0)) h.lf = r.u(1)
        }
        if (pps.tiles != 0 || pps.wpp != 0) {
            val n = r.ue(); h.entryLen = 0
            if (n > 0) { h.entryLen = r.ue() + 1; h.entries = IntArray(n) { r.u(h.entryLen) } }
        }
        if (pps.extHdr != 0) repeat(r.ue()) { r.u(8) }
        if (r.u(1) != 1) throw Unsupported("slice header out of step")
        while (!r.aligned) if (r.u(1) != 0) throw Unsupported("slice header out of step")
        var esc = r.p shr 3
        for (e in epb) { if (e < esc) esc++ else break }
        h.dataAt = from + esc; h.dataEnd = to
        return h
    }

    /** [st]: POC -> used by this picture. Returns nothing; the used ones' order is worked out by the caller. */
    private fun writeRps(w: BW, cur: Int, st: Map<Int, Int>) {
        val neg = st.keys.filter { it < cur }.sortedDescending(); val pos = st.keys.filter { it > cur }.sorted()
        w.ue(neg.size); w.ue(pos.size)
        var prev = cur
        for (p in neg) { w.ue(prev - p - 1); w.u(1, st[p]!!); prev = p }
        prev = cur
        for (p in pos) { w.ue(p - prev - 1); w.u(1, st[p]!!); prev = p }
    }

    private fun writeSlice(out: ByteArrayOutputStream, src: ByteArray, h: H, newType: Int, ppsId: Int, lmp: Int, poc: Int, st: Map<Int, Int>, lt: Int?, mod: Array<IntArray?>) {
        val w = BW(); val pps = h.pps; val sps = h.sps
        w.u(1, h.first)
        if (irap(newType)) w.u(1, h.noOutputPrior)
        w.ue(ppsId)
        if (h.first == 0) { if (pps.dep != 0) w.u(1, h.dependent); w.u(h.addrBits, h.addr) }
        if (h.dependent == 0) {
            w.ue(h.sliceType)
            if (pps.out != 0) w.u(1, h.picOutput)
            if (!(newType == 19 || newType == 20)) {
                w.u(POC_BITS, poc and ((1 shl POC_BITS) - 1))
                w.u(1, 0); writeRps(w, poc, st)
                w.ue(if (lt != null) 1 else 0)
                if (lt != null) { w.u(POC_BITS, lt and ((1 shl POC_BITS) - 1)); w.u(1, 1); w.u(1, 0) }
                if (sps.tmvp != 0) w.u(1, h.tmvp)
            }
            if (sps.sao != 0) { w.u(1, h.saoL); if (sps0!!.chroma != 0) w.u(1, h.saoC) }
            if (h.sliceType != 2) {
                w.u(1, h.override)
                if (h.override != 0) { w.ue(h.nl0 - 1); if (h.sliceType == 0) w.ue(h.nl1 - 1) }
                val ncur = st.values.sum() + (if (lt != null) 1 else 0)
                if (ncur != h.ncur) throw Unsupported("reference count changed")
                if (lmp != 0 && ncur > 1) {
                    val eb = clog2(ncur)
                    for (li in 0 until (if (h.sliceType == 0) 2 else 1)) {
                        val m = mod[li]
                        if (m == null) w.u(1, 0) else { w.u(1, 1); for (e in m) w.u(eb, e) }
                    }
                }
                if (h.sliceType == 0) w.u(1, h.mvdL1Zero)
                if (pps.cabacInit != 0) w.u(1, h.cabacInit)
                if (h.tmvp != 0) {
                    if (h.sliceType == 0) w.u(1, h.colL0)
                    if ((h.colL0 != 0 && h.nl0 > 1) || (h.colL0 == 0 && h.nl1 > 1)) w.ue(h.colIdx)
                }
                if (h.pwtBits > 0) w.copy(h.rbsp, h.pwtAt, h.pwtBits)
                w.ue(h.merge)
            }
            w.se(h.qp)
            if (pps.chromaQp != 0) { w.se(h.cb); w.se(h.cr) }
            if (pps.dbfOverride != 0) w.u(1, h.dbfOverride)
            if (h.dbfOverride != 0) { w.u(1, h.dbfDisabled); if (h.dbfDisabled == 0) { w.se(h.beta); w.se(h.tc) } }
            if (h.lf >= 0) w.u(1, h.lf)
        }
        if (h.entryLen >= 0) {
            w.ue(h.entries.size)
            if (h.entries.isNotEmpty()) { w.ue(h.entryLen - 1); for (e in h.entries) w.u(h.entryLen, e) }
        }
        w.trailing()
        out.write(SC); out.write(hdr(newType, h.tid)); escape(w.bytes(), out)
        out.write(src, h.dataAt, h.dataEnd - h.dataAt)
    }

    // ------------------------------------------------------------ the copy picture
    private class Cabac {
        var low = 0; var range = 510; var first = true; var outstanding = 0; val bits = BW()
        private fun put(b: Int) { if (first) first = false else bits.bit(b); while (outstanding > 0) { bits.bit(1 - b); outstanding-- } }
        private fun renorm() { while (range < 256) { if (low < 256) put(0) else if (low >= 512) { low -= 512; put(1) } else { low -= 256; outstanding++ }; range = range shl 1; low = low shl 1 } }
        /** [st]: [state, most probable bit]. */
        fun encode(st: IntArray, b: Int) {
            val r = LPS[st[0] * 4 + ((range shr 6) and 3)]
            range -= r
            if (b != st[1]) { low += range; range = r; if (st[0] == 0) st[1] = 1 - st[1]; st[0] = NEXT_LPS[st[0]] }
            else if (st[0] < 62) st[0]++
            renorm()
        }
        fun terminate(b: Int) {
            range -= 2
            if (b != 0) { low += range; range = 2; renorm(); put((low shr 9) and 1); bits.bit((low shr 8) and 1); bits.bit(1) }    // that last 1 is the stop bit
            else renorm()
        }
        companion object {
            fun state(init: Int, qp: Int = 26): IntArray {
                val m = (init shr 4) * 5 - 45; val n = ((init and 15) shl 3) - 16
                val pre = (((m * qp) shr 4) + n).coerceIn(1, 126)
                return if (pre <= 63) intArrayOf(63 - pre, 0) else intArrayOf(pre - 64, 1)
            }
        }
    }

    /** The picture data of a P slice in which every coding unit is skipped (merged, no motion, reference 0): a copy of that reference. */
    private fun copySliceData(s: Sps): ByteArray {
        val c = Cabac()
        val split = arrayOf(Cabac.state(107), Cabac.state(139), Cabac.state(126))
        val skip = arrayOf(Cabac.state(197), Cabac.state(185), Cabac.state(201))
        val mw = (s.w + (1 shl s.minCb) - 1) shr s.minCb; val mh = (s.h + (1 shl s.minCb) - 1) shr s.minCb
        val depth = IntArray(mw * mh) { -1 }
        fun cq(x: Int, y: Int, log2: Int, d: Int) {
            val size = 1 shl log2; val bx = x shr s.minCb; val by = y shr s.minCb
            val fits = x + size <= s.w && y + size <= s.h
            val sp = if (fits && log2 > s.minCb) {
                val inc = (if (bx > 0 && depth[by * mw + bx - 1] > d) 1 else 0) + (if (by > 0 && depth[(by - 1) * mw + bx] > d) 1 else 0)
                c.encode(split[inc], 0); false
            } else log2 > s.minCb
            if (sp) {
                val hf = size shr 1
                for ((xx, yy) in listOf(x to y, x + hf to y, x to y + hf, x + hf to y + hf)) if (xx < s.w && yy < s.h) cq(xx, yy, log2 - 1, d + 1)
                return
            }
            c.encode(skip[(if (bx > 0) 1 else 0) + (if (by > 0) 1 else 0)], 1)     // every neighbour there is, is a skipped unit too
            val n = size shr s.minCb
            for (j in by until minOf(mh, by + n)) for (i in bx until minOf(mw, bx + n)) depth[j * mw + i] = d
        }
        val cw = (s.w + (1 shl s.ctb) - 1) shr s.ctb; val ch = (s.h + (1 shl s.ctb) - 1) shr s.ctb
        for (cy in 0 until ch) for (cx in 0 until cw) { cq(cx shl s.ctb, cy shl s.ctb, s.ctb, 0); c.terminate(if (cy == ch - 1 && cx == cw - 1) 1 else 0) }
        while (c.bits.n and 7 != 0) c.bits.bit(0)
        return c.bits.bytes()
    }

    private fun writeCopy(out: ByteArrayOutputStream, type: Int, tid: Int, poc: Int, st: Map<Int, Int>) {
        val s = sps0!!; val w = BW()
        w.u(1, 1); w.ue(PPS_C)
        w.ue(1)                  // a P slice
        w.u(1, 0)                // not shown
        w.u(POC_BITS, poc and ((1 shl POC_BITS) - 1))
        w.u(1, 0); writeRps(w, poc, st)
        w.ue(0)
        if (s.tmvp != 0) w.u(1, 0)
        if (s.sao != 0) { w.u(1, 0); if (s.chroma != 0) w.u(1, 0) }
        w.u(1, 0)                // one reference, the PPS default
        w.ue(4)                  // one merge candidate
        w.se(0)
        w.trailing()
        val o = ByteArrayOutputStream(); o.write(w.bytes()); o.write(copyData)
        out.write(SC); out.write(hdr(type, tid)); escape(o.toByteArray(), out)
    }

    // ------------------------------------------------------------ one access unit
    private var prevTid0 = 0
    private var fresh = true
    @Volatile var folded = 0L; private set
    /** Right pictures that take their motion prediction from the left picture: the copy can't stand in for that, the picture would drift. */
    @Volatile var motionFromLeft = 0L; private set

    /** After a seek: the next sample starts a new run of pictures. */
    fun reset() { prevTid0 = 0; fresh = true }

    /**
     * One sample (an access unit in Annex B, both layers) -> its pictures in decoding order: left, copy, right.
     * An empty list when the sample holds no picture, or when the stream's parameter sets haven't all come yet.
     */
    fun fold(d: ByteArray, len: Int): List<Pic> {
        val ls = ArrayList<H>(); val rs = ArrayList<H>(); val rpu = ByteArrayOutputStream()
        for (n in nals(d, len)) {
            val t = (d[n[0]].toInt() shr 1) and 63
            when {
                t < 32 -> { if (!ready()) return emptyList(); val h = parseSlice(d, n[0], n[1]); (if (h.layer == 0) ls else rs).add(h) }
                t in 32..34 -> if (params == null) param(d, n[0], n[1])
                t == 62 -> { rpu.write(SC); rpu.write(d, n[0], n[1] - n[0]) }
            }
        }
        if (ls.isEmpty()) return emptyList()
        val hL = ls[0]
        if (hL.type == 21 || hL.type == 8 || hL.type == 9) throw Unsupported("open GOP (pictures that lean on ones before the point playback can start from)")
        // picture order count of this access unit (both layers share it)
        val bits = hL.sps.pocBits; val mx = 1 shl bits
        val p = if (hL.type == 19 || hL.type == 20) 0 else {
            val plsb = prevTid0 and (mx - 1); val pmsb = prevTid0 - plsb
            val msb = if (irap(hL.type) && fresh) 0 else if (hL.pocLsb < plsb && plsb - hL.pocLsb >= mx / 2) pmsb + mx else if (hL.pocLsb > plsb && hL.pocLsb - plsb > mx / 2) pmsb - mx else pmsb
            msb + hL.pocLsb
        }
        fresh = false
        if (hL.tid == 0 && !(hL.type in 6..9 || (hL.type < 16 && hL.type % 2 == 0))) prevTid0 = p
        val rpsL = HashMap<Int, Int>(); for (e in hL.rps) rpsL[p + e[0]] = e[1]
        val rpsR = HashMap<Int, Int>(); if (rs.isNotEmpty()) for (e in rs[0].rps) rpsR[p + e[0]] = e[1]
        // left pictures to keep after this one: its own reference set and itself (the next left picture trims that);
        // right pictures to keep: what this access unit's right picture lists
        val keepL = HashMap<Int, Int>(); for (q in rpsL.keys) keepL[q] = 0; keepL[p] = 0
        val keepR = HashMap<Int, Int>(); for (q in rpsR.keys) keepR[q + 2 * K] = 0
        if ((hL.type == 19 || hL.type == 20) && rs.isNotEmpty() && !irap(rs[0].type)) throw Unsupported("left IDR with a right picture that isn't one")
        val out = ArrayList<Pic>(3)
        // left
        var o = ByteArrayOutputStream()
        if (irap(hL.type)) o.write(params!!)
        var st = HashMap<Int, Int>(keepR); st.putAll(rpsL)
        for (h in ls) writeSlice(o, d, h, h.type, h.ppsId, h.pps.lmp, p, st, null, if (h.dependent == 0) h.mod else arrayOfNulls(2))
        o.write(rpu.toByteArray())
        out.add(Pic(o.toByteArray(), 0))
        if (rs.isEmpty()) { folded++; return out }
        val hR = rs[0]; val il = hR.il != 0
        // copy
        if (il) {
            o = ByteArrayOutputStream()
            st = HashMap(keepR); st.putAll(keepL); st[p] = 1
            writeCopy(o, if (hL.type == 8 || hL.type == 9) 9 else if (hL.type == 6 || hL.type == 7) 7 else 1, hL.tid, p + K, st)
            out.add(Pic(o.toByteArray(), 1))
        }
        // right
        o = ByteArrayOutputStream()
        st = HashMap(keepL); for ((q, u) in rpsR) st[q + 2 * K] = u
        val cur = p + 2 * K
        val stB = st.keys.filter { it < cur && st[it] != 0 }.sortedDescending(); val stA = st.keys.filter { it > cur && st[it] != 0 }.sorted()
        val ilx = if (il) listOf(-1) else emptyList()      // -1 stands for the left picture of this moment
        val old = arrayOf(stB + ilx + stA, stA + stB + ilx); val new = arrayOf(stB + stA + ilx, stA + stB + ilx)
        for (h in rs) {
            val mod = arrayOfNulls<IntArray>(2)
            if (h.dependent == 0 && h.sliceType != 2) {
                val n = old[0].size
                for (li in 0..1) {
                    val cnt = if (li == 0) h.nl0 else h.nl1
                    if (cnt == 0 || n == 0) continue
                    val m = h.mod[li]
                    val fin = IntArray(cnt) { if (m != null) old[li][m[it]] else old[li][it % n] }
                    if ((0 until cnt).any { fin[it] != new[li][it % n] }) mod[li] = IntArray(cnt) { new[li].indexOf(fin[it]) }
                    if (h.tmvp != 0 && ((li == 0) == (h.colL0 != 0)) && fin[h.colIdx] == -1) motionFromLeft++
                }
            }
            writeSlice(o, d, h, if (irap(hR.type)) 1 else hR.type, h.ppsId + PPS_R, 1, cur, st, if (il) p + K else null, mod)
        }
        o.write(rpu.toByteArray())
        out.add(Pic(o.toByteArray(), 2))
        folded++
        return out
    }
}
