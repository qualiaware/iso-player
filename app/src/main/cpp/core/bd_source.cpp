#include "bd_source.h"
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>
extern "C" {
#include "libbluray/bluray.h"
#include "libbluray/bdnav/mpls_data.h"
}

static int readBlocks(void* handle, void* buf, int lba, int num) {
    int fd = (int)(intptr_t)handle;
    int64_t off = (int64_t)lba * 2048, want = (int64_t)num * 2048, got = 0;
    while (got < want) {
        ssize_t n = pread(fd, (uint8_t*)buf + got, (size_t)(want - got), off + got);
        if (n <= 0) break;
        got += n;
    }
    return (int)(got / 2048);
}

BdSource::~BdSource() { if (bd_) bd_close(bd_); }

bool BdSource::open(int fd, const std::string& path, const std::string& tmpDir) {
    tmpDir_ = tmpDir;
    fd_ = fd;
    if (fd >= 0) {
        bd_ = bd_init();
        if (!bd_ || !bd_open_stream(bd_, (void*)(intptr_t)fd, readBlocks)) {
            error = "Could not read this file as a Blu-ray image (UDF).";
            return false;
        }
    } else {
        bd_ = bd_open(path.c_str(), nullptr);
        if (!bd_) { error = "Could not open Blu-ray image."; return false; }
    }
    const BLURAY_DISC_INFO* di = bd_get_disc_info(bd_);
    if (!di || !di->bluray_detected) { error = "No Blu-ray structure (BDMV) found in this image."; return false; }
    if (di->disc_name) name_ = di->disc_name;
    if (name_.empty() && di->udf_volume_id) name_ = di->udf_volume_id;

    loadMeta();
    uint32_t n = bd_get_titles(bd_, TITLES_RELEVANT, 60);
    if (!n) n = bd_get_titles(bd_, TITLES_RELEVANT, 0);
    for (uint32_t i = 0; i < n; i++) {
        BLURAY_TITLE_INFO* ti = bd_get_title_info(bd_, i, 0);
        if (!ti) continue;
        BdTitle t;
        t.index = (int)i;
        t.playlist = (int)ti->playlist;
        t.duration90 = (int64_t)ti->duration;
        t.baseIsRight = ti->mvc_base_view_r_flag != 0;
        for (uint32_t c = 0; c < ti->clip_count; c++) {
            const BLURAY_CLIP_INFO& ci = ti->clips[c];
            BdItem it;
            it.clip = std::string(ci.clip_id, strnlen(ci.clip_id, 5));
            it.in90 = (int64_t)ci.in_time; it.out90 = (int64_t)ci.out_time; it.start90 = (int64_t)ci.start_time;
            t.items.push_back(it);
            if (c == 0) {
                if (ci.video_stream_count) t.videoPid = ci.video_streams[0].pid;
                for (int a = 0; a < ci.audio_stream_count; a++) {
                    const BLURAY_STREAM_INFO& s = ci.audio_streams[a];
                    t.audio.push_back({s.pid, s.coding_type, s.format, std::string((const char*)s.lang, strnlen((const char*)s.lang, 3))});
                }
                for (int a = 0; a < ci.pg_stream_count; a++) {
                    const BLURAY_STREAM_INFO& s = ci.pg_streams[a];
                    if (s.coding_type != 0x90) continue;   // bitmap PGS only (no text subtitles)
                    t.subs.push_back({s.pid, s.coding_type, 0, std::string((const char*)s.lang, strnlen((const char*)s.lang, 3))});
                }
            }
        }
        for (uint32_t c = 0; c < ti->chapter_count; c++) t.chapters.push_back((int64_t)ti->chapters[c].start);
        bd_free_title_info(ti);
        if (t.items.empty()) continue;
        loadDependentClips(t);
        titles_.push_back(std::move(t));
    }
    if (titles_.empty()) { error = "No playable titles found on this disc."; return false; }
    // Main title: longest 3D title, else longest title.
    int best = -1;
    for (size_t i = 0; i < titles_.size(); i++) {
        if (best < 0) { best = (int)i; continue; }
        const BdTitle& a = titles_[i]; const BdTitle& b = titles_[best];
        if (a.is3D != b.is3D ? a.is3D : a.duration90 > b.duration90) best = (int)i;
    }
    main_ = best;
    return true;
}

