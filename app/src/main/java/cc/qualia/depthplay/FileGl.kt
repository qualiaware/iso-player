package cc.qualia.depthplay

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The app's own renderer for video files. The decoder draws into [input]; each frame is then redrawn onto the
 * screen's surface as two eyes side by side. Going through here is what lets a file have its eyes swapped,
 * its brightness changed, or a red/cyan anaglyph picture pulled apart into a left and a right eye.
 */
class FileGl {
    private val thread = HandlerThread("filegl").apply { start() }
    private val h = Handler(thread.looper)
    private var dpy = EGL14.EGL_NO_DISPLAY
    private var ctx = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var win = EGL14.EGL_NO_SURFACE
    private var idle = EGL14.EGL_NO_SURFACE
    private var tex = 0
    private var st: SurfaceTexture? = null
    private var prog = 0
    private var progMatch = 0
    private var progFill = 0
    // Anaglyph auto colour: per eye, a quarter-size map of how far the other tint is offset, raw and filled in.
    private val mapRaw = IntArray(2); private val mapFill = IntArray(2); private val fbo = IntArray(4)
    private var mapW = 0; private var mapH = 0
    private val mtx = FloatArray(16)
    private var haveFrame = false
    private var dead = false

    /** What the decoder should draw into. */
    var input: Surface? = null; private set
    /** How the two eyes are packed in the file: 0 one picture, 1 side by side, 2 over-under, 3 red/cyan anaglyph. */
    @Volatile var packing = 0
    @Volatile var swap = false
    /** Anaglyph glasses the file was made for: 0 red/cyan, 1 green/magenta, 2 amber/blue. */
    @Volatile var anaType = 0
    /** Anaglyph colour, as the shader numbers it: 0 auto match (experimental), 1 line-up, 2 black and white, 3 simple colour. */
    @Volatile var anaMode = 3
    /** Anaglyph: how far apart the two tints sit for things at screen depth, as a fraction of the picture width. */
    @Volatile var anaShift = 0f
    /** Size of the decoded picture, for the anaglyph match (which works in steps of a few pixels). */
    @Volatile var srcW = 1920
    @Volatile var srcH = 1080
    @Volatile var brightness = 1f
    /** False draws one eye across the whole surface, for a flat 2D screen. */
    @Volatile var twoEyes = true
    @Volatile var frames = 0L; private set
    @Volatile var error = ""; private set

    fun start(): Boolean {
        val done = CountDownLatch(1)
        h.post { try { init() } catch (t: Throwable) { error = t.toString(); Log.i("isoplayer", "filegl: $t") }; done.countDown() }
        done.await(3, TimeUnit.SECONDS)
        return input != null
    }

