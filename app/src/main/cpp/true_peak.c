#include <arm_neon.h>
#include <jni.h>
#include <math.h>

// Matches the interpolation dimensions in TruePeakMeter.
#define TAPS 32
#define PHASES 3
#define BLOCK 64

JNIEXPORT jdouble JNICALL
Java_dev_narratr_audio_TruePeakNative_interpolatedPeak(JNIEnv *env, jobject object,
                                                      jdoubleArray input, jint frames,
                                                      jdoubleArray filter)
{
    if (frames <= 0 || frames > BLOCK) return 0.0;

    double samples[TAPS - 1 + BLOCK];
    double coefficients[PHASES * TAPS];
    (*env)->GetDoubleArrayRegion(env, input, 0, TAPS - 1 + frames, samples);
    if ((*env)->ExceptionCheck(env)) return 0.0;
    (*env)->GetDoubleArrayRegion(env, filter, 0, PHASES * TAPS, coefficients);
    if ((*env)->ExceptionCheck(env)) return 0.0;

    // Each lane is a separate output frame, so the tap order stays the same.
    float64x2_t maximum = vdupq_n_f64(0.0);
    int start = 0;
    for (; start + 1 < frames; start += 2) {
        for (int phase = 0; phase < PHASES; ++phase) {
            float64x2_t sum = vdupq_n_f64(0.0);
            for (int tap = 0; tap < TAPS; ++tap) {
                float64x2_t pair = vld1q_f64(samples + start + tap);
                sum = vaddq_f64(sum, vmulq_n_f64(pair, coefficients[phase * TAPS + tap]));
            }
            maximum = vmaxq_f64(maximum, vabsq_f64(sum));
        }
    }

    double peak = vmaxvq_f64(maximum);
    if (start < frames) {
        for (int phase = 0; phase < PHASES; ++phase) {
            double sum = 0.0;
            for (int tap = 0; tap < TAPS; ++tap) {
                sum += coefficients[phase * TAPS + tap] * samples[start + tap];
            }
            double magnitude = fabs(sum);
            if (magnitude > peak) peak = magnitude;
        }
    }
    return peak;
}
