#pragma once
#include <atomic>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>
#include <android/native_window.h>
#include "player.h"
#include "scene_gl.h"

class Renderer {
public:
    explicit Renderer(Player* p) : player_(p) {}
    ~Renderer() { stop(); }
    void start();
    void stop();
    void setWindows(std::vector<ANativeWindow*> wins);   // takes ownership of the references
    // Diagnostics, readable from any thread.
    std::atomic<int> dSurfaces{0}, dCreateFail{0}, dCreateErr{0}, dSwapOk{0}, dSwapFail{0}, dSwapErr{0}, dW{0}, dH{0}, dCtx{0};
    void setParams(const RenderParams& p) { std::lock_guard<std::mutex> l(m_); bool c = params_.cursor; float x = params_.curX, y = params_.curY; params_ = p; params_.cursor = c; params_.curX = x; params_.curY = y; dirty_ = true; }
    void setCursor(float x, float y, bool on) { std::lock_guard<std::mutex> l(m_); if (!on && !params_.cursor) return; params_.cursor = on; params_.curX = x; params_.curY = y; dirty_ = true; }

private:
    void loop();
    Player* player_;
    std::thread t_;
    std::atomic<bool> quit_{false};
    std::mutex m_;
    std::condition_variable applied_;
    std::vector<ANativeWindow*> pending_;
    bool pendingSet_ = false, dirty_ = true;
    RenderParams params_;
};

class AudioOut {
public:
    explicit AudioOut(Player* p) : player_(p) {}
    ~AudioOut() { stop(); }
    void start();
    void stop();
    Player* player_;
    void* stream_ = nullptr;
    std::atomic<bool> restart_{false};
    int ch_ = 2;                 // channels of the open stream
    double latency_ = -1;        // the output's latency, smoothed (its raw figure jitters, a lot over Bluetooth)
    std::mutex m_;
};
