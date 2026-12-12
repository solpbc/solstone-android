// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

#include <jni.h>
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

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass type = (*env)->FindClass(env, "app/solstone/core/rust/PhoneRust");
    JNINativeMethod methods[] = {
        {"download", "(JJZI[B)I", (void *)download},
        {"recognize", "(I[B)I", (void *)recognize},
    };
    if (!type || (*env)->RegisterNatives(env, type, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
