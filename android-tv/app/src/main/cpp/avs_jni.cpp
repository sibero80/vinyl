#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

#ifndef HAVE_LIBAVS
#define HAVE_LIBAVS 0
#endif

#if HAVE_LIBAVS
#include <avs.h>
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VinylVizAVS", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VinylVizAVS", __VA_ARGS__)

#if HAVE_LIBAVS
struct AvsHolder {
    AVS_Handle avs = 0;
    std::mutex renderMu;
    std::mutex audioMu;
    std::vector<float> stagedLeft;
    std::vector<float> stagedRight;
    std::vector<float> renderLeft;
    std::vector<float> renderRight;
    std::vector<uint32_t> fb;
    int64_t sampleClock = 0;
};
#endif

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_vinylviz_AvsBridge_nativeIsAvailable(JNIEnv* /*env*/, jclass /*clazz*/) {
    return HAVE_LIBAVS ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_vinylviz_AvsBridge_nativeCreate(JNIEnv* env, jobject /*thiz*/, jstring basePath) {
#if HAVE_LIBAVS
    const char* cBase = basePath ? env->GetStringUTFChars(basePath, nullptr) : nullptr;
    AVS_Handle avs = avs_init(cBase, AVS_AUDIO_EXTERNAL, AVS_BEAT_EXTERNAL);
    if (cBase) {
        env->ReleaseStringUTFChars(basePath, cBase);
    }
    if (!avs) {
        LOGE("avs_init failed: %s", avs_error_str(0));
        return 0;
    }
    auto* holder = new AvsHolder();
    holder->avs = avs;
    holder->stagedLeft.reserve(4096);
    holder->stagedRight.reserve(4096);
    holder->renderLeft.reserve(4096);
    holder->renderRight.reserve(4096);
    LOGI("libavs initialized");
    return reinterpret_cast<jlong>(holder);
#else
    (void)env; (void)basePath;
    return 0;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_vinylviz_AvsBridge_nativeLoadPreset(JNIEnv* env, jobject /*thiz*/, jlong ptr, jstring path) {
#if HAVE_LIBAVS
    if (!ptr || !path) return JNI_FALSE;
    auto* holder = reinterpret_cast<AvsHolder*>(ptr);
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    bool ok = false;
    if (cpath) {
        std::lock_guard<std::mutex> lock(holder->renderMu);
        if (holder->avs) {
            ok = avs_preset_load(holder->avs, cpath);
            if (ok) {
                LOGI("Loaded AVS preset: %s", cpath);
            } else {
                LOGE("Failed loading AVS preset %s: %s", cpath, avs_error_str(holder->avs));
            }
        }
        env->ReleaseStringUTFChars(path, cpath);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
#else
    (void)env; (void)ptr; (void)path;
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AvsBridge_nativeAddPcm16(JNIEnv* env, jobject /*thiz*/, jlong ptr, jshortArray pcm, jint frames, jfloat agcMult) {
#if HAVE_LIBAVS
    if (!ptr || !pcm || frames <= 0) return;
    auto* holder = reinterpret_cast<AvsHolder*>(ptr);
    jsize len = env->GetArrayLength(pcm);
    if (len < frames * 2) return;
    jshort* data = env->GetShortArrayElements(pcm, nullptr);
    if (!data) return;
    {
        std::lock_guard<std::mutex> lock(holder->audioMu);
        if (holder->stagedLeft.size() > 16384) {
            holder->stagedLeft.clear();
            holder->stagedRight.clear();
        }
        const float invScale = std::clamp(agcMult, 0.65f, 2.4f) / 32768.0f;
        for (jint i = 0; i < frames; ++i) {
            holder->stagedLeft.push_back(std::clamp(static_cast<float>(data[i * 2]) * invScale, -1.0f, 1.0f));
            holder->stagedRight.push_back(std::clamp(static_cast<float>(data[i * 2 + 1]) * invScale, -1.0f, 1.0f));
        }
    }
    env->ReleaseShortArrayElements(pcm, data, JNI_ABORT);
#else
    (void)env; (void)ptr; (void)pcm; (void)frames; (void)agcMult;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_vinylviz_AvsBridge_nativeRenderRgba(
    JNIEnv* env, jobject /*thiz*/, jlong ptr, jobject outRgba, jint width, jint height, jboolean isBeat
) {
#if HAVE_LIBAVS
    if (!ptr || !outRgba || width < 4 || height < 2) return JNI_FALSE;
    auto* holder = reinterpret_cast<AvsHolder*>(ptr);
    uint8_t* dst = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(outRgba));
    jlong cap = env->GetDirectBufferCapacity(outRgba);
    const size_t aw = static_cast<size_t>(width & ~3);
    const size_t ah = static_cast<size_t>(height & ~1);
    const size_t neededBytes = aw * ah * 4u;
    if (!dst || cap < static_cast<jlong>(neededBytes)) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(holder->renderMu);
    if (!holder->avs) return JNI_FALSE;

    holder->renderLeft.clear();
    holder->renderRight.clear();
    {
        std::lock_guard<std::mutex> aLock(holder->audioMu);
        holder->renderLeft.swap(holder->stagedLeft);
        holder->renderRight.swap(holder->stagedRight);
    }
    if (!holder->renderLeft.empty()) {
        holder->sampleClock += static_cast<int64_t>(holder->renderLeft.size());
        avs_audio_set(
            holder->avs,
            holder->renderLeft.data(),
            holder->renderRight.data(),
            holder->renderLeft.size(),
            48000,
            holder->sampleClock
        );
    }

    if (holder->fb.size() != aw * ah) {
        holder->fb.assign(aw * ah, 0u);
    }
    bool ok = avs_render_frame(
        holder->avs,
        holder->fb.data(),
        aw,
        ah,
        -1,
        isBeat == JNI_TRUE,
        AVS_PIXEL_RGB0_8
    );
    if (!ok) {
        return JNI_FALSE;
    }

    // Swizzle AVS_PIXEL_RGB0_8 (0x00RRGGBB, top-down) -> OpenGL RGBA8 (bottom-up).
    for (size_t y = 0; y < ah; ++y) {
        const uint32_t* srcRow = holder->fb.data() + (ah - 1u - y) * aw;
        uint8_t* dstRow = dst + y * aw * 4u;
        for (size_t x = 0; x < aw; ++x) {
            const uint32_t px = srcRow[x];
            dstRow[x * 4u + 0u] = static_cast<uint8_t>((px >> 16) & 0xffu);
            dstRow[x * 4u + 1u] = static_cast<uint8_t>((px >> 8) & 0xffu);
            dstRow[x * 4u + 2u] = static_cast<uint8_t>(px & 0xffu);
            dstRow[x * 4u + 3u] = 255u;
        }
    }
    return JNI_TRUE;
#else
    (void)env; (void)ptr; (void)outRgba; (void)width; (void)height; (void)isBeat;
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AvsBridge_nativeSetMouse(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jfloat x, jfloat y, jboolean down
) {
#if HAVE_LIBAVS
    if (!ptr) return;
    auto* holder = reinterpret_cast<AvsHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->renderMu);
    if (holder->avs) {
        avs_input_mouse_pos_set(holder->avs, static_cast<double>(x), static_cast<double>(y));
        avs_input_mouse_button_set(holder->avs, 0u, down == JNI_TRUE);
    }
#else
    (void)ptr; (void)x; (void)y; (void)down;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AvsBridge_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
#if HAVE_LIBAVS
    if (!ptr) return;
    auto* holder = reinterpret_cast<AvsHolder*>(ptr);
    {
        std::lock_guard<std::mutex> lock(holder->renderMu);
        if (holder->avs) {
            avs_free(holder->avs);
            holder->avs = 0;
        }
    }
    delete holder;
#else
    (void)ptr;
#endif
}

}