// The stereoscopic sub path (type 8) lives in the playlist extension data.
void BdSource::loadDependentClips(BdTitle& t) {
    char rel[64];
    snprintf(rel, sizeof rel, "BDMV/PLAYLIST/%05d.mpls", t.playlist);
    void* data = nullptr; int64_t size = 0;
    if (!bd_read_file(bd_, rel, &data, &size) || !data) return;
    std::string tmp = tmpDir_ + "/pl.mpls";
    FILE* f = fopen(tmp.c_str(), "wb");
    if (f) { fwrite(data, 1, (size_t)size, f); fclose(f); }
    free(data);
    if (!f) return;
    MPLS_PL* pl = bd_read_mpls(tmp.c_str());
    remove(tmp.c_str());
    if (!pl) return;
    for (int s = 0; s < pl->ext_sub_count; s++) {
        const MPLS_SUB& sp = pl->ext_sub_path[s];
        if (sp.type != mpls_sub_path_ss_video) continue;
        for (int i = 0; i < sp.sub_playitem_count; i++) {
            const MPLS_SUB_PI& spi = sp.sub_play_item[i];
            int idx = spi.sync_play_item_id < t.items.size() && sp.sub_playitem_count != (int)t.items.size()
                          ? spi.sync_play_item_id : i;
            if (idx < (int)t.items.size() && spi.clip_count > 0) {
                t.items[idx].depClip = std::string(spi.clip[0].clip_id, strnlen(spi.clip[0].clip_id, 5));
                t.is3D = true;
            }
        }
    }
    bd_free_mpls(pl);
}

// Discs may carry a small XML description with a proper title and cover thumbnails (BDMV/META/DL/bdmt_xxx.xml).
void BdSource::loadMeta() {
    static const char* langs[] = {"eng", "fra", "deu", "spa", "jpn"};
    for (const char* lang : langs) {
        std::string rel = std::string("BDMV/META/DL/bdmt_") + lang + ".xml";
        void* data = nullptr; int64_t size = 0;
        if (!bd_read_file(bd_, rel.c_str(), &data, &size) || !data) continue;
        std::string xml((const char*)data, (size_t)size);
        free(data);
        size_t a = xml.find("<di:name>"), b = xml.find("</di:name>");
        if (a != std::string::npos && b != std::string::npos && b > a + 9) {
            std::string nm = xml.substr(a + 9, b - a - 9);
            if (!nm.empty() && nm.size() < 200) name_ = nm;
        }
        // pick the largest thumbnail listed
        std::string best; long bestArea = 0;
        for (size_t p = xml.find("<di:thumbnail"); p != std::string::npos; p = xml.find("<di:thumbnail", p + 1)) {
            size_t e = xml.find('>', p);
            if (e == std::string::npos) break;
            std::string tag = xml.substr(p, e - p);
            size_t h1 = tag.find("href=\"");
            if (h1 == std::string::npos) continue;
            size_t h2 = tag.find('"', h1 + 6);
            std::string href = tag.substr(h1 + 6, h2 - h1 - 6);
            long w = 1, hgt = 1;
            size_t s1 = tag.find("size=\"");
            if (s1 != std::string::npos) sscanf(tag.c_str() + s1 + 6, "%ldx%ld", &w, &hgt);
            if (w * hgt >= bestArea && href.find("..") == std::string::npos) { bestArea = w * hgt; best = href; }
        }
        if (!best.empty()) {
            std::string img = "BDMV/META/DL/" + best;
            void* d2 = nullptr; int64_t s2 = 0;
            if (bd_read_file(bd_, img.c_str(), &d2, &s2) && d2 && s2 > 0 && s2 < 8 * 1024 * 1024) cover_.assign((uint8_t*)d2, (uint8_t*)d2 + s2);
            free(d2);
        }
        return;
    }
}
