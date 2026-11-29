// Host-side check of the playback core: mvctest <iso-or-folder> [frames] [threads] [seekMs] [dump.ppm]
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <sys/stat.h>
#include <thread>
#include <atomic>
#include "player.h"

static uint64_t fnv(const std::vector<uint8_t>& v, uint64_t h) { for (uint8_t b : v) { h ^= b; h *= 1099511628211ull; } return h; }

int main(int argc, char** argv) {
    if (argc < 2) return 1;
    int frames = argc > 2 ? atoi(argv[2]) : 100;
    int threads = argc > 3 ? atoi(argv[3]) : 0;
    long seekMs = argc > 4 ? atol(argv[4]) : 0;
    Player p;
    struct stat st; stat(argv[1], &st);
    int fd = S_ISDIR(st.st_mode) ? -1 : open(argv[1], O_RDONLY);
    if (!p.open(fd, argv[1], "/tmp")) { printf("open failed: %s\n", p.error().c_str()); return 2; }
    printf("%s\n", p.describeJson().c_str());
    if (!getenv("REALTIME")) p.setFreeRun(true);
    p.setDecoderThreads(threads);
    int t = p.source()->mainTitle();
    const BdTitle& ti = p.source()->titles()[t];
    p.selectTitle(t, ti.audio.empty() ? -1 : 0, ti.subs.empty() ? -1 : 0, seekMs);
    p.setPlaying(true);
    if (getenv("REALTIME")) {   // real clock: a fake sound card pulls audio while frames are shown on time
        double secs = atof(getenv("REALTIME"));
        std::atomic<bool> stop{false}, started{false}; std::atomic<long> total{0}, silent{0};
        std::thread aud([&] {
            std::vector<float> buf(480 * 2);
            auto next = std::chrono::steady_clock::now();
            while (!stop) { p.pullAudio(buf.data(), 480, 0.05); for (int i = 0; i < 480 && started; i++) { total++; if (buf[i * 2] == 0.f && buf[i * 2 + 1] == 0.f) silent++; }
                next += std::chrono::milliseconds(10); std::this_thread::sleep_until(next); }
        });
        auto s0 = std::chrono::steady_clock::now(); std::shared_ptr<VideoFrame> lf; int shown = 0; double firstPts = -1, lastPts2 = 0, firstWall = 0, lastWall = 0;
        bool seeked = false;
        while (true) {
            double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - s0).count();
            if (el > secs) break;
            if (getenv("MIDSEEK") && !seeked && el > secs / 2) { seeked = true; p.seekMs(atol(getenv("MIDSEEK"))); firstPts = -1; }
            int64_t w; auto f = p.frameForDisplay(w);
            if (f && f != lf) { lf = f; shown++; if (firstPts < 0) { firstPts = f->pts / 90000.0; firstWall = el; started = true; } lastPts2 = f->pts / 90000.0; lastWall = el; }
            std::this_thread::sleep_for(std::chrono::microseconds(w > 0 ? w : 500));
        }
        stop = true; aud.join();
        PlayerStats s = p.stats();
        printf("realtime: shown=%d media=%.2fs wall=%.2fs (rate %.3f) pos=%.2fs dropped=%lld stalls=%lld audioSilent=%.1f%% underruns=%lld\n", shown,
               lastPts2 - firstPts, lastWall - firstWall, (lastPts2 - firstPts) / (lastWall - firstWall + 1e-9), p.positionMs() / 1000.0,
               (long long)s.framesDropped, (long long)s.stalls, 100.0 * silent / (total + 1), (long long)s.audioUnderruns);
        p.stop(); return 0;
    }
    if (getenv("STRESS")) {   // random seeks while decoding
        int rounds = atoi(getenv("STRESS")); srand(1); int shown = 0;
        for (int r = 0; r < rounds; r++) {
            p.seekMs(rand() % (int)(ti.duration90 / 90));
            std::shared_ptr<VideoFrame> lf; int got = 0, idle2 = 0;
            int want = 1 + rand() % 12;
            while (got < want && idle2 < 2000) { int64_t w; auto f = p.frameForDisplay(w); if (f && f != lf) { lf = f; got++; shown++; idle2 = 0; } else { if (p.ended()) break; std::this_thread::sleep_for(std::chrono::milliseconds(1)); idle2++; } }
            if (idle2 >= 2000) { printf("STALL at round %d\n", r); return 3; }
        }
        printf("stress ok: %d rounds, %d frames\n", rounds, shown); p.stop(); return 0;
    }
    auto t0 = std::chrono::steady_clock::now();
    std::shared_ptr<VideoFrame> last;
    int n = 0; uint64_t h = 1469598103934665603ull; int64_t lastPts = -1; int nonMono = 0, diffViews = 0;
    int idle = 0;
    while (n < frames && idle < 3000) {
        int64_t w; auto f = p.frameForDisplay(w);
        if (!f || f == last) { if (p.ended()) break; std::this_thread::sleep_for(std::chrono::milliseconds(1)); idle++; continue; }
        idle = 0; last = f; n++;
        if (f->pts <= lastPts) nonMono++;
        if (n <= 3 || n == frames) printf("frame %d pts=%.3fs %dx%d stereo=%d\n", n, f->pts / 90000.0, f->w, f->h, f->stereo);
        lastPts = f->pts;
        for (int v = 0; v < (f->stereo ? 2 : 1); v++) for (int k = 0; k < 3; k++) h = fnv(f->plane[v][k], h);
        if (f->stereo && f->plane[0][0] != f->plane[1][0]) diffViews++;
        if (argc > 5 && n == (argc > 6 ? atoi(argv[6]) : frames)) {
            FILE* o = fopen(argv[5], "wb");
            int W = f->w * (f->stereo ? 2 : 1);
            fprintf(o, "P5\n%d %d\n255\n", W, f->h);
            for (int y = 0; y < f->h; y++) for (int v = 0; v < (f->stereo ? 2 : 1); v++) fwrite(f->plane[v][0].data() + (size_t)y * f->w, 1, f->w, o);
            fclose(o);
        }
    }
    double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    PlayerStats s = p.stats();
    printf("frames=%d in %.2fs (%.1f fps) hash=%016llx nonMonotonic=%d viewsDiffer=%d errors=%lld unpaired=%lld decodeMs=%.2f audioSec=%.2f subPics=%lld\n",
           n, sec, n / sec, (unsigned long long)h, nonMono, diffViews, (long long)s.decodeErrors, (long long)s.unpaired, s.decodeMs, s.audioFrames / 48000.0, (long long)s.subPictures);
    p.stop();
    return 0;
}
