// Playback engine: demux -> (edge264 MVC video | FFmpeg audio | PGS subtitles) -> clocked frame queue.
#pragma once
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>
#include "bd_source.h"
#include "ts_demux.h"

struct VideoFrame {
    int w = 0, h = 0, cw = 0, ch = 0;
    bool stereo = false;
    int64_t pts = 0;          // playlist time, 90 kHz
    uint32_t serial = 0;
    std::vector<uint8_t> plane[2][3];   // [view][Y,Cb,Cr], tightly packed
};

struct SubPicture {
    int64_t pts = 0;
    uint32_t serial = 0;
    int vw = 1920, vh = 1080;
    struct Rect { int x, y, w, h; std::vector<uint8_t> rgba; };   // premultiplied RGBA
    std::vector<Rect> rects;  // empty = clear the screen
};

struct PlayerStats {
    double decodeMs = 0;      // average decode time per stereo frame
    double decodeFps = 0;     // decoder throughput if it ran flat out
    int64_t audioFrames = 0, subPictures = 0;
    int64_t framesShown = 0, framesDropped = 0, unpaired = 0, stalls = 0, decodeErrors = 0, audioUnderruns = 0;
    int videoQueue = 0, frameQueue = 0;
    int width = 0, height = 0;
    bool stereo = false;
};

class Player {
public:
    Player();
    ~Player();

    bool open(int fd, const std::string& path, const std::string& tmpDir);
    std::string error() const { return src_ ? src_->error : err_; }
    std::string describeJson() const;
    const BdSource* source() const { return src_.get(); }

    // Playback control (thread safe).
    bool selectTitle(int titleIdx, int audioIdx, int subIdx, int64_t startMs);
    void stop();
    void setPlaying(bool p);
    bool playing() const { return playing_; }
    void seekMs(int64_t ms);
    void setAudioTrack(int idx);
    void setSubTrack(int idx);          // -1 = off
    std::atomic<float> gain_{1.f};
    void setSubDelayMs(int ms) { subDelay90_ = (int64_t)ms * 90; }   // + shows subtitles later
    void setDecoderThreads(int n) { decThreads_ = n; }   // 0 = single thread, -1 = auto
    int64_t positionMs();
    int64_t durationMs() const;
    bool ended() const { return ended_; }
    bool baseIsRight() const { return title_.baseIsRight; }
    PlayerStats stats();

    // Renderer side. Returns the frame that should be on screen now (may be the same as last time);
    // waitUs receives a hint for how long the caller may sleep.
    std::shared_ptr<VideoFrame> frameForDisplay(int64_t& waitUs);
    std::shared_ptr<SubPicture> subtitleNow();

    // Audio sink side: fill interleaved float at 48 kHz, [ch] channels (2 stereo, 8 for 7.1 surround). latencySec = time
    // until these samples are heard.
    void setVolume(float v) { gain_ = v < 0 ? 0 : v; }
    void pullAudio(float* out, int frames, double latencySec, int ch = 2) {
        pullAudioRaw(out, frames, latencySec, ch);
        float g = gain_;
        if (g != 1.f) for (int i = 0; i < frames * ch; i++) { float x = out[i] * g; out[i] = x > 1.f ? 1.f : x < -1.f ? -1.f : x; }
    }
    void pullAudioRaw(float* out, int frames, double latencySec, int ch = 2);
    /** 2: everything mixed to stereo. 8: surround kept as 7.1 (for the system's spatializer); stereo tracks stay on the front pair. */
    std::atomic<int> outCh_{2};
    /** Seconds the sound is held back against the picture (+) or brought forward (-), for wireless headphones. */
    std::atomic<double> audioDelay_{0.0};
    std::atomic<int64_t> syncFixes_{0};

    // Test hook: no clock, frames are handed out as fast as they decode and audio is discarded.
    void setFreeRun(bool f) { freeRun_ = f; }

private:
    struct Au { uint32_t serial; int64_t pts; bool eos = false; std::vector<uint8_t> data; };
    struct APkt { uint32_t serial; int64_t pts; uint8_t extId; std::vector<uint8_t> data; };
    struct AudioChunk { uint32_t serial; int64_t pts; std::vector<float> s; size_t pos = 0; int ch = 2; };

    void demuxLoop();
    void videoLoop();
    void audioLoop();
    void doSeek(int64_t t90);
    bool openItem(bool dep, int idx);
    bool readSome(bool dep);
    void decodeSub(const Pes& pes, int64_t pts);
    void resetSubDecoder();
    void startThreads();
    void stopThreads();
    std::shared_ptr<VideoFrame> allocFrame();
    double clockNow();                    // 90 kHz
    void clockSet(int64_t pts);

    std::unique_ptr<BdSource> src_;
    std::string err_;
    BdTitle title_;
    uint16_t depPid_ = 0x1012;
    int audioIdx_ = 0, subIdx_ = -1;
    int decThreads_ = 0;
    std::atomic<int64_t> subDelay90_{0};
    bool freeRun_ = false;

    std::mutex m_;
    std::condition_variable cv_;
    std::thread demuxT_, videoT_, audioT_;
    std::atomic<bool> quit_{false}, playing_{false}, ended_{false};
    bool running_ = false;

    uint32_t serial_ = 1;
    int64_t seekReq_ = -1;                // pending seek target, 90 kHz
    int64_t seekTarget_ = 0;              // frames before this are decoded but not shown
    std::deque<Au> vq_, dq_;
    std::deque<APkt> aq_;
    std::deque<std::shared_ptr<VideoFrame>> outq_;
    std::vector<std::shared_ptr<SubPicture>> subs_;
    std::deque<AudioChunk> ring_;
    size_t ringFrames_ = 0;
    bool baseEnded_ = false, depEnded_ = false, videoEnded_ = false;

    // demux thread state
    std::unique_ptr<TsFile> baseTs_, depTs_;
    int baseItem_ = 0, depItem_ = 0;
    void* subCtx_ = nullptr;
    int64_t subPcsPts_ = -1;
    int64_t frameDur_ = 3754;

    // clock
    int64_t clockBase_ = 0;               // pts at clockT0_
    int64_t clockT0_ = 0;                 // steady time (us)
    bool clockRun_ = false;
    uint32_t clockSerial_ = 0;            // serial the clock has been started for
    std::shared_ptr<VideoFrame> shown_;

    std::vector<std::unique_ptr<VideoFrame>> pool_;
    std::mutex poolM_;

    PlayerStats st_;
    double decAccumMs_ = 0; int decCount_ = 0;
};
