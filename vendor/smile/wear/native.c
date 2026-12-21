// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
#include <jni.h>

#include "smile.h"
#define JNI(name) JNIEXPORT Java_org_solpbc_smile_Player_##name
#define PLAYER ((Smile*)(intptr_t)handle)

jlong JNI(open)(JNIEnv* env, jclass cls, jbyteArray xml, jint mode, jint color) {
  if (!xml) return 0;
  jsize n = (*env)->GetArrayLength(env, xml);
  jbyte* p = (*env)->GetByteArrayElements(env, xml, NULL);
  if (!p) return 0;
  Smile* s = smile_open_with((const uint8_t*)p, n, mode, color);
  (*env)->ReleaseByteArrayElements(env, xml, p, JNI_ABORT);
  return (intptr_t)s;
}
jstring JNI(error)(JNIEnv* env, jclass cls, jlong handle) {
  return (*env)->NewStringUTF(env, smile_error(PLAYER));
}
void JNI(release)(JNIEnv* env, jclass cls, jlong handle) {
  smile_close(PLAYER);
}
void JNI(reset)(JNIEnv* env, jclass cls, jlong handle) { smile_reset(PLAYER); }
jint JNI(queue)(JNIEnv* env, jclass cls, jlong handle, jlong at, jstring id,
                jint kind, jfloat v) {
  if (!id) return smile_queue(PLAYER, at, NULL, kind, v);
  const char* s = (*env)->GetStringUTFChars(env, id, NULL);
  if (!s) return -2;
  int result = smile_queue(PLAYER, at, s, kind, v);
  (*env)->ReleaseStringUTFChars(env, id, s);
  return result;
}
jobject JNI(span)(JNIEnv* env, jclass cls, jlong handle, jint index) {
  uint32_t n;
  const float* p = smile_span(PLAYER, index, &n);
  return p ? (*env)->NewDirectByteBuffer(env, (void*)p, n * sizeof(float))
           : NULL;
}
jobject JNI(info)(JNIEnv* env, jclass cls, jlong handle, jint field) {
  uint32_t n;
  const uint8_t* p = smile_info(PLAYER, field, &n);
  return p ? (*env)->NewDirectByteBuffer(env, (void*)p, n) : NULL;
}
jobject JNI(text)(JNIEnv* env, jclass cls, jlong handle, jint index) {
  uint32_t n;
  const uint8_t* p = smile_text(PLAYER, index, &n);
  return p ? (*env)->NewDirectByteBuffer(env, (void*)p, n) : NULL;
}
jobject JNI(pixels)(JNIEnv* env, jclass cls, jlong handle, jint index) {
  uint32_t n;
  const uint8_t* p = smile_pixels(PLAYER, index, &n);
  return p ? (*env)->NewDirectByteBuffer(env, (void*)p, n) : NULL;
}
jlong JNI(sample)(JNIEnv* env, jclass cls, jlong handle, jlong ms, jfloat w,
                  jfloat h) {
  return smile_draw(PLAYER, ms, w, h);
}

jint JNI(setLabel)(JNIEnv* env, jclass cls, jlong handle, jstring id, jbyteArray value) {
  const char* name = (*env)->GetStringUTFChars(env, id, NULL);
  if (!name) return -2;
  jsize n = (*env)->GetArrayLength(env, value);
  jbyte* data = (*env)->GetByteArrayElements(env, value, NULL);
  int i = smile_set_text(PLAYER, name, (const uint8_t*)data, n);
  if (data) (*env)->ReleaseByteArrayElements(env, value, data, JNI_ABORT);
  (*env)->ReleaseStringUTFChars(env, id, name);
  return i;
}
