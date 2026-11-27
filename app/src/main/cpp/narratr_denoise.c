#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "rnnoise.h"

#define FRAME 480

typedef struct {
    DenoiseState *network;
    // RNNoise synthesizes the frame from two hops ago.
    float dry[2][FRAME];
    int slot;
} SpeechFilter;

JNIEXPORT jlong JNICALL
Java_dev_narratr_audio_SpeechDenoiser_create(JNIEnv *env, jobject self) {
    if (rnnoise_get_frame_size() != FRAME) return 0;
    SpeechFilter *filter = calloc(1, sizeof(*filter));
    if (filter == NULL) return 0;
    filter->network = rnnoise_create(NULL);
    if (filter->network == NULL) {
        free(filter);
        return 0;
    }
    return (jlong)(intptr_t)filter;
}

JNIEXPORT void JNICALL
Java_dev_narratr_audio_SpeechDenoiser_process(JNIEnv *env, jobject self, jlong handle,
                                              jfloatArray samples, jfloat strength) {
    SpeechFilter *filter = (SpeechFilter *)(intptr_t)handle;
    float input[FRAME], output[FRAME];
    (*env)->GetFloatArrayRegion(env, samples, 0, FRAME, input);
    if ((*env)->ExceptionCheck(env)) return;
    for (int i = 0; i < FRAME; i++) input[i] *= 32768.f;
    rnnoise_process_frame(filter->network, output, input);
    float *dry = filter->dry[filter->slot];
    for (int i = 0; i < FRAME; i++) {
        output[i] = (dry[i] + strength * (output[i] - dry[i])) / 32768.f;
        dry[i] = input[i];
    }
    filter->slot ^= 1;
    (*env)->SetFloatArrayRegion(env, samples, 0, FRAME, output);
}

JNIEXPORT void JNICALL
Java_dev_narratr_audio_SpeechDenoiser_destroy(JNIEnv *env, jobject self, jlong handle) {
    SpeechFilter *filter = (SpeechFilter *)(intptr_t)handle;
    rnnoise_destroy(filter->network);
    free(filter);
}
