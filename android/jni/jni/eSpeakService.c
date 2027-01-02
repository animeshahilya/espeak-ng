/*
 * Copyright (C) 2012-2017 Reece H. Dunn
 * Copyright (C) 2011 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * This file contains the JNI bindings to eSpeak used by SpeechSynthesis.java.
 *
 * Android Version: 8.0 (Oreo)
 * API Version:     26
 *
 * Threading invariant: every espeak_Synth/Synchronize pair runs to completion
 * on its calling thread (single-flight). events->user_data is the caller's
 * local ref, so it must never outlive nativeSynthesize; keep it that way --
 * going async would require promoting it to a global ref.
 */

#include <stdio.h>
#include <unistd.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>

#ifdef HAVE_BARQ
#include "barq.h"
#endif
#include <espeak-ng/speak_lib.h>
#include <sonic.h>
#include <zstd.h>
#include <Log.h>

#include "japanese.h"
#include "piperPhonemizer.h"

#define BUFFER_SIZE_IN_MILLISECONDS 80

/* Converts a Java jstring (UTF-16) to wchar_t* (UTF-32).
 *
 * Direct UTF-16 decoding handles surrogate pairs properly and avoids
 * double-conversion via Modified UTF-8 or out-of-bounds pointer reads
 * on malformed or truncated byte sequences.
 */
//@{

static wchar_t *unicode_string(JNIEnv *env, jstring str)
{
  if (str == NULL) return NULL;

  const jsize len = (*env)->GetStringLength(env, str);
  const jchar *chars = (*env)->GetStringChars(env, str, NULL);
  if (chars == NULL) return NULL;

  if ((size_t)len + 1 > SIZE_MAX / sizeof(wchar_t)) {
    (*env)->ReleaseStringChars(env, str, chars);
    return NULL;
  }
  wchar_t *utf32 = (wchar_t *)malloc(((size_t)len + 1) * sizeof(wchar_t));
  if (utf32 == NULL) {
    (*env)->ReleaseStringChars(env, str, chars);
    return NULL;
  }

  jsize src = 0;
  size_t dst = 0;
  while (src < len) {
    jchar c = chars[src++];
    if (c >= 0xD800 && c <= 0xDBFF && src < len) {
      jchar low = chars[src];
      if (low >= 0xDC00 && low <= 0xDFFF) {
        src++;
        utf32[dst++] = (wchar_t)(((c - 0xD800) << 10) + (low - 0xDC00) + 0x10000);
        continue;
      }
    }
    utf32[dst++] = (wchar_t)c;
  }
  utf32[dst] = 0;

  (*env)->ReleaseStringChars(env, str, chars);
  return utf32;
}

/* Helper to free unicode_string result */
static void free_unicode_string(wchar_t *str)
{
  if (str) free(str);
}

/* Converts a Java jstring (UTF-16) to standard RFC 3629 UTF-8 char*.
 *
 * Unlike JNI's GetStringUTFChars, which produces Modified UTF-8 (encoding
 * supplementary code points U+10000+ as pairs of 3-byte surrogate sequences,
 * and \0 as 0xC0 0x80), this produces standard UTF-8 with true 4-byte
 * sequences for astral plane code points, exactly as expected by eSpeak's utf8_in.
 * Releases the pinned jchar buffer immediately upon transcoding.
 */
static char *utf16_to_utf8_buf(JNIEnv *env, jstring str, char *stack_buf, size_t stack_cap,
                               size_t *out_len, int *out_allocated)
{
  if (out_len) *out_len = 0;
  if (out_allocated) *out_allocated = 0;
  if (str == NULL) return NULL;

  const jsize len = (*env)->GetStringLength(env, str);
  const jchar *chars = (*env)->GetStringChars(env, str, NULL);
  if (chars == NULL) return NULL;
  /* At most 3 bytes per UTF-16 unit: reject lengths whose byte count could
   * wrap size_t on 32-bit (the lite build) instead of under-allocating. */
  if ((size_t)len > (SIZE_MAX - 1) / 3) {
    (*env)->ReleaseStringChars(env, str, chars);
    return NULL;
  }

  char *utf8;
  int allocated = 0;
  const size_t max_bytes = (size_t)len * 3 + 1;
  if (stack_buf != NULL && max_bytes <= stack_cap) {
    /* Single pass into the caller's stack buffer: avoids a second scan and malloc/free. */
    utf8 = stack_buf;
  } else {
    // First pass: compute exact standard UTF-8 byte count
    size_t utf8_len = 0;
    for (jsize i = 0; i < len; i++) {
      jchar c = chars[i];
      if (c < 0x80) {
        utf8_len += 1;
      } else if (c < 0x800) {
        utf8_len += 2;
      } else if (c >= 0xD800 && c <= 0xDBFF && (i + 1) < len &&
                 chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
        utf8_len += 4;
        i++;
      } else {
        utf8_len += 3;
      }
    }

    utf8 = (char *)malloc(utf8_len + 1);
    if (utf8 == NULL) {
      (*env)->ReleaseStringChars(env, str, chars);
      return NULL;
    }
    allocated = 1;
  }

  // Encode standard UTF-8
  size_t dst = 0;
  for (jsize i = 0; i < len; i++) {
    jchar c = chars[i];
    if (c < 0x80) {
      utf8[dst++] = (char)c;
    } else if (c < 0x800) {
      utf8[dst++] = (char)(0xC0 | (c >> 6));
      utf8[dst++] = (char)(0x80 | (c & 0x3F));
    } else if (c >= 0xD800 && c <= 0xDBFF && (i + 1) < len &&
               chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
      uint32_t cp = (((uint32_t)(c - 0xD800) << 10) | (chars[i + 1] - 0xDC00)) + 0x10000;
      i++;
      utf8[dst++] = (char)(0xF0 | (cp >> 18));
      utf8[dst++] = (char)(0x80 | ((cp >> 12) & 0x3F));
      utf8[dst++] = (char)(0x80 | ((cp >> 6) & 0x3F));
      utf8[dst++] = (char)(0x80 | (cp & 0x3F));
    } else {
      utf8[dst++] = (char)(0xE0 | (c >> 12));
      utf8[dst++] = (char)(0x80 | ((c >> 6) & 0x3F));
      utf8[dst++] = (char)(0x80 | (c & 0x3F));
    }
  }
  utf8[dst] = '\0';

  (*env)->ReleaseStringChars(env, str, chars);
  if (out_len) *out_len = dst;
  if (out_allocated) *out_allocated = allocated;
  return utf8;
}

