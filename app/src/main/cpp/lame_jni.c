#include <jni.h>
#include <stdlib.h>
#include "lame.h"

#define FN(name) Java_com_raed_videotoaudio_LameEncoder_##name

JNIEXPORT jlong JNICALL FN(nativeInit)(JNIEnv *env, jclass cls, jint sampleRate, jint channels, jint bitrate, jint quality) {
    lame_t l = lame_init();
    if (!l) return 0;
    lame_set_in_samplerate(l, sampleRate);
    lame_set_num_channels(l, channels);
    lame_set_mode(l, channels == 1 ? MONO : JOINT_STEREO);
    lame_set_VBR(l, vbr_off);
    lame_set_brate(l, bitrate);
    lame_set_quality(l, quality);
    lame_set_write_id3tag_automatic(l, 0);
    lame_set_bWriteVbrTag(l, 0);
    if (lame_init_params(l) < 0) { lame_close(l); return 0; }
    return (jlong) (intptr_t) l;
}

/* pcm: interleaved 16-bit samples (channels as given to init). frames = samples per channel */
JNIEXPORT jint JNICALL FN(nativeEncode)(JNIEnv *env, jclass cls, jlong h, jshortArray pcm, jint frames, jint channels, jbyteArray out) {
    lame_t l = (lame_t) (intptr_t) h;
    if (!l || frames <= 0) return 0;
    jsize outLen = (*env)->GetArrayLength(env, out);
    jshort *in = (*env)->GetShortArrayElements(env, pcm, NULL);
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    int r;
    if (channels == 1) r = lame_encode_buffer(l, in, in, frames, (unsigned char *) o, outLen);
    else r = lame_encode_buffer_interleaved(l, in, frames, (unsigned char *) o, outLen);
    (*env)->ReleaseShortArrayElements(env, pcm, in, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    return r;
}

JNIEXPORT jint JNICALL FN(nativeFlush)(JNIEnv *env, jclass cls, jlong h, jbyteArray out) {
    lame_t l = (lame_t) (intptr_t) h;
    if (!l) return 0;
    jsize outLen = (*env)->GetArrayLength(env, out);
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    int r = lame_encode_flush(l, (unsigned char *) o, outLen);
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    return r;
}

JNIEXPORT void JNICALL FN(nativeClose)(JNIEnv *env, jclass cls, jlong h) {
    lame_t l = (lame_t) (intptr_t) h;
    if (l) lame_close(l);
}
