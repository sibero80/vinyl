#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <android/log.h>
#include <mutex>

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
};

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
    projectm_set_mesh_size(h, 24, 18);
    projectm_set_aspect_correction(h, true);
    projectm_set_preset_locked(h, true);
    projectm_set_soft_cut_duration(h, 1.0);
    projectm_set_beat_sensitivity(h, 1.2f);
    LOGI("projectM v4 created (%dx%d)", width, height);

    auto* holder = new PMHolder();
    holder->handle = h;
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
Java_com_vinylviz_ProjectMBridge_nativeRenderFrame(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr, jint fboId) {
#if HAVE_PROJECTM
    if (!ptr) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->mu);
    if (holder->handle) {
        if (fboId > 0) {
            projectm_opengl_render_frame_fbo(holder->handle, static_cast<uint32_t>(fboId));
        } else {
            projectm_opengl_render_frame(holder->handle);
        }
    }
#else
    (void)ptr; (void)fboId;
#endif
}

JNIEXPORT void JNICALL
Java_com_vinylviz_ProjectMBridge_nativeSetTexturePath(JNIEnv* env, jobject /*thiz*/, jlong ptr, jstring dirPath) {
#if HAVE_PROJECTM
    if (!ptr || !dirPath) return;
    auto* holder = reinterpret_cast<PMHolder*>(ptr);
    const char* cdir = env->GetStringUTFChars(dirPath, nullptr);
    if (cdir) {
        std::lock_guard<std::mutex> lock(holder->mu);
        if (holder->handle) {
            const char* paths[1] = { cdir };
            projectm_set_texture_search_paths(holder->handle, paths, 1);
            LOGI("MilkDrop texture search path set: %s", cdir);
        }
        env->ReleaseStringUTFChars(dirPath, cdir);
    }
#else
    (void)env; (void)ptr; (void)dirPath;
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
