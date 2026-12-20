#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <android/log.h>
#include <atomic>
#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#ifndef HAVE_PROJECTM
#define HAVE_PROJECTM 0
#endif

#if HAVE_PROJECTM
#include <projectM-4/projectM.h>
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VinylVizPM", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VinylVizPM", __VA_ARGS__)

#if HAVE_PROJECTM
struct PMHolder {
    projectm_handle handle = nullptr;
    std::mutex mu;
    std::atomic<bool> presetFailed{false};
    bool touchActive = false;
    std::vector<float> sculptBuf;
    float lpL = 0.0f;
    float lpR = 0.0f;
};

static void on_preset_switch_failed(const char* preset_filename, const char* message, void* user_data) {
    LOGE("MilkDrop preset failed (%s): %s", preset_filename ? preset_filename : "?", message ? message : "unknown");
    auto* holder = static_cast<PMHolder*>(user_data);
    if (holder) {
        holder->presetFailed.store(true, std::memory_order_relaxed);
    }
}

static void* resolve_gl_proc(const char* name, void* /*user_data*/) {
    void* p = reinterpret_cast<void*>(eglGetProcAddress(name));
    if (!p) {
        p = dlsym(RTLD_DEFAULT, name);
    }
    return p;
}
#endif

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_vinylviz_ProjectMBridge_nativeIsAvailable(JNIEnv* /*env*/, jclass /*clazz*/) {
    return HAVE_PROJECTM ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_vinylviz_ProjectMBridge_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/, jint width, jint height) {
#if HAVE_PROJECTM
    projectm_handle h = projectm_create_with_opengl_load_proc(resolve_gl_proc, nullptr);
    if (!h) {
        LOGE("projectm_create_with_opengl_load_proc failed");
        return 0;
    }
    projectm_set_window_size(h, static_cast<size_t>(width), static_cast<size_t>(height));
    projectm_set_fps(h, 60);
    projectm_set_mesh_size(h, 32, 24);
    projectm_set_aspect_correction(h, true);
    projectm_set_preset_locked(h, true);
    projectm_set_soft_cut_duration(h, 1.0);
    projectm_set_hard_cut_duration(h, 15.0);
    projectm_set_hard_cut_sensitivity(h, 1.4f);
    projectm_set_beat_sensitivity(h, 1.85f);
    projectm_set_preset_start_clean(h, false);
    LOGI("projectM v4 created (%dx%d)", width, height);

    auto* holder = new PMHolder();
    holder->handle = h;
    projectm_set_preset_switch_failed_event_callback(h, on_preset_switch_failed, holder);
    return reinterpret_cast<jlong>(holder);
#else
    (void)width;
    (void)height;
    return 0;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeResize(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jint width, jint height) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->mu);
    if (holder->handle) {
        projectm_set_window_size(holder->handle, static_cast<size_t>(width), static_cast<size_t>(height));
    }
#else
    (void)ptr; (void)width; (void)height;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeAddPcm16(JNIEnv* env, jobject /*thiz*/, jlong ptr, jshortArray pcm, jint frames) {
#if HAVE_PROJECTM
    if (!ptr || frames <= 0) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    jshort* data = env->GetShortArrayElements(pcm, nullptr);
    if (!data) return;
    {
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            projectm_pcm_add_int16(holder->handle, reinterpret_cast<const int16_t*>(data),
                                   static_cast<unsigned int>(frames), PROJECTM_STEREO);
        }
    }
    env->ReleaseShortArrayElements(pcm, data, JNI_ABORT);
#else
    (void)env; (void)ptr; (void)pcm; (void)frames;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeAddSculptedPcm16(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong ptr,
    jshortArray pcm,
    jint frames,
    jfloat kick,
    jfloat snare,
    jfloat downbeat,
    jfloat vocalLevel,
    jfloat vocalOnset,
    jfloat onsetSens
) {
#if HAVE_PROJECTM
    if (!ptr || !pcm || frames <= 0) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    jsize len = env->GetArrayLength(pcm);
    if (len < frames * 2) return;
    jshort* data = env->GetShortArrayElements(pcm, nullptr);
    if (!data) return;
    {
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            const size_t nFloats = static_cast<size_t>(frames) * 2u;
            if (holder->sculptBuf.size() < nFloats) {
                holder->sculptBuf.resize(nFloats);
            }
            const float invScale = 1.0f / 32768.0f;
            const float sensClamp = std::clamp(onsetSens, 0.4f, 2.0f);
            const float sensScale = 0.55f + 0.45f * sensClamp;
            const float punch = kick * 1.10f + snare * 0.68f + downbeat * 0.42f + vocalOnset * 0.30f;
            const float gain = std::clamp(0.62f + punch * sensScale, 0.50f, 2.65f);
            const float vBoost = (vocalLevel > 0.22f)
                ? std::clamp((vocalLevel - 0.22f) / 0.78f, 0.0f, 1.0f)
                : 0.0f;
            const float midGain = 1.0f + vBoost * 0.48f;
            const float sideGain = 1.0f - vBoost * 0.22f;
            const float subGain = kick * 0.55f;
            const float lpAlpha = 0.018f;
            float lpL = holder->lpL;
            float lpR = holder->lpR;
            float* out = holder->sculptBuf.data();
            for (jint i = 0; i < frames; ++i) {
                float l = static_cast<float>(data[i * 2]) * invScale;
                float r = static_cast<float>(data[i * 2 + 1]) * invScale;
                lpL += lpAlpha * (l - lpL);
                lpR += lpAlpha * (r - lpR);
                if (vBoost > 0.0f) {
                    const float mid = 0.5f * (l + r) * midGain;
                    const float side = 0.5f * (l - r) * sideGain;
                    l = mid + side;
                    r = mid - side;
                }
                l += lpL * subGain;
                r += lpR * subGain;
                const float sl = l * gain;
                const float sr = r * gain;
                out[i * 2] = std::clamp(sl / (1.0f + 0.25f * fabsf(sl)), -1.0f, 1.0f);
                out[i * 2 + 1] = std::clamp(sr / (1.0f + 0.25f * fabsf(sr)), -1.0f, 1.0f);
            }
            holder->lpL = lpL;
            holder->lpR = lpR;
            projectm_pcm_add_float(
                holder->handle,
                out,
                static_cast<unsigned int>(frames),
                PROJECTM_STEREO
            );
        }
    }
    env->ReleaseShortArrayElements(pcm, data, JNI_ABORT);
