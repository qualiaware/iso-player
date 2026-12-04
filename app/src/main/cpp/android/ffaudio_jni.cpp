// Software audio decoding for video files: AC-3, E-AC-3, DTS and TrueHD through FFmpeg, as 16-bit stereo, or as 5.1 / 7.1
// in Android's channel order when the headset's spatializer is to turn the surround into 3D sound.
// The headset has no decoders of its own for these, so the app's Media3 audio renderer calls in here.
#include <jni.h>
#include <cstring>
#include <vector>
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libswresample/swresample.h>
}

struct FfAudio {
    AVCodecContext* ctx = nullptr;
    AVCodecParserContext* parser = nullptr;
    SwrContext* swr = nullptr;
    AVFrame* frame = nullptr;
    AVPacket* pkt = nullptr;
    AVCodecID id = AV_CODEC_ID_NONE;
    int swrRate = 0, swrFmt = -1, swrCh = 0, rate = 0;
    int maxCh = 2, outCh = 2;      // how many channels may come out (2 = stereo mix), and how many do
    std::vector<uint8_t> in;
};

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_cc_qualia_depthplay_Native_##name

static void drain(FfAudio* a, uint8_t* out, int cap, int& written) {
    while (avcodec_receive_frame(a->ctx, a->frame) >= 0) {
        AVFrame* f = a->frame;
        if (f->sample_rate <= 0 || f->ch_layout.nb_channels <= 0) continue;
        if (!a->swr || a->swrRate != f->sample_rate || a->swrFmt != f->format || a->swrCh != f->ch_layout.nb_channels) {
            if (a->swr) swr_free(&a->swr);
            AVChannelLayout outl = AV_CHANNEL_LAYOUT_STEREO, inl;
            av_channel_layout_copy(&inl, &f->ch_layout);
            if (inl.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&inl, f->ch_layout.nb_channels);
            // surround kept: 7.1 (L R C LFE BL BR SL SR) or 5.1 with back surrounds (L R C LFE BL BR), Android's orders
            int inCh = f->ch_layout.nb_channels;
            if (a->maxCh >= 8 && inCh >= 7) { AVChannelLayout l71 = AV_CHANNEL_LAYOUT_7POINT1; outl = l71; }
            else if (a->maxCh >= 6 && inCh >= 3) { AVChannelLayout l51 = AV_CHANNEL_LAYOUT_5POINT1_BACK; outl = l51; }
            a->outCh = outl.nb_channels;
            swr_alloc_set_opts2(&a->swr, &outl, AV_SAMPLE_FMT_S16, f->sample_rate, &inl, (AVSampleFormat)f->format, f->sample_rate, 0, nullptr);
            if (!a->swr || swr_init(a->swr) < 0) { if (a->swr) swr_free(&a->swr); continue; }
            a->swrRate = f->sample_rate; a->swrFmt = f->format; a->swrCh = f->ch_layout.nb_channels; a->rate = f->sample_rate;
        }
        int frameBytes = a->outCh * 2;
        int room = (cap - written) / frameBytes;
        if (room <= 0) continue;
        uint8_t* op[1] = {out + written};
        int n = swr_convert(a->swr, op, room, (const uint8_t**)f->extended_data, f->nb_samples);
        if (n > 0) written += n * frameBytes;
    }
}

FN(jlong, ffaCreate)(JNIEnv* env, jobject, jstring jname, jint maxCh) {
    const char* name = env->GetStringUTFChars(jname, nullptr);
    AVCodecID id = !strcmp(name, "ac3") ? AV_CODEC_ID_AC3 : !strcmp(name, "eac3") ? AV_CODEC_ID_EAC3 : !strcmp(name, "dca") ? AV_CODEC_ID_DTS
                 : !strcmp(name, "truehd") ? AV_CODEC_ID_TRUEHD : AV_CODEC_ID_NONE;
    env->ReleaseStringUTFChars(jname, name);
    const AVCodec* codec = avcodec_find_decoder(id);
    if (!codec) return 0;
    FfAudio* a = new FfAudio();
    a->id = id; a->maxCh = maxCh < 2 ? 2 : maxCh > 8 ? 8 : maxCh;
    a->ctx = avcodec_alloc_context3(codec);
    AVDictionary* opts = nullptr;
    if (id == AV_CODEC_ID_TRUEHD && a->maxCh <= 2) av_dict_set(&opts, "downmix", "stereo", 0);     // for a stereo mix, decode the stereo presentation, not all eight channels
    int opened = a->ctx ? avcodec_open2(a->ctx, codec, &opts) : -1;
    av_dict_free(&opts);
    if (opened < 0) { if (a->ctx) avcodec_free_context(&a->ctx); delete a; return 0; }
    if (id == AV_CODEC_ID_TRUEHD) a->parser = av_parser_init(id);    // samples arrive as several access units stuck together
    a->frame = av_frame_alloc(); a->pkt = av_packet_alloc();
    return (jlong)a;
}

FN(jint, ffaDecode)(JNIEnv* env, jobject, jlong h, jobject jin, jint offset, jint size, jobject jout) {
    FfAudio* a = (FfAudio*)h;
    uint8_t* in = (uint8_t*)env->GetDirectBufferAddress(jin);
    uint8_t* out = (uint8_t*)env->GetDirectBufferAddress(jout);
    int cap = (int)env->GetDirectBufferCapacity(jout);
    if (!a || !in || !out || size <= 0) return 0;
    a->in.assign((size_t)size + AV_INPUT_BUFFER_PADDING_SIZE, 0);
    memcpy(a->in.data(), in + offset, (size_t)size);
    int written = 0;
    if (!a->parser) {
        a->pkt->data = a->in.data(); a->pkt->size = size;
        if (avcodec_send_packet(a->ctx, a->pkt) >= 0) drain(a, out, cap, written);
    } else {
        const uint8_t* p = a->in.data(); int left = size; int idle = 0;
        while (left > 0) {
            uint8_t* od = nullptr; int os = 0;
            int used = av_parser_parse2(a->parser, a->ctx, &od, &os, p, left, AV_NOPTS_VALUE, AV_NOPTS_VALUE, 0);
            if (used < 0) break;
            p += used; left -= used;
            if (os > 0) { a->pkt->data = od; a->pkt->size = os; if (avcodec_send_packet(a->ctx, a->pkt) >= 0) drain(a, out, cap, written); }
            if (!used && !os) { if (++idle > 1) break; } else idle = 0;     // the parser asks for the same bytes again once when it locks on
        }
    }
    return written;
}

FN(jint, ffaRate)(JNIEnv*, jobject, jlong h) { return h ? ((FfAudio*)h)->rate : 0; }
FN(jint, ffaChannels)(JNIEnv*, jobject, jlong h) { return h ? ((FfAudio*)h)->outCh : 2; }

FN(void, ffaReset)(JNIEnv*, jobject, jlong h) {
    FfAudio* a = (FfAudio*)h; if (!a) return;
    avcodec_flush_buffers(a->ctx);
    if (a->parser) { av_parser_close(a->parser); a->parser = av_parser_init(a->id); }
}

FN(void, ffaRelease)(JNIEnv*, jobject, jlong h) {
    FfAudio* a = (FfAudio*)h; if (!a) return;
    if (a->parser) av_parser_close(a->parser);
    if (a->swr) swr_free(&a->swr);
    av_frame_free(&a->frame); av_packet_free(&a->pkt);
    avcodec_free_context(&a->ctx);
    delete a;
}
