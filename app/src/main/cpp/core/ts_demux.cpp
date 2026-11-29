#include "ts_demux.h"
#include <cstring>
extern "C" {
#include "libbluray/bluray.h"
#include "file/filesystem.h"
}

static int64_t rdTs(const uint8_t* p) {
    return ((int64_t)(p[0] & 0x0E) << 29) | ((int64_t)p[1] << 22) | ((int64_t)(p[2] & 0xFE) << 14) |
           ((int64_t)p[3] << 7) | ((int64_t)p[4] >> 1);
}

int parsePesHeader(const uint8_t* p, int len, Pes& pes, int& payloadLen) {
    if (len < 9 || p[0] != 0 || p[1] != 0 || p[2] != 1) return -1;
    pes.streamId = p[3];
    int pesLen = (p[4] << 8) | p[5];
    int flags = p[7];
    int hdrLen = p[8];
    if (9 + hdrLen > len) return -1;
    const uint8_t* q = p + 9;
    const uint8_t* end = q + hdrLen;
    pes.pts = pes.dts = -1;
    pes.extId = 0;
    if ((flags & 0x80) && q + 5 <= end) { pes.pts = rdTs(q); q += 5; }
    if ((flags & 0x40) && q + 5 <= end) { pes.dts = rdTs(q); q += 5; }
    if (flags & 0x20) q += 6;   // ESCR
    if (flags & 0x10) q += 3;   // ES rate
    if (flags & 0x08) q += 1;   // DSM trick mode
    if (flags & 0x04) q += 1;   // additional copy info
    if (flags & 0x02) q += 2;   // CRC
    if ((flags & 0x01) && q < end) {
        int ef = *q++;
        if (ef & 0x80) q += 16;
        if ((ef & 0x40) && q < end) q += 1 + q[0];
        if (ef & 0x20) q += 2;
        if (ef & 0x10) q += 2;
        if ((ef & 0x01) && q + 1 < end) {
            q++; // marker + extension field length
            if (!(q[0] & 0x80)) pes.extId = q[0] & 0x7F;
        }
    }
    payloadLen = pesLen ? pesLen - 3 - hdrLen : 0;
    if (payloadLen < 0) payloadLen = 0;
    return 9 + hdrLen;
}

TsFile::TsFile(bluray* bd, const std::string& path) {
    fp_ = bd_open_file_dec(bd, path.c_str());
    if (!fp_) return;
    size_ = fp_->seek(fp_, 0, SEEK_END);
    fp_->seek(fp_, 0, SEEK_SET);
    buf_.resize(192 * 2048);
    want_.assign(0x2000, false);
}

TsFile::~TsFile() { if (fp_) fp_->close(fp_); }

void TsFile::setPids(const std::vector<uint16_t>& pids) {
    wantAll_ = pids.empty();
    want_.assign(0x2000, false);
    for (auto p : pids) want_[p & 0x1FFF] = true;
    for (auto it = asm_.begin(); it != asm_.end();) {
        if (!wantAll_ && !want_[it->first]) it = asm_.erase(it); else ++it;
    }
}

void TsFile::seekPacket(int64_t pkt) {
    if (!fp_) return;
    if (pkt < 0) pkt = 0;
    if (pkt > packetCount()) pkt = packetCount();
    fp_->seek(fp_, pkt * 192, SEEK_SET);
    filePkt_ = pkt;
    bufPos_ = bufLen_ = 0;
    eof_ = flushed_ = false;
    asm_.clear();
    out_.clear();
}

bool TsFile::fill() {
    if (eof_) return false;
    size_t got = 0;
    while (got < buf_.size()) {
        int64_t n = fp_->read(fp_, buf_.data() + got, (int64_t)(buf_.size() - got));
        if (n <= 0) break;
        got += (size_t)n;
    }
    got -= got % 192;
    if (!got) { eof_ = true; return false; }
    bufPos_ = 0; bufLen_ = got; filePkt_ += got / 192;
    return true;
}

