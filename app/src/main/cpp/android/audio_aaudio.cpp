// Stereo float output through AAudio; the player decides which samples are due.
#include "renderer.h"
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <time.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "mvcplayer", __VA_ARGS__)

static aaudio_data_callback_result_t onData(AAudioStream* s, void* user, void* data, int32_t frames) {
    AudioOut* self = (AudioOut*)user;
    double latency = 0.06;
    int64_t pos = 0, tns = 0;
    if (AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &pos, &tns) == AAUDIO_OK) {
        timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
        int64_t now = (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
        double l = (AAudioStream_getFramesWritten(s) - pos) / 48000.0 - (now - tns) / 1e9;
        if (l > 0 && l < 0.6) latency = l;
    }
    self->player_->pullAudio((float*)data, frames, latency);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void onError(AAudioStream*, void* user, aaudio_result_t) {
    ((AudioOut*)user)->restart_ = true;      // e.g. headphones were connected; reopened from the app's poll
}

void AudioOut::start() {
    std::lock_guard<std::mutex> l(m_);
    if (stream_ && !restart_) return;
    if (stream_) { AAudioStream_requestStop((AAudioStream*)stream_); AAudioStream_close((AAudioStream*)stream_); stream_ = nullptr; }
    restart_ = false;
    AAudioStreamBuilder* b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, 48000);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MOVIE);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setDataCallback(b, onData, this);
    AAudioStreamBuilder_setErrorCallback(b, onError, this);
    AAudioStream* s = nullptr;
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) { LOGI("audio open failed: %s", AAudio_convertResultToText(r)); return; }
    stream_ = s;
    AAudioStream_requestStart(s);
}

void AudioOut::stop() {
    std::lock_guard<std::mutex> l(m_);
    if (!stream_) return;
    AAudioStream_requestStop((AAudioStream*)stream_);
    AAudioStream_close((AAudioStream*)stream_);
    stream_ = nullptr;
}
