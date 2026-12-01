#include <jni.h>

#include <array>
#include <cstring>
#include <utility>

namespace {
using Float4 = float __attribute__((vector_size(16)));

Float4 load(const float *samples) {
    Float4 values;
    std::memcpy(&values, samples, sizeof(values));
    return values;
}

void store(float *samples, Float4 values) {
    std::memcpy(samples, &values, sizeof(values));
}

template <int Size>
struct Plan {
    std::array<int, Size> reverse;
    std::array<float, Size - 1> cosine;
    std::array<float, Size - 1> sine;
    bool ready = false;

    Plan(JNIEnv *env, jfloatArray cosines, jfloatArray sines) {
        std::array<float, Size / 2> baseCosine, baseSine;
        env->GetFloatArrayRegion(cosines, 0, baseCosine.size(), baseCosine.data());
        if (env->ExceptionCheck()) return;
        env->GetFloatArrayRegion(sines, 0, baseSine.size(), baseSine.data());
        if (env->ExceptionCheck()) return;

        reverse[0] = 0;
        for (int i = 1; i < Size; ++i) {
            reverse[i] = (reverse[i / 2] >> 1) | ((i & 1) * (Size / 2));
        }
        // Pack the original Kotlin coefficients in butterfly order so every vector load is contiguous.
        for (int half = 1; half < Size; half *= 2) {
            const int step = Size / (half * 2);
            for (int i = 0; i < half; ++i) {
                cosine[half - 1 + i] = baseCosine[i * step];
                sine[half - 1 + i] = baseSine[i * step];
            }
        }
        ready = true;
    }

    void transform(float *real, float *imaginary, bool inverse) const {
        for (int i = 0; i < Size; ++i) {
            const int other = reverse[i];
            if (i < other) {
                std::swap(real[i], real[other]);
                std::swap(imaginary[i], imaginary[other]);
            }
        }
        const float direction = inverse ? 1.0f : -1.0f;
        const Float4 signs = {direction, direction, direction, direction};
        for (int half = 1; half < Size; half *= 2) {
            const float *c = cosine.data() + half - 1;
            const float *s = sine.data() + half - 1;
            for (int block = 0; block < Size; block += half * 2) {
                float *leftReal = real + block;
                float *leftImaginary = imaginary + block;
                float *rightReal = leftReal + half;
                float *rightImaginary = leftImaginary + half;
                int i = 0;
                for (; i + 4 <= half; i += 4) {
                    const Float4 cr = load(c + i);
                    const Float4 si = signs * load(s + i);
                    const Float4 rr = load(rightReal + i);
                    const Float4 ri = load(rightImaginary + i);
                    const Float4 r = cr * rr - si * ri;
                    const Float4 im = cr * ri + si * rr;
                    const Float4 lr = load(leftReal + i);
                    const Float4 li = load(leftImaginary + i);
                    store(rightReal + i, lr - r);
                    store(rightImaginary + i, li - im);
                    store(leftReal + i, lr + r);
                    store(leftImaginary + i, li + im);
                }
                for (; i < half; ++i) {
                    const float si = direction * s[i];
                    const float r = c[i] * rightReal[i] - si * rightImaginary[i];
                    const float im = c[i] * rightImaginary[i] + si * rightReal[i];
                    rightReal[i] = leftReal[i] - r;
                    rightImaginary[i] = leftImaginary[i] - im;
                    leftReal[i] += r;
                    leftImaginary[i] += im;
                }
            }
        }
    }
};

template <int Size>
bool transform(JNIEnv *env, jfloatArray real, jfloatArray imaginary,
               jfloatArray cosines, jfloatArray sines, bool inverse) {
    static const Plan<Size> plan(env, cosines, sines);
    if (!plan.ready) return false;
    float *realSamples = env->GetFloatArrayElements(real, nullptr);
    if (!realSamples) return false;
    float *imaginarySamples = env->GetFloatArrayElements(imaginary, nullptr);
    if (imaginarySamples) {
        plan.transform(realSamples, imaginarySamples, inverse);
        env->ReleaseFloatArrayElements(imaginary, imaginarySamples, 0);
    }
    env->ReleaseFloatArrayElements(real, realSamples, imaginarySamples ? 0 : JNI_ABORT);
    return imaginarySamples != nullptr;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_narratr_audio_DenoiseNative_transformFft(JNIEnv *env, jobject, jfloatArray real,
        jfloatArray imaginary, jfloatArray cosines, jfloatArray sines, jboolean inverse) {
    const jsize size = env->GetArrayLength(real);
    if (env->GetArrayLength(imaginary) != size || env->GetArrayLength(cosines) != size / 2 ||
        env->GetArrayLength(sines) != size / 2 || env->IsSameObject(real, imaginary)) return JNI_FALSE;
    switch (size) {
        case 2048: return transform<2048>(env, real, imaginary, cosines, sines, inverse);
        case 16384: return transform<16384>(env, real, imaginary, cosines, sines, inverse);
        default: return JNI_FALSE;
    }
}
