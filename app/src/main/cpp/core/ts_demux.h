// Minimal BDAV (192-byte packet) transport stream reader with PES reassembly.
#pragma once
#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <string>
#include <vector>

struct bluray;
struct bd_file_s;

struct Pes {
    uint16_t pid = 0;
    uint8_t streamId = 0;
    uint8_t extId = 0;       // stream_id_extension (0 when absent)
    int64_t pts = -1;        // 90 kHz, -1 when absent
    int64_t dts = -1;
    std::vector<uint8_t> data;
};

class TsFile {
public:
    // path is disc-relative, e.g. "BDMV/STREAM/00001.m2ts"
    TsFile(bluray* bd, const std::string& path);
    ~TsFile();
    bool ok() const { return fp_ != nullptr; }
    int64_t packetCount() const { return size_ / 192; }

    // Only PES on wanted PIDs are assembled. Empty set = everything.
    void setPids(const std::vector<uint16_t>& pids);
    // Returns false at end of file (after flushing pending PES).
    bool next(Pes& out);
    void seekPacket(int64_t pkt);
    int64_t tellPacket() const { return filePkt_ - (int64_t)(bufLen_ - bufPos_) / 192; }

    // First PID carrying a video PES (stream_id 0xE0..0xEF) near the file start, 0 if none.
    uint16_t detectVideoPid();
    // Largest packet index whose following first PTS on pid is <= target (90 kHz).
    int64_t bisect(uint16_t pid, int64_t targetPts);

private:
    struct Asm { Pes pes; int expect = 0; bool active = false; };
    bool fill();
    void feed(const uint8_t* p);
    int64_t firstPtsFrom(int64_t pkt, uint16_t pid, int maxPackets);

    bd_file_s* fp_ = nullptr;
    int64_t size_ = 0;
    int64_t filePkt_ = 0;             // packet index of the end of buf_
    std::vector<uint8_t> buf_;
    size_t bufPos_ = 0, bufLen_ = 0;
    bool eof_ = false, flushed_ = false;
    bool wantAll_ = true;
    std::vector<bool> want_;
    std::map<uint16_t, Asm> asm_;
    std::deque<Pes> out_;
};

// Parse a PES header. Returns payload offset or -1. Fills pts/dts/streamId/extId and declared payload length (0 = unbounded).
int parsePesHeader(const uint8_t* p, int len, Pes& pes, int& payloadLen);
