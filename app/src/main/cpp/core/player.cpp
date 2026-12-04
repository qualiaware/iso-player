#include "player.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <cstdlib>
extern "C" {
#include "edge264.h"
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "mvcplayer", __VA_ARGS__)
#else
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

static const size_t kVideoQueueMax = 48;   // access units buffered ahead of the decoder
static const size_t kFrameQueueMax = 5;    // decoded stereo frames ahead of the display
static const size_t kPairWindow = 40;
static const size_t kRingMax = 48000 * 6 / 10;

static int64_t nowUs() {
    return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

Player::Player() {}
Player::~Player() { stop(); }

bool Player::open(int fd, const std::string& path, const std::string& tmpDir) {
    stop();
    src_.reset(new BdSource());
    return src_->open(fd, path, tmpDir);
}

static std::string jesc(const std::string& s) {
    std::string o;
    for (unsigned char c : s) {
        if (c == '"' || c == '\\') { o += '\\'; o += (char)c; }
        else if (c < 0x20) o += ' ';
        else o += (char)c;
    }
    return o;
}

static const char* codecName(uint8_t c) {
    switch (c) {
        case 0x80: return "LPCM"; case 0x81: return "Dolby Digital"; case 0x82: return "DTS";
        case 0x83: return "Dolby TrueHD"; case 0x84: return "Dolby Digital Plus";
        case 0x85: return "DTS-HD HR"; case 0x86: return "DTS-HD MA"; case 0x90: return "PGS";
        case 0xA1: return "Dolby Digital Plus (secondary)"; case 0xA2: return "DTS Express";
    }
    return "Unknown";
}

static const char* layoutName(uint8_t f) {
    switch (f) { case 1: return "mono"; case 3: return "stereo"; case 6: return "surround"; case 12: return "stereo+surround"; }
    return "";
}

std::string Player::describeJson() const {
    if (!src_) return "{}";
    std::string j = "{\"name\":\"" + jesc(src_->discName()) + "\",\"main\":" + std::to_string(src_->mainTitle()) + ",\"titles\":[";
    bool first = true;
    for (auto& t : src_->titles()) {
        if (!first) j += ",";
        first = false;
        j += "{\"playlist\":" + std::to_string(t.playlist) + ",\"durationMs\":" + std::to_string(t.duration90 / 90) +
             ",\"is3D\":" + (t.is3D ? "true" : "false") + ",\"baseIsRight\":" + (t.baseIsRight ? "true" : "false") + ",\"audio\":[";
        for (size_t i = 0; i < t.audio.size(); i++) {
            if (i) j += ",";
            j += "{\"lang\":\"" + jesc(t.audio[i].lang) + "\",\"codec\":\"" + codecName(t.audio[i].coding) + "\",\"layout\":\"" + layoutName(t.audio[i].format) + "\"}";
        }
        j += "],\"subs\":[";
        for (size_t i = 0; i < t.subs.size(); i++) {
            if (i) j += ",";
            j += "{\"lang\":\"" + jesc(t.subs[i].lang) + "\"}";
        }
        j += "],\"chaptersMs\":[";
        for (size_t i = 0; i < t.chapters.size(); i++) {
            if (i) j += ",";
            j += std::to_string(t.chapters[i] / 90);
        }
        j += "]}";
    }
    return j + "]}";
}

// ---------------------------------------------------------------- control

bool Player::selectTitle(int titleIdx, int audioIdx, int subIdx, int64_t startMs) {
    if (!src_ || titleIdx < 0 || titleIdx >= (int)src_->titles().size()) return false;
    stopThreads();
    title_ = src_->titles()[titleIdx];
    audioIdx_ = audioIdx < (int)title_.audio.size() ? audioIdx : (title_.audio.empty() ? -1 : 0);
    subIdx_ = subIdx < (int)title_.subs.size() ? subIdx : -1;
    {
        std::lock_guard<std::mutex> l(m_);
        serial_++;
        seekReq_ = std::max<int64_t>(0, startMs * 90);
        seekTarget_ = seekReq_;
        clockBase_ = seekReq_;
        clockRun_ = false;
        ended_ = false;
        shown_.reset();
        st_ = PlayerStats();
    }
    startThreads();
    return true;
}

void Player::startThreads() {
    quit_ = false;
    running_ = true;
    demuxT_ = std::thread(&Player::demuxLoop, this);
    videoT_ = std::thread(&Player::videoLoop, this);
    audioT_ = std::thread(&Player::audioLoop, this);
}

void Player::stopThreads() {
    if (!running_) return;
    { std::lock_guard<std::mutex> l(m_); quit_ = true; }
    cv_.notify_all();
    demuxT_.join(); videoT_.join(); audioT_.join();
    running_ = false;
    std::lock_guard<std::mutex> l(m_);
    vq_.clear(); dq_.clear(); aq_.clear(); outq_.clear(); ring_.clear(); ringFrames_ = 0; subs_.clear();
    baseTs_.reset(); depTs_.reset();
}

void Player::stop() {
    stopThreads();
    playing_ = false;
    std::lock_guard<std::mutex> l(m_);
    shown_.reset();
}

double Player::clockNow() {
    if (playing_ && clockRun_ && clockSerial_ == serial_) return clockBase_ + (nowUs() - clockT0_) * 0.09;
    return (double)clockBase_;
}

void Player::clockSet(int64_t pts) {
    clockBase_ = pts; clockT0_ = nowUs(); clockSerial_ = serial_;
}

void Player::setPlaying(bool p) {
    std::lock_guard<std::mutex> l(m_);
    int64_t c = (int64_t)clockNow();
    playing_ = p;
    clockBase_ = c; clockT0_ = nowUs();
    cv_.notify_all();
}

void Player::seekMs(int64_t ms) {
    std::lock_guard<std::mutex> l(m_);
    int64_t t = std::max<int64_t>(0, std::min<int64_t>(ms * 90, title_.duration90 - 90000));
    serial_++;
    seekReq_ = t;
    seekTarget_ = t;
    clockBase_ = t;
    clockRun_ = false;
    ended_ = false;
    vq_.clear(); dq_.clear(); aq_.clear(); outq_.clear(); ring_.clear(); ringFrames_ = 0; subs_.clear();
    cv_.notify_all();
}

void Player::setAudioTrack(int idx) {
    int64_t pos = positionMs();
    { std::lock_guard<std::mutex> l(m_); audioIdx_ = idx < (int)title_.audio.size() ? idx : -1; }
    seekMs(pos);
}

void Player::setSubTrack(int idx) {
    int64_t pos = positionMs();
    { std::lock_guard<std::mutex> l(m_); subIdx_ = idx < (int)title_.subs.size() ? idx : -1; }
    seekMs(pos);
}

int64_t Player::positionMs() {
    std::lock_guard<std::mutex> l(m_);
    if (clockSerial_ != serial_) return seekTarget_ / 90;
    return std::min<int64_t>((int64_t)(clockNow() / 90), title_.duration90 / 90);
}

int64_t Player::durationMs() const { return title_.duration90 / 90; }

PlayerStats Player::stats() {
    std::lock_guard<std::mutex> l(m_);
    PlayerStats s = st_;
    s.videoQueue = (int)vq_.size();
    s.frameQueue = (int)outq_.size();
    return s;
}

// ---------------------------------------------------------------- display side

std::shared_ptr<VideoFrame> Player::frameForDisplay(int64_t& waitUs) {
    std::lock_guard<std::mutex> l(m_);
    waitUs = 8000;
    while (!outq_.empty() && outq_.front()->serial != serial_) outq_.pop_front();
    if (outq_.empty()) {
        if (videoEnded_ && (clockSerial_ == serial_ || freeRun_)) ended_ = true;
        else if (playing_ && clockRun_ && clockSerial_ == serial_ && shown_ && clockNow() > shown_->pts + 3 * frameDur_) {
            // The decoder has fallen behind: hold the clock instead of racing ahead of the picture.
            clockBase_ = (int64_t)clockNow(); clockRun_ = false; st_.stalls++;
        }
        cv_.notify_all();
        return shown_;
    }
    if (freeRun_) {
        shown_ = outq_.front(); outq_.pop_front(); st_.framesShown++; waitUs = 0; cv_.notify_all();
        return shown_;
    }
    if (clockSerial_ != serial_) {            // first frame after a start or seek: show it at once
        shown_ = outq_.front(); outq_.pop_front();
        clockSet(shown_->pts); clockRun_ = false;
        st_.framesShown++; waitUs = 0; cv_.notify_all();
        return shown_;
    }
    if (!clockRun_) {
        if (outq_.size() >= 3 || videoEnded_) { clockRun_ = true; clockT0_ = nowUs(); }
        else return shown_;
    }
    if (!playing_) return shown_;
    double now = clockNow();
    while (outq_.size() >= 2 && outq_[1]->pts <= now) { outq_.pop_front(); st_.framesDropped++; }
    auto& f = outq_.front();
    if (f->pts <= now + 360) {
        shown_ = f; outq_.pop_front(); st_.framesShown++;
        cv_.notify_all();
        if (!outq_.empty()) waitUs = (int64_t)std::max(0.0, std::min(8000.0, (outq_.front()->pts - now) / 0.09 - 1000));
    } else {
        waitUs = (int64_t)std::max(300.0, std::min(8000.0, (f->pts - now) / 0.09 - 1000));
    }
    return shown_;
}

std::shared_ptr<SubPicture> Player::subtitleNow() {
    std::lock_guard<std::mutex> l(m_);
    if (clockSerial_ != serial_ && !freeRun_) return nullptr;
    double now = (freeRun_ ? (shown_ ? (double)shown_->pts : 0.0) : clockNow()) - (double)subDelay90_.load();
    std::shared_ptr<SubPicture> best;
    for (auto& s : subs_) {
        if (s->serial != serial_) continue;
        if (s->pts <= now) best = s; else break;
    }
    // Forget pictures that have been replaced.
    if (best) while (subs_.size() > 1 && subs_.front() != best) subs_.erase(subs_.begin());
    return (best && !best->rects.empty()) ? best : nullptr;
}

void Player::pullAudioRaw(float* out, int frames, double latencySec, int ch) {
    memset(out, 0, sizeof(float) * (size_t)ch * (size_t)frames);
    std::lock_guard<std::mutex> l(m_);
    if (!playing_ || !clockRun_ || clockSerial_ != serial_) return;
    double target = clockNow() + (latencySec - audioDelay_.load()) * 90000.0;
    int done = 0;
    bool first = true;
    while (done < frames) {
        // chunks from before a seek, or mixed for the other channel count (just switched), are dropped
        while (!ring_.empty() && (ring_.front().serial != serial_ || ring_.front().ch != ch || ring_.front().pos >= ring_.front().s.size() / ring_.front().ch)) {
            const AudioChunk& d = ring_.front();
            ringFrames_ -= d.s.size() / d.ch - std::min(d.pos, d.s.size() / d.ch);
            ring_.pop_front();
        }
        if (ring_.empty()) {
            st_.audioUnderruns++;
            if (st_.audioUnderruns < 20 || st_.audioUnderruns % 50 == 0) LOGI("audio: ran dry %lld times (%d of %d frames filled)", (long long)st_.audioUnderruns, done, frames);
            break;
        }
        AudioChunk& c = ring_.front();
        if (first) {
            first = false;
            double head = c.pts + c.pos * 90000.0 / 48000.0;
            double diff = head - target;              // > 0: audio is ahead of the picture
            // Only a big jump (a seek, a stall) is corrected by silence or skipping. The picture follows the sound for
            // everything smaller: over Bluetooth the output takes sound in 200 ms gulps and its latency figure jitters,
            // and hard corrections there were heard as a skip every few seconds.
            if (diff > 0.40 * 90000) {
                if (++syncFixes_ < 30) LOGI("audio sync: %.0f ms ahead, waiting (latency %.0f ms)", diff / 90.0, latencySec * 1000);
                int sil = (int)std::min<double>(frames, diff * 48000.0 / 90000.0);
                done += sil;
                continue;
            } else if (diff < -0.40 * 90000) {
                if (++syncFixes_ < 30) LOGI("audio sync: %.0f ms behind, skipping ahead (latency %.0f ms)", -diff / 90.0, latencySec * 1000);
                size_t skip = (size_t)(-diff * 48000.0 / 90000.0);
                while (skip && !ring_.empty()) {
                    AudioChunk& d = ring_.front();
                    size_t avail = d.s.size() / d.ch - d.pos, n = std::min(avail, skip);
                    d.pos += n; skip -= n; ringFrames_ -= n;
                    if (d.pos >= d.s.size() / d.ch) ring_.pop_front();
                }
                first = false;
                continue;
            } else {
                clockBase_ += (int64_t)(diff * 0.05);   // steer the clock toward the audio: the picture follows the sound
            }
        }
        size_t avail = c.s.size() / ch - c.pos, n = std::min<size_t>(avail, (size_t)(frames - done));
        memcpy(out + (size_t)done * ch, c.s.data() + c.pos * ch, n * ch * sizeof(float));
        c.pos += n; done += (int)n; ringFrames_ -= n;
    }
    cv_.notify_all();
}

std::shared_ptr<VideoFrame> Player::allocFrame() {
    std::unique_ptr<VideoFrame> f;
    {
        std::lock_guard<std::mutex> l(poolM_);
        if (!pool_.empty()) { f = std::move(pool_.back()); pool_.pop_back(); }
    }
    if (!f) f.reset(new VideoFrame());
    return std::shared_ptr<VideoFrame>(f.release(), [this](VideoFrame* p) {
        std::lock_guard<std::mutex> l(poolM_);
        if (pool_.size() < 10) pool_.emplace_back(p); else delete p;
    });
}

// ---------------------------------------------------------------- demux thread

bool Player::openItem(bool dep, int idx) {
    if (idx >= (int)title_.items.size()) return false;
    const BdItem& it = title_.items[idx];
    const std::string& clip = dep ? it.depClip : it.clip;
    if (clip.empty()) return false;
    std::unique_ptr<TsFile> ts(new TsFile(src_->bd(), "BDMV/STREAM/" + clip + ".m2ts"));
    if (!ts->ok()) { LOGI("cannot open clip %s", clip.c_str()); return false; }
    if (dep) {
        uint16_t pid = ts->detectVideoPid();
        if (pid) depPid_ = pid;
        ts->setPids({depPid_});
        depTs_ = std::move(ts); depItem_ = idx;
    } else {
        std::vector<uint16_t> pids{title_.videoPid};
        if (audioIdx_ >= 0) pids.push_back(title_.audio[audioIdx_].pid);
        if (subIdx_ >= 0) pids.push_back(title_.subs[subIdx_].pid);
        ts->setPids(pids);
        baseTs_ = std::move(ts); baseItem_ = idx;
    }
    return true;
}

void Player::doSeek(int64_t t90) {
    int idx = 0;
    for (size_t i = 0; i < title_.items.size(); i++)
        if (t90 >= title_.items[i].start90) idx = (int)i;
    const BdItem& it = title_.items[idx];
    int64_t local = t90 - it.start90 + it.in90;
    baseEnded_ = depEnded_ = false;
    resetSubDecoder();
    if (openItem(false, idx)) {
        if (local > it.in90 + 45000) {
            baseTs_->seekPacket(baseTs_->bisect(title_.videoPid, local - 90000));
        }
    } else baseEnded_ = true;
    if (title_.is3D && openItem(true, idx)) {
        if (local > it.in90 + 45000) depTs_->seekPacket(depTs_->bisect(depPid_, local - 135000));
    } else { depTs_.reset(); depEnded_ = true; }
}

// Reads a little from one of the two clip files and routes the packets. Returns false when nothing was read.
bool Player::readSome(bool dep) {
    std::unique_ptr<TsFile>& ts = dep ? depTs_ : baseTs_;
    if (!ts) return false;
    int item = dep ? depItem_ : baseItem_;
    const BdItem& it = title_.items[item];
    for (int n = 0; n < 24; n++) {
        Pes pes;
        bool got = ts->next(pes);
        bool pastEnd = got && pes.pts >= 0 && pes.pid == (dep ? depPid_ : title_.videoPid) && pes.pts >= it.out90 + 90000;
        if (!got || pastEnd) {
            // next play item, or the end of the title
            if (item + 1 < (int)title_.items.size() && openItem(dep, item + 1)) return true;
            std::lock_guard<std::mutex> l(m_);
            if (dep) depEnded_ = true;
            else {
                baseEnded_ = true;
                vq_.push_back(Au{serial_, 0, true, {}});
            }
            cv_.notify_all();
            return true;
        }
        int64_t pts = pes.pts >= 0 ? pes.pts - it.in90 + it.start90 : -1;
        if (dep) {
            if (pes.pid != depPid_ || pts < 0) continue;
            std::lock_guard<std::mutex> l(m_);
            dq_.push_back(Au{serial_, pts, false, std::move(pes.data)});
            cv_.notify_all();
            return true;
        }
        if (pes.pid == title_.videoPid) {
            if (pts < 0) continue;
            std::lock_guard<std::mutex> l(m_);
            vq_.push_back(Au{serial_, pts, false, std::move(pes.data)});
            cv_.notify_all();
            return true;
        } else if (audioIdx_ >= 0 && pes.pid == title_.audio[audioIdx_].pid) {
            std::lock_guard<std::mutex> l(m_);
            aq_.push_back(APkt{serial_, pts, pes.extId, std::move(pes.data)});
            cv_.notify_all();
        } else if (subIdx_ >= 0 && pes.pid == title_.subs[subIdx_].pid) {
            decodeSub(pes, pts);
        }
    }
    return true;
}

void Player::demuxLoop() {
    for (;;) {
        int64_t seek = -1;
        {
            std::unique_lock<std::mutex> l(m_);
            if (quit_) break;
            if (seekReq_ >= 0) { seek = seekReq_; seekReq_ = -1; videoEnded_ = false; }
        }
        if (seek >= 0) { doSeek(seek); continue; }
        bool needBase, needDep;
        {
            std::lock_guard<std::mutex> l(m_);
            needBase = !baseEnded_ && vq_.size() < kVideoQueueMax;
            needDep = !depEnded_ && depTs_ && dq_.size() < kVideoQueueMax;
        }
        bool did = false;
        if (needBase) did |= readSome(false);
        if (needDep) did |= readSome(true);
        if (!did) {
            std::unique_lock<std::mutex> l(m_);
            if (quit_) break;
            if (seekReq_ < 0) cv_.wait_for(l, std::chrono::milliseconds(15));
        }
    }
    resetSubDecoder();
}

// ---------------------------------------------------------------- subtitles (PGS via FFmpeg)

void Player::resetSubDecoder() {
    AVCodecContext* c = (AVCodecContext*)subCtx_;
    if (c) { avcodec_free_context(&c); subCtx_ = nullptr; }
    subPcsPts_ = -1;
}

void Player::decodeSub(const Pes& pes, int64_t pts) {
    AVCodecContext* c = (AVCodecContext*)subCtx_;
    if (!c) {
        const AVCodec* codec = avcodec_find_decoder(AV_CODEC_ID_HDMV_PGS_SUBTITLE);
        if (!codec) return;
        c = avcodec_alloc_context3(codec);
        if (avcodec_open2(c, codec, nullptr) < 0) { avcodec_free_context(&c); return; }
        subCtx_ = c;
    }
    if (!pes.data.empty() && pes.data[0] == 0x16 && pts >= 0) subPcsPts_ = pts;   // presentation time of this display set
    std::vector<uint8_t> buf(pes.data.size() + AV_INPUT_BUFFER_PADDING_SIZE, 0);
    memcpy(buf.data(), pes.data.data(), pes.data.size());
    AVPacket* pkt = av_packet_alloc();
    pkt->data = buf.data(); pkt->size = (int)pes.data.size(); pkt->pts = pts;
    AVSubtitle sub; int got = 0;
    memset(&sub, 0, sizeof sub);
    if (avcodec_decode_subtitle2(c, &sub, &got, pkt) >= 0 && got) {
        auto sp = std::make_shared<SubPicture>();
        sp->pts = subPcsPts_ >= 0 ? subPcsPts_ : (pts >= 0 ? pts : 0);
        sp->vw = c->width > 0 ? c->width : 1920; sp->vh = c->height > 0 ? c->height : 1080;
        for (unsigned i = 0; i < sub.num_rects; i++) {
            AVSubtitleRect* r = sub.rects[i];
            if (!r || r->type != SUBTITLE_BITMAP || r->w <= 0 || r->h <= 0 || !r->data[0] || !r->data[1]) continue;
            SubPicture::Rect o{r->x, r->y, r->w, r->h, {}};
            o.rgba.resize((size_t)r->w * r->h * 4);
            const uint32_t* pal = (const uint32_t*)r->data[1];
            for (int y = 0; y < r->h; y++) {
                const uint8_t* srow = r->data[0] + y * r->linesize[0];
                uint8_t* d = o.rgba.data() + (size_t)y * r->w * 4;
                for (int x = 0; x < r->w; x++, d += 4) {
                    uint32_t p = pal[srow[x]];
                    uint32_t a = p >> 24;
                    d[0] = (uint8_t)(((p >> 16) & 0xFF) * a / 255);
                    d[1] = (uint8_t)(((p >> 8) & 0xFF) * a / 255);
                    d[2] = (uint8_t)((p & 0xFF) * a / 255);
                    d[3] = (uint8_t)a;
                }
            }
            sp->rects.push_back(std::move(o));
        }
        avsubtitle_free(&sub);
        std::lock_guard<std::mutex> l(m_);
        sp->serial = serial_;
        st_.subPictures++;
        if (freeRun_) LOGI("sub pts=%.3f rects=%d %dx%d", sp->pts / 90000.0, (int)sp->rects.size(), sp->vw, sp->vh);
        subs_.push_back(sp);
        if (subs_.size() > 64) subs_.erase(subs_.begin());
    }
    av_packet_free(&pkt);
}

// ---------------------------------------------------------------- video thread (edge264)

static inline const uint8_t* findSc(const uint8_t* p, const uint8_t* end) {
    for (; p + 3 <= end; p++) {
        if (p[2] > 1) { p += 2; continue; }
        if (p[0] == 0 && p[1] == 0 && p[2] == 1) return p;
    }
    return end;
}

template <class F> static void forEachNal(const std::vector<uint8_t>& au, F fn) {
    const uint8_t* end = au.data() + au.size();
    const uint8_t* sc = findSc(au.data(), end);
    while (sc < end) {
        const uint8_t* nal = sc + 3;
        const uint8_t* next = findSc(nal, end);
        const uint8_t* nalEnd = next;
        while (nalEnd > nal && nalEnd[-1] == 0) nalEnd--;    // trailing zero bytes belong to the next start code
        if (nalEnd > nal) fn(nal, nalEnd);
        sc = next;
    }
}

static bool hasNalType(const std::vector<uint8_t>& au, int type) {
    bool f = false;
    forEachNal(au, [&](const uint8_t* n, const uint8_t*) { if ((n[0] & 0x1F) == type) f = true; });
    return f;
}

// Access unit bytes must outlive the slices that worker threads are still parsing.
struct AuHold {
    std::vector<uint8_t> base, dep;
    std::atomic<int> refs{1};
    static void unref(int, void* arg) { AuHold* h = (AuHold*)arg; if (--h->refs == 0) delete h; }
};

void Player::videoLoop() {
    Edge264Decoder* dec = nullptr;
    int decThreads = -99;
    uint32_t mySerial = 0;
    bool needKey = true;
    std::multiset<int64_t> ptsHeap;
    int64_t lastPoc = INT64_MIN, pocStep = 0;
    int64_t lastOutPts = -1;

    auto drain = [&](bool block) -> bool {      // returns false if interrupted by quit/seek
        Edge264Frame frm;
        while (!edge264_get_frame(dec, &frm, 0)) {
            // Map the frame to a timestamp: frames leave in display order, so it takes the smallest pending PTS.
            int skip = 0;
            if (lastPoc != INT64_MIN && (frm.display_poc >> 32) == (lastPoc >> 32)) {
                int64_t d = frm.display_poc - lastPoc;
                if (d > 0) {
                    if (!pocStep || d < pocStep) pocStep = d;
                    int64_t n = d / pocStep;
                    if (n > 1 && n <= 4) skip = (int)n - 1;     // frames the decoder could not produce
                }
            }
            lastPoc = frm.display_poc;
            while (skip-- > 0 && ptsHeap.size() > 1) ptsHeap.erase(ptsHeap.begin());
            while (ptsHeap.size() > 32) ptsHeap.erase(ptsHeap.begin());
            int64_t pts;
            if (!ptsHeap.empty()) { pts = *ptsHeap.begin(); ptsHeap.erase(ptsHeap.begin()); }
            else pts = lastOutPts + frameDur_;
            if (lastOutPts >= 0 && pts > lastOutPts && pts - lastOutPts < 9000) frameDur_ = pts - lastOutPts;
            lastOutPts = pts;
            if (frm.bit_depth_Y != 8 || !frm.samples[0]) continue;
            if (pts + frameDur_ / 2 < seekTarget_) continue;            // decoded only to reach the seek point
            auto f = allocFrame();
            f->w = frm.width_Y; f->h = frm.height_Y; f->cw = frm.width_C; f->ch = frm.height_C;
            f->stereo = frm.samples_mvc[0] != nullptr;
            f->pts = pts; f->serial = mySerial;
            for (int v = 0; v < (f->stereo ? 2 : 1); v++) {
                const uint8_t* const* src = v ? frm.samples_mvc : frm.samples;
                for (int p = 0; p < 3; p++) {
                    int w = p ? f->cw : f->w, h = p ? f->ch : f->h, stride = p ? frm.stride_C : frm.stride_Y;
                    auto& dst = f->plane[v][p];
                    dst.resize((size_t)w * h);
                    for (int y = 0; y < h; y++) memcpy(dst.data() + (size_t)y * w, src[p] + (ptrdiff_t)y * stride, (size_t)w);
                }
            }
            std::unique_lock<std::mutex> l(m_);
            st_.width = f->w; st_.height = f->h; st_.stereo = f->stereo;
            while (!quit_ && serial_ == mySerial && outq_.size() >= kFrameQueueMax) {
                if (!block) break;
                cv_.wait_for(l, std::chrono::milliseconds(20));
            }
            if (quit_ || serial_ != mySerial) return false;
            outq_.push_back(f);
            cv_.notify_all();
        }
        return true;
    };

    AuHold* hold = nullptr;
    auto feed = [&](const uint8_t* nal, const uint8_t* end) -> bool {
        for (;;) {
            hold->refs++;
            int r = edge264_decode_NAL(dec, nal, end, AuHold::unref, hold);
            if (r != 0) hold->refs--;                 // the callback only fires for accepted units
            if (r == ENOBUFS) {
                if (!drain(true)) return false;
                if (decThreads) std::this_thread::sleep_for(std::chrono::microseconds(300));
                continue;
            }
            if (r == EBADMSG) { std::lock_guard<std::mutex> l(m_); st_.decodeErrors++; }
            return true;
        }
    };
    static const uint8_t kEmpty[1] = {0};

    for (;;) {
        Au base, dep;
        bool haveDep = false;
        {
            std::unique_lock<std::mutex> l(m_);
            for (;;) {
                if (quit_) break;
                while (!vq_.empty() && vq_.front().serial != serial_) vq_.pop_front();
                while (!dq_.empty() && dq_.front().serial != serial_) dq_.pop_front();
                if (!vq_.empty()) {
                    if (vq_.front().eos || !title_.is3D || !depTs_) break;
                    // pair with the dependent view component that has the same PTS
                    int64_t pts = vq_.front().pts;
                    size_t lim = std::min(dq_.size(), kPairWindow), i = 0;
                    for (; i < lim; i++) if (dq_[i].pts == pts) break;
                    if (i < lim) { dq_.erase(dq_.begin(), dq_.begin() + i); haveDep = true; break; }
                    if (dq_.size() >= kPairWindow || depEnded_) { st_.unpaired++; break; }
                }
                cv_.wait_for(l, std::chrono::milliseconds(20));
            }
            if (quit_) break;
            base = std::move(vq_.front()); vq_.pop_front();
            if (haveDep) { dep = std::move(dq_.front()); dq_.pop_front(); }
            cv_.notify_all();
        }
        if (base.serial != mySerial || !dec || decThreads != decThreads_) {
            if (dec && decThreads != decThreads_) edge264_free(&dec);
            if (!dec) { decThreads = decThreads_; dec = edge264_alloc(decThreads, nullptr, nullptr, 0, nullptr, nullptr, nullptr); }
            else edge264_flush(dec);
            mySerial = base.serial;
            needKey = true; ptsHeap.clear(); lastPoc = INT64_MIN; lastOutPts = -1;
        }
        if (base.eos) {
            for (;;) {
                int r = edge264_decode_NAL(dec, kEmpty, kEmpty, nullptr, nullptr);
                if (!drain(true)) break;
                if (r == ENODATA || (r != ENOBUFS && r != 0)) break;
                if (decThreads) std::this_thread::sleep_for(std::chrono::microseconds(300));
            }
            std::lock_guard<std::mutex> l(m_);
            if (serial_ == mySerial) videoEnded_ = true;
            continue;
        }
        if (needKey) {
            if (!hasNalType(base.data, 7)) continue;        // wait for an access unit that carries an SPS
            needKey = false;
        }
        int64_t t0 = nowUs();
        ptsHeap.insert(base.pts);
        bool ok = true;
        hold = new AuHold();
        hold->base = std::move(base.data);
        if (haveDep) hold->dep = std::move(dep.data);
        const std::vector<uint8_t>& bdat = hold->base;
        const std::vector<uint8_t>& ddat = hold->dep;
        bool key = hasNalType(bdat, 7);
        if (key && haveDep)   // make the stereo parameter sets known before the base picture of this unit
            forEachNal(ddat, [&](const uint8_t* n, const uint8_t* e) { if (ok && (n[0] & 0x1F) == 15) ok = feed(n, e); });
        forEachNal(bdat, [&](const uint8_t* n, const uint8_t* e) {
            int t = n[0] & 0x1F;
            if (ok && t != 9 && t != 12) ok = feed(n, e);
        });
        if (ok && haveDep)
            forEachNal(ddat, [&](const uint8_t* n, const uint8_t* e) {
                int t = n[0] & 0x1F;
                if (ok && t != 24 && t != 12 && !(key && t == 15)) ok = feed(n, e);
            });
        AuHold::unref(0, hold); hold = nullptr;
        int64_t t1 = nowUs();
        {
            std::lock_guard<std::mutex> l(m_);
            decAccumMs_ += (t1 - t0) / 1000.0; decCount_++;
            if (decCount_ >= 24) {
                st_.decodeMs = decAccumMs_ / decCount_;
                st_.decodeFps = st_.decodeMs > 0 ? 1000.0 / st_.decodeMs : 0;
                decAccumMs_ = 0; decCount_ = 0;
            }
        }
        if (ok) drain(true);
    }
    if (dec) edge264_free(&dec);
}

// ---------------------------------------------------------------- audio thread (FFmpeg)

void Player::audioLoop() {
    AVCodecContext* ctx = nullptr;
    AVCodecParserContext* parser = nullptr;
    SwrContext* swr = nullptr;
    AVFrame* frame = av_frame_alloc();
    AVPacket* pkt = av_packet_alloc();
    int swrRate = 0, swrFmt = -1, swrCh = 0, swrOut = 0;
    uint32_t mySerial = 0;
    int myTrack = -2, myCh = 2;
    int64_t nextPts = -1;
    std::vector<uint8_t> inbuf;

    auto closeAll = [&]() {
        if (parser) { av_parser_close(parser); parser = nullptr; }
        if (ctx) avcodec_free_context(&ctx);
        if (swr) swr_free(&swr);
        swrRate = 0;
    };

    auto output = [&]() -> bool {      // push decoded frames to the ring; false when interrupted
        while (avcodec_receive_frame(ctx, frame) >= 0) {
            if (frame->sample_rate <= 0 || frame->ch_layout.nb_channels <= 0) continue;
            const int want = outCh_.load() == 8 ? 8 : 2;
            if (!swr || swrRate != frame->sample_rate || swrFmt != frame->format || swrCh != frame->ch_layout.nb_channels || swrOut != want) {
                if (swr) swr_free(&swr);
                AVChannelLayout outl = AV_CHANNEL_LAYOUT_STEREO;
                if (want == 8) { AVChannelLayout l71 = AV_CHANNEL_LAYOUT_7POINT1; outl = l71; }     // Android's 7.1 order: L R C LFE BL BR SL SR
                AVChannelLayout inl;
                av_channel_layout_copy(&inl, &frame->ch_layout);
                if (inl.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&inl, frame->ch_layout.nb_channels);
                swr_alloc_set_opts2(&swr, &outl, AV_SAMPLE_FMT_FLT, 48000, &inl, (AVSampleFormat)frame->format, frame->sample_rate, 0, nullptr);
                if (!swr || swr_init(swr) < 0) {
                    // a layout the mixer has no recipe for: treat the channels as the usual arrangement for that count
                    if (swr) swr_free(&swr);
                    av_channel_layout_uninit(&inl);
                    av_channel_layout_default(&inl, frame->ch_layout.nb_channels);
                    swr_alloc_set_opts2(&swr, &outl, AV_SAMPLE_FMT_FLT, 48000, &inl, (AVSampleFormat)frame->format, frame->sample_rate, 0, nullptr);
                    if (!swr || swr_init(swr) < 0) { if (swr) swr_free(&swr); LOGI("audio: no way to mix %d channels", frame->ch_layout.nb_channels); continue; }
                }
                swrRate = frame->sample_rate; swrFmt = frame->format; swrCh = frame->ch_layout.nb_channels; swrOut = want;
            }
            int maxOut = (int)av_rescale_rnd(swr_get_delay(swr, frame->sample_rate) + frame->nb_samples, 48000, frame->sample_rate, AV_ROUND_UP) + 32;
            AudioChunk c;
            c.ch = swrOut;
            c.s.resize((size_t)maxOut * c.ch);
            uint8_t* outp[1] = {(uint8_t*)c.s.data()};
            int n = swr_convert(swr, outp, maxOut, (const uint8_t**)frame->extended_data, frame->nb_samples);
            if (n <= 0) continue;
            c.s.resize((size_t)n * c.ch);
            if (frame->pts != AV_NOPTS_VALUE) nextPts = frame->pts;
            if (nextPts < 0) continue;
            c.pts = nextPts; c.serial = mySerial;
            nextPts += (int64_t)n * 90000 / 48000;
            std::unique_lock<std::mutex> l(m_);
            st_.audioFrames += n;
            if (freeRun_) continue;
            while (!quit_ && serial_ == mySerial && ringFrames_ > kRingMax) cv_.wait_for(l, std::chrono::milliseconds(20));
            if (quit_ || serial_ != mySerial) return false;
            ringFrames_ += (size_t)n;
            ring_.push_back(std::move(c));
        }
        return true;
    };

    for (;;) {
        APkt p;
        int track; uint8_t coding = 0;
        {
            std::unique_lock<std::mutex> l(m_);
            for (;;) {
                if (quit_) break;
                while (!aq_.empty() && aq_.front().serial != serial_) aq_.pop_front();
                if (!aq_.empty()) break;
                cv_.wait_for(l, std::chrono::milliseconds(20));
            }
            if (quit_) break;
            p = std::move(aq_.front()); aq_.pop_front();
            track = audioIdx_;
            if (track >= 0 && track < (int)title_.audio.size()) coding = title_.audio[track].coding;
        }
        if (track < 0) continue;
        if (track != myTrack || !ctx || myCh != outCh_.load()) {
            closeAll();
            myTrack = track;
            AVCodecID id = AV_CODEC_ID_NONE;
            switch (coding) {
                case 0x80: id = AV_CODEC_ID_PCM_BLURAY; break;
                case 0x81: id = AV_CODEC_ID_AC3; break;
                case 0x84: case 0xA1: id = AV_CODEC_ID_EAC3; break;
                case 0x82: case 0x85: case 0x86: case 0xA2: id = AV_CODEC_ID_DTS; break;
                case 0x83: id = AV_CODEC_ID_TRUEHD; break;
            }
            const AVCodec* codec = avcodec_find_decoder(id);
            if (!codec) { LOGI("no decoder for audio coding 0x%02x", coding); continue; }
            ctx = avcodec_alloc_context3(codec);
            ctx->pkt_timebase = AVRational{1, 90000};
            // TrueHD carries a ready-made stereo presentation next to the 5.1/7.1 one. Asking for it means the decoder
            // only unpacks two channels instead of eight, and no layout is ever too exotic to mix down.
            AVDictionary* opts = nullptr;
            if (id == AV_CODEC_ID_TRUEHD && outCh_.load() != 8) av_dict_set(&opts, "downmix", "stereo", 0);
            myCh = outCh_.load();
            int opened = avcodec_open2(ctx, codec, &opts);
            av_dict_free(&opts);
            if (opened < 0) { avcodec_free_context(&ctx); continue; }
            if (id != AV_CODEC_ID_PCM_BLURAY) parser = av_parser_init(id);
            mySerial = 0;
        }
        if (p.serial != mySerial) {
            mySerial = p.serial;
            avcodec_flush_buffers(ctx);
            if (parser) { AVCodecID id = ctx->codec_id; av_parser_close(parser); parser = av_parser_init(id); }
            nextPts = -1;
        }
        if (coding == 0x83 && p.extId == 0x76) continue;      // AC-3 core that rides along with TrueHD
        inbuf.assign(p.data.size() + AV_INPUT_BUFFER_PADDING_SIZE, 0);
        memcpy(inbuf.data(), p.data.data(), p.data.size());
        const uint8_t* in = inbuf.data();
        int left = (int)p.data.size();
        int64_t pts = p.pts >= 0 ? p.pts : AV_NOPTS_VALUE;
        bool ok = true;
        if (!parser) {
            pkt->data = inbuf.data(); pkt->size = left; pkt->pts = pts;
            if (avcodec_send_packet(ctx, pkt) >= 0) ok = output();
        } else {
            int idle = 0;
            while (left > 0 && ok) {
                uint8_t* od = nullptr; int os = 0;
                int used = av_parser_parse2(parser, ctx, &od, &os, in, left, pts, AV_NOPTS_VALUE, 0);
                if (used < 0) break;
                in += used; left -= used; pts = AV_NOPTS_VALUE;
                if (os > 0) {
                    pkt->data = od; pkt->size = os; pkt->pts = parser->pts;
                    if (avcodec_send_packet(ctx, pkt) >= 0) ok = output();
                }
                // TrueHD's parser says "used nothing, made nothing" once, right when it locks on, and wants the same bytes again.
                // Only a second empty answer in a row means it is stuck.
                if (!used && !os) { if (++idle > 1) break; } else idle = 0;
            }
        }
    }
    closeAll();
    av_frame_free(&frame);
    av_packet_free(&pkt);
}
