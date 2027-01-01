#define _GNU_SOURCE
#include <android/log.h>
#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    int big = 0;

    for (; n < CPU_SETSIZE; n++) {
        char path[80];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) {
            break;
        }
        if (fscanf(f, "%d", &cap[n]) != 1) {
            cap[n] = 0;
        }
        fclose(f);
        if (cap[n] > max_cap) {
            max_cap = cap[n];
        }
    }

    if (n <= 0 || max_cap <= 0) {
        return 0;
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }

    if (big > 0) {
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            return 0;
        }
    }
    return big;
}

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg ? msg : "tinyasr native error");
    }
}

JNIEXPORT jint JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativePinBigCores(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    int big = pin_to_big_cores();
    LOGI("Pinned current ASR thread to %d big core(s)", big);
    return (jint)big;
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeLoadFile(
    JNIEnv *env,
    jclass clazz,
    jstring asrPath,
    jstring vadPath,
    jstring paraPath,
    jint requestedThreads
) {
    (void)clazz;
    if (!asrPath || !vadPath) {
        throw_runtime(env, "ASR and VAD model paths are required");
        return 0;
    }

    const char *c_asr = (*env)->GetStringUTFChars(env, asrPath, NULL);
    const char *c_vad = (*env)->GetStringUTFChars(env, vadPath, NULL);
    const char *c_para = paraPath ? (*env)->GetStringUTFChars(env, paraPath, NULL) : NULL;

    char err[512];
    memset(err, 0, sizeof(err));

    tinyasr_models *models = tinyasr_load_file(c_asr, c_vad, err, sizeof(err));
    if (!models) {
        LOGE("tinyasr_load_file failed: %s", err);
        (*env)->ReleaseStringUTFChars(env, asrPath, c_asr);
        (*env)->ReleaseStringUTFChars(env, vadPath, c_vad);
        if (c_para) (*env)->ReleaseStringUTFChars(env, paraPath, c_para);
        throw_runtime(env, err[0] ? err : "Failed to load tinyasr model");
        return 0;
    }

    if (c_para && c_para[0] != '\0') {
        char para_err[512];
        memset(para_err, 0, sizeof(para_err));
        if (!tinyasr_set_para_file(models, c_para, para_err, sizeof(para_err))) {
            LOGE("tinyasr_set_para_file failed (continuing without paragraphs): %s", para_err);
        }
    }

    uint32_t threads = requestedThreads > 0 ? (uint32_t)requestedThreads : 1u;
    tinyasr_set_threads(models, threads);

    LOGI("Loaded tinyasr model (%u langs, %u threads, chunk %u ms): %s",
         tinyasr_lang_count(models), threads, tinyasr_chunk_ms(models), c_asr);

    (*env)->ReleaseStringUTFChars(env, asrPath, c_asr);
    (*env)->ReleaseStringUTFChars(env, vadPath, c_vad);
    if (c_para) (*env)->ReleaseStringUTFChars(env, paraPath, c_para);

    return (jlong)(uintptr_t)models;
}

JNIEXPORT void JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeFreeModel(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle
) {
    (void)env;
    (void)clazz;
    tinyasr_models *models = (tinyasr_models *)(uintptr_t)modelHandle;
    if (models) {
        tinyasr_free(models);
    }
}

JNIEXPORT jint JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeChunkMs(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle
) {
    (void)env;
    (void)clazz;
    tinyasr_models *models = (tinyasr_models *)(uintptr_t)modelHandle;
    return (jint)tinyasr_chunk_ms(models);
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeSessionNew(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle,
    jstring lang,
    jint beam,
    jint lowCpu
) {
    (void)clazz;
    tinyasr_models *models = (tinyasr_models *)(uintptr_t)modelHandle;
    if (!models || !lang) {
        throw_runtime(env, "Model handle and language code are required");
        return 0;
    }

    const char *c_lang = (*env)->GetStringUTFChars(env, lang, NULL);
    char err[512];
    memset(err, 0, sizeof(err));

    tinyasr_session *session = tinyasr_session_new(
        models,
        c_lang,
        NULL,
        (uint32_t)(beam >= 0 ? beam : 0),
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );

    (*env)->ReleaseStringUTFChars(env, lang, c_lang);

    if (!session) {
        LOGE("tinyasr_session_new failed: %s", err);
        throw_runtime(env, err[0] ? err : "Failed to start tinyasr session");
        return 0;
    }
    return (jlong)(uintptr_t)session;
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeSessionPush(
    JNIEnv *env,
    jclass clazz,
    jlong sessionHandle,
    jfloatArray pcmSamples,
    jint sampleCount
) {
    (void)clazz;
    tinyasr_session *session = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (!session || !pcmSamples || sampleCount <= 0) {
        return (*env)->NewStringUTF(env, "[]");
    }

    jfloat *samples = (*env)->GetFloatArrayElements(env, pcmSamples, NULL);
    if (!samples) {
        return (*env)->NewStringUTF(env, "[]");
    }

    const char *json = tinyasr_session_push(session, samples, (size_t)sampleCount);
    jstring out = (*env)->NewStringUTF(env, json ? json : "[]");

    (*env)->ReleaseFloatArrayElements(env, pcmSamples, samples, JNI_ABORT);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeSessionFinish(
    JNIEnv *env,
    jclass clazz,
    jlong sessionHandle
) {
    (void)clazz;
    tinyasr_session *session = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (!session) {
        return (*env)->NewStringUTF(env, "[]");
    }

    const char *json = tinyasr_session_finish(session);
    return (*env)->NewStringUTF(env, json ? json : "[]");
}

JNIEXPORT void JNICALL
Java_com_tinyasr_quickball_TinyAsrNative_nativeSessionFree(
    JNIEnv *env,
    jclass clazz,
    jlong sessionHandle
) {
    (void)env;
    (void)clazz;
    tinyasr_session *session = (tinyasr_session *)(uintptr_t)sessionHandle;
    if (session) {
        tinyasr_session_free(session);
    }
}
