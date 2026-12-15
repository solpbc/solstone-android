// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "include/SolstoneRust.h"
#include "include/spl_client_ffi.h"

#define SPL_MAX_JNI_BYTES (16 * 1024 * 1024)

static void spl_wipe(void *ptr, size_t len) {
    if (!ptr || len == 0) return;
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    while (len--) {
        *p++ = 0;
    }
}

static jbyteArray spl_to_jbytes(JNIEnv *env, SplBytes res) {
    if ((res.len > 0 && !res.ptr) || res.len > (size_t)INT32_MAX) {
        spl_bytes_free(res);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)res.len);
    if (out && res.len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)res.len, (const jbyte *)res.ptr);
    }
    spl_bytes_free(res);
    if (!out || (*env)->ExceptionCheck(env)) {
        return NULL;
    }
    return out;
}

static jbyteArray spl_call_bytes(
    JNIEnv *env,
    jbyteArray req,
    SplBytes (*fn)(const uint8_t *, size_t)
) {
    uint8_t *copy = NULL;
    size_t len = 0;
    if (req != NULL) {
        jsize n = (*env)->GetArrayLength(env, req);
        if (n < 0 || n > SPL_MAX_JNI_BYTES) return NULL;
        len = (size_t)n;
        if (len > 0) {
            copy = (uint8_t *)malloc(len);
            if (!copy) return NULL;
            (*env)->GetByteArrayRegion(env, req, 0, n, (jbyte *)copy);
            if ((*env)->ExceptionCheck(env)) {
                spl_wipe(copy, len);
                free(copy);
                return NULL;
            }
        }
    }
    SplBytes res = fn(copy, len);
    if (copy) {
        spl_wipe(copy, len);
        free(copy);
    }
    return spl_to_jbytes(env, res);
}

static jbyteArray spl_call_u64_bytes(
    JNIEnv *env,
    jlong handle,
    jbyteArray req,
    SplBytes (*fn)(uint64_t, const uint8_t *, size_t)
) {
    uint8_t *copy = NULL;
    size_t len = 0;
    if (req != NULL) {
        jsize n = (*env)->GetArrayLength(env, req);
        if (n < 0 || n > SPL_MAX_JNI_BYTES) return NULL;
        len = (size_t)n;
        if (len > 0) {
            copy = (uint8_t *)malloc(len);
            if (!copy) return NULL;
            (*env)->GetByteArrayRegion(env, req, 0, n, (jbyte *)copy);
            if ((*env)->ExceptionCheck(env)) {
                spl_wipe(copy, len);
                free(copy);
                return NULL;
            }
        }
    }
    SplBytes res = fn((uint64_t)handle, copy, len);
    if (copy) {
        spl_wipe(copy, len);
        free(copy);
    }
    return spl_to_jbytes(env, res);
}

static jbyteArray spl_call_u64(JNIEnv *env, jlong handle, SplBytes (*fn)(uint64_t)) {
    return spl_to_jbytes(env, fn((uint64_t)handle));
}

static jbyteArray jni_spl_derive_mark(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_derive_mark);
}

static jbyteArray jni_spl_parse_pair_link(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_parse_pair_link);
}

static jbyteArray jni_spl_generate_csr(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_generate_csr);
}

static jbyteArray jni_spl_extract_ca_jid(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_extract_ca_jid);
}

static jbyteArray jni_spl_cert_chain_fingerprints(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_cert_chain_fingerprints);
}

static jbyteArray jni_spl_verify_key_binding(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_verify_key_binding);
}

static jbyteArray jni_spl_parse_relay_token_claims(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_parse_relay_token_claims);
}

static jbyteArray jni_spl_validate_relay_access(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_validate_relay_access);
}

static jbyteArray jni_spl_pair_start(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_pair_start);
}

static jbyteArray jni_spl_pair_cancel(JNIEnv *env, jobject self, jlong op_id) {
    (void)self;
    return spl_call_u64(env, op_id, spl_pair_cancel);
}

static jbyteArray jni_spl_enroll_device(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_enroll_device);
}

static jbyteArray jni_spl_refresh_device_token(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_refresh_device_token);
}

static jbyteArray jni_spl_session_create(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl_session_create);
}

static jbyteArray jni_spl_session_connect(JNIEnv *env, jobject self, jlong session_id, jbyteArray req) {
    (void)self;
    return spl_call_u64_bytes(env, session_id, req, spl_session_connect);
}

static jbyteArray jni_spl_session_status(JNIEnv *env, jobject self, jlong session_id, jlong now_unix_ms) {
    (void)self;
    return spl_to_jbytes(env, spl_session_status((uint64_t)session_id, (int64_t)now_unix_ms));
}

