// Opens an unencrypted Blu-ray ISO (or folder) and describes its playlists.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

struct bluray;

struct BdStream {
    uint16_t pid = 0;
    uint8_t coding = 0;     // BD stream coding type (0x80 LPCM, 0x81 AC3, 0x82 DTS, 0x83 TrueHD, 0x84 E-AC3, 0x85/0x86 DTS-HD, 0x90 PGS)
    uint8_t format = 0;     // audio channel layout code
    std::string lang;
};

struct BdItem {
    std::string clip;       // "00001"
    std::string depClip;    // dependent-view clip, empty when 2D
    int64_t in90 = 0, out90 = 0;   // clip timestamps, 90 kHz
    int64_t start90 = 0;           // playlist time of the item start
};

struct BdTitle {
    int index = 0;
    int playlist = 0;
    int64_t duration90 = 0;
    bool is3D = false;
    bool baseIsRight = false;
    uint16_t videoPid = 0x1011;
    std::vector<BdItem> items;
    std::vector<BdStream> audio, subs;
    std::vector<int64_t> chapters;   // playlist time, 90 kHz
};

class BdSource {
public:
    ~BdSource();
    // fd >= 0: read the image through this descriptor (not closed here). Otherwise open path.
    bool open(int fd, const std::string& path, const std::string& tmpDir);
    const std::vector<BdTitle>& titles() const { return titles_; }
    int mainTitle() const { return main_; }
    bluray* bd() const { return bd_; }
    const std::string& discName() const { return name_; }
    // Cover picture from the disc's own metadata (JPEG bytes), empty when the disc has none.
    const std::vector<uint8_t>& cover() const { return cover_; }
    std::string error;

private:
    void loadDependentClips(BdTitle& t);
    void loadMeta();
    std::vector<uint8_t> cover_;
    bluray* bd_ = nullptr;
    int fd_ = -1;
    std::string tmpDir_, name_;
    std::vector<BdTitle> titles_;
    int main_ = -1;
};
