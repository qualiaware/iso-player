#include <jni.h>
#include <android/native_window_jni.h>
#include <cstdio>
#include <string>
#include <unistd.h>
#include "renderer.h"

struct Engine {
    Player player;
    Renderer renderer{&player};
    AudioOut audio{&player};
    int fd = -1;
};

static Engine* E(jlong h) { return (Engine*)h; }
#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_cc_qualia_depthplay_Native_##name

FN(jlong, create)(JNIEnv*, jobject) { return (jlong) new Engine(); }

FN(void, destroy)(JNIEnv*, jobject, jlong h) {
    Engine* e = E(h);
    e->renderer.stop(); e->audio.stop(); e->player.stop();
    int fd = e->fd;
    delete e;
    if (fd >= 0) close(fd);
}

FN(jboolean, open)(JNIEnv* env, jobject, jlong h, jint fd, jstring tmp) {
    Engine* e = E(h);
    const char* t = env->GetStringUTFChars(tmp, nullptr);
    std::string tmpDir(t);
    env->ReleaseStringUTFChars(tmp, t);
    e->fd = fd;
    return e->player.open(fd, "", tmpDir) ? JNI_TRUE : JNI_FALSE;
}

FN(jstring, error)(JNIEnv* env, jobject, jlong h) { return env->NewStringUTF(E(h)->player.error().c_str()); }
FN(jbyteArray, cover)(JNIEnv* env, jobject, jlong h) {
    const BdSource* s = E(h)->player.source();
    if (!s || s->cover().empty()) return nullptr;
    jbyteArray a = env->NewByteArray((jsize)s->cover().size());
    env->SetByteArrayRegion(a, 0, (jsize)s->cover().size(), (const jbyte*)s->cover().data());
    return a;
}
FN(jstring, describe)(JNIEnv* env, jobject, jlong h) { return env->NewStringUTF(E(h)->player.describeJson().c_str()); }

FN(jboolean, selectTitle)(JNIEnv*, jobject, jlong h, jint title, jint audio, jint sub, jlong startMs) {
    Engine* e = E(h);
    if (!e->player.selectTitle(title, audio, sub, startMs)) return JNI_FALSE;
    e->renderer.start();
    e->audio.start();
    return JNI_TRUE;
}

FN(void, setSurfaces)(JNIEnv* env, jobject, jlong h, jobjectArray arr) {
    std::vector<ANativeWindow*> wins;
    jsize n = arr ? env->GetArrayLength(arr) : 0;
    for (jsize i = 0; i < n; i++) {
        jobject s = env->GetObjectArrayElement(arr, i);
        if (s) { ANativeWindow* w = ANativeWindow_fromSurface(env, s); if (w) wins.push_back(w); env->DeleteLocalRef(s); }
    }
    E(h)->renderer.setWindows(std::move(wins));
}

FN(void, setPlaying)(JNIEnv*, jobject, jlong h, jboolean p) {
    Engine* e = E(h);
    if (p && e->audio.restart_) e->audio.start();
    e->player.setPlaying(p);
}
FN(void, seek)(JNIEnv*, jobject, jlong h, jlong ms) { E(h)->player.seekMs(ms); }
FN(jlong, position)(JNIEnv*, jobject, jlong h) { return E(h)->player.positionMs(); }
FN(jlong, duration)(JNIEnv*, jobject, jlong h) { return E(h)->player.durationMs(); }
FN(jboolean, ended)(JNIEnv*, jobject, jlong h) { return E(h)->player.ended(); }
FN(void, setAudioTrack)(JNIEnv*, jobject, jlong h, jint i) { E(h)->player.setAudioTrack(i); }
FN(void, setSubTrack)(JNIEnv*, jobject, jlong h, jint i) { E(h)->player.setSubTrack(i); }
FN(void, setDecoderThreads)(JNIEnv*, jobject, jlong h, jint n) { E(h)->player.setDecoderThreads(n); }

FN(void, setRenderParams)(JNIEnv*, jobject, jlong h, jint mode, jboolean swap, jfloat bright, jfloat conv, jfloat subDepth, jfloat subScale, jfloat subShiftY, jfloat zoom) {
    RenderParams p;
    p.mode = mode; p.swapEyes = swap; p.brightness = bright; p.convergence = conv;
    p.subDepth = subDepth; p.subScale = subScale; p.subShiftY = subShiftY; p.zoom = zoom < 1 ? 1 : zoom;
    E(h)->renderer.setParams(p);
}

FN(void, setSubDelay)(JNIEnv*, jobject, jlong h, jint ms) { E(h)->player.setSubDelayMs(ms); }
FN(void, setVolume)(JNIEnv*, jobject, jlong h, jfloat v) { E(h)->player.setVolume(v); }
FN(void, setAudioDelay)(JNIEnv*, jobject, jlong h, jfloat sec) { E(h)->player.audioDelay_ = (double)sec; }
// 2 stereo, 8 surround as 7.1 for the system's spatializer; the stream is reopened on the next poll if it changed
FN(void, setAudioChannels)(JNIEnv*, jobject, jlong h, jint ch) {
    auto* e = E(h);
    int c = ch == 8 ? 8 : 2;
    if (e->player.outCh_.exchange(c) != c) e->audio.restart_ = true;
}
FN(void, setCursor)(JNIEnv*, jobject, jlong h, jfloat x, jfloat y, jboolean on) { E(h)->renderer.setCursor(x, y, on); }

FN(jstring, stats)(JNIEnv* env, jobject, jlong h) {
    Engine* e = E(h);
    if (e->audio.restart_) e->audio.start();
    PlayerStats s = e->player.stats();
    char buf[900];
    snprintf(buf, sizeof buf,
             "{\"decodeMs\":%.1f,\"decodeFps\":%.1f,\"shown\":%lld,\"dropped\":%lld,\"stalls\":%lld,\"unpaired\":%lld,\"errors\":%lld,"
             "\"underruns\":%lld,\"vq\":%d,\"fq\":%d,\"w\":%d,\"h\":%d,\"stereo\":%s,"
             "\"gl\":\"ctx %d · surfaces %d · create fails %d (0x%x) · swaps ok %d · swap fails %d (0x%x) · buffer %dx%d\"}",
             s.decodeMs, s.decodeFps, (long long)s.framesShown, (long long)s.framesDropped, (long long)s.stalls, (long long)s.unpaired,
             (long long)s.decodeErrors, (long long)s.audioUnderruns, s.videoQueue, s.frameQueue, s.width, s.height, s.stereo ? "true" : "false",
             e->renderer.dCtx.load(), e->renderer.dSurfaces.load(), e->renderer.dCreateFail.load(), e->renderer.dCreateErr.load(), e->renderer.dSwapOk.load(),
             e->renderer.dSwapFail.load(), e->renderer.dSwapErr.load(), e->renderer.dW.load(), e->renderer.dH.load());
    return env->NewStringUTF(buf);
}