static char *utf16_to_utf8(JNIEnv *env, jstring str, size_t *out_len)
{
  return utf16_to_utf8_buf(env, str, NULL, 0, out_len, NULL);
}

//@}

#define LOG_TAG "eSpeakService"
/* LOGV on every JNI entry used to ship in release builds (logcat spam plus
 * formatting cost on the synthesis path). NDEBUG is set for release CMake
 * configs, so verbose logging follows the build type automatically. */
#ifndef NDEBUG
#define DEBUG true
#else
#define DEBUG false
#endif

enum synthesis_result {
  SYNTH_CONTINUE = 0,
  SYNTH_ABORT = 1
};

static JavaVM *jvm = NULL;
static jmethodID METHOD_nativeSynthCallback;
static jmethodID METHOD_nativeSynthWordCallback;

/* Audio frames handed to the Java layer so far for the current request.
 * Reset by nativeSynthesize before each espeak_Synth call. */
static _Atomic int frames_delivered = 0;

/* Generation counter: each nativeSynthesize call increments this.
 * The callback checks the generation it was started with; if nativeStop()
 * is called, it increments stop_generation, invalidating the running synthesis
 * and returning SYNTH_ABORT immediately.
 * This avoids the race where nativeStop() sets a boolean flag, then
 * a new nativeSynthesize() immediately clears it, leaving the old callback
 * still running without seeing the stop. */
static atomic_int stop_generation;
static atomic_int current_synthesis_generation;
/* Set when a Java callback throws and the callback aborts synthesis: the
 * synth thread then resets embedded parameter state (espeak_Cancel)
 * instead of leaking it into the next utterance. */
static atomic_int synth_aborted = 0;

/* The APK's assets: compiled dictionaries are read from espeak-dicts/ there
 * instead of being extracted (~30 MB for all languages). The Java object is
 * held by a global reference so the native pointer stays valid. */
static AAssetManager *s_assets = NULL;
static jobject s_assetRef = NULL;

static JNIEnv *getJniEnv() {
  JNIEnv *env = NULL;
  if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
    return env;
  }
  /* Not attached (shouldn't normally happen -- the callback runs on the
   * nativeSynthesize caller's thread -- but attach rather than crash). */
  if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK) {
    return NULL;
  }
  return env;
}

/* A pending Java exception plus further JNI calls is undefined behaviour, so
 * every upcall site bails out through here instead of pressing on. The error
 * log keeps the abort visible in logcat; synthesis failures from it surface
 * on the Java side as a truncated/completed request, never a crash. */
static int check_jni_exception(JNIEnv *env) {
  if ((*env)->ExceptionCheck(env)) {
    if (DEBUG) LOGE("Clearing pending Java exception in synth callback");
    (*env)->ExceptionClear(env);
    return 1;
  }
  return 0;
}

static char *readDictionaryAsset(const char *name, int *size);

/* espeak_ERROR -> JNI boolean, logging the three named failures under the
 * caller's espeak function name (NULL logs nothing). */
static jboolean result_to_jni(const char *fn, espeak_ERROR result) {
  switch (result) {
    case EE_OK:             return JNI_TRUE;
    case EE_INTERNAL_ERROR: if (fn) LOGE("%s: internal error.", fn); break;
    case EE_BUFFER_FULL:    if (fn) LOGE("%s: buffer full.", fn); break;
    case EE_NOT_FOUND:      if (fn) LOGE("%s: not found.", fn); break;
  }
  return JNI_FALSE;
}

