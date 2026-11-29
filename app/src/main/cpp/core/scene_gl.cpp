#include "scene_gl.h"
#include <cstdio>
#include <cmath>


static const char* kVS = R"(#version 300 es
layout(location=0) in vec2 aPos;
uniform vec4 uRect;      // x, y, w, h in clip space
uniform vec4 uUv;        // u0, v0, u1, v1
out vec2 vUv;
void main() {
    vUv = mix(uUv.xy, uUv.zw, aPos);
    gl_Position = vec4(uRect.xy + aPos * uRect.zw, 0.0, 1.0);
})";

static const char* kFSYuv = R"(#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uY, uU, uV;
uniform float uBright;
out vec4 o;
void main() {
    if (vUv.x < 0.0 || vUv.x > 1.0 || vUv.y < 0.0 || vUv.y > 1.0) { o = vec4(0.0, 0.0, 0.0, 1.0); return; }
    float y = (texture(uY, vUv).r - 0.0627451) * 1.164384;
    float u = texture(uU, vUv).r - 0.5019608;
    float v = texture(uV, vUv).r - 0.5019608;
    vec3 c = vec3(y + 1.792741 * v, y - 0.213249 * u - 0.532909 * v, y + 2.112402 * u);   // BT.709, video range
    o = vec4(clamp(c, 0.0, 1.0) * uBright, 1.0);
})";

static const char* kFSRgba = R"(#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uY;
uniform float uBright;
out vec4 o;
void main() { vec4 c = texture(uY, vUv); o = vec4(c.rgb * uBright, c.a); })";

// Copies a slice of the side-by-side scene to one facet surface.
static const char* kFSBlit = R"(#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uY;
uniform vec2 uSlice;     // start, width of this facet within one eye (0..1)
out vec4 o;
void main() {
    float eye = step(0.5, vUv.x);
    float x = fract(vUv.x * 2.0);
    if (vUv.x >= 1.0) x = 1.0;
    o = vec4(texture(uY, vec2((eye + uSlice.x + x * uSlice.y) * 0.5, vUv.y)).rgb, 1.0);
})";

static GLuint compile(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0; glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) { char log[512]; glGetShaderInfoLog(s, sizeof log, nullptr, log); fprintf(stderr, "shader: %s\n", log); }
    return s;
}
static GLuint program(const char* fs) {
    GLuint p = glCreateProgram();
    glAttachShader(p, compile(GL_VERTEX_SHADER, kVS));
    glAttachShader(p, compile(GL_FRAGMENT_SHADER, fs));
    glLinkProgram(p);
    return p;
}
static GLuint tex(GLenum filter = GL_LINEAR) {
    GLuint t; glGenTextures(1, &t);
    glBindTexture(GL_TEXTURE_2D, t);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return t;
}


