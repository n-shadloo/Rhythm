#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>
#include <chromaprint.h>

namespace {
struct Stream {
    ChromaprintContext *ctx = chromaprint_new(CHROMAPRINT_ALGORITHM_DEFAULT);
    std::vector<int16_t> tail;
    int channels;
    int remaining;
    int audible = 0;
    int filled = 0;
    int next = 0;

    Stream(int rate, int channels, int padding)
        : tail(padding), channels(channels), remaining(120 * rate) {}
    ~Stream() { chromaprint_free(ctx); }
};

// Android PCM is interleaved, little-endian on all supported ABIs. Codec
// slices need not start at an aligned address.
bool sample(const uint8_t *p, int bytes, bool floating, int &value) {
    if (floating) {
        float f;
        std::memcpy(&f, p, sizeof(f));
        if (!std::isfinite(f)) return false;
        value = static_cast<int>(std::clamp(f * 32768.f, -32768.f, 32767.f));
    } else if (bytes == 1) {
        value = (p[0] - 128) * 256;
    } else {
        int16_t high;
        std::memcpy(&high, p + bytes - 2, sizeof(high));
        value = high;
    }
    return true;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_chromahub_rhythm_nativeaudio_NativeFingerprint_create(
        JNIEnv *, jobject, jint rate, jint channels, jint padding) {
    if (rate < 8000 || rate > 192000 || channels < 1 || channels > 8 ||
        padding < 0 || padding > 65536) return 0;
    try {
        auto stream = std::make_unique<Stream>(rate, channels, padding);
        if (!stream->ctx || !chromaprint_start(stream->ctx, rate, 1)) return 0;
        return reinterpret_cast<jlong>(stream.release());
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_chromahub_rhythm_nativeaudio_NativeFingerprint_feed(
        JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset, jint frames,
        jint bytes, jboolean floating) {
    auto *s = reinterpret_cast<Stream *>(handle);
    if (!s || offset < 0 || frames < 1 || frames > 4096 || bytes < 1 || bytes > 4 ||
        (floating && bytes != 4) ||
        offset + jlong(frames) * bytes * s->channels > env->GetDirectBufferCapacity(buffer)) return false;
    auto *p = static_cast<const uint8_t *>(env->GetDirectBufferAddress(buffer));
    if (!p) return false;
    p += offset;
    int16_t mono[4096];
    int count = 0;
    for (int i = 0; i < frames && s->remaining; ++i) {
        int sum = 0;
        for (int ch = 0; ch < s->channels; ++ch, p += bytes) {
            int value;
            if (!sample(p, bytes, floating, value)) return false;
            sum += value;
        }
        int16_t mixed = sum / s->channels;
        // Withhold the final encoder padding even when it spans codec buffers.
        if (!s->tail.empty()) {
            std::swap(mixed, s->tail[s->next]);
            s->next = (s->next + 1) % s->tail.size();
            if (s->filled < static_cast<int>(s->tail.size())) {
                ++s->filled;
                continue;
            }
        }
        mono[count++] = mixed;
        if (std::abs(int(mixed)) > 32) ++s->audible;
        --s->remaining;
    }
    try {
        return !count || chromaprint_feed(s->ctx, mono, count);
    } catch (...) {
        return false;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_chromahub_rhythm_nativeaudio_NativeFingerprint_finish(JNIEnv *env, jobject, jlong handle) {
    auto *s = reinterpret_cast<Stream *>(handle);
    if (!s || !s->audible) return nullptr;
    try {
        char *encoded = nullptr;
        if (!chromaprint_finish(s->ctx) || !chromaprint_get_fingerprint(s->ctx, &encoded))
            return nullptr;
        auto result = env->NewStringUTF(encoded);
        chromaprint_dealloc(encoded);
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_chromahub_rhythm_nativeaudio_NativeFingerprint_destroy(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Stream *>(handle);
}