/* Installs the APK-assets dictionary reader once (nativeCreate calls this
 * on both its already-initialized and its fresh path). */
static void install_dictionary_reader(JNIEnv *env, jobject assets) {
  if (assets == NULL || s_assets != NULL) return;
  jobject ref = (*env)->NewGlobalRef(env, assets);
  if (ref != NULL) {
    s_assetRef = ref;
    s_assets = AAssetManager_fromJava(env, ref);
    espeak_SetDictionaryReader(readDictionaryAsset);
  }
}

/* Callback from espeak.  Should call back to the TTS API */
static int SynthCallback(short *audioData, int numSamples,
                         espeak_EVENT *events) {
  JNIEnv *env = getJniEnv();
  if (env == NULL || events == NULL || events->user_data == NULL) {
    return SYNTH_ABORT;
  }
  if ((*env)->EnsureLocalCapacity(env, 16) != 0) {
    return SYNTH_ABORT;
  }
  jobject object = (jobject)events->user_data;
  if (METHOD_nativeSynthCallback == NULL) return SYNTH_ABORT;

  /* If an abort was requested (stop_generation bumped), notify Java and return SYNTH_ABORT
   * to immediately halt synthesis in libespeak-ng. */
  if (atomic_load(&stop_generation) != atomic_load(&current_synthesis_generation)) {
    (*env)->CallVoidMethod(env, object, METHOD_nativeSynthCallback, NULL);
    if (check_jni_exception(env)) { atomic_store(&synth_aborted, 1);
      return SYNTH_ABORT;
    }
    return SYNTH_ABORT;
  }

  /* espeak marks the end of the request with a NULL buffer, not with a zero
   * sample count -- an empty buffer can legitimately occur mid-stream.
   * Notify Java of completion and return SYNTH_CONTINUE (0) so espeak_Synth
   * completes cleanly with EE_OK. */
  if (audioData == NULL) {
    (*env)->CallVoidMethod(env, object, METHOD_nativeSynthCallback, NULL);
    if (check_jni_exception(env)) { atomic_store(&synth_aborted, 1);
      return SYNTH_ABORT;
    }
    return SYNTH_CONTINUE;
  }

  for (espeak_EVENT *event = events;
       event->type != espeakEVENT_LIST_TERMINATED; ++event) {
    if (event->type != espeakEVENT_WORD)
      continue;

    /* event->sample is an absolute frame index within the request, but it is
     * recorded inside WavegenFill2() before libsonic compresses the buffer, so
     * at sonic-accelerated rates (wpm above espeakRATE_MAXIMUM) it can point
     * past the audio actually produced.  Clamping to the current buffer keeps
     * it exact while sonic is idle and bounded by one buffer when it is not. */
    const int delivered = atomic_load(&frames_delivered);
    int marker = event->sample;
    if (marker < delivered)
      marker = delivered;
    else if (marker > delivered + numSamples)
      marker = delivered + numSamples;

    if (METHOD_nativeSynthWordCallback == NULL) continue;
    (*env)->CallVoidMethod(env, object, METHOD_nativeSynthWordCallback,
                           (jint) event->text_position, (jint) event->length,
                           (jint) marker);
    if (check_jni_exception(env)) { atomic_store(&synth_aborted, 1);
      return SYNTH_ABORT;
    }
  }

  if (numSamples > 0) {
    jbyteArray arrayAudioData = (*env)->NewByteArray(env, numSamples * 2);
    if (arrayAudioData == NULL) {
      return SYNTH_ABORT;
    }
    (*env)->SetByteArrayRegion(env, arrayAudioData, 0, (numSamples * 2), (jbyte *) audioData);
    if (check_jni_exception(env)) { atomic_store(&synth_aborted, 1);
      (*env)->DeleteLocalRef(env, arrayAudioData);
      return SYNTH_ABORT;
    }
    (*env)->CallVoidMethod(env, object, METHOD_nativeSynthCallback, arrayAudioData);
    /* The callback runs many times per request without returning to Java, so
     * the local reference has to be released here or the table overflows. */
    (*env)->DeleteLocalRef(env, arrayAudioData);
    if (check_jni_exception(env)) { atomic_store(&synth_aborted, 1);
      return SYNTH_ABORT;
    }
    atomic_fetch_add(&frames_delivered, numSamples);
  }

  return SYNTH_CONTINUE;
}

#ifdef __cplusplus
extern "C" {
#endif /* __cplusplus */

JNIEXPORT jint
JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  jvm = vm;
  JNIEnv *env;

  if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
    LOGE("Failed to get the environment using GetEnv()");
    return -1;
  }

  return JNI_VERSION_1_6;
}

