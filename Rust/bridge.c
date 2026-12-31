// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "include/SolstoneRust.h"
#include "include/spl_client_ffi.h"

#define SPL_MAX_JNI_BYTES (16 * 1024 * 1024)
#define FOLDER_MAX_JNI_BYTES (32 * 1024 * 1024)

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

// Keyed enrollment is synchronous. Only the session owns a global reference.
extern SplBytes spl2_invite(const uint8_t *, size_t);
extern SplBytes spl2_compare(const uint8_t *, size_t);
extern int32_t spl2_enroll(const uint8_t *, size_t, uintptr_t,
                           int32_t (*)(uintptr_t, const uint8_t *, size_t));
extern uint64_t spl2_open(uintptr_t, int32_t (*)(uintptr_t, int32_t, uint8_t *, size_t));

static jbyteArray jni_spl2_invite(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl2_invite);
}

static jbyteArray jni_spl2_compare(JNIEnv *env, jobject self, jbyteArray req) {
    (void)self;
    return spl_call_bytes(env, req, spl2_compare);
}

static int clear_callback_error(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

static int wipe_array(JNIEnv *env, jbyteArray data, size_t len) {
    const jbyte zero[1024] = {0};
    int ok = 1;
    for (size_t i = 0; i < len; i += sizeof(zero)) {
        size_t n = len - i < sizeof(zero) ? len - i : sizeof(zero);
        (*env)->SetByteArrayRegion(env, data, (jsize)i, (jsize)n, zero);
        if (clear_callback_error(env)) ok = 0;
    }
    (*env)->DeleteLocalRef(env, data);
    return ok;
}

typedef struct { JNIEnv *env; jobject target; jmethodID save; } StageCallback;

static int32_t save_stage(uintptr_t addr, const uint8_t *bytes, size_t len) {
    StageCallback *ctx = (StageCallback *)addr;
    JNIEnv *env = ctx->env;
    if (!bytes || !len || len > 524288) return 0;
    jbyteArray data = (*env)->NewByteArray(env, (jsize)len);
    if (clear_callback_error(env) || !data) return 0;
    (*env)->SetByteArrayRegion(env, data, 0, (jsize)len, (const jbyte *)bytes);
    jboolean saved = JNI_FALSE;
    if (!clear_callback_error(env)) {
        saved = (*env)->CallBooleanMethod(env, ctx->target, ctx->save, data);
        if (clear_callback_error(env)) saved = JNI_FALSE;
    }
    return wipe_array(env, data, len) && saved == JNI_TRUE;
}

static jint jni_spl2_enroll(JNIEnv *env, jobject self, jbyteArray req, jobject target) {
    (void)self;
    if (!req || !target) return 0;
    uint8_t copy[1282];
    jsize n = (*env)->GetArrayLength(env, req);
    if (n < 4 || n > (jsize)sizeof(copy)) return 0;
    jclass type = (*env)->GetObjectClass(env, target);
    if (!type) return 0;
    StageCallback ctx = {env, target, (*env)->GetMethodID(env, type, "save", "([B)Z")};
    if (!ctx.save) return 0;
    (*env)->GetByteArrayRegion(env, req, 0, n, (jbyte *)copy);
    jint result = (*env)->ExceptionCheck(env) ? 0 : spl2_enroll(copy, n, (uintptr_t)&ctx, save_stage);
    spl_wipe(copy, sizeof(copy));
    return result;
}

typedef struct { JavaVM *vm; jobject target; jmethodID guard; jmethodID proof; } KeyedOwner;

static int32_t invoke_slot(uintptr_t addr, int32_t op, uint8_t *out, size_t capacity) {
    KeyedOwner *owner = (KeyedOwner *)addr;
    JavaVM *vm = owner->vm;
    JNIEnv *env = NULL;
    jint state = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (state == JNI_EDETACHED) {
#ifdef __ANDROID__
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return 0;
#else
        if ((*vm)->AttachCurrentThread(vm, (void **)&env, NULL) != JNI_OK) return 0;
#endif
    } else if (state != JNI_OK) {
        return 0;
    }
    int32_t result = 0;
    if (op == 3) {
        (*env)->DeleteGlobalRef(env, owner->target);
        free(owner);
    } else if (op == 4 && out && capacity && capacity <= 66000) {
        jbyteArray data = (*env)->NewByteArray(env, (jsize)capacity);
        if (!clear_callback_error(env) && data) {
            jint n = (*env)->CallIntMethod(env, owner->target, owner->proof, data);
            if (!clear_callback_error(env) && n > 0 && (size_t)n <= capacity) {
                (*env)->GetByteArrayRegion(env, data, 0, n, (jbyte *)out);
                if (!clear_callback_error(env)) result = n;
            }
            if (!wipe_array(env, data, capacity)) result = 0;
        }
    } else if (op >= 0 && op <= 2) {
        jboolean ok = (*env)->CallBooleanMethod(env, owner->target, owner->guard, (jint)op);
        if (!clear_callback_error(env) && ok == JNI_TRUE) result = 1;
    }
    if (state == JNI_EDETACHED) (*vm)->DetachCurrentThread(vm);
    return result;
}

static jlong jni_spl2_open(JNIEnv *env, jobject self, jobject target) {
    (void)self;
    if (!target) return 0;
    jclass type = (*env)->GetObjectClass(env, target);
    if (!type) return 0;
    jmethodID guard = (*env)->GetMethodID(env, type, "guard", "(I)Z");
    if (!guard) return 0;
    jmethodID proof = (*env)->GetMethodID(env, type, "proof", "([B)I");
    if (!proof) return 0;
    KeyedOwner *owner = calloc(1, sizeof(*owner));
    if (!owner) return 0;
    if ((*env)->GetJavaVM(env, &owner->vm) != JNI_OK ||
        !(owner->target = (*env)->NewGlobalRef(env, target))) {
        free(owner);
        return 0;
    }
    owner->guard = guard;
    owner->proof = proof;
    return (jlong)spl2_open((uintptr_t)owner, invoke_slot);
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

static jint jni_classify_folder_dir(JNIEnv *env, jobject self, jbyteArray input) {
    (void)self;
    if (!input) return -1;
    jsize n = (*env)->GetArrayLength(env, input);
    if (n < 0 || n > FOLDER_MAX_JNI_BYTES) return -1;
    uint8_t *copy = NULL;
    if (n > 0) {
        copy = (uint8_t *)malloc((size_t)n);
        if (!copy) return -1;
        (*env)->GetByteArrayRegion(env, input, 0, n, (jbyte *)copy);
        if ((*env)->ExceptionCheck(env)) {
            free(copy);
            return -1;
        }
    }
    uint8_t code = solstone_folder_classify_dir(copy, (size_t)n);
    free(copy);
    return code <= 3 ? (jint)code : -1;
}

static jbyteArray jni_detect_folder_packages(JNIEnv *env, jobject self, jbyteArray input) {
    (void)self;
    if (!input) return NULL;
    jsize n = (*env)->GetArrayLength(env, input);
    if (n < 0 || n > FOLDER_MAX_JNI_BYTES) return NULL;
    uint8_t *copy = NULL;
    if (n > 0) {
        copy = (uint8_t *)malloc((size_t)n);
        if (!copy) return NULL;
        (*env)->GetByteArrayRegion(env, input, 0, n, (jbyte *)copy);
        if ((*env)->ExceptionCheck(env)) {
            free(copy);
            return NULL;
        }
    }
    uint8_t *out_ptr = NULL;
    size_t out_len = 0;
    bool ok = solstone_folder_detect_packages(copy, (size_t)n, &out_ptr, &out_len);
    free(copy);
    if (!ok || (out_len > 0 && !out_ptr) || out_len > (size_t)INT32_MAX) {
        if (out_ptr) solstone_folder_free_bytes(out_ptr, out_len);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)out_len);
    if (out && out_len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)out_len, (const jbyte *)out_ptr);
    }
    solstone_folder_free_bytes(out_ptr, out_len);
    if (!out || (*env)->ExceptionCheck(env)) return NULL;
    return out;
}

