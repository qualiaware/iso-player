package cc.qualia.depthplay

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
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
    // ---- VR depth for 6DoF: how far apart each spot is between the eyes, on a small grid, read back a few times a second
    @Volatile var depthOn = false
    @Volatile var onDepth: ((FloatArray, Int, Int) -> Unit)? = null
    private var progDepth = 0
    private val depthTex = IntArray(1); private val depthFbo = IntArray(1); private var depthReady = false
    private var depthFrame = 0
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
    /** Cutout (chroma key): pixels close to [keyRgb] turn black, which the glasses show as clear. keyOn false leaves the picture as it is. */
    @Volatile var keyOn = false
    @Volatile var keyRgb = floatArrayOf(0.1f, 0.8f, 0.2f)
    @Volatile var keyTol = 0.12f
    @Volatile var keySoft = 0.08f
    /** A colour to read off the picture (0..1 across and down one eye's picture), for the cutout's colour picker. */
    @Volatile private var pickAt: FloatArray? = null
    private var onPicked: ((FloatArray) -> Unit)? = null
    fun pick(u: Float, v: Float, done: (FloatArray) -> Unit) { onPicked = done; pickAt = floatArrayOf(u, v); redraw() }
    /** Guess the backdrop colour from the picture's borders (where a green or blue screen almost always is). */
    fun detectKey(done: (FloatArray?) -> Unit) { onDetected = done; detect = true; redraw() }
    @Volatile private var detect = false
    private var onDetected: ((FloatArray?) -> Unit)? = null

    /** The most common strongly coloured hue round the edges of one eye's picture, as an average colour; null if there's none. */
    private fun borderColour(eyeW: Int, hh: Int): FloatArray? {
        val bins = Array(12) { FloatArray(4) }       // per 30° of hue: r, g, b sums and a count
        val hsv = FloatArray(3)
        fun band(x: Int, y: Int, bw: Int, bh: Int) {
            val b = ByteBuffer.allocateDirect(bw * bh * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(x, y, bw, bh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
            for (i in 0 until bw * bh step 7) {
                val r = b.get(i * 4).toInt() and 0xff; val g = b.get(i * 4 + 1).toInt() and 0xff; val bl = b.get(i * 4 + 2).toInt() and 0xff
                android.graphics.Color.RGBToHSV(r, g, bl, hsv)
                if (hsv[1] < 0.3f || hsv[2] < 0.12f) continue
                val k = ((hsv[0] / 30f).toInt()).coerceIn(0, 11)
                bins[k][0] += r / 255f; bins[k][1] += g / 255f; bins[k][2] += bl / 255f; bins[k][3] += 1f
            }
        }
        val t = 6
        band((eyeW * 0.03f).toInt(), 0, t, hh); band((eyeW * 0.97f).toInt() - t, 0, t, hh)
        band(0, (hh * 0.03f).toInt(), eyeW, t); band(0, (hh * 0.97f).toInt() - t, eyeW, t)
        val best = bins.maxByOrNull { it[3] } ?: return null
        if (best[3] < 40f) return null
        return floatArrayOf(best[0] / best[3], best[1] / best[3], best[2] / best[3])
    }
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
    /** Dolby Vision profile 5: 0 off, 1 on (the picture is IPT-PQ-c2 and each frame's RPU says how to undo it). */
    @Volatile var dv = 0
    private var rpu: DoviRpu? = null
    /** dv 2 (a PQ picture without RPU processing): its brightest, from the file's HDR10 metadata. */
    @Volatile var peakNits = 1000f
    private var lastSurface: Surface? = null
    private var p3Ok = false
    private var pqOk = false
    private var cfg10: EGLConfig? = null
    @Volatile var outBits = 8; private set
    /** Debugging: when set, the first keyframes drawn as Dolby Vision are saved here as raw RGBA (bottom row first). */
    @Volatile var dumpDir: java.io.File? = null
    private var dumped = 0
    private val dovi = DoviGl()
    private var doviOk = false
    private var gles3 = false
    /** Why Dolby Vision can't be shown properly here, or empty. */
    val dvStatus: String get() = dovi.status
    val dvProblem: String get() = if (doviOk) "" else dovi.error.ifEmpty { "no OpenGL ES 3" }
    /**
     * The eyes come one after the other from the decoder (a folded MV-HEVC stream, see [Fold]): left, then right, as separate
     * pictures. Each is drawn, with its colour processing, into a texture of its own, and the pair goes to the screen when
     * the right one has come.
     */
    @Volatile var seq = false
    private val eyeTex = IntArray(2); private val eyeFbo = IntArray(2); private var eyeW = 0; private var eyeH = 0; private var eyeBits = 0
    private var progBlit = 0
    private var leftPts = -1L; private var lastEye = 1; private var flat = true; private var haveEyes = false
    /** Pairs shown, and left pictures shown on their own because no right one followed (paused after a seek, or one was dropped). */
    @Volatile var pairs = 0L; private set
    @Volatile var lonelyLefts = 0L; private set
    private val lonely = Runnable { if (!dead && seq && haveEyes) try { flat = true; lonelyLefts++; present() } catch (t: Throwable) { error = t.toString() } }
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
        // OpenGL ES 3 where there is one (Dolby Vision needs it), else 2 as before
        for (es3 in listOf(true, false)) {
            val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, if (es3) 0x40 /* EGL_OPENGL_ES3_BIT_KHR */ else EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE)
            if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0) || n[0] == 0) continue
            cfg = cfgs[0]
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (es3) 3 else 2, EGL14.EGL_NONE), 0)
            if (ctx != EGL14.EGL_NO_CONTEXT) { gles3 = es3; break }
        }
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        idle = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, idle, idle, ctx)) { "eglMakeCurrent" }
        val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
        Log.i("isoplayer", "filegl: ${GLES20.glGetString(GLES20.GL_VERSION)} / ${GLES20.glGetString(GLES20.GL_RENDERER)} yuv_target=${ext.contains("GL_EXT_YUV_target")} external_essl3=${ext.contains("GL_OES_EGL_image_external_essl3")}")
        prog = program(VERT, HEAD + COLOR)
        doviOk = gles3 && dovi.init(ext)
        val eglExt = EGL14.eglQueryString(dpy, EGL14.EGL_EXTENSIONS) ?: ""
        p3Ok = eglExt.contains("EGL_EXT_gl_colorspace_display_p3_passthrough")
        pqOk = eglExt.contains("EGL_EXT_gl_colorspace_bt2020_pq")
        if (gles3) {
            val c = arrayOfNulls<EGLConfig>(1); val k = IntArray(1)
            val a = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2, EGL14.EGL_NONE)
            if (EGL14.eglChooseConfig(dpy, a, 0, c, 0, 1, k, 0) && k[0] > 0) {
                val r = IntArray(1); EGL14.eglGetConfigAttrib(dpy, c[0], EGL14.EGL_RED_SIZE, r, 0)
                if (r[0] == 10) cfg10 = c[0]
            }
        }
        Log.i("isoplayer", "filegl: P3 surfaces ${if (p3Ok) "yes" else "no"}, PQ surfaces ${if (pqOk) "yes" else "no"}, 10-bit config ${cfg10 != null}")
        Log.i("isoplayer", "filegl: es3=$gles3 dolby vision shader=" + (if (doviOk) "ok" else dovi.error))
        try { progMatch = program(VERT, HEAD + MATCH); progFill = program(VERT, HEAD + FILL) } catch (t: Throwable) { error = "anaglyph match: $t"; progMatch = 0 }
        try { progBlit = program(VERT, "precision mediump float; varying vec2 vUv; uniform sampler2D uT; void main() { gl_FragColor = texture2D(uT, vUv); }") } catch (t: Throwable) { Log.i("isoplayer", "filegl: blit shader: $t"); progBlit = 0 }
        try { progDepth = program(VERT, HEAD + DEPTH) } catch (t: Throwable) { Log.i("isoplayer", "filegl: depth shader: $t"); progDepth = 0 }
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
                lastSurface = surface
                if (surface != null && surface.isValid) {
                    // The surface is tagged with what its values mean, so the system can show them: Display P3 (passed
                    // through as written), or BT.2020 PQ for HDR (10 bits a channel where the driver allows)
                    fun make(c: EGLConfig?, space: Int): Boolean {
                        val w = EGL14.eglCreateWindowSurface(dpy, c, surface, if (space != 0) intArrayOf(0x309D /* EGL_GL_COLORSPACE_KHR */, space, EGL14.EGL_NONE) else intArrayOf(EGL14.EGL_NONE), 0)
                        if (w == EGL14.EGL_NO_SURFACE) return false
                        if (!EGL14.eglMakeCurrent(dpy, w, w, ctx)) { EGL14.eglMakeCurrent(dpy, idle, idle, ctx); EGL14.eglDestroySurface(dpy, w); return false }
                        win = w; return true
                    }
                    val want = if (dv != 0) HdrOut.want else 0
                    HdrOut.mode = when {
                        want == 2 && pqOk && cfg10 != null && make(cfg10, 0x3340 /* BT2020_PQ_EXT */) -> 2.also { outBits = 10 }
                        want == 2 && pqOk && make(cfg, 0x3340) -> 2.also { outBits = 8 }
                        want >= 1 && p3Ok && make(cfg, 0x3490 /* DISPLAY_P3_PASSTHROUGH_EXT */) -> 1.also { outBits = 8 }
                        make(cfg, 0) -> 0.also { outBits = 8 }
                        else -> 0
                    }
                    Log.i("isoplayer", "filegl: output surface ${HdrOut.name}, $outBits bits" + if (want != HdrOut.mode) " (asked for mode $want)" else "")
                    if (win == EGL14.EGL_NO_SURFACE) error = "window surface " + EGL14.eglGetError()
                }
                if (haveFrame) draw()
            } catch (t: Throwable) { error = t.toString() }
        }
    }

    /** Makes the output surface again (after the P3 setting changed). */
    fun refreshOutput() { val s = lastSurface; if (s != null) setOutput(s) }

    /** Draws the last frame again, after a setting changed while paused. */
    fun redraw() { h.post { if (!dead && haveFrame) try { draw() } catch (t: Throwable) { error = t.toString() } } }

    private fun frame() {
        if (dead) return
        try {
            val out = if (win != EGL14.EGL_NO_SURFACE) win else idle
            EGL14.eglMakeCurrent(dpy, out, out, ctx)
            st?.updateTexImage(); st?.getTransformMatrix(mtx); haveFrame = true
            if (dv == 1 || seq) rpu = DvTap.forFrame(st?.timestamp ?: 0L)
            if (seq && progBlit != 0) eyeFrame(DvTap.lastPts) else draw()
        } catch (t: Throwable) { error = t.toString() }
    }

    /** One eye's picture has come: [pts] is its time, whose last two bits say which eye (0 left, 2 right). */
    private fun eyeFrame(pts: Long) {
        val eye = if (pts >= 0) (if ((pts and 3L) == 2L) 1 else 0) else 1 - lastEye
        lastEye = eye
        val bits = if (outBits == 10 && gles3) 10 else 8
        val w = srcW.coerceIn(16, 4096); val hh = srcH.coerceIn(16, 4096)
        if (eyeTex[0] == 0 || eyeW != w || eyeH != hh || eyeBits != bits) {
            if (eyeTex[0] != 0) { GLES20.glDeleteTextures(2, eyeTex, 0); GLES20.glDeleteFramebuffers(2, eyeFbo, 0) }
            GLES20.glGenTextures(2, eyeTex, 0); GLES20.glGenFramebuffers(2, eyeFbo, 0)
            for (e in 0..1) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, eyeTex[e])
                if (bits == 10) GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGB10_A2, w, hh, 0, GLES20.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, null)
                else GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, hh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, eyeFbo[e])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, eyeTex[e], 0)
                GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            eyeW = w; eyeH = hh; eyeBits = bits; haveEyes = false
            Log.i("isoplayer", "filegl: eye textures ${w}x$hh, $bits bits")
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, eyeFbo[eye])
        GLES20.glViewport(0, 0, eyeW, eyeH)
        val r = rpu
        if (dv == 1 && doviOk && r != null) {
            GLES20.glUseProgram(dovi.prog)
            GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            dovi.use(r, peakNits, tex, mtx, 0, 0f, brightness); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } else if (dv == 1 && doviOk) {
            GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)      // no metadata yet: black, not purple and green
        } else {
            GLES20.glUseProgram(prog); common(prog)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uPacking"), 0); GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGain"), brightness)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uKeyOn"), 0f); GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uMode"), 3)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uEye"), 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        haveEyes = true
        h.removeCallbacks(lonely)
        if (eye == 0) {
            leftPts = pts
            if (!twoEyes) { flat = true; present() } else h.postDelayed(lonely, 90)      // a right picture normally follows within half a frame
        } else if (twoEyes && (pts < 0 || leftPts < 0 || pts - leftPts in 1..60_000)) { flat = false; pairs++; present() }
        // a right picture whose left one was dropped isn't shown: the two eyes would be from different moments
    }

    /** The two eye textures to the screen, side by side (or the left one alone: [flat]). */
    private fun present() {
        if (win == EGL14.EGL_NO_SURFACE || !haveEyes) return
        EGL14.eglMakeCurrent(dpy, win, win, ctx)
        val q = IntArray(2)
        EGL14.eglQuerySurface(dpy, win, EGL14.EGL_WIDTH, q, 0); EGL14.eglQuerySurface(dpy, win, EGL14.EGL_HEIGHT, q, 1)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glUseProgram(progBlit)
        GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlit, "uT"), 0)
        fun eye(e: Int) { GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, eyeTex[if (flat) 0 else e]); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4) }
        if (twoEyes) for (e in 0..1) { GLES20.glViewport(if (e == 0) 0 else q[0] / 2, 0, q[0] / 2, q[1]); eye(if (swap) 1 - e else e) }
        else { GLES20.glViewport(0, 0, q[0], q[1]); eye(0) }
        EGL14.eglSwapBuffers(dpy, win)
        frames++
    }

    private fun draw() {
        if (win == EGL14.EGL_NO_SURFACE) return
        if (seq && progBlit != 0) { present(); return }
        EGL14.eglMakeCurrent(dpy, win, win, ctx)
        val q = IntArray(2)
        EGL14.eglQuerySurface(dpy, win, EGL14.EGL_WIDTH, q, 0); EGL14.eglQuerySurface(dpy, win, EGL14.EGL_HEIGHT, q, 1)
        val w = q[0]; val hh = q[1]
        val auto = packing == 3 && anaMode == 0 && progMatch != 0
        if (auto) maps()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val r = rpu
        if (dv == 1 && doviOk && r == null) {
            // a Dolby Vision frame without its metadata would show raw (purple and green): black until it arrives
            GLES20.glViewport(0, 0, w, hh); GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(dpy, win)
            return
        }
        if (dv != 0 && doviOk && (r != null || dv == 2)) {
            GLES20.glUseProgram(dovi.prog)
            GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            fun eye(content: Int) { dovi.use(if (dv == 1) r else null, peakNits, tex, mtx, packing.coerceAtMost(2), content.toFloat(), brightness); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4) }
            if (twoEyes) for (e in 0..1) { GLES20.glViewport(if (e == 0) 0 else w / 2, 0, w / 2, hh); eye(if (swap) 1 - e else e) }
            else { GLES20.glViewport(0, 0, w, hh); eye(if (swap) 1 else 0) }
            dumpDir?.let { d -> if (dumped < 3 && frames > 48 && DvTap.lastKey) dump(d, w, hh) }
            EGL14.eglSwapBuffers(dpy, win)
            frames++
            return
        }
        if (depthOn && progDepth != 0 && packing in 1..2 && depthFrame++ % 6 == 0) depthPass()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glUseProgram(prog)
        common(prog)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uPacking"), packing)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGain"), brightness)
        // a colour pick reads the picture as it is, so this one frame is drawn without the key
        val pk = pickAt; val det = detect
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uKeyOn"), if (keyOn && pk == null && !det) 1f else 0f)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uKey"), keyRgb[0], keyRgb[1], keyRgb[2])
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uKeyTol"), keyTol)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uKeySoft"), keySoft)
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
        if (pk != null) {
            // average a small patch round the spot, in the left eye's picture (GL counts rows from the bottom)
            val eyeW = if (twoEyes) w / 2 else w
            val x = (pk[0].coerceIn(0f, 1f) * (eyeW - 1)).toInt().coerceIn(2, eyeW - 3); val y = ((1f - pk[1].coerceIn(0f, 1f)) * (hh - 1)).toInt().coerceIn(2, hh - 3)
            val b = ByteBuffer.allocateDirect(5 * 5 * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(x - 2, y - 2, 5, 5, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
            val rgb = FloatArray(3)
            for (i in 0 until 25) for (c in 0..2) rgb[c] += (b.get(i * 4 + c).toInt() and 0xff) / 255f / 25f
            pickAt = null
            val cb = onPicked; onPicked = null
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb?.invoke(rgb) }
            Log.i("isoplayer", "cutout pick at ${pk[0]},${pk[1]}: ${rgb.joinToString()}")
        }
        if (det) {
            val c = borderColour(if (twoEyes) w / 2 else w, hh)
            detect = false
            val cb = onDetected; onDetected = null
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb?.invoke(c) }
            Log.i("isoplayer", "cutout detect: ${c?.joinToString() ?: "nothing strongly coloured round the edges"}")
        }
        EGL14.eglSwapBuffers(dpy, win)
        frames++
        if (pk != null || det) redraw()      // and straight back to the keyed picture
    }

    private fun dump(dir: java.io.File, w: Int, h: Int) {
        try {
            val b = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
            val f = java.io.File(dir, "dv_${DvTap.lastPts}_${w}x${h}_g${brightness}.rgba")
            java.io.FileOutputStream(f).channel.use { it.write(b) }
            dumped++; Log.i("isoplayer", "filegl: saved ${f.name}")
        } catch (t: Throwable) { dumped = 99; Log.i("isoplayer", "filegl: dump failed $t") }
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

    /** The 6DoF depth pass: a DW x DH grid over the left eye, red = disparity (0..1 of the search range), green = confidence. */
    private fun depthPass() {
        try {
            if (!depthReady) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glGenTextures(1, depthTex, 0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex[0])
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, DW, DH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glGenFramebuffers(1, depthFbo, 0); GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, depthFbo[0])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, depthTex[0], 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                depthReady = true
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, depthFbo[0])
            GLES20.glViewport(0, 0, DW, DH)
            GLES20.glUseProgram(progDepth); common(progDepth)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progDepth, "uPacking"), packing)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progDepth, "uStep"), 0.5f / DW)        // patch: 7 samples half a cell apart
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progDepth, "uRow"), 0.5f / DH)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progDepth, "uStepD"), DEPTH_RANGE / 29f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val b = ByteBuffer.allocateDirect(DW * DH * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, DW, DH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
            // rows come bottom first: flip so row 0 is the top of the picture; disparity as a share of the eye's width
            val out = FloatArray(DW * DH * 2)
            for (y in 0 until DH) for (x in 0 until DW) {
                val i = ((DH - 1 - y) * DW + x) * 4; val o = (y * DW + x) * 2
                out[o] = (b.get(i).toInt() and 0xff) / 255f * DEPTH_RANGE; out[o + 1] = (b.get(i + 1).toInt() and 0xff) / 255f
            }
            val cb = onDepth
            if (cb != null) android.os.Handler(android.os.Looper.getMainLooper()).post { cb(out, DW, DH) }
        } catch (t: Throwable) { Log.i("isoplayer", "filegl: depth pass: $t"); depthOn = false }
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
                    try { EGL14.eglMakeCurrent(dpy, idle, idle, ctx); dovi.release() } catch (t: Throwable) { }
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
        /** The depth grid's size, and how far (as a share of an eye's width) the search for the same detail goes. */
        const val DW = 96; const val DH = 48
        const val DEPTH_RANGE = 0.035f
        const val DEPTH = """
// VR depth for 6DoF, at low resolution: for each spot of the left eye's picture, how far left the same detail sits in
// the right eye's picture (with parallel cameras nearer things sit further left on the right). A 7x3 patch of brightness,
// compared by normalised cross-correlation over 32 offsets of uStepD each.
uniform int uPacking;
uniform float uStepD;
vec2 eyeUv(vec2 uv, float eye) {
    if (uPacking == 1) return vec2((uv.x + eye) * 0.5, uv.y);
    return vec2(uv.x, (uv.y + 1.0 - eye) * 0.5);
}
float lum(vec2 uv, float eye) { return dot(px(eyeUv(uv, eye)), vec3(0.299, 0.587, 0.114)); }
void main() {
    float a[21]; float sa = 0.0; float saa = 0.0;
    for (int r = 0; r < 3; r++) for (int i = 0; i < 7; i++) {
        float v = lum(vUv + vec2(float(i - 3) * uStep, float(r - 1) * uRow), 0.0);
        a[r * 7 + i] = v; sa += v; saa += v * v;
    }
    float va = saa - sa * sa / 21.0;
    float best = 0.0; float top = -2.0; float sum = 0.0;
    for (int k = 0; k < 32; k++) {
        float off = -float(k - 2) * uStepD;
        float sb = 0.0; float sbb = 0.0; float sab = 0.0;
        for (int r = 0; r < 3; r++) for (int i = 0; i < 7; i++) {
            float v = lum(vUv + vec2(off + float(i - 3) * uStep, float(r - 1) * uRow), 1.0);
            sb += v; sbb += v * v; sab += a[r * 7 + i] * v;
        }
        float vb = sbb - sb * sb / 21.0;
        float c = (sab - sa * sb / 21.0) / sqrt(max(va * vb, 1e-8));
        sum += c;
        if (c > top) { top = c; best = float(k - 2); }
    }
    // sure when the best match clearly beats the rest and there's detail to match at all
    float conf = clamp((top - sum / 32.0) * 2.0, 0.0, 1.0) * step(0.0004, va);
    gl_FragColor = vec4(clamp(best / 29.0, 0.0, 1.0), conf, 0.0, 1.0);
}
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
uniform float uKeyOn;
uniform vec3 uKey;
uniform float uKeyTol;
uniform float uKeySoft;
// colour without brightness (Cb, Cr): a backdrop keeps its hue in light and shade
vec2 chromaOf(vec3 c) { return vec2(dot(c, vec3(-0.169, -0.331, 0.5)), dot(c, vec3(0.5, -0.419, -0.081))); }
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
    // cutout: what's close to the key colour turns black, with a soft edge, and its colour spill is pulled out of the edges
    // that stay. The glasses are see-through, so black already shows the room. The picture stays opaque: a see-through
    // picture let the other eye's view show through it (the cutout looked doubled).
    float a = 1.0;
    if (uKeyOn > 0.5) {
        a = smoothstep(uKeyTol, uKeyTol + uKeySoft, distance(chromaOf(c), chromaOf(uKey)));
        c = mix(c, vec3(dot(c, vec3(0.299, 0.587, 0.114))), (1.0 - a) * 0.7);
    }
    gl_FragColor = vec4(c * uGain * a, 1.0);
}
"""

    }
}