JNIEXPORT void
JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
  // Cleanup global references if any
  METHOD_nativeSynthCallback = NULL;
  METHOD_nativeSynthWordCallback = NULL;
  JNIEnv *env = NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK && env != NULL) {
    if (s_assetRef != NULL) {
      (*env)->DeleteGlobalRef(env, s_assetRef);
    }
  }
  s_assetRef = NULL;
  s_assets = NULL;
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeClassInit(
    JNIEnv* env, jclass clazz) {
  if (DEBUG) LOGV("%s", __FUNCTION__);
  jmethodID synth = (*env)->GetMethodID(env, clazz, "nativeSynthCallback", "([B)V");
  if (synth == NULL || check_jni_exception(env)) {
    LOGE("nativeClassInit: GetMethodID failed (callback methods not found)");
    return JNI_FALSE;
  }
  jmethodID word = (*env)->GetMethodID(env, clazz, "nativeSynthWordCallback", "(III)V");
  if (word == NULL || check_jni_exception(env)) {
    LOGE("nativeClassInit: GetMethodID failed (callback methods not found)");
    return JNI_FALSE;
  }
  // Published together: SynthCallback never calls through a half-set pair.
  METHOD_nativeSynthCallback = synth;
  METHOD_nativeSynthWordCallback = word;

  return JNI_TRUE;
}

static atomic_int s_sampleRate = 0;

/* Reads a zstd-compressed asset (stored uncompressed in the APK, so the
 * buffer is mapped, not copied) into a malloc'd buffer the caller frees.
 * Everything the build packs goes through here: the dictionaries
 * (espeak-dicts/<name>_dict.zst) and the text data (data/<path>.zst). */
static char *unpackAsset(AAssetManager *assets, const char *path, size_t *size) {
  AAsset *asset = AAssetManager_open(assets, path, AASSET_MODE_BUFFER);
  if (asset == NULL) return NULL;
  const void *packed = AAsset_getBuffer(asset);
  const off_t assetLen = AAsset_getLength(asset);
  if (packed == NULL || assetLen <= 0) {
    AAsset_close(asset);
    return NULL;
  }
  const size_t packedSize = (size_t)assetLen;
  const unsigned long long length = ZSTD_getFrameContentSize(packed, packedSize);
  char *data = NULL;
  if (length > 0 && length <= 0x7fffffff) { /* also rules out ZSTD_CONTENTSIZE_* */
    data = malloc((size_t)length);
    if (data != NULL && ZSTD_decompress(data, (size_t)length, packed, packedSize) != length) {
      free(data);
      data = NULL;
    }
  }
  AAsset_close(asset);
  if (data != NULL) *size = (size_t)length;
  return data;
}

static char *unpackAssetWithDict(AAssetManager *assets, const char *path,
                                 const void *dict, size_t dictSize, size_t *size) {
  AAsset *asset = AAssetManager_open(assets, path, AASSET_MODE_BUFFER);
  if (asset == NULL) return NULL;
  const void *packed = AAsset_getBuffer(asset);
  const off_t assetLen = AAsset_getLength(asset);
  if (packed == NULL || assetLen <= 0) {
    AAsset_close(asset);
    return NULL;
  }
  const size_t packedSize = (size_t)assetLen;
  const unsigned long long length = ZSTD_getFrameContentSize(packed, packedSize);
  char *data = NULL;
  if (length > 0 && length <= 0x7fffffff) {
    data = malloc((size_t)length);
    if (data != NULL) {
      ZSTD_DCtx *dctx = ZSTD_createDCtx();
      size_t got = dctx
          ? ZSTD_decompress_usingDict(dctx, data, (size_t)length, packed, packedSize, dict, dictSize)
          : (size_t)-1;
      if (dctx) ZSTD_freeDCtx(dctx);
      if (ZSTD_isError(got) || got != length) {
        free(data);
        data = NULL;
      }
    }
  }
  AAsset_close(asset);
  if (data != NULL) *size = (size_t)length;
  return data;
}

static char *readDictionaryAsset(const char *name, int *size) {
  if (s_assets == NULL || name == NULL) return NULL;
  char path[96];
  if (snprintf(path, sizeof(path), "espeak-dicts/%s_dict.zst", name) >= (int)sizeof(path)) return NULL;
  size_t length = 0;
  char *data = unpackAsset(s_assets, path, &length);
  if (data != NULL) {
    *size = (int)length;
    return data;
  }
  /* *-better_dict may be stored as a zstd raw-content patch against <base>_dict. */
  const size_t nlen = strlen(name);
  static const char BETTER[] = "-better";
  const size_t blen = sizeof(BETTER) - 1;
  if (nlen <= blen || strcmp(name + nlen - blen, BETTER) != 0) return NULL;
  char base[64];
  const size_t baseLen = nlen - blen;
  if (baseLen >= sizeof(base)) return NULL;
  memcpy(base, name, baseLen);
  base[baseLen] = '\0';
  char basePath[96], patchPath[96];
  if (snprintf(basePath, sizeof(basePath), "espeak-dicts/%s_dict.zst", base) >= (int)sizeof(basePath)) return NULL;
  if (snprintf(patchPath, sizeof(patchPath), "espeak-dicts/%s_dict.zpatch", name) >= (int)sizeof(patchPath)) return NULL;
  size_t dictSize = 0;
  char *dict = unpackAsset(s_assets, basePath, &dictSize);
  if (dict == NULL) return NULL;
  data = unpackAssetWithDict(s_assets, patchPath, dict, dictSize, &length);
  free(dict);
  if (data != NULL) *size = (int)length;
  return data;
}

