// Renders one decoded frame through the real scene code with Mesa and writes the result as PPM images.
// rendertest <iso> <frameNo> <out-prefix> [zoom] [mode]
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <thread>
#include "player.h"
#include "scene_gl.h"

static void save(const char* path, int w, int h) {
    std::vector<uint8_t> px((size_t)w * h * 4);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    FILE* f = fopen(path, "wb");
    fprintf(f, "P6\n%d %d\n255\n", w, h);
    for (int y = h - 1; y >= 0; y--) for (int x = 0; x < w; x++) fwrite(&px[((size_t)y * w + x) * 4], 1, 3, f);
    fclose(f);
}

int main(int argc, char** argv) {
    if (argc < 4) return 1;
    EGLDisplay dpy = eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, nullptr);
    if (!eglInitialize(dpy, nullptr, nullptr)) { printf("no EGL\n"); return 2; }
    const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLConfig cfg; EGLint n;
    eglChooseConfig(dpy, ca, &cfg, 1, &n);
    const EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, xa);
    const EGLint pa[] = {EGL_WIDTH, 4, EGL_HEIGHT, 4, EGL_NONE};
    EGLSurface pb = eglCreatePbufferSurface(dpy, cfg, pa);
    eglMakeCurrent(dpy, pb, pb, ctx);
    printf("GL: %s\n", (const char*)glGetString(GL_VERSION));

    Player p;
    int fd = open(argv[1], O_RDONLY);
    if (!p.open(fd, argv[1], "/tmp")) { printf("open failed\n"); return 3; }
    p.setFreeRun(true);
    int t = p.source()->mainTitle();
    const BdTitle& ti = p.source()->titles()[t];
    p.selectTitle(t, -1, ti.subs.empty() ? -1 : 0, 0);
    p.setPlaying(true);
    int want = atoi(argv[2]), got = 0, idle = 0;
    std::shared_ptr<VideoFrame> f, last;
    while (got < want && idle < 3000) {
        int64_t w; auto x = p.frameForDisplay(w);
        if (x && x != last) { last = x; f = x; got++; idle = 0; } else { std::this_thread::sleep_for(std::chrono::milliseconds(1)); idle++; }
    }
    auto sub = p.subtitleNow();
    printf("frame %d pts=%.3f %dx%d stereo=%d subtitle=%s\n", got, f ? f->pts / 90000.0 : -1, f ? f->w : 0, f ? f->h : 0, f ? f->stereo : 0, sub ? "yes" : "no");

    SceneGl scene; scene.init();
    RenderParams P;
    if (argc > 4) P.zoom = (float)atof(argv[4]);
    if (argc > 5) P.mode = atoi(argv[5]);
    scene.compose(f, sub, P, p.baseIsRight());
    printf("glError after compose: 0x%x\n", glGetError());
    for (int k : {1, 5}) {
        int w = ((SceneGl::kEyeW + k - 1) / k) * 2, h = SceneGl::kEyeH;
        GLuint tex, fbo;
        glGenTextures(1, &tex); glBindTexture(GL_TEXTURE_2D, tex);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glGenFramebuffers(1, &fbo);
        for (int i = 0; i < k; i++) {
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            scene.blit(i, k, w, h);
            char name[256]; snprintf(name, sizeof name, "%s_k%d_%d.ppm", argv[3], k, i);
            save(name, w, h);
        }
        printf("glError after blit k=%d: 0x%x\n", k, glGetError());
    }
    p.stop();
    return 0;
}
