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
    /** Anaglyph: put back the colour that can be guessed from the two tints, instead of plain black and white. */
    @Volatile var anaColor = true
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
        prog = program(VERT, FRAG)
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
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uM"), 1, false, mtx, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uPacking"), packing)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uGain"), brightness)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uAna"), anaType)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uAnaColor"), if (anaColor) 1f else 0f)
        GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        val eye = GLES20.glGetUniformLocation(prog, "uEye")
        if (twoEyes) for (e in 0..1) {
            GLES20.glViewport(if (e == 0) 0 else w / 2, 0, w / 2, hh)
            GLES20.glUniform1f(eye, if (swap) 1f - e else e.toFloat())
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } else {
            GLES20.glViewport(0, 0, w, hh); GLES20.glUniform1f(eye, if (swap) 1f else 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGL14.eglSwapBuffers(dpy, win)
        frames++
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
        const val FRAG = """#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uM;
uniform int uPacking;
uniform float uEye;
uniform float uGain;
uniform int uAna;
uniform float uAnaColor;
void main() {
    vec2 uv = vUv;
    if (uPacking == 1) uv.x = (uv.x + uEye) * 0.5;
    else if (uPacking == 2) uv.y = (uv.y + 1.0 - uEye) * 0.5;
    vec3 c = texture2D(uTex, (uM * vec4(uv, 0.0, 1.0)).xy).rgb;
    if (uPacking == 3) {
        // Each eye's picture is the brightness of its own tint. The colour that survives in the combined picture is
        // laid back over both, which is right wherever the two eyes agree and fringes a little where they don't.
        float l = uAna == 0 ? c.r : (uAna == 1 ? c.g : (c.r + c.g) * 0.5);
        float r = uAna == 0 ? (c.g + c.b) * 0.5 : (uAna == 1 ? (c.r + c.b) * 0.5 : c.b);
        float g = uEye < 0.5 ? l : r;
        vec3 chroma = c - vec3(dot(c, vec3(0.299, 0.587, 0.114)));
        c = clamp(vec3(g) + chroma * uAnaColor, 0.0, 1.0);
    }
    gl_FragColor = vec4(c * uGain, 1.0);
}"""
    }
}