JNIEXPORT jbyteArray
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeUnpackAsset(
    JNIEnv *env, jclass clazz, jobject assets, jstring path) {
  AAssetManager *manager = assets ? AAssetManager_fromJava(env, assets) : NULL;
  const char *c_path = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
  if (manager == NULL) {
    if (c_path != NULL) (*env)->ReleaseStringUTFChars(env, path, c_path);
    return NULL;
  }
  if (c_path == NULL) return NULL; /* no path, or OOM with exception pending */
  size_t length = 0;
  char *data = unpackAsset(manager, c_path, &length);
  (*env)->ReleaseStringUTFChars(env, path, c_path);
  if (data == NULL) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)length);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)length, (const jbyte *)data);
    if (check_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, out);
      out = NULL;
    }
  }
  free(data);
  return out;
}

#ifdef HAVE_BARQ
JNIEXPORT jlong
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeBarqOpen(
    JNIEnv *env, jclass clazz, jstring path) {
  const char *c_path = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
  if (c_path == NULL) return 0;
  void *barq = barq_open(c_path);
  (*env)->ReleaseStringUTFChars(env, path, c_path);
  return (jlong)(intptr_t)barq;
}

JNIEXPORT jbyteArray
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeBarqMark(
    JNIEnv *env, jclass clazz, jlong barq, jbyteArray text) {
  if (barq == 0 || text == NULL) return NULL;
  const jsize length = (*env)->GetArrayLength(env, text);
  jbyte *bytes = (*env)->GetByteArrayElements(env, text, NULL);
  if (bytes == NULL) return NULL;
  size_t marked_length = 0;
  char *marked = barq_mark((void *)(intptr_t)barq, (const char *)bytes, (size_t)length, &marked_length);
  (*env)->ReleaseByteArrayElements(env, text, bytes, JNI_ABORT);
  if (marked == NULL) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)marked_length);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)marked_length, (const jbyte *)marked);
  }
  barq_free(marked);
  return out;
}

JNIEXPORT void
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeBarqClose(
    JNIEnv *env, jclass clazz, jlong barq) {
  barq_close((void *)(intptr_t)barq);
}
#endif

JNIEXPORT jint
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeCreate(
    JNIEnv *env, jobject object, jstring path, jobject assets) {
  if (DEBUG) LOGV("%s [env=%p, object=%p]", __FUNCTION__, env, object);

  const int cachedRate = atomic_load(&s_sampleRate);
  if (cachedRate > 0) {
    if (DEBUG) LOGV("Already initialized with sample rate %d", cachedRate);
    /* A second create with assets still installs the dictionary reader. */
    install_dictionary_reader(env, assets);
    return cachedRate;
  }

  const char *c_path = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
  if (path != NULL && c_path == NULL) return 0; // JNI OOM: exception pending

  if (DEBUG) LOGV("Initializing with path %s", c_path ? c_path : "(null)");
  install_dictionary_reader(env, assets);
  const int rate = espeak_Initialize(AUDIO_OUTPUT_SYNCHRONOUS, BUFFER_SIZE_IN_MILLISECONDS, c_path, 0);

  if (c_path) (*env)->ReleaseStringUTFChars(env, path, c_path);
  if (rate > 0) {
    atomic_store(&s_sampleRate, rate);
    return rate;
  }

  /* JNI contract: strictly positive sample rate on success, 0 on failure.
   * espeak_Initialize reports failure as -1 (EE_INTERNAL_ERROR); never leak
   * that through, Java treats any value <= 0 as "not initialized". */
  if (DEBUG) LOGV("espeak_Initialize failed with rate %d", rate);
  return 0;
}

