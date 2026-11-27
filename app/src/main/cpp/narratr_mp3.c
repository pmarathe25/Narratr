#include <jni.h>
#include <stdint.h>

#include "lame.h"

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
    jsize mp3_size = (*env)->GetArrayLength(env, mp3);
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (samples == NULL) {
        return -1;
    }
    jbyte *output = (*env)->GetByteArrayElements(env, mp3, NULL);
    if (output == NULL) {
        (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
        return -1;
    }

    lame_t encoder = (lame_t)(intptr_t)handle;
    int size = lame_encode_buffer(encoder, samples + offset, NULL, count,
                                  (unsigned char *)output, mp3_size);
    (*env)->ReleaseByteArrayElements(env, mp3, output, size > 0 ? 0 : JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    return size;
}

JNIEXPORT jint JNICALL
Java_dev_narratr_export_LameNative_flush(JNIEnv *env, jobject object,
                                        jlong handle, jbyteArray mp3)
{
    jsize mp3_size = (*env)->GetArrayLength(env, mp3);
    jbyte *output = (*env)->GetByteArrayElements(env, mp3, NULL);
    if (output == NULL) {
        return -1;
    }
    int size = lame_encode_flush((lame_t)(intptr_t)handle,
                                 (unsigned char *)output, mp3_size);
    (*env)->ReleaseByteArrayElements(env, mp3, output, size > 0 ? 0 : JNI_ABORT);
    return size;
}

JNIEXPORT jint JNICALL
Java_dev_narratr_export_LameNative_tag(JNIEnv *env, jobject object,
                                      jlong handle, jbyteArray mp3)
{
    jsize mp3_size = (*env)->GetArrayLength(env, mp3);
    jbyte *output = (*env)->GetByteArrayElements(env, mp3, NULL);
    if (output == NULL) {
        return -1;
    }
    size_t size = lame_get_lametag_frame((lame_t)(intptr_t)handle,
                                       (unsigned char *)output, (size_t)mp3_size);
    (*env)->ReleaseByteArrayElements(env, mp3, output,
                                    size > 0 && size <= (size_t)mp3_size ? 0 : JNI_ABORT);
    return size <= (size_t)mp3_size ? (jint)size : -1;
}

JNIEXPORT void JNICALL
Java_dev_narratr_export_LameNative_close(JNIEnv *env, jobject object, jlong handle)
{
    lame_close((lame_t)(intptr_t)handle);
}
