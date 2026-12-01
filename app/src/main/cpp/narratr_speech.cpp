#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <memory>

#include "deepfilternet/df3.h"

namespace {
constexpr int ModelFrame = 512;
constexpr int BatchFrames = ModelFrame * 8;

Df3 *model(jlong handle) { return reinterpret_cast<Df3 *>(handle); }
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_narratr_audio_DeepFilterEngine_nativeOpen(JNIEnv *env, jobject, jobject assets) {
    AAssetManager *manager = AAssetManager_fromJava(env, assets);
    if (!manager) return 0;
    std::unique_ptr<AAsset, decltype(&AAsset_close)> weights(
        AAssetManager_open(manager, "models/df3.weights", AASSET_MODE_BUFFER), AAsset_close);
    if (!weights) return 0;
    const void *buffer = AAsset_getBuffer(weights.get());
    if (!buffer) return 0;
    try {
        return reinterpret_cast<jlong>(df3_create(buffer, AAsset_getLength(weights.get())));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_narratr_audio_DeepFilterEngine_nativeReset(JNIEnv *, jobject, jlong handle) {
    df3_reset(model(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_narratr_audio_DeepFilterEngine_nativeProcess(
    JNIEnv *env, jobject, jlong handle, jfloatArray input, jfloatArray output, jint frames) {
    std::array<float, BatchFrames> in, out;
    for (int start = 0; start < frames; start += BatchFrames) {
        const int count = std::min(BatchFrames, frames - start);
        env->GetFloatArrayRegion(input, start, count, in.data());
        if (env->ExceptionCheck()) return;
        for (int frame = 0; frame < count; frame += ModelFrame) {
            df3_run(model(handle), in.data() + frame, out.data() + frame);
        }
        env->SetFloatArrayRegion(output, start, count, out.data());
        if (env->ExceptionCheck()) return;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_narratr_audio_DeepFilterEngine_nativeClose(JNIEnv *, jobject, jlong handle) {
    df3_destroy(model(handle));
}