#else
    (void)env; (void)ptr; (void)pcm; (void)frames;
    (void)kick; (void)snare; (void)downbeat;
    (void)vocalLevel; (void)vocalOnset; (void)onsetSens;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeRenderFrame(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jint fboId, jdouble frameTimeSec
) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->mu);
    if (holder->handle) {
        if (frameTimeSec >= 0.0) {
            projectm_set_frame_time(holder->handle, static_cast<double>(frameTimeSec));
        }
        if (fboId > 0) {
            projectm_opengl_render_frame_fbo(holder->handle, static_cast<uint32_t>(fboId));
        } else {
            projectm_opengl_render_frame(holder->handle);
        }
    }
#else
    (void)ptr; (void)fboId; (void)frameTimeSec;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeSetTexturePaths(JNIEnv* env, jobject /*thiz*/, jlong ptr, jobjectArray dirs) {
#if HAVE_PROJECTM
    if (!ptr || !dirs) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    jsize n = env->GetArrayLength(dirs);
    std::vector<std::string> owned;
    owned.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(dirs, i));
        if (!jstr) continue;
        const char* c = env->GetStringUTFChars(jstr, nullptr);
        if (c) {
            owned.emplace_back(c);
            env->ReleaseStringUTFChars(jstr, c);
        }
        env->DeleteLocalRef(jstr);
    }
    if (!owned.empty()) {
        std::vector<const char*> ptrs;
        ptrs.reserve(owned.size());
        for (const auto& s : owned) ptrs.push_back(s.c_str());
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            projectm_set_texture_search_paths(holder->handle, ptrs.data(), ptrs.size());
            LOGI("MilkDrop texture search paths set (%zu dirs)", ptrs.size());
        }
    }
#else
    (void)env; (void)ptr; (void)dirs;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_vinylviz_ProjectMBridge_nativePollPresetFailed(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
#if HAVE_PROJECTM
    if (!ptr) return JNI_FALSE;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    return holder->presetFailed.exchange(false, std::memory_order_relaxed) ? JNI_TRUE : JNI_FALSE;
#else
    (void)ptr;
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeSetParams(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jint fps, jfloat beatSens, jboolean hardCut) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->mu);
    if (holder->handle) {
        projectm_set_fps(holder->handle, static_cast<int32_t>(fps));
        projectm_set_beat_sensitivity(holder->handle, beatSens);
        projectm_set_hard_cut_enabled(holder->handle, hardCut == JNI_TRUE);
    }
#else
    (void)ptr; (void)fps; (void)beatSens; (void)hardCut;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeTouchMelody(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jfloat x, jfloat y, jboolean onset, jboolean active
) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->mu);
    if (!holder->handle) return;
    if (active != JNI_TRUE) {
        if (holder->touchActive) {
            projectm_touch_destroy_all(holder->handle);
            holder->touchActive = false;
        }
        return;
    }
    if (onset == JNI_TRUE || !holder->touchActive) {
        projectm_touch_destroy_all(holder->handle);
        projectm_touch(holder->handle, x, y, 1, PROJECTM_TOUCH_TYPE_RADIAL_BLOB);
        holder->touchActive = true;
    } else {
        projectm_touch_drag(holder->handle, x, y, 1);
    }
#else
    (void)ptr; (void)x; (void)y; (void)onset; (void)active;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeLoadPreset(JNIEnv* env, jobject /*thiz*/, jlong ptr, jstring path, jboolean smooth) {
#if HAVE_PROJECTM
    if (!ptr || !path) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    if (cpath) {
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            projectm_load_preset_file(holder->handle, cpath, smooth == JNI_TRUE);
            LOGI("Loaded MilkDrop preset: %s", cpath);
        }
        env->ReleaseStringUTFChars(path, cpath);
    }
#else
    (void)env; (void)ptr; (void)path; (void)smooth;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    {
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            projectm_destroy(holder->handle);
            holder->handle = nullptr;
        }
    }
    delete holder;
#else
    (void)ptr;
#endif
}

}