void SceneGl::init() {
    pYuv_ = program(kFSYuv); pRgba_ = program(kFSRgba); pBlit_ = program(kFSBlit);
    glUseProgram(pYuv_);
    glUniform1i(glGetUniformLocation(pYuv_, "uY"), 0);
    glUniform1i(glGetUniformLocation(pYuv_, "uU"), 1);
    glUniform1i(glGetUniformLocation(pYuv_, "uV"), 2);
    const float quad[] = {0, 0, 1, 0, 0, 1, 1, 1};
    glGenBuffers(1, &vbo_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof quad, quad, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    for (auto& v : yuv_) for (auto& t : v) t = tex();
    scene_ = tex();
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, kEyeW * 2, kEyeH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    {   // pointer: a white ring with a dark edge and a centre dot, premultiplied
        const int N = 64; std::vector<uint8_t> px(N * N * 4, 0);
        for (int y = 0; y < N; y++) for (int x = 0; x < N; x++) {
            float dx = x + 0.5f - N / 2, dy = y + 0.5f - N / 2, r = sqrtf(dx * dx + dy * dy);
            float white = (r > 17 && r < 23) || r < 3.5f ? 1.f : 0.f, dark = (r >= 23 && r < 26) || (r > 14.5f && r <= 17) || (r >= 3.5f && r < 5.5f) ? 0.75f : 0.f;
            uint8_t* p = &px[(y * N + x) * 4];
            p[0] = p[1] = p[2] = (uint8_t)(white * 255); p[3] = (uint8_t)((white > 0 ? 1.f : dark) * 255);
        }
        ringTex_ = tex();
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, N, N, 0, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    }
    glGenFramebuffers(1, &fbo_);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, scene_, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

void SceneGl::compose(const std::shared_ptr<VideoFrame>& f, const std::shared_ptr<SubPicture>& sub, const RenderParams& P, bool baseRight) {
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    if (f && f != shown_) {
        for (int v = 0; v < (f->stereo ? 2 : 1); v++)
            for (int p = 0; p < 3; p++) {
                int w = p ? f->cw : f->w, h = p ? f->ch : f->h;
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_2D, yuv_[v][p]);
                if (texW_ != f->w || texH_ != f->h || texStereo_ != f->stereo)
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, f->plane[v][p].data());
                else
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, f->plane[v][p].data());
            }
        texW_ = f->w; texH_ = f->h; texStereo_ = f->stereo;
        shown_ = f;
    }
    if (sub != subShown_) {
        if (!subTex_.empty()) glDeleteTextures((GLsizei)subTex_.size(), subTex_.data());
        subTex_.clear();
        if (sub) for (auto& r : sub->rects) {
            GLuint t = tex();
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, r.w, r.h, 0, GL_RGBA, GL_UNSIGNED_BYTE, r.rgba.data());
            subTex_.push_back(t);
        }
        subShown_ = sub;
    }
    glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
    glDisable(GL_BLEND);
    glClearColor(0, 0, 0, 1);
    glViewport(0, 0, kEyeW * 2, kEyeH);
    glClear(GL_COLOR_BUFFER_BIT);
    if (!shown_) { glBindFramebuffer(GL_FRAMEBUFFER, 0); return; }
    for (int eye = 0; eye < 2; eye++) {
        int view = eye;                                    // view 0 = base view
        if (baseRight) view ^= 1;
        if (P.swapEyes) view ^= 1;
        if (P.mode == 1) view = baseRight ? 1 : 0;
        if (P.mode == 2) view = baseRight ? 0 : 1;
        if (!shown_->stereo) view = 0;
        glViewport(eye * kEyeW, 0, kEyeW, kEyeH);
        glUseProgram(pYuv_);
        for (int p = 0; p < 3; p++) { glActiveTexture(GL_TEXTURE0 + p); glBindTexture(GL_TEXTURE_2D, yuv_[view][p]); }
        glUniform1f(glGetUniformLocation(pYuv_, "uBright"), P.brightness);
        glUniform4f(glGetUniformLocation(pYuv_, "uRect"), -1, -1, 2, 2);
        float shift = (P.mode == 0 ? P.convergence : 0.0f) * (eye == 0 ? 1.0f : -1.0f);
        float half = 0.5f / P.zoom;
        // v is flipped: texture row 0 is the top of the picture
        glUniform4f(glGetUniformLocation(pYuv_, "uUv"), 0.5f - half + shift, 0.5f + half, 0.5f + half + shift, 0.5f - half);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        if (subShown_ && !subTex_.empty()) {
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(pRgba_);
            glUniform1f(glGetUniformLocation(pRgba_, "uBright"), P.brightness);
            glUniform4f(glGetUniformLocation(pRgba_, "uUv"), 0, 1, 1, 0);
            glActiveTexture(GL_TEXTURE0);
            float disp = (P.mode == 0 ? P.subDepth : 0.0f) * (eye == 0 ? 1.0f : -1.0f) * 2.0f;
            for (size_t i = 0; i < subTex_.size(); i++) {
                const auto& r = subShown_->rects[i];
                float vw = (float)subShown_->vw, vh = (float)subShown_->vh;
                float cx = (r.x + r.w * 0.5f) / vw * 2 - 1, cy = 1 - (r.y + r.h * 0.5f) / vh * 2;
                float w = r.w / vw * 2 * P.subScale, h = r.h / vh * 2 * P.subScale;
                cy += P.subShiftY * 2;
                glBindTexture(GL_TEXTURE_2D, subTex_[i]);
                glUniform4f(glGetUniformLocation(pRgba_, "uRect"), cx - w / 2 + disp, cy - h / 2, w, h);
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            }
            glDisable(GL_BLEND);
        }
        if (P.cursor) {
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(pRgba_);
            glUniform1f(glGetUniformLocation(pRgba_, "uBright"), 1.0f);
            glUniform4f(glGetUniformLocation(pRgba_, "uUv"), 0, 1, 1, 0);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, ringTex_);
            float w = 0.05f, h = w * 16.0f / 9.0f;
            glUniform4f(glGetUniformLocation(pRgba_, "uRect"), P.curX * 2 - 1 - w / 2, 1 - P.curY * 2 - h / 2, w, h);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            glDisable(GL_BLEND);
        }
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

void SceneGl::blit(int i, int k, int w, int h) {
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glDisable(GL_BLEND);
    glViewport(0, 0, w, h);
    glUseProgram(pBlit_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, scene_);
    glUniform4f(glGetUniformLocation(pBlit_, "uRect"), -1, -1, 2, 2);
    glUniform4f(glGetUniformLocation(pBlit_, "uUv"), 0, 0, 1, 1);
    glUniform2f(glGetUniformLocation(pBlit_, "uSlice"), (float)i / k, 1.0f / k);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}
