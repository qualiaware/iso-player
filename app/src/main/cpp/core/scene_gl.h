// Pure OpenGL ES 3 scene: converts a decoded stereo frame (plus subtitles) into a side-by-side picture,
// then hands slices of it to one or more output surfaces. No EGL or Android code in here.
#pragma once
#include <GLES3/gl3.h>
#include <memory>
#include <vector>
#include "player.h"

struct RenderParams {
    int mode = 0;              // 0 = 3D, 1 = 2D (left eye), 2 = 2D (right eye)
    bool swapEyes = false;
    float brightness = 1.0f;   // 0.1 .. 1
    float convergence = 0.0f;  // fraction of picture width each eye is shifted
    float subDepth = 0.004f;   // fraction of width; + brings subtitles toward the viewer
    float subScale = 1.0f;
    float subShiftY = 0.0f;    // fraction of height, + moves subtitles up
    float zoom = 1.0f;
    bool cursor = false;       // pointer drawn into the picture, at screen depth
    float curX = 0.5f, curY = 0.5f;   // 0..1 across and down the picture         // 1 = whole picture; >1 crops (e.g. to fill with 2.39:1 films)
};

class SceneGl {
public:
    static const int kEyeW = 1920, kEyeH = 1080;
    void init();
    // Uploads what changed and redraws the side-by-side scene into an internal texture.
    void compose(const std::shared_ptr<VideoFrame>& f, const std::shared_ptr<SubPicture>& sub, const RenderParams& P, bool baseRight);
    // Draws facet i of k into the currently bound framebuffer (viewport w x h).
    void blit(int i, int k, int w, int h);

private:
    GLuint pYuv_ = 0, pRgba_ = 0, pBlit_ = 0, vbo_ = 0, fbo_ = 0, scene_ = 0;
    GLuint yuv_[2][3] = {};
    GLuint ringTex_ = 0;
    int texW_ = 0, texH_ = 0; bool texStereo_ = false;
    std::vector<GLuint> subTex_;
    std::shared_ptr<SubPicture> subShown_;
    std::shared_ptr<VideoFrame> shown_;
};
