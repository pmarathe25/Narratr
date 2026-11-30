#include <arm_neon.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "waveform_rpc.h"

struct waveform_session {
    void *library;
    uint64_t handle;
    int (*invoke)(uint64_t, uint32_t, waveform_rpc_arg *);
    int (*close)(uint64_t);
    void (*release_buffer)(void *);
    int16_t *samples;
    int32_t *peaks;
};

static void free_buffers(struct waveform_session *session)
{
    if (session->samples) session->release_buffer(session->samples);
    if (session->peaks) session->release_buffer(session->peaks);
    session->samples = NULL;
    session->peaks = NULL;
}

static int allocate_buffers(struct waveform_session *session)
{
    const int input_bytes = WAVEFORM_WINDOWS * WAVEFORM_FRAMES * sizeof(*session->samples);
    const int output_bytes = WAVEFORM_WINDOWS * sizeof(*session->peaks);
    void *(*alloc_shared)(int, uint32_t, int) = dlsym(session->library, "rpcmem_alloc");
    void (*free_shared)(void *) = dlsym(session->library, "rpcmem_free");
    if (alloc_shared && free_shared) {
        enum { RPCMEM_HEAP_ID_SYSTEM = 25, RPCMEM_DEFAULT_FLAGS = 1 };
        session->release_buffer = free_shared;
        session->samples = alloc_shared(RPCMEM_HEAP_ID_SYSTEM, RPCMEM_DEFAULT_FLAGS, input_bytes);
        session->peaks = alloc_shared(RPCMEM_HEAP_ID_SYSTEM, RPCMEM_DEFAULT_FLAGS, output_bytes);
        if (session->samples && session->peaks) return 1;
        free_buffers(session);
    }
    session->release_buffer = free;
    session->samples = malloc(input_bytes);
    session->peaks = malloc(output_bytes);
    return session->samples && session->peaks;
}

JNIEXPORT jlong JNICALL
Java_dev_narratr_audio_HexagonWaveform_open(JNIEnv *env, jobject object)
{
    void *library = dlopen("libcdsprpc.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) return 0;

    struct waveform_session *session = calloc(1, sizeof(*session));
    if (!session) {
        dlclose(library);
        return 0;
    }
    session->library = library;
    session->invoke = dlsym(library, "remote_handle64_invoke");
    session->close = dlsym(library, "remote_handle64_close");
    int (*open)(const char *, uint64_t *) = dlsym(library, "remote_handle64_open");
    int (*control)(uint32_t, void *, uint32_t) = dlsym(library, "remote_session_control");
    if (open && control && session->invoke && session->close) {
        const char *uri = "file:///libnarratr_waveform_skel.so"
                          "?narratr_waveform_skel_handle_invoke&_modver=1.0&_dom=cdsp";
        // Request Qualcomm's isolated unsigned compute-DSP process domain.
        enum { DSPRPC_CONTROL_UNSIGNED_MODULE = 2, CDSP_DOMAIN_ID = 3 };
        struct { int domain; int enable; } options = {CDSP_DOMAIN_ID, 1};
        if (control(DSPRPC_CONTROL_UNSIGNED_MODULE, &options, sizeof(options)) == 0 &&
            open(uri, &session->handle) == 0) {
            if (allocate_buffers(session)) return (jlong)(intptr_t)session;
            free_buffers(session);
            session->close(session->handle);
        }
    }
    dlclose(library);
    free(session);
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_dev_narratr_audio_HexagonWaveform_measure(JNIEnv *env, jobject object, jlong handle,
                                             jshortArray input, jint windows, jintArray output)
{
    if (!handle || windows < 1 || windows > WAVEFORM_WINDOWS) return JNI_FALSE;
    struct waveform_session *session = (struct waveform_session *)(intptr_t)handle;
    int frames = windows * WAVEFORM_FRAMES;
    (*env)->GetShortArrayRegion(env, input, 0, frames, session->samples);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    memset(session->peaks, 0xff, windows * sizeof(*session->peaks));
    waveform_rpc_arg args[] = {
        {.buffer = {session->samples, frames * sizeof(*session->samples)}},
        {.buffer = {session->peaks, windows * sizeof(*session->peaks)}}
    };
    if (session->invoke(session->handle, WAVEFORM_RPC_PEAKS, args) != 0) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, output, 0, windows, session->peaks);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT void JNICALL
Java_dev_narratr_audio_HexagonWaveform_close(JNIEnv *env, jobject object, jlong handle)
{
    struct waveform_session *session = (struct waveform_session *)(intptr_t)handle;
    free_buffers(session);
    session->close(session->handle);
    dlclose(session->library);
    free(session);
}

JNIEXPORT jboolean JNICALL
Java_dev_narratr_audio_HexagonWaveform_measureCpu(JNIEnv *env, jobject object, jshortArray input,
                                                jint windows, jintArray output)
{
    if (windows < 1 || windows > WAVEFORM_WINDOWS ||
        (*env)->GetArrayLength(env, input) < windows * WAVEFORM_FRAMES ||
        (*env)->GetArrayLength(env, output) < windows) return JNI_FALSE;
    jshort *input_samples = (*env)->GetPrimitiveArrayCritical(env, input, NULL);
    if (!input_samples) return JNI_FALSE;
    jint peaks[WAVEFORM_WINDOWS];
    for (int window = 0; window < windows; ++window) {
        const jshort *samples = input_samples + window * WAVEFORM_FRAMES;
        uint16x8_t maximum[4] = {0};
        for (int i = 0; i < WAVEFORM_FRAMES; i += 32) {
            for (int lane = 0; lane < 4; ++lane) {
                int16x8_t values = vld1q_s16(samples + i + lane * 8);
                maximum[lane] = vmaxq_u16(maximum[lane], vreinterpretq_u16_s16(vabsq_s16(values)));
            }
        }
        uint16x8_t left = vmaxq_u16(maximum[0], maximum[1]);
        uint16x8_t right = vmaxq_u16(maximum[2], maximum[3]);
        peaks[window] = vmaxvq_u16(vmaxq_u16(left, right));
    }
    (*env)->ReleasePrimitiveArrayCritical(env, input, input_samples, JNI_ABORT);
    (*env)->SetIntArrayRegion(env, output, 0, windows, peaks);
    return !(*env)->ExceptionCheck(env);
}
