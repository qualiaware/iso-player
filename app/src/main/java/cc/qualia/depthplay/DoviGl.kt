package cc.qualia.depthplay

import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/**
 * Where HDR pictures are turned into what the screen is sent. The glasses show SDR, so everything ends as SDR:
 * [targetNits] of the source become the surface's white. If an HDR surface ever exists, this is the one place to change
 * (output PQ instead of tone mapping to SDR).
 */
object HdrOut {
    /** Source brightness (cd/m²) that becomes full white on an SDR surface: the HDR reference white (BT.2408). */
    @Volatile var targetNits = 203f
    /** The display's peak, the tone mapping target when the output is HDR. */
    @Volatile var displayNits = 500f
    /** Output asked for (settings) and what the surface could be made as (FileGl): 0 SDR BT.709, 1 SDR Display P3,
     *  2 HDR, BT.2020 PQ. */
    @Volatile var want = 0
    @Volatile var mode = 0
    val p3: Boolean get() = mode == 1
    val pq: Boolean get() = mode == 2
    val name: String get() = when (mode) { 1 -> "SDR, Display P3"; 2 -> "HDR (BT.2020 PQ, up to %.0f nits)".format(displayNits); else -> "SDR, BT.709" }

    /** Linear BT.2020 to the surface's primaries, row-major. */
    fun fromBt2020(wide: Boolean = p3): DoubleArray = if (wide) BT2020_TO_P3 else BT2020_TO_709
    /** Linear BT.2020 to what the surface holds now (an HDR surface is BT.2020 itself). */
    fun outMatrix(): DoubleArray = if (pq) doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0) else fromBt2020()
    /** Where the tone curve puts the source's top: SDR white, or the display's peak for HDR output. */
    val toneTarget: Float get() = if (pq) displayNits else targetNits

    private val BT2020_TO_709 = doubleArrayOf(1.660491, -0.587641, -0.072850, -0.124550, 1.132900, -0.008349, -0.018151, -0.100579, 1.118730)
    private val BT2020_TO_P3 = doubleArrayOf(1.343578, -0.282180, -0.061399, -0.065297, 1.075788, -0.010490, 0.002822, -0.019598, 1.016777)
}

/**
 * Dolby Vision profile 5 in the app's own renderer: raw Y'CbCr (GL_EXT_YUV_target) -> RPU reshaping (polynomial / MMR)
 * -> IPT-PQ-c2 to L'M'S' -> PQ to linear LMS -> BT.2020 -> tone mapped to SDR (BT.2390 curve on the intensity, in IPT,
 * the way libplacebo does it) -> the surface's primaries, gamma 2.4.
 * Checked against mpv/libplacebo 7.387 on three frames of a test film: the decode matched to 0.3/255 on average, the SDR
 * picture to about 1/255. The maths follows the published Dolby Vision / BT.2390 / PQ
 * formulas as libplacebo (LGPL) uses them; its code was read, not copied.
 */
class DoviGl {
    var prog = 0; private set
    var error = ""; private set
    private var coefTex = 0
    private val coef = ByteBuffer.allocateDirect(8 * 24 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var last: DoviRpu? = null
    private var lastKey = ""
    /** What the shader is doing with the current scene, in plain words, for the stats. */
    @Volatile var status = ""; private set

    /** Needs an OpenGL ES 3 context current. False (and [error] set) when the GPU can't do it. */
    fun init(ext: String): Boolean {
        if (!ext.contains("GL_EXT_YUV_target")) { error = "no GL_EXT_YUV_target"; return false }
        try {
            prog = link(VERT, FRAG)
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); coefTex = t[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, coefTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, 8, 24, 0, GLES20.GL_RGBA, GLES20.GL_FLOAT, null)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            return true
        } catch (t: Throwable) { error = t.message ?: t.toString(); prog = 0; Log.i("isoplayer", "dovi gl: $error"); return false }
    }