JNIEXPORT jobjectArray
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeGetAvailableVoices(
    JNIEnv *env, jobject object) {
  if (DEBUG) LOGV("%s", __FUNCTION__);

  const espeak_VOICE **voices = espeak_ListVoices(NULL);
  if (voices == NULL) return NULL;

  int count;

  // First, count the number of voices returned.
  for (count = 0; voices[count] != NULL; count++);

  // Next, create a Java String array.
  jclass stringClass = (*env)->FindClass(env, "java/lang/String");
  if (stringClass == NULL) return NULL;
  jobjectArray voicesArray = (jobjectArray) (*env)->NewObjectArray(
      env, count * 4, stringClass, NULL);
  (*env)->DeleteLocalRef(env, stringClass);
  if (voicesArray == NULL) return NULL;

  const espeak_VOICE *v;
  char gender_buf[12];
  char age_buf[12];

  // Finally, populate the array. A NULL entry is legal (Java skips it), so
  // OOM on one string doesn't poison the whole voice list. Each NewStringUTF
  // is checked for a pending exception right away, before any further JNI
  // call touches it - calling SetObjectArrayElement (or another
  // NewStringUTF) while an exception is pending is undefined behavior per
  // the JNI spec, even though the value being stored would be NULL.
  for (int i = 0, voicesIndex = 0; (v = voices[i]) != NULL; i++) {
    const char *lang_name = (v->languages != NULL && v->languages[0] != '\0') ? v->languages + 1 : "";
    const char *identifier = (v->identifier != NULL) ? v->identifier : "";
    snprintf(gender_buf, sizeof(gender_buf), "%d", v->gender);
    snprintf(age_buf, sizeof(age_buf), "%d", v->age);

    const char *fields[4] = {lang_name, identifier, gender_buf, age_buf};
    for (int f = 0; f < 4; f++) {
      jstring value = (*env)->NewStringUTF(env, fields[f]);
      if (check_jni_exception(env)) return NULL;
      (*env)->SetObjectArrayElement(env, voicesArray, voicesIndex++, value);
      if (check_jni_exception(env)) {
        if (value != NULL) (*env)->DeleteLocalRef(env, value);
        return NULL;
      }
      if (value != NULL) (*env)->DeleteLocalRef(env, value);
    }
  }

  return voicesArray;
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSetVoiceByName(
    JNIEnv *env, jobject object, jstring name) {
  const char *c_name = name ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
  if (c_name == NULL) return JNI_FALSE; /* no name, or OOM with an exception pending */

  if (DEBUG) LOGV("%s(name=%s)", __FUNCTION__, c_name);

  const espeak_ERROR result = espeak_SetVoiceByName(c_name);

  if (c_name) (*env)->ReleaseStringUTFChars(env, name, c_name);

  return result_to_jni("espeak_SetVoiceByName", result);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSetVoiceByProperties(
    JNIEnv *env, jobject object, jstring language, jint gender, jint age) {
  const char *c_language = language ? (*env)->GetStringUTFChars(env, language, NULL) : NULL;

  if (DEBUG) LOGV("%s(language=%s, gender=%d, age=%d)", __FUNCTION__, c_language ? c_language : "(null)", gender, age);

  espeak_VOICE voice_select;
  memset(&voice_select, 0, sizeof(espeak_VOICE));
  voice_select.languages = c_language;
  voice_select.gender = (int) gender;
  voice_select.age = (int) age;

  const espeak_ERROR result = espeak_SetVoiceByProperties(&voice_select);

  if (c_language) (*env)->ReleaseStringUTFChars(env, language, c_language);

  return result_to_jni("espeak_SetVoiceByProperties", result);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSetParameter(
    JNIEnv *env, jobject object, jint parameter, jint value) {
  if (DEBUG) LOGV("%s(parameter=%d, value=%d)", __FUNCTION__, parameter, value);
  const espeak_ERROR result = espeak_SetParameter((espeak_PARAMETER)parameter, (int)value, 0);

  return result_to_jni("espeak_SetParameter", result);
}

JNIEXPORT jint
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeGetParameter(
    JNIEnv *env, jobject object, jint parameter, jint current) {
  if (DEBUG) LOGV("%s(parameter=%d, pitch=%d)", __FUNCTION__, parameter, current);
  return espeak_GetParameter((espeak_PARAMETER)parameter, (int)current);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSetPunctuationCharacters(
    JNIEnv *env, jobject object, jstring characters) {
  if (DEBUG) LOGV("%s)", __FUNCTION__);
  if (characters == NULL) return JNI_FALSE;

  wchar_t *list = unicode_string(env, characters);
  if (list == NULL && characters != NULL) {
    return JNI_FALSE;
  }
  const espeak_ERROR result = espeak_SetPunctuationList(list);
  free_unicode_string(list);
  return result_to_jni("espeak_SetPunctuationList", result);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSetScriptLanguage(
    JNIEnv *env, jobject object, jstring script, jstring language) {
  if (DEBUG) LOGV("%s", __FUNCTION__);
  const char *c_script = script ? (*env)->GetStringUTFChars(env, script, NULL) : NULL;
  if (script != NULL && c_script == NULL) {
    (*env)->ExceptionClear(env);
    return JNI_FALSE;
  }
  const char *c_language = language ? (*env)->GetStringUTFChars(env, language, NULL) : NULL;
  if (language != NULL && c_language == NULL) {
    if (c_script) (*env)->ReleaseStringUTFChars(env, script, c_script);
    (*env)->ExceptionClear(env);
    return JNI_FALSE;
  }
  const espeak_ERROR result = espeak_SetScriptLanguage(c_script, c_language);
  if (c_script) (*env)->ReleaseStringUTFChars(env, script, c_script);
  if (c_language) (*env)->ReleaseStringUTFChars(env, language, c_language);
  return result_to_jni(NULL, result);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSynthesize(
    JNIEnv *env, jobject object, jstring text, jboolean isSsml) {
  if (DEBUG) LOGV("%s", __FUNCTION__);
  /* Transcode Java UTF-16 directly into standard UTF-8. Unlike GetStringUTFChars
   * (which returns Modified UTF-8, splitting astral plane characters U+10000+
   * into surrogate pairs), utf16_to_utf8 encodes true 4-byte UTF-8 sequences
   * and unpins the Java string characters immediately before the synchronous
   * espeak_Synth call runs. A null jstring synthesizes as empty. */
  char stack_text[3073];
  int text_allocated = 0;
  char *c_text = NULL;
  size_t c_length = 0;
  if (text != NULL) {
    c_text = utf16_to_utf8_buf(env, text, stack_text, sizeof(stack_text), &c_length, &text_allocated);
    if (c_text == NULL) {
      return JNI_FALSE;
    }
  }
  unsigned int unique_identifier;

  espeak_SetSynthCallback(SynthCallback);
  atomic_store(&frames_delivered, 0);
  atomic_store(&synth_aborted, 0);
  int current_generation = atomic_fetch_add(&stop_generation, 1) + 1;
  atomic_store(&current_synthesis_generation, current_generation);
  const char *synth_input = c_text ? c_text : "";
  /* espeakPHONEMES is safe for non-SSML text: it only makes espeak recognize
   * the [[ ]] Kirshenbaum-phoneme escape when that literal sequence appears,
   * which is exactly why the Java layer (TtsService.sanitizeText's "NVDA
   * eSpeak driver fix") splits any incidental "[[" in ordinary text into
   * "[ [" first - needed so UserDictionary phoneme-override entries (built
   * as "[[ ... ]]") actually take effect instead of being read as literal
   * bracket characters.
   *
   * Gated on !isSsml, though, because that Java-side escaping - and
   * sanitizeForWatchdog's bracket handling - both explicitly skip SSML text
   * ("bracket runs are left intact, so SSML markup is never mangled", by
   * TtsService's own doc comment): an SSML <speak> body whose text content
   * legitimately contains a literal "[[" was previously spoken as-is, and
   * unconditionally enabling this flag here would make espeak reinterpret
   * that text as entering phoneme mode with no closing "]]" ever escaped
   * for it, corrupting the rest of the utterance. UserDictionary phoneme
   * injection only ever runs on the non-SSML path (TtsService gates
   * applyRules/applyCharacterRule on !isSsml too), so SSML callers never
   * needed this flag on in the first place. */
  const espeak_ERROR result = espeak_Synth(synth_input, (size_t)c_length, 0,  // position
               POS_CHARACTER, 0, // end position (0 means no end position)
               isSsml ? espeakCHARS_UTF8 | espeakSSML                // UTF-8 encoded SSML
                      : espeakCHARS_UTF8 | espeakPHONEMES,           // UTF-8 encoded text
               &unique_identifier, object);
  espeak_Synchronize();

  if (text_allocated) free(c_text);

  const int stopped =
      atomic_load(&stop_generation) != atomic_load(&current_synthesis_generation);
  if (!stopped && atomic_load(&synth_aborted)) {
    /* A Java callback threw and aborted the synthesis: reset any embedded
     * parameter state (e.g. an SSML <prosody>) on this thread, as after a
     * stop, so it cannot leak into the next utterance. */
    espeak_Cancel();
  }
  if (stopped) {
    /* Here rather than in nativeStop: espeak_Cancel() resets every speech
     * parameter (rate tables, the translator's intonation) from
     * saved_parameters, which raced the synthesis still running on this
     * thread when called from the framework's stop thread. On this thread
     * it restores parameters an aborted SSML <prosody> left behind. */
    espeak_Cancel();
  }

  if (result == EE_OK) {
    return JNI_TRUE;
  }

  if (stopped) {
    if (DEBUG) LOGV("espeak_Synth: stopped early");
    return JNI_TRUE;
  }

  return result_to_jni("espeak_Synth", result);
}

JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeStop(
    JNIEnv *env, jobject object) {
  if (DEBUG) LOGV("%s", __FUNCTION__);
  /* The synthesis callback sees the new generation and aborts; espeak_Cancel()
   * cannot interrupt a synchronous synthesis (see nativeSynthesize). */
  atomic_fetch_add(&stop_generation, 1);

  return JNI_TRUE;
}

JNIEXPORT void
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeTerminate(
    JNIEnv *env, jobject object) {
  if (DEBUG) LOGV("%s", __FUNCTION__);
  espeak_Terminate();
  espeak_SetDictionaryReader(NULL);
  if (s_assetRef != NULL) {
    (*env)->DeleteGlobalRef(env, s_assetRef);
    s_assetRef = NULL;
  }
  s_assets = NULL;
  atomic_store(&s_sampleRate, 0);
}

/* Piper support: this fork's eSpeak NG as the phonemizer for Piper neural
 * voices (see piperPhonemizer.h). Called under SpeechSynthesis.sSynthLock
 * like every other espeak_* entry point; it changes the active voice, which
 * the Java side accounts for by invalidating its voice memo. */
JNIEXPORT jstring
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativePhonemizeForPiper(
    JNIEnv *env, jobject object, jstring voice, jstring text, jint tie) {
  if (voice == NULL || text == NULL) return NULL;
  const char *c_voice = (*env)->GetStringUTFChars(env, voice, NULL);
  if (c_voice == NULL) return NULL; /* OOM: exception pending */
  char stack_text[3073];
  int text_allocated = 0;
  char *c_text = utf16_to_utf8_buf(env, text, stack_text, sizeof(stack_text), NULL, &text_allocated);
  if (c_text == NULL) {
    (*env)->ReleaseStringUTFChars(env, voice, c_voice);
    return NULL;
  }

  char *records = natural_phonemize(c_voice, c_text, (int)tie);
  if (records == NULL && DEBUG) LOGE("natural_phonemize failed for voice %s", c_voice);
  (*env)->ReleaseStringUTFChars(env, voice, c_voice);
  if (text_allocated) free(c_text);
  if (records == NULL) return NULL;

  /* Records are real UTF-8 (IPA is all BMP, separators are ASCII controls),
   * so NewStringUTF's modified-UTF-8 reading of it is exact. */
  jstring result = (*env)->NewStringUTF(env, records);
  free(records);
  return result;
}

/* Japanese as kana, for eSpeak to read (japanese.h). The dictionary's path is
 * ASCII; the text goes and comes back as real UTF-8 bytes,
 * since NewStringUTF cannot take a character beyond U+FFFF. */
JNIEXPORT jbyteArray
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeJapaneseKana(
    JNIEnv *env, jclass clazz, jstring dictionary, jstring text) {
  if (dictionary == NULL || text == NULL) return NULL;
  const char *path = (*env)->GetStringUTFChars(env, dictionary, NULL);
  if (path == NULL) return NULL;
  char *c_text = utf16_to_utf8(env, text, NULL);
  char *pieces = c_text != NULL ? japanese_kana(path, c_text) : NULL;
  (*env)->ReleaseStringUTFChars(env, dictionary, path);
  free(c_text);
  if (pieces == NULL) return NULL;
  const jsize length = (jsize)strlen(pieces);
  jbyteArray result = (*env)->NewByteArray(env, length);
  if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0, length, (const jbyte *)pieces);
  free(pieces);
  return result;
}

/* Speed/pitch change of already-synthesized PCM with libsonic - the same
 * library eSpeak uses above 450 wpm - for Piper speeds past what the model
 * can do itself, and for the pitch setting (a VITS model has no pitch knob).
 * One stream per chunk: a chunk played in pieces is fed piece by piece and
 * flushed only at its end. Flushing every piece padded each with silence
 * and restarted the waveform at the next: a click at every join. */
JNIEXPORT jlong
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSonicOpen(
    JNIEnv *env, jclass clazz, jint sampleRate, jfloat speed, jfloat pitch) {
  if (sampleRate <= 0 || !(speed > 0.0f) || !(pitch > 0.0f) || speed > 16.0f || pitch > 16.0f) return 0;
  sonicStream stream = sonicCreateStream(sampleRate, 1);
  if (stream == NULL) return 0;
  sonicSetSpeed(stream, speed);
  sonicSetPitch(stream, pitch);
  sonicSetQuality(stream, 0);
  return (jlong)(intptr_t)stream;
}

/* Feeds samples (may be null) and returns what the stream has ready - all of it when last. */
JNIEXPORT jshortArray
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSonicWrite(
    JNIEnv *env, jclass clazz, jlong handle, jshortArray samples, jboolean last) {
  sonicStream stream = (sonicStream)(intptr_t)handle;
  if (stream == NULL) return NULL;
  const jsize n = samples != NULL ? (*env)->GetArrayLength(env, samples) : 0;
  if (n > 0) {
    jshort *in = (*env)->GetShortArrayElements(env, samples, NULL);
    if (in == NULL) return NULL;
    const int ok = sonicWriteShortToStream(stream, in, n);
    (*env)->ReleaseShortArrayElements(env, samples, in, JNI_ABORT);
    if (!ok) return NULL;
  }
  if (last && !sonicFlushStream(stream)) return NULL;

  const int available = sonicSamplesAvailable(stream);
  jshortArray result = (*env)->NewShortArray(env, available > 0 ? available : 0);
  if (result == NULL || available <= 0) return result;
  short *out = (short *)malloc((size_t)available * sizeof(short));
  if (out == NULL) return NULL;
  const int got = sonicReadShortFromStream(stream, out, available);
  if (got != available) {
    free(out);
    return NULL;
  }
  (*env)->SetShortArrayRegion(env, result, 0, got, out);
  free(out);
  if (check_jni_exception(env)) {
    (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT void
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeSonicClose(
    JNIEnv *env, jclass clazz, jlong handle) {
  if (handle != 0) sonicDestroyStream((sonicStream)(intptr_t)handle);
}

#ifdef __cplusplus
}
#endif /* __cplusplus */
