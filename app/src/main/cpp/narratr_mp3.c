#include <jni.h>
#include <stdint.h>

#include "lame.h"

// Matches MAX_ENCODE_FRAMES and the output capacity in LameMp3.kt.
#define MAX_PCM_FRAMES 8192
#define MP3_BUFFER_SIZE 18000

static jint copy_output(JNIEnv *env, jbyteArray target, const unsigned char *buffer, int size)
{
    if (size > (*env)->GetArrayLength(env, target)) {
        return -1;
    }
    if (size > 0) {
        (*env)->SetByteArrayRegion(env, target, 0, size, (const jbyte *)buffer);
    }
    return size;
}

JNIEXPORT jlong JNICALL
Java_dev_narratr_export_LameNative_create(JNIEnv *env, jobject object)
{
    lame_t encoder = lame_init();
    if (encoder == NULL) {
        return 0;
    }

    lame_set_write_id3tag_automatic(encoder, 0);
    if (lame_set_in_samplerate(encoder, 48000) != 0 ||
        lame_set_out_samplerate(encoder, 48000) != 0 ||
        lame_set_num_channels(encoder, 1) != 0 ||
        lame_set_mode(encoder, MONO) != 0 ||
        lame_set_VBR(encoder, vbr_off) != 0 ||
        lame_set_brate(encoder, 128) != 0 ||
        lame_set_quality(encoder, 2) != 0 ||
        lame_set_bWriteVbrTag(encoder, 1) != 0 ||
        lame_init_params(encoder) < 0) {
        lame_close(encoder);
        return 0;
    }
    return (jlong)(intptr_t)encoder;
}

JNIEXPORT jint JNICALL
Java_dev_narratr_export_LameNative_encode(JNIEnv *env, jobject object,
                                         jlong handle, jshortArray pcm,
                                         jint offset, jint count, jbyteArray mp3)
{
    jsize pcm_size = (*env)->GetArrayLength(env, pcm);
    if (offset < 0 || count < 0 || count > MAX_PCM_FRAMES || offset > pcm_size - count) {
        return -1;
    }
    jshort samples[MAX_PCM_FRAMES];
    (*env)->GetShortArrayRegion(env, pcm, offset, count, samples);
    if ((*env)->ExceptionCheck(env)) {
        return -1;
    }

    unsigned char output[MP3_BUFFER_SIZE];
    lame_t encoder = (lame_t)(intptr_t)handle;
    int size = lame_encode_buffer(encoder, samples, NULL, count, output, sizeof(output));
    return copy_output(env, mp3, output, size);
}

JNIEXPORT jint JNICALL
Java_dev_narratr_export_LameNative_flush(JNIEnv *env, jobject object,
                                        jlong handle, jbyteArray mp3)
{
    unsigned char output[MP3_BUFFER_SIZE];
    int size = lame_encode_flush((lame_t)(intptr_t)handle,
                                 output, sizeof(output));
    return copy_output(env, mp3, output, size);
}

JNIEXPORT jint JNICALL
Java_dev_narratr_export_LameNative_tag(JNIEnv *env, jobject object,
                                      jlong handle, jbyteArray mp3)
{
    unsigned char output[MP3_BUFFER_SIZE];
    size_t size = lame_get_lametag_frame((lame_t)(intptr_t)handle,
                                       output, sizeof(output));
    return size <= sizeof(output) ? copy_output(env, mp3, output, (int)size) : -1;
}

JNIEXPORT void JNICALL
Java_dev_narratr_export_LameNative_close(JNIEnv *env, jobject object, jlong handle)
{
    lame_close((lame_t)(intptr_t)handle);
}