    private fun init() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "eglInitialize" }
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        cfg = cfgs[0]
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        idle = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, idle, idle, ctx)) { "eglMakeCurrent" }
        prog = program(VERT, HEAD + COLOR)
        try { progMatch = program(VERT, HEAD + MATCH); progFill = program(VERT, HEAD + FILL) } catch (t: Throwable) { error = "anaglyph match: $t"; progMatch = 0 }
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val s = SurfaceTexture(tex)
        s.setOnFrameAvailableListener({ frame() }, h)
        st = s
        input = Surface(s)
    }

    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val id = GLES20.glCreateShader(type); GLES20.glShaderSource(id, src); GLES20.glCompileShader(id)
            val ok = IntArray(1); GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(id) }
            return id
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glBindAttribLocation(p, 0, "aPos"); GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    /** Points the renderer at the screen's surface, or at nothing (frames are still taken from the decoder so it never stalls). */
    fun setOutput(surface: Surface?) {
        h.post {
            if (dead || ctx == EGL14.EGL_NO_CONTEXT) return@post
            try {
                EGL14.eglMakeCurrent(dpy, idle, idle, ctx)
                if (win != EGL14.EGL_NO_SURFACE) { EGL14.eglDestroySurface(dpy, win); win = EGL14.EGL_NO_SURFACE }
                if (surface != null && surface.isValid) {
                    win = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
                    if (win == EGL14.EGL_NO_SURFACE) error = "window surface " + EGL14.eglGetError()
                }
                if (haveFrame) draw()
            } catch (t: Throwable) { error = t.toString() }
        }
    }

    /** Draws the last frame again, after a setting changed while paused. */
    fun redraw() { h.post { if (!dead && haveFrame) try { draw() } catch (t: Throwable) { error = t.toString() } } }

    private fun frame() {
        if (dead) return
        try {
            val out = if (win != EGL14.EGL_NO_SURFACE) win else idle
            EGL14.eglMakeCurrent(dpy, out, out, ctx)
            st?.updateTexImage(); st?.getTransformMatrix(mtx); haveFrame = true
            draw()
        } catch (t: Throwable) { error = t.toString() }
    }

    private fun draw() {
        if (win == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(dpy, win, win, ctx)
        val q = IntArray(2)
        EGL14.eglQuerySurface(dpy, win, EGL14.EGL_WIDTH, q, 0); EGL14.eglQuerySurface(dpy, win, EGL14.EGL_HEIGHT, q, 1)
        val w = q[0]; val hh = q[1]
        val auto = packing == 3 && anaMode == 0 && progMatch != 0
        if (auto) maps()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glUseProgram(prog)
        common(prog)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uPacking"), packing)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGain"), brightness)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uMode"), if (auto) 0 else if (anaMode == 0) 3 else anaMode)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uD"), 1)
        val eye = GLES20.glGetUniformLocation(prog, "uEye")
        fun one(content: Int) {
            GLES20.glUniform1f(eye, content.toFloat())
            if (auto) { GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mapFill[content]); GLES20.glActiveTexture(GLES20.GL_TEXTURE0) }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        if (twoEyes) for (e in 0..1) { GLES20.glViewport(if (e == 0) 0 else w / 2, 0, w / 2, hh); one(if (swap) 1 - e else e) }
        else { GLES20.glViewport(0, 0, w, hh); one(if (swap) 1 else 0) }
        EGL14.eglSwapBuffers(dpy, win)
        frames++
    }

    private fun common(p: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uM"), 1, false, mtx, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uAna"), anaType)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uShift"), anaShift)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uStep"), 3f / srcW.coerceAtLeast(16))
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uRow"), 4f / srcH.coerceAtLeast(16))
        GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
    }

    /** The two quarter-size passes for anaglyph auto colour: find the offsets, then fill in the unsure spots. */
    private fun maps() {
        val mw = (srcW + 3) / 4; val mh = (srcH + 3) / 4
        if (mw != mapW || mh != mapH) {
            if (mapW != 0) { GLES20.glDeleteTextures(2, mapRaw, 0); GLES20.glDeleteTextures(2, mapFill, 0); GLES20.glDeleteFramebuffers(4, fbo, 0) }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glGenTextures(2, mapRaw, 0); GLES20.glGenTextures(2, mapFill, 0); GLES20.glGenFramebuffers(4, fbo, 0)
            for (k in 0..3) {
                val t = if (k < 2) mapRaw[k] else mapFill[k - 2]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, mw, mh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                for ((p, v) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE))
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, v)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[k])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t, 0)
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            mapW = mw; mapH = mh
        }
        GLES20.glViewport(0, 0, mw, mh)
        for (e in 0..1) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[e])
            GLES20.glUseProgram(progMatch); common(progMatch)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progMatch, "uEye"), e.toFloat())
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[2 + e])
            GLES20.glUseProgram(progFill); common(progFill)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFill, "uEye"), e.toFloat())
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mapRaw[e]); GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progFill, "uD"), 1)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progFill, "uTexel"), 1f / mw, 1f / mh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    fun release() {
        h.post {
            dead = true
            try {
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (win != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, win)
                    if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, idle)
                    if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                }
                input?.release(); st?.release()
            } catch (t: Throwable) { }
            thread.quitSafely()
        }
    }

    private companion object {
        val QUAD = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        const val VERT = "attribute vec2 aPos; varying vec2 vUv; void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }"
        // vUv has (0,0) at the bottom left of the picture as you look at it; uM turns that into the decoder's own coordinates.
        const val HEAD = """#extension GL_OES_EGL_image_external : require
#define SAMPLER samplerExternalOES
#define TEX texture2D
precision highp float;
varying vec2 vUv;
uniform SAMPLER uTex;
uniform mat4 uM;
uniform float uEye;
uniform int uAna;
uniform float uShift;
uniform float uStep;
uniform float uRow;
vec3 px(vec2 uv) { return TEX(uTex, (uM * vec4(uv, 0.0, 1.0)).xy).rgb; }
float sig(vec3 c, vec3 m) { return dot(c, m) / dot(m, vec3(1.0)); }
vec3 maskL() { return uAna == 0 ? vec3(1.0, 0.0, 0.0) : (uAna == 1 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 1.0, 0.0)); }
vec3 ownMask() { return uEye < 0.5 ? maskL() : vec3(1.0) - maskL(); }
float baseShift() { return (uEye < 0.5 ? 1.0 : -1.0) * uShift; }
"""
        const val MATCH = """
// Pass 1, at a quarter of the resolution: for each spot, which horizontal offset in the other eye's channels looks most
// like this eye's channels around it (normalised cross-correlation over a 7x3 patch, 25 candidates, sub-step refined).
void main() {
    vec3 own = ownMask(); vec3 other = vec3(1.0) - own;
    float base = baseShift();
    float sb[25]; float sbb[25]; float sab[25];
    for (int j = 0; j < 25; j++) { sb[j] = 0.0; sbb[j] = 0.0; sab[j] = 0.0; }
    float sa = 0.0; float saa = 0.0;
    for (int r = 0; r < 3; r++) {
        float y = float(r - 1) * uRow;
        float a[7]; float b[31];
        for (int i = 0; i < 7; i++) { a[i] = sig(px(vUv + vec2(float(i - 3) * uStep, y)), own); sa += a[i]; saa += a[i] * a[i]; }
        for (int k = 0; k < 31; k++) b[k] = sig(px(vUv + vec2(base + float(k - 15) * uStep, y)), other);
        for (int j = 0; j < 25; j++) {
            for (int i = 0; i < 7; i++) { float v = b[j + i]; sb[j] += v; sbb[j] += v * v; sab[j] += a[i] * v; }
        }
    }
    float n = 21.0;
    float va = saa - sa * sa / n;
    float best = 0.0; float top = -2.0; float sm = 0.0; float sp = 0.0;
    float prev = -2.0;
    for (int j = 0; j < 25; j++) {
        float vb = sbb[j] - sb[j] * sb[j] / n;
        float s = (sab[j] - sa * sb[j] / n) / sqrt(max(va * vb, 1e-8));
        sab[j] = s;
    }
    for (int j = 0; j < 25; j++) {
        float s = sab[j] - 0.004 * abs(float(j - 12));
        if (s > top) { top = s; best = float(j); }
    }
    // refine between steps with a parabola through the best score and its neighbours
    float d = best - 12.0;
    for (int j = 1; j < 24; j++) {
        if (float(j) == best) {
            float s0 = sab[j - 1]; float s1 = sab[j]; float s2 = sab[j + 1];
            float den = s0 - 2.0 * s1 + s2;
            if (den < -1e-4) d += clamp(0.5 * (s0 - s2) / den, -0.5, 0.5);
        }
    }
    float conf = va > 0.00015 ? clamp((top - 0.5) * 2.5, 0.0, 1.0) : 0.0;
    gl_FragColor = vec4(d / 26.0 + 0.5, conf, 0.0, 1.0);
}
"""
        const val FILL = """
// Pass 2: spread confident matches into flat, unsure patches (confidence-weighted 5x5 average).
uniform sampler2D uD;
uniform vec2 uTexel;
void main() {
    float sw = 0.0; float sd = 0.0;
    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
        vec4 t = texture2D(uD, vUv + vec2(float(x), float(y)) * uTexel);
        float w = t.g * (x == 0 && y == 0 ? 2.0 : 1.0) + 1e-4;
        sw += w; sd += w * t.r;
    }
    gl_FragColor = vec4(sd / sw, 0.0, 0.0, 1.0);
}
"""
        const val COLOR = """
// Last pass, full size: draws one eye. For anaglyph, this eye's channels from here and the other eye's channels from
// where the match pass found the same spot.
uniform int uPacking;
uniform int uMode;
uniform float uGain;
uniform sampler2D uD;
void main() {
    vec2 uv = vUv;
    if (uPacking == 1) uv.x = (uv.x + uEye) * 0.5;
    else if (uPacking == 2) uv.y = (uv.y + 1.0 - uEye) * 0.5;
    vec3 c = px(uv);
    if (uPacking == 3) {
        vec3 own = ownMask(); vec3 other = vec3(1.0) - own;
        if (uMode == 2) c = vec3(sig(c, own));
        else if (uMode == 3) {
            // simple colour: each eye's brightness, with the overall tint of the frame laid back over it
            vec3 chroma = c - vec3(dot(c, vec3(0.299, 0.587, 0.114)));
            c = clamp(vec3(sig(c, own)) + chroma, 0.0, 1.0);
        }
        else {
            float d = uMode == 0 ? (texture2D(uD, uv).r - 0.5) * 26.0 : 0.0;
            c = c * own + px(uv + vec2(baseShift() + d * uStep, 0.0)) * other;
        }
    }
    gl_FragColor = vec4(c * uGain, 1.0);
}
"""

    }
}