    /** Sets the program's uniforms for this frame's RPU (only what changed). The program must be in use. */
    /** [r] null: a plain PQ BT.2020 picture (HDR10, or Dolby Vision's HDR10 base layer) whose brightest is [peakNits]. */
    fun use(r: DoviRpu?, peakNits: Float, oesTex: Int, mtx: FloatArray, packing: Int, eye: Float, gain: Float) {
        fun loc(n: String) = GLES20.glGetUniformLocation(prog, n)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(loc("uTex"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, coefTex)
        GLES20.glUniform1i(loc("uCoef"), 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniformMatrix4fv(loc("uM"), 1, false, mtx, 0)
        GLES20.glUniform1i(loc("uPacking"), packing)
        GLES20.glUniform1f(loc("uEye"), eye)
        GLES20.glUniform1f(loc("uGain"), gain)
        val dm = r?.dm
        val key = "${HdrOut.toneTarget} ${HdrOut.mode} ${dm?.l1Min} ${dm?.l1Max} ${dm?.sourceMaxPq} $peakNits"
        if (r == null) { usePq(peakNits, key, ::loc); return }
        if (r === last && key == lastKey) return
        GLES20.glUniform1i(loc("uMode"), 0)
        // reshaping: pivots as uniforms, coefficients in the 8x24 float texture (row = component * 8 + piece)
        val piv = FloatArray(28); val num = IntArray(3)
        coef.clear(); for (k in 0 until 8 * 24 * 4) coef.put(0f)
        for (c in 0..2) {
            val p = r.pivots[c]; num[c] = p.size
            val scale = 1f / ((1 shl r.blBits) - 1)
            for (k in p.indices) piv[c * 9 + k] = p[k] * scale
            for (i in 0 until p.size - 1) {
                val base = ((c * 8 + i) * 8) * 4
                if (r.method[c][i] == 0) for (k in 0..2) coef.put(base + k, r.poly[c][i][k].toFloat())
                else {
                    coef.put(base + 3, r.mmrOrder[c][i].toFloat())
                    coef.put(base + 4, r.mmrConst[c][i].toFloat())
                    for (o in 0 until r.mmrOrder[c][i]) for (j in 0..6) {
                        val texel = 2 + o * 2 + (if (j < 3) 0 else 1); val comp = if (j < 3) j else j - 3
                        coef.put(base + texel * 4 + comp, r.mmr[c][i][o * 7 + j].toFloat())
                    }
                }
            }
        }
        coef.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 8, 24, GLES20.GL_RGBA, GLES20.GL_FLOAT, coef)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform4fv(loc("uPiv"), 7, piv, 0)
        GLES20.glUniform3i(loc("uNum"), num[0], num[1], num[2])
        // colour: ycc -> L'M'S' (with offset), the RPU's crosstalk, and HPE LMS -> BT.2020 -> output primaries
        val d = dm ?: DEFAULT_DM
        GLES20.glUniformMatrix3fv(loc("uYcc"), 1, false, colMajor(d.yccToRgb), 0)
        GLES20.glUniform3f(loc("uOff"), d.yccOffset[0].toFloat(), d.yccOffset[1].toFloat(), d.yccOffset[2].toFloat())
        GLES20.glUniformMatrix3fv(loc("uLms"), 1, false, colMajor(d.rgbToLms), 0)
        GLES20.glUniformMatrix3fv(loc("uOut"), 1, false, colMajor(mul(HdrOut.outMatrix(), LMS_TO_2020)), 0)
        // tone mapping: the scene's range (L1) if there is one, else the grade's, onto the SDR white
        val smin = (if (d.l1Max > 0) d.l1Min else 0) / 4095.0
        val smax = (if (d.l1Max > 0) d.l1Max else d.sourceMaxPq.takeIf { it > 0 } ?: 3079) / 4095.0
        val tmax = pqOetf(HdrOut.toneTarget / 10000.0)
        GLES20.glUniform4f(loc("uTone"), smin.toFloat(), smax.toFloat(), tmax.toFloat(), if (smax > tmax) 1f else 0f)
        // A grade that never goes above the SDR white (Dolby Vision 3D is mastered to 100 nits) would sit at half brightness:
        // its own peak is white then. The grade's peak, not the scene's, so the level doesn't move from scene to scene.
        val grade = if (d.sourceMaxPq > 0) pqEotf(d.sourceMaxPq / 4095.0) * 10000 else 0.0
        val white = if (!HdrOut.pq && grade > 0 && grade < HdrOut.targetNits) grade.coerceAtLeast(100.0) else HdrOut.targetNits.toDouble()
        GLES20.glUniform1f(loc("uScale"), (10000.0 / white).toFloat())
        GLES20.glUniform1i(loc("uPq"), if (HdrOut.pq) 1 else 0)
        if (key != lastKey) {
            val peak = pqEotf(smax) * 10000
            status = if (white < HdrOut.targetNits) "low-light grade (peak %.0f nits), shown with %.0f nits as white".format(peak, white) + " · " + HdrOut.name else toneWords(peak, smax > tmax)
        }
        if (key != lastKey) Log.i("isoplayer", "dovi gl: scene L1 ${d.l1Min}/${d.l1Avg}/${d.l1Max}, $status")
        last = r; lastKey = key
    }

    private fun usePq(peakNits: Float, key: String, loc: (String) -> Int) {
        if (last == null && key == lastKey) return
        GLES20.glUniform1i(loc("uMode"), 1)
        GLES20.glUniformMatrix3fv(loc("uYcc"), 1, false, colMajor(BT2020_NCL), 0)
        GLES20.glUniformMatrix3fv(loc("uLms"), 1, false, colMajor(inv(LMS_TO_2020)), 0)
        GLES20.glUniformMatrix3fv(loc("uOut"), 1, false, colMajor(mul(HdrOut.outMatrix(), LMS_TO_2020)), 0)
        val smax = pqOetf(peakNits / 10000.0); val tmax = pqOetf(HdrOut.toneTarget / 10000.0)
        GLES20.glUniform4f(loc("uTone"), 0f, smax.toFloat(), tmax.toFloat(), if (smax > tmax) 1f else 0f)
        GLES20.glUniform1f(loc("uScale"), (10000.0 / HdrOut.targetNits).toFloat())
        GLES20.glUniform1i(loc("uPq"), if (HdrOut.pq) 1 else 0)
        status = toneWords(peakNits.toDouble(), smax > tmax)
        Log.i("isoplayer", "dovi gl: PQ picture, $status")
        last = null; lastKey = key
    }

    private fun toneWords(peak: Double, squeezed: Boolean): String = if (HdrOut.pq)
        (if (squeezed) "peak %.0f nits fitted to the display's %.0f".format(peak, HdrOut.displayNits) else "peak %.0f nits, within the display's %.0f".format(peak, HdrOut.displayNits)) + " · " + HdrOut.name
    else (if (squeezed) "peak %.0f nits compressed so %.0f nits is white".format(peak, HdrOut.targetNits) else "peak %.0f nits, fits without compression (%.0f nits is white)".format(peak, HdrOut.targetNits)) + " · " + HdrOut.name

    fun release() { if (prog != 0) GLES20.glDeleteProgram(prog); if (coefTex != 0) GLES20.glDeleteTextures(1, intArrayOf(coefTex), 0); prog = 0; coefTex = 0 }

    private fun link(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val id = GLES20.glCreateShader(type); GLES20.glShaderSource(id, src); GLES20.glCompileShader(id)
            val ok = IntArray(1); GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "dovi shader: " + GLES20.glGetShaderInfoLog(id) }
            return id
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glBindAttribLocation(p, 0, "aPos"); GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "dovi link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        /** HPE LMS -> linear BT.2020 (Dolby Vision's output space), row-major. */
        val LMS_TO_2020 = doubleArrayOf(3.06441879, -2.16597676, 0.10155818, -0.65612108, 1.78554118, -0.12943749, 0.01736321, -0.04725154, 1.03004253)
        private val DEFAULT_DM = DoviRpu.Dm(
            doubleArrayOf(1.0, 0.0975, 0.2052, 1.0, -0.1139, 0.1332, 1.0, 0.0326, -0.6769), doubleArrayOf(0.0, 0.5, 0.5),
            doubleArrayOf(1.0425, -0.0213, -0.0213, -0.0213, 1.0425, -0.0213, -0.0213, -0.0213, 1.0425),
            IntArray(9), LongArray(3), IntArray(9), 7, 3079, 0, -1, -1, -1, 0, 0, 0, 0)

        /** BT.2020 non-constant luminance Y'CbCr -> R'G'B' (Cb, Cr centred on 0). */
        val BT2020_NCL = doubleArrayOf(1.0, 0.0, 1.4746, 1.0, -0.16455, -0.57135, 1.0, 1.8814, 0.0)
        fun inv(m: DoubleArray): DoubleArray {
            val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
            val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
            return doubleArrayOf((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det, (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det, (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det)
        }
        fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { val i = it / 3; val j = it % 3; a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j] }
        fun colMajor(m: DoubleArray) = FloatArray(9) { m[(it % 3) * 3 + it / 3].toFloat() }
        fun pqEotf(e: Double): Double { val p = e.coerceAtLeast(0.0).pow(1 / 78.84375); return ((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p)).pow(1 / 0.1593017578125) }
        fun pqOetf(y: Double): Double { val l = y.coerceAtLeast(0.0).pow(0.1593017578125); return ((0.8359375 + 18.8515625 * l) / (1 + 18.6875 * l)).pow(78.84375) }

        const val VERT = """#version 300 es
in vec2 aPos;
out vec2 vUv;
void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
"""
        const val FRAG = """#version 300 es
#extension GL_EXT_YUV_target : require
precision highp float;
precision highp int;
in vec2 vUv;
out vec4 outColor;
uniform __samplerExternal2DY2YEXT uTex;
uniform highp sampler2D uCoef;
uniform mat4 uM;
uniform int uPacking;
uniform float uEye;
uniform float uGain;
uniform vec4 uPiv[7];
uniform ivec3 uNum;
uniform mat3 uYcc;
uniform vec3 uOff;
uniform mat3 uLms;
uniform mat3 uOut;
uniform vec4 uTone;
uniform float uScale;
uniform int uMode;
uniform int uPq;

const float M1 = 0.1593017578125, M2 = 78.84375, C1 = 0.8359375, C2 = 18.8515625, C3 = 18.6875;
vec3 pqEotf(vec3 e) { e = pow(max(e, 0.0), vec3(1.0 / M2)); return pow(max(e - C1, 0.0) / (C2 - C3 * e), vec3(1.0 / M1)); }
vec3 pqOetf(vec3 l) { l = pow(max(l, 0.0), vec3(M1)); return pow((C1 + C2 * l) / (1.0 + C3 * l), vec3(M2)); }
float piv(int c, int k) { int i = c * 9 + k; return uPiv[i / 4][i % 4]; }

// one component of the RPU's reshaping: a polynomial or an MMR (all three input components) per piece
float reshape(int c, vec3 sig) {
    int n = uNum[c];
    float s = clamp(sig[c], piv(c, 0), piv(c, n - 1));
    int p = 0;
    for (int k = 1; k < 8; k++) if (k < n - 1 && s >= piv(c, k)) p = k;
    int row = c * 8 + p;
    vec4 a = texelFetch(uCoef, ivec2(0, row), 0);
    float r;
    if (a.w < 0.5) r = a.x + s * (a.y + s * a.z);
    else {
        vec3 t0 = sig;
        vec4 t1 = vec4(sig.x * sig.y, sig.x * sig.z, sig.y * sig.z, sig.x * sig.y * sig.z);
        r = texelFetch(uCoef, ivec2(1, row), 0).x;
        vec3 p0 = t0; vec4 p1 = t1;
        for (int o = 0; o < 3; o++) {
            if (float(o) >= a.w) break;
            r += dot(texelFetch(uCoef, ivec2(2 + o * 2, row), 0).xyz, p0) + dot(texelFetch(uCoef, ivec2(3 + o * 2, row), 0), p1);
            p0 *= t0; p1 *= t1;
        }
    }
    return clamp(r, 0.0, 1.0);
}

// BT.2390 knee in PQ, on the scene's range (libplacebo's knee offset of 1)
float tone(float x) {
    float smin = uTone.x, smax = uTone.y;
    float maxl = (uTone.z - smin) / (smax - smin);
    float ks = 2.0 * maxl - 1.0;
    float e = (clamp(x, smin, smax) - smin) / (smax - smin);
    if (ks < 1.0 && e > ks) {
        float tb = (e - ks) / (1.0 - ks); float tb2 = tb * tb; float tb3 = tb2 * tb;
        e = (2.0 * tb3 - 3.0 * tb2 + 1.0) * ks + (tb3 - 2.0 * tb2 + tb) * (1.0 - ks) + (-2.0 * tb3 + 3.0 * tb2) * maxl;
    }
    return x < smin ? x : e * (smax - smin) + smin;
}

const mat3 LMS2IPT = mat3(0.4, 4.455, 0.8056, 0.4, -4.851, 0.3572, 0.2, 0.396, -1.1628);

void main() {
    vec2 uv = vUv;
    if (uPacking == 1) uv.x = (uv.x + uEye) * 0.5;
    else if (uPacking == 2) uv.y = (uv.y + 1.0 - uEye) * 0.5;
    vec3 sig = texture(uTex, (uM * vec4(uv, 0.0, 1.0)).xy).xyz;
    vec3 lms;
    if (uMode == 0) {
        vec3 v = vec3(reshape(0, sig), reshape(1, sig), reshape(2, sig));
        lms = uLms * pqEotf(uYcc * (v - uOff));
    } else {
        // HDR10: limited-range 10-bit BT.2020 Y'CbCr, PQ
        vec3 e = (sig * 1023.0 - vec3(64.0, 512.0, 512.0)) / vec3(876.0, 896.0, 896.0);
        lms = uLms * pqEotf(uYcc * e);
    }
    if (uTone.w > 0.5) {
        vec3 ipt = LMS2IPT * pqOetf(lms);
        float i0 = ipt.x; float i1 = tone(i0);
        vec2 hull = vec2(i0, i1); hull = ((hull - 6.0) * hull + 9.0) * hull;
        ipt.yz *= min(i1 > 1e-6 ? i0 / i1 : 1.0, hull.x > 1e-9 ? hull.y / hull.x : 1.0);
        ipt.x = i1;
        lms = pqEotf(inverse(LMS2IPT) * ipt);
    }
    vec3 rgb;
    if (uPq == 1) rgb = pqOetf(clamp(uOut * lms, 0.0, 1.0) * uGain);     // HDR surface: absolute PQ, BT.2020
    else rgb = pow(clamp(uOut * lms * uScale, 0.0, 1.0), vec3(1.0 / 2.4)) * uGain;
    // a little noise before the surface, against banding in dark gradients
    float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
    outColor = vec4(rgb + n / (uPq == 1 ? 1023.0 : 255.0), 1.0);
}
"""
    }
}