void TsFile::feed(const uint8_t* p) {
    if (p[4] != 0x47) return;                       // lost sync: files are block aligned, skip packet
    const uint8_t* ts = p + 4;
    uint16_t pid = ((ts[1] & 0x1F) << 8) | ts[2];
    if (!wantAll_ && !want_[pid]) return;
    if (pid < 0x20 || pid == 0x1FFF) return;
    int afc = (ts[3] >> 4) & 3;
    if (!(afc & 1)) return;
    int off = 4;
    if (afc & 2) off += 1 + ts[4];
    if (off >= 188) return;
    bool pusi = ts[1] & 0x40;
    const uint8_t* pl = ts + off;
    int plLen = 188 - off;
    Asm& a = asm_[pid];
    if (pusi) {
        if (a.active && !a.pes.data.empty()) out_.push_back(std::move(a.pes));
        a.pes = Pes();
        a.pes.pid = pid;
        int payloadLen = 0;
        int ho = parsePesHeader(pl, plLen, a.pes, payloadLen);
        if (ho < 0) { a.active = false; return; }
        a.active = true;
        a.expect = payloadLen;
        a.pes.data.reserve(payloadLen ? payloadLen : 65536);
        a.pes.data.insert(a.pes.data.end(), pl + ho, pl + plLen);
    } else if (a.active) {
        a.pes.data.insert(a.pes.data.end(), pl, pl + plLen);
    } else {
        return;
    }
    if (a.expect && (int)a.pes.data.size() >= a.expect) {
        a.pes.data.resize(a.expect);
        out_.push_back(std::move(a.pes));
        a.pes = Pes();
        a.active = false;
    }
}

bool TsFile::next(Pes& out) {
    if (!fp_) return false;
    for (;;) {
        if (!out_.empty()) { out = std::move(out_.front()); out_.pop_front(); return true; }
        if (bufPos_ >= bufLen_) {
            if (!fill()) {
                if (!flushed_) {
                    flushed_ = true;
                    for (auto& kv : asm_)
                        if (kv.second.active && !kv.second.pes.data.empty()) out_.push_back(std::move(kv.second.pes));
                    asm_.clear();
                    continue;
                }
                return false;
            }
        }
        feed(buf_.data() + bufPos_);
        bufPos_ += 192;
    }
}

int64_t TsFile::firstPtsFrom(int64_t pkt, uint16_t pid, int maxPackets) {
    std::vector<uint8_t> tmp(192 * 512);
    fp_->seek(fp_, pkt * 192, SEEK_SET);
    int scanned = 0;
    while (scanned < maxPackets) {
        int64_t n = fp_->read(fp_, tmp.data(), (int64_t)tmp.size());
        if (n < 192) break;
        for (int64_t o = 0; o + 192 <= n; o += 192, scanned++) {
            const uint8_t* ts = tmp.data() + o + 4;
            if (ts[0] != 0x47) continue;
            if ((((ts[1] & 0x1F) << 8) | ts[2]) != pid || !(ts[1] & 0x40)) continue;
            int afc = (ts[3] >> 4) & 3;
            if (!(afc & 1)) continue;
            int off = 4 + ((afc & 2) ? 1 + ts[4] : 0);
            if (off >= 188) continue;
            Pes p; int pl;
            if (parsePesHeader(ts + off, 188 - off, p, pl) >= 0 && p.pts >= 0) return p.dts >= 0 ? p.dts : p.pts;
        }
    }
    return -1;
}

int64_t TsFile::bisect(uint16_t pid, int64_t target) {
    if (!fp_) return 0;
    int64_t lo = 0, hi = packetCount();
    while (hi - lo > 4096) {
        int64_t mid = lo + (hi - lo) / 2;
        int64_t t = firstPtsFrom(mid, pid, 200000);
        if (t >= 0 && t <= target) lo = mid; else hi = mid;
    }
    return lo;
}

uint16_t TsFile::detectVideoPid() {
    if (!fp_) return 0;
    std::vector<uint8_t> tmp(192 * 4096);
    fp_->seek(fp_, 0, SEEK_SET);
    int64_t n = fp_->read(fp_, tmp.data(), (int64_t)tmp.size());
    uint16_t found = 0;
    for (int64_t o = 0; o + 192 <= n && !found; o += 192) {
        const uint8_t* ts = tmp.data() + o + 4;
        if (ts[0] != 0x47 || !(ts[1] & 0x40)) continue;
        int afc = (ts[3] >> 4) & 3;
        if (!(afc & 1)) continue;
        int off = 4 + ((afc & 2) ? 1 + ts[4] : 0);
        if (off + 4 > 188) continue;
        const uint8_t* pl = ts + off;
        if (pl[0] == 0 && pl[1] == 0 && pl[2] == 1 && (pl[3] & 0xF0) == 0xE0) found = ((ts[1] & 0x1F) << 8) | ts[2];
    }
    seekPacket(0);
    return found;
}
