// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "include/SolstoneRust.h"

static jint recognize(JNIEnv *env, jobject self, jint format, jbyteArray bytes) {
    if (!bytes) return -1;
    jsize n = (*env)->GetArrayLength(env, bytes);
    if (n > 32 * 1024 * 1024) return -1;
    if (n == 0) return 0;
    // Don't pin the Java heap while parsing.
    jbyte *copy = malloc((size_t)n);
    if (!copy) return -1;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, copy);
    jint result = (*env)->ExceptionCheck(env) ? -1 :
        solstone_recognize(format, (const uint8_t *)copy, (size_t)n);
    free(copy);
    return result;
}

static jint decide_folder(JNIEnv *env, jobject self, jboolean selected, jboolean other,
                          jboolean within_limit, jboolean details_only) {
    FolderDelivery result = solstone_folder_delivery(selected, other, within_limit, details_only);
    if (!result.included) return 0;
    return result.content ? 2 : 1;
}

static jbyteArray notice_dispatch(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    if (!request) return NULL;
    jsize n = (*env)->GetArrayLength(env, request);
    if (n < 0 || n > 16 * 1024 * 1024) return NULL;
    uint8_t *copy = NULL;
    if (n > 0) {
        copy = (uint8_t *)malloc((size_t)n);
        if (!copy) return NULL;
        (*env)->GetByteArrayRegion(env, request, 0, n, (jbyte *)copy);
        if ((*env)->ExceptionCheck(env)) {
            free(copy);
            return NULL;
        }
    }
    uint8_t *out_ptr = NULL;
    size_t out_len = 0;
    int32_t ok = solstone_notice_dispatch_json(copy, (size_t)n, &out_ptr, &out_len);
    free(copy);
    if (!ok || (out_len > 0 && !out_ptr) || out_len > (size_t)INT32_MAX) {
        if (out_ptr) solstone_notice_free(out_ptr, out_len);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)out_len);
    if (out && out_len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)out_len, (const jbyte *)out_ptr);
    }
    solstone_notice_free(out_ptr, out_len);
    if (!out || (*env)->ExceptionCheck(env)) return NULL;
    return out;
}

static jint download(JNIEnv *env, jobject self, jlong total, jlong saved, jboolean seekable,
                     jint status, jbyteArray fields) {
    if (!fields) return -1;
    jsize n = (*env)->GetArrayLength(env, fields);
    jbyte copy[1024];
    if (n <= 0 || (size_t)n > sizeof(copy)) return -1;
    (*env)->GetByteArrayRegion(env, fields, 0, n, copy);
    if ((*env)->ExceptionCheck(env)) return -1;
    return sol_export_download(total, saved, seekable, 0, status, (const uint8_t *)copy, (size_t)n);
}

static jint proof(JNIEnv *env, jobject self, jint step, jint http, jint id, jbyteArray words) {
    if (!words) return -1;
    jsize n = (*env)->GetArrayLength(env, words);
    jbyte buffer[3074];
    if (n < 2 || n > sizeof(buffer)) return -1;
    (*env)->GetByteArrayRegion(env, words, 0, n, buffer);
    return (*env)->ExceptionCheck(env) ? -1 :
        sol_import_proof(step, http, id, (const uint8_t *)buffer, n);
}

static jint session(JNIEnv *env, jobject self, jint http, jint item, jint upload,
                    jlong total, jlong reported, jlong next, jlong chunk, jlong minimum) {
    return sol_import_open(http, item, upload, total, reported, next, chunk, minimum);
}

static jint receipt(JNIEnv *env, jobject self, jlong offset, jlong total, jlong sent,
                    jlong next, jlong reported, jint complete) {
    return sol_import_receipt(offset, total, sent, next, reported, complete);
}

static jlong piece(JNIEnv *env, jobject self, jlong size, jlong offset, jlong total) {
    return sol_import_length(size, offset, total);
}

static jlong resume(JNIEnv *env, jobject self, jlong advertised, jlong previous, jlong next,
                    jlong total, jboolean retry) {
    return sol_import_resume(2, advertised, advertised, previous, next, total, retry);
}

static jlong grow(JNIEnv *env, jobject self, jlong advertised, jlong current, jlong sent, jlong nanos) {
    return sol_import_grow(2, advertised, current, 0, sent, nanos).size;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass type = (*env)->FindClass(env, "app/solstone/core/rust/PhoneRust");
    JNINativeMethod methods[] = {
        {"download", "(JJZI[B)I", (void *)download},
        {"proof", "(III[B)I", (void *)proof},
        {"session", "(IIIJJJJJ)I", (void *)session},
        {"receipt", "(JJJJJI)I", (void *)receipt},
        {"piece", "(JJJ)J", (void *)piece},
        {"resume", "(JJJJZ)J", (void *)resume},
        {"grow", "(JJJJ)J", (void *)grow},
        {"decideFolder", "(ZZZZ)I", (void *)decide_folder},
        {"nativeNoticeDispatch", "([B)[B", (void *)notice_dispatch},
        {"recognize", "(I[B)I", (void *)recognize},
    };
    if (!type || (*env)->RegisterNatives(env, type, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
