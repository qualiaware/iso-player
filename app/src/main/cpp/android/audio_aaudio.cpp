// Float output through AAudio, stereo or 7.1 (for the system's spatializer); the player decides which samples are due.
#include "renderer.h"
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <time.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "mvcplayer", __VA_ARGS__)

static aaudio_data_callback_result_t onData(AAudioStream* s, void* user, void* data, int32_t frames) {
    AudioOut* self = (AudioOut*)user;
    int64_t pos = 0, tns = 0;
    if (AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &pos, &tns) == AAUDIO_OK) {
        timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
        int64_t now = (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
        double l = (AAudioStream_getFramesWritten(s) - pos) / 48000.0 - (now - tns) / 1e9;
        if (l > 0 && l < 1.0) self->latency_ = self->latency_ < 0 ? l : self->latency_ * 0.95 + l * 0.05;
    }
    self->player_->pullAudio((float*)data, frames, self->latency_ < 0 ? 0.06 : self->latency_, self->ch_);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void onError(AAudioStream*, void* user, aaudio_result_t) {
    ((AudioOut*)user)->restart_ = true;      // e.g. headphones were connected; reopened from the app's poll
}

void AudioOut::start() {
    std::lock_guard<std::mutex> l(m_);
    int ch = player_->outCh_.load() == 8 ? 8 : 2;
    if (stream_ && !restart_ && ch == ch_) return;
    if (stream_) { AAudioStream_requestStop((AAudioStream*)stream_); AAudioStream_close((AAudioStream*)stream_); stream_ = nullptr; }
    restart_ = false;
    AAudioStreamBuilder* b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    if (ch == 8) AAudioStreamBuilder_setChannelMask(b, AAUDIO_CHANNEL_7POINT1); else AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, 48000);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MOVIE);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setDataCallback(b, onData, this);
    AAudioStreamBuilder_setErrorCallback(b, onError, this);
    AAudioStream* s = nullptr;
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK && ch == 8) {
        // no 7.1 output here: back to stereo
        LOGI("audio: 7.1 stream refused (%s), stereo instead", AAudio_convertResultToText(r));
        player_->outCh_ = 2; ch = 2;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT); AAudioStreamBuilder_setChannelCount(b, 2); AAudioStreamBuilder_setSampleRate(b, 48000);
        AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA); AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MOVIE);
        AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
        AAudioStreamBuilder_setDataCallback(b, onData, this); AAudioStreamBuilder_setErrorCallback(b, onError, this);
        r = AAudioStreamBuilder_openStream(b, &s);
        AAudioStreamBuilder_delete(b);
    }
    if (r != AAUDIO_OK) { LOGI("audio open failed: %s", AAudio_convertResultToText(r)); return; }
    LOGI("audio: %d channel stream, %d Hz, %d frames a burst", AAudioStream_getChannelCount(s), AAudioStream_getSampleRate(s), AAudioStream_getFramesPerBurst(s));
    stream_ = s; ch_ = ch; latency_ = -1;
    AAudioStream_requestStart(s);
}

void AudioOut::stop() {
    std::lock_guard<std::mutex> l(m_);
    if (!stream_) return;
    AAudioStream_requestStop((AAudioStream*)stream_);
    AAudioStream_close((AAudioStream*)stream_);
    stream_ = nullptr;
}
