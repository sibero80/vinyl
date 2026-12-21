#include <jni.h>
#include <algorithm>
#include <mutex>

#include "dsp_core.hpp"

namespace {
struct DspHolder {
    vinylviz::DspCore core;
    // Protects params + computeSnapshot state only; pushStereoPcm16 uses DspCore::inputMu_.
    std::mutex computeMu;
};
} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_vinylviz_AudioAnalyzer_nativeCreate(JNIEnv* /*env*/, jclass /*clazz*/) {
    auto* holder = new DspHolder();
    return reinterpret_cast<jlong>(holder);
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AudioAnalyzer_nativeDestroy(JNIEnv* /*env*/, jclass /*clazz*/, jlong ptr) {
    if (!ptr) return;
    auto* holder = reinterpret_cast<DspHolder*>(ptr);
    delete holder;
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AudioAnalyzer_nativeSetParams(
    JNIEnv* env, jclass /*clazz*/, jlong ptr, jfloatArray packed12
) {
    if (!ptr || !packed12) return;
    if (env->GetArrayLength(packed12) < 12) return;
    float p[12];
    env->GetFloatArrayRegion(packed12, 0, 12, p);
    auto* holder = reinterpret_cast<DspHolder*>(ptr);
    std::lock_guard<std::mutex> lock(holder->computeMu);
    holder->core.setParamsPacked(p);
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AudioAnalyzer_nativePushPcm16(
    JNIEnv* env, jclass /*clazz*/, jlong ptr, jshortArray pcm, jint frameCount
) {
    if (!ptr || !pcm || frameCount <= 0) return;
    const jsize len = env->GetArrayLength(pcm);
    if (len < frameCount * 2) return;
    auto* holder = reinterpret_cast<DspHolder*>(ptr);
    static constexpr jint kChunkFrames = 512;
    int16_t chunkBuf[kChunkFrames * 2];
    jint offset = 0;
    while (offset < frameCount) {
        const jint count = std::min(kChunkFrames, frameCount - offset);
        env->GetShortArrayRegion(pcm, offset * 2, count * 2, reinterpret_cast<jshort*>(chunkBuf));
        holder->core.pushStereoPcm16(chunkBuf, static_cast<int>(count));
        offset += count;
    }
}

JNIEXPORT void JNICALL
Java_com_vinylviz_AudioAnalyzer_nativeComputeSnapshot(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong ptr,
    jbyteArray outTex,
    jfloatArray outBands64,
    jfloatArray outMetrics36,
    jlong nowNs
) {
    if (!ptr || !outTex || !outBands64 || !outMetrics36) return;
    if (env->GetArrayLength(outTex) < vinylviz::kTexWidth * vinylviz::kTexHeight) return;
    if (env->GetArrayLength(outBands64) < vinylviz::kBands64) return;
    if (env->GetArrayLength(outMetrics36) < vinylviz::kMetricsCount) return;

    uint8_t texLocal[vinylviz::kTexWidth * vinylviz::kTexHeight];
    float bandsLocal[vinylviz::kBands64];
    float metricsLocal[vinylviz::kMetricsCount];

    auto* holder = reinterpret_cast<DspHolder*>(ptr);
    {
        std::lock_guard<std::mutex> lock(holder->computeMu);
        holder->core.computeSnapshot(texLocal, bandsLocal, metricsLocal, static_cast<int64_t>(nowNs));
    }

    env->SetByteArrayRegion(outTex, 0, vinylviz::kTexWidth * vinylviz::kTexHeight, reinterpret_cast<const jbyte*>(texLocal));
    env->SetFloatArrayRegion(outBands64, 0, vinylviz::kBands64, bandsLocal);
    env->SetFloatArrayRegion(outMetrics36, 0, vinylviz::kMetricsCount, metricsLocal);
}

} // extern "C"
