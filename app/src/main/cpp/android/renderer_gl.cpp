// Draws decoded stereo frames side by side into one or more Android surfaces (several = curved screen facets).
#include "renderer.h"
#define EGL_EGLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <chrono>
#include <time.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "mvcplayer", __VA_ARGS__)

void Renderer::start() { if (t_.joinable()) return; quit_ = false; t_ = std::thread(&Renderer::loop, this); }

void Renderer::stop() {
    if (!t_.joinable()) return;
    quit_ = true; t_.join();
    std::lock_guard<std::mutex> l(m_);
    for (auto w : pending_) ANativeWindow_release(w);
    pending_.clear(); pendingSet_ = false;
}

void Renderer::setWindows(std::vector<ANativeWindow*> wins) {
    std::unique_lock<std::mutex> l(m_);
    for (auto w : pending_) ANativeWindow_release(w);
    pending_ = std::move(wins);
    pendingSet_ = true; dirty_ = true;
    // Wait until the render thread has let go of the old surfaces, so the caller may destroy them.
    if (t_.joinable() && !quit_) applied_.wait_for(l, std::chrono::milliseconds(700), [this] { return !pendingSet_; });
}

void Renderer::loop() {
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(dpy, nullptr, nullptr);
    const EGLint cfgAttr[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                              EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLConfig cfg; EGLint n = 0;
    eglChooseConfig(dpy, cfgAttr, &cfg, 1, &n);
    const EGLint ctxAttr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctxAttr);
    const EGLint pbAttr[] = {EGL_WIDTH, 4, EGL_HEIGHT, 4, EGL_NONE};
    EGLSurface pb = eglCreatePbufferSurface(dpy, cfg, pbAttr);
    dCtx = (ctx != EGL_NO_CONTEXT && eglMakeCurrent(dpy, pb, pb, ctx)) ? 1 : -(int)eglGetError();

    SceneGl sceneGl;
    sceneGl.init();
    std::shared_ptr<SubPicture> subShown;
    std::shared_ptr<VideoFrame> shown;

    std::vector<ANativeWindow*> wins;
    std::vector<EGLSurface> surfs;
    auto dropSurfaces = [&]() {
        eglMakeCurrent(dpy, pb, pb, ctx);
        for (auto s : surfs) if (s != EGL_NO_SURFACE) eglDestroySurface(dpy, s);
        for (auto w : wins) ANativeWindow_release(w);
        surfs.clear(); wins.clear();
    };

    while (!quit_) {
        RenderParams P; bool redraw = false;
        {
            std::lock_guard<std::mutex> l(m_);
            if (pendingSet_) {
                dropSurfaces();
                wins = std::move(pending_); pending_.clear(); pendingSet_ = false;
                int k = (int)wins.size();
                for (auto w : wins) {
                    int w2 = ((SceneGl::kEyeW + k - 1) / k) * 2;
                    ANativeWindow_setBuffersGeometry(w, w2, SceneGl::kEyeH, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM);
                    EGLSurface s = eglCreateWindowSurface(dpy, cfg, w, nullptr);
                    if (s == EGL_NO_SURFACE) { dCreateErr = eglGetError(); dCreateFail++; LOGI("eglCreateWindowSurface failed 0x%x", dCreateErr.load()); }
                    surfs.push_back(s);
                }
                for (auto s : surfs) if (s != EGL_NO_SURFACE) { eglMakeCurrent(dpy, s, s, ctx); eglSwapInterval(dpy, 0); }
                dSurfaces = (int)surfs.size();
                eglMakeCurrent(dpy, pb, pb, ctx);
                applied_.notify_all();
            }
            P = params_;
            if (dirty_) { redraw = true; dirty_ = false; }
        }
        int64_t waitUs = 8000;
        auto f = player_->frameForDisplay(waitUs);
        auto sub = player_->subtitleNow();
        if (f != shown) redraw = true;
        if (sub != subShown) redraw = true;
        if (!redraw || !f || surfs.empty()) {
            if (waitUs > 0) std::this_thread::sleep_for(std::chrono::microseconds(waitUs));
            if (f != shown && surfs.empty()) shown = f;
            continue;
        }

        shown = f; subShown = sub;
        sceneGl.compose(f, sub, P, player_->baseIsRight());

        // ---- hand a slice to every facet, all stamped with the same presentation time
        timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
        EGLnsecsANDROID when = (EGLnsecsANDROID)ts.tv_sec * 1000000000LL + ts.tv_nsec + 12000000LL;
        int k = (int)surfs.size();
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        for (int i = 0; i < k; i++) {
            if (surfs[i] == EGL_NO_SURFACE) continue;
            eglMakeCurrent(dpy, surfs[i], surfs[i], ctx);
            EGLint sw = 0, sh = 0;
            eglQuerySurface(dpy, surfs[i], EGL_WIDTH, &sw); eglQuerySurface(dpy, surfs[i], EGL_HEIGHT, &sh);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            sceneGl.blit(i, k, sw, sh);
            if (k > 1) eglPresentationTimeANDROID(dpy, surfs[i], when);
            dW = sw; dH = sh;
            if (eglSwapBuffers(dpy, surfs[i])) dSwapOk++; else { dSwapErr = eglGetError(); dSwapFail++; }
        }
        eglMakeCurrent(dpy, pb, pb, ctx);
    }
    dropSurfaces();
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, pb);
    eglDestroyContext(dpy, ctx);
}