static jbyteArray jni_spl_session_shutdown(JNIEnv *env, jobject self, jlong session_id) {
    (void)self;
    return spl_call_u64(env, session_id, spl_session_shutdown);
}

static jbyteArray jni_spl_session_destroy(JNIEnv *env, jobject self, jlong session_id) {
    (void)self;
    return spl_call_u64(env, session_id, spl_session_destroy);
}

static jbyteArray jni_spl_stream_open(JNIEnv *env, jobject self, jlong session_id, jbyteArray req) {
    (void)self;
    return spl_call_u64_bytes(env, session_id, req, spl_stream_open);
}

static jbyteArray jni_spl_stream_write(
    JNIEnv *env,
    jobject self,
    jlong stream_handle,
    jbyteArray bytes,
    jint offset,
    jint length
) {
    (void)self;
    if (offset < 0 || length < 0 || length > SPL_MAX_JNI_BYTES) return NULL;
    uint8_t *copy = NULL;
    if (length > 0) {
        if (!bytes) return NULL;
        jsize n = (*env)->GetArrayLength(env, bytes);
        if (offset > n || length > n - offset) return NULL;
        copy = (uint8_t *)malloc((size_t)length);
        if (!copy) return NULL;
        (*env)->GetByteArrayRegion(env, bytes, offset, length, (jbyte *)copy);
        if ((*env)->ExceptionCheck(env)) {
            spl_wipe(copy, (size_t)length);
            free(copy);
            return NULL;
        }
    }
    SplBytes res = spl_stream_write((uint64_t)stream_handle, copy, (size_t)length);
    if (copy) {
        spl_wipe(copy, (size_t)length);
        free(copy);
    }
    return spl_to_jbytes(env, res);
}

static jbyteArray jni_spl_stream_finish_write(JNIEnv *env, jobject self, jlong stream_handle) {
    (void)self;
    return spl_call_u64(env, stream_handle, spl_stream_finish_write);
}

static jbyteArray jni_spl_stream_read(JNIEnv *env, jobject self, jlong stream_handle) {
    (void)self;
    return spl_call_u64(env, stream_handle, spl_stream_read);
}

static jbyteArray jni_spl_stream_cancel(JNIEnv *env, jobject self, jlong stream_handle) {
    (void)self;
    return spl_call_u64(env, stream_handle, spl_stream_cancel);
}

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
    (void)reserved;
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
        {"nativeSplDeriveMark", "([B)[B", (void *)jni_spl_derive_mark},
        {"nativeSplParsePairLink", "([B)[B", (void *)jni_spl_parse_pair_link},
        {"nativeSplGenerateCsr", "([B)[B", (void *)jni_spl_generate_csr},
        {"nativeSplExtractCaJid", "([B)[B", (void *)jni_spl_extract_ca_jid},
        {"nativeSplCertChainFingerprints", "([B)[B", (void *)jni_spl_cert_chain_fingerprints},
        {"nativeSplVerifyKeyBinding", "([B)[B", (void *)jni_spl_verify_key_binding},
        {"nativeSplParseRelayTokenClaims", "([B)[B", (void *)jni_spl_parse_relay_token_claims},
        {"nativeSplValidateRelayAccess", "([B)[B", (void *)jni_spl_validate_relay_access},
        {"nativeSplPairStart", "([B)[B", (void *)jni_spl_pair_start},
        {"nativeSplPairCancel", "(J)[B", (void *)jni_spl_pair_cancel},
        {"nativeSplEnrollDevice", "([B)[B", (void *)jni_spl_enroll_device},
        {"nativeSplRefreshDeviceToken", "([B)[B", (void *)jni_spl_refresh_device_token},
        {"nativeSplSessionCreate", "([B)[B", (void *)jni_spl_session_create},
        {"nativeSplSessionConnect", "(J[B)[B", (void *)jni_spl_session_connect},
        {"nativeSplSessionStatus", "(JJ)[B", (void *)jni_spl_session_status},
        {"nativeSplSessionShutdown", "(J)[B", (void *)jni_spl_session_shutdown},
        {"nativeSplSessionDestroy", "(J)[B", (void *)jni_spl_session_destroy},
        {"nativeSplStreamOpen", "(J[B)[B", (void *)jni_spl_stream_open},
        {"nativeSplStreamWrite", "(J[BII)[B", (void *)jni_spl_stream_write},
        {"nativeSplStreamFinishWrite", "(J)[B", (void *)jni_spl_stream_finish_write},
        {"nativeSplStreamRead", "(J)[B", (void *)jni_spl_stream_read},
        {"nativeSplStreamCancel", "(J)[B", (void *)jni_spl_stream_cancel},
    };
    if (!type || (*env)->RegisterNatives(env, type, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