typedef int32_t (*answer_bytes)(const uint8_t *, size_t, uint8_t **, size_t *);

static jbyteArray answer(JNIEnv *env, jbyteArray request, answer_bytes call) {
    if (!request) return NULL;
    jsize n = (*env)->GetArrayLength(env, request);
    if (n < 0 || n > 16 * 1024 * 1024) return NULL;
    uint8_t *copy = NULL;
    if (n > 0) {
        copy = (uint8_t *)malloc((size_t)n);
        if (!copy) {
            // Nothing ran, so this must not look like an answer about these bytes.
            jclass type = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
            if (type) (*env)->ThrowNew(env, type, "no room for the request");
            return NULL;
        }
        (*env)->GetByteArrayRegion(env, request, 0, n, (jbyte *)copy);
        if ((*env)->ExceptionCheck(env)) {
            free(copy);
            return NULL;
        }
    }
    uint8_t *out_ptr = NULL;
    size_t out_len = 0;
    int32_t ok = call(copy, (size_t)n, &out_ptr, &out_len);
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

static jbyteArray notice_dispatch(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    return answer(env, request, solstone_notice_dispatch_json);
}

static jbyteArray garmin_glow(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    return answer(env, request, solstone_garmin_glow);
}

static jbyteArray garmin_rest(JNIEnv *env, jobject self, jbyteArray clip) {
    (void)self;
    return answer(env, clip, solstone_garmin_rest);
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
        {"nativeClassifyFolderDir", "([B)I", (void *)jni_classify_folder_dir},
        {"nativeDetectFolderPackages", "([B)[B", (void *)jni_detect_folder_packages},
        {"nativeNoticeDispatch", "([B)[B", (void *)notice_dispatch},
        {"nativeGarminGlow", "([B)[B", (void *)garmin_glow},
        {"nativeGarminRest", "([B)[B", (void *)garmin_rest},
        {"recognize", "(I[B)I", (void *)recognize},
        {"nativeSpl2Invite", "([B)[B", (void *)jni_spl2_invite},
        {"nativeSpl2Compare", "([B)[B", (void *)jni_spl2_compare},
        {"nativeSpl2Enroll", "([BLapp/solstone/core/rust/KeyedSave;)I", (void *)jni_spl2_enroll},
        {"nativeSpl2Open", "(Lapp/solstone/core/rust/KeyedGuard;)J", (void *)jni_spl2_open},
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
