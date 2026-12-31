/*
 * Copyright (C) 2026 animeshahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * Natural voices for the NVDA add-on, in the engine DLL: a thin ONNX Runtime
 * binding, the Piper phonemizer and libsonic, exported for ctypes.
 *
 * ONNX Runtime is loaded at run time (LoadLibrary + OrtGetApiBase) from the
 * path the add-on downloaded it to, so the DLL loads and eSpeak speaks without
 * it. Tensors are opaque handles: the driver makes inputs, runs a session and
 * reads outputs in place, so a voice's audio and Pocket's key/value cache never
 * pass through Python as numbers. Audio goes float -> libsonic (rate, pitch,
 * volume and the sample-rate change to eSpeak's player) -> 16-bit PCM.
 */

#include <windows.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <espeak-ng/speak_lib.h>
#include <onnxruntime_c_api.h>
#include <sonic.h>

#include "japanese.h"

#define NV_API __declspec(dllexport)

static const OrtApi *ort;
static OrtEnv *env;
static OrtAllocator *allocator;
static CRITICAL_SECTION run_lock;
static CRITICAL_SECTION open_lock;
static SRWLOCK phonemize_lock = SRWLOCK_INIT; /* its own: nv_stop() must not wait for a dictionary to load */
static int locks_ready; /* run_lock/open_lock initialised (before ort is published) */
#define MAX_RUNNING 16
static OrtRunOptions *running_list[MAX_RUNNING]; /* the runs nv_stop() terminates */
static int running_count;
static int speaking;          /* between nv_speaking(1) and nv_speaking(0) */
static int terminate_pending; /* a stop during that speech: its later runs stop at once too */

static void set_error(OrtStatus *status, char *err, int errlen)
{
	if (err != NULL && errlen > 0) {
		snprintf(err, (size_t)errlen, "%s",
			status && ort ? ort->GetErrorMessage(status) : "ONNX Runtime error");
	}
	if (status && ort) ort->ReleaseStatus(status);
}

#define TRY(call) do { OrtStatus *s_ = (call); if (s_) { set_error(s_, err, errlen); goto fail; } } while (0)

static SRWLOCK ort_load_lock = SRWLOCK_INIT;
static int nv_ort_load_locked(const wchar_t *path, char *err, int errlen);

/* Load onnxruntime.dll from path. 0 on success. Serialised: separate
 * Engine instances (synth switch, preload thread) must not race the
 * one-time load - double LoadLibrary leaks an OrtEnv and re-initialises
 * run_lock under a live run. */
NV_API int nv_ort_load(const wchar_t *path, char *err, int errlen)
{
	AcquireSRWLockExclusive(&ort_load_lock);
	int rc = nv_ort_load_locked(path, err, errlen);
	ReleaseSRWLockExclusive(&ort_load_lock);
	return rc;
}

static int nv_ort_load_locked(const wchar_t *path, char *err, int errlen)
{
	if (err != NULL && errlen > 0) err[0] = 0;
	if (ort != NULL) return 0;
	HMODULE dll = LoadLibraryExW(path, NULL, LOAD_WITH_ALTERED_SEARCH_PATH);
	if (dll == NULL) {
		if (err != NULL && errlen > 0)
			snprintf(err, (size_t)errlen, "cannot load ONNX Runtime (error %lu)", GetLastError());
		return -1;
	}
	typedef const OrtApiBase *(ORT_API_CALL *GetBase)(void);
	GetBase get = (GetBase)(void *)GetProcAddress(dll, "OrtGetApiBase");
	const OrtApiBase *base = get ? get() : NULL;
	const OrtApi *api = base ? base->GetApi(ORT_API_VERSION) : NULL;
	if (api == NULL) {
		if (err != NULL && errlen > 0)
			snprintf(err, (size_t)errlen, "this ONNX Runtime is too old (needs API %d)", ORT_API_VERSION);
		FreeLibrary(dll);
		return -1;
	}
	/* Build into locals and publish only on full success: publishing ort
	 * first let a concurrent caller enter nv_run with env still NULL (and
	 * run_lock uninitialised), and a failure path leaked the DLL and env. */
	OrtEnv *new_env = NULL;
	OrtAllocator *new_allocator = NULL;
	if (!locks_ready) {
		InitializeCriticalSection(&run_lock);
		InitializeCriticalSection(&open_lock);
		locks_ready = 1;
	}
	OrtStatus *s = api->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "espeakAdvanced", &new_env);
	if (s == NULL) s = api->GetAllocatorWithDefaultOptions(&new_allocator);
	if (s != NULL) {
		if (err != NULL && errlen > 0)
			snprintf(err, (size_t)errlen, "%s", api->GetErrorMessage(s));
		api->ReleaseStatus(s);
		if (new_env) api->ReleaseEnv(new_env);
		FreeLibrary(dll);
		return -1;
	}
	env = new_env;
	allocator = new_allocator;
	ort = api;
	return 0;
}

/*
 * Open a model. With optimized (a path), the graph optimized for this
 * machine is written there at the first open and loaded from there after:
 * loads are several times faster. fold_qdq folds INT8 weights into floats once
 * (Kitten; see PiperVoiceConfig.foldsWeights on Android).
 */
static void *nv_open_impl(const wchar_t *model, int threads, const wchar_t *optimized, int fold_qdq,
                     char *err, int errlen)
{
	OrtSessionOptions *o = NULL;
	OrtSession *session = NULL;
	wchar_t part[1024] = L"";
	if (ort == NULL) {
		snprintf(err, (size_t)errlen, "ONNX Runtime is not loaded");
		return NULL;
	}
	TRY(ort->CreateSessionOptions(&o));
	TRY(ort->SetIntraOpNumThreads(o, threads));
	TRY(ort->SetInterOpNumThreads(o, 1));
	TRY(ort->DisableMemPattern(o));
	/* Threads spin during a run but stop at its end, not after every run. */
	TRY(ort->AddSessionConfigEntry(o, "session.force_spinning_stop", "1"));
	const int have = optimized != NULL && GetFileAttributesW(optimized) != INVALID_FILE_ATTRIBUTES;
	if (have) {
		TRY(ort->SetSessionGraphOptimizationLevel(o, ORT_DISABLE_ALL));
		OrtStatus *s = ort->CreateSession(env, optimized, o, &session);
		if (s == NULL) goto done;
		ort->ReleaseStatus(s); /* stale or damaged: rebuild it */
		DeleteFileW(optimized);
	}
	TRY(ort->SetSessionGraphOptimizationLevel(o, ORT_ENABLE_ALL));
	if (fold_qdq) TRY(ort->AddSessionConfigEntry(o, "session.disable_quant_qdq", "1"));
	if (optimized != NULL) {
		TRY(ort->AddSessionConfigEntry(o, "session.save_model_format", "ORT"));
		/* Written under another name first: NVDA or Windows can end in the middle of it. */
		if (_snwprintf_s(part, 1024, _TRUNCATE, L"%s.part", optimized) < 0) part[0] = 0;
		TRY(ort->SetOptimizedModelFilePath(o, part[0] ? part : optimized));
	}
	OrtStatus *opened = ort->CreateSession(env, model, o, &session);
	if (opened != NULL && part[0]) { /* a full disk: the voice speaks all the same */
		ort->ReleaseStatus(opened);
		ort->ReleaseSessionOptions(o);
		DeleteFileW(part);
		return nv_open_impl(model, threads, NULL, fold_qdq, err, errlen);
	}
	TRY(opened);
	if (part[0] && !MoveFileExW(part, optimized, MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH))
		DeleteFileW(part); /* made again at the next load */
done:
	ort->ReleaseSessionOptions(o);
	return session;
fail:
	if (o) ort->ReleaseSessionOptions(o);
	if (part[0]) DeleteFileW(part);
	return NULL;
}

/* Serialised: two threads opening one voice could both write its optimised
 * file at once (torn file), or one could delete the file the other just
 * saved. Loads are already effectively serial from the driver. */
NV_API void *nv_open(const wchar_t *model, int threads, const wchar_t *optimized, int fold_qdq,
                     char *err, int errlen)
{
	if (ort == NULL || !locks_ready) {
		if (err != NULL && errlen > 0) snprintf(err, (size_t)errlen, "ONNX Runtime is not loaded");
		return NULL;
	}
	EnterCriticalSection(&open_lock);
	void *session = nv_open_impl(model, threads, optimized, fold_qdq, err, errlen);
	LeaveCriticalSection(&open_lock);
	return session;
}

NV_API void nv_close(void *session)
{
	if (ort && session) ort->ReleaseSession((OrtSession *)session);
}

/* Name of input (output != 0: output) index into buf; returns how many there are. */
NV_API int nv_io_name(void *session, int output, int index, char *buf, int len)
{
	if (ort == NULL || session == NULL) return 0;
	size_t count = 0;
	OrtSession *s = (OrtSession *)session;
	OrtStatus *st = output ? ort->SessionGetOutputCount(s, &count) : ort->SessionGetInputCount(s, &count);
	if (st) { ort->ReleaseStatus(st); return 0; }
	if (buf != NULL && index >= 0 && (size_t)index < count) {
		char *name = NULL;
		st = output ? ort->SessionGetOutputName(s, (size_t)index, allocator, &name)
		            : ort->SessionGetInputName(s, (size_t)index, allocator, &name);
		if (st) { ort->ReleaseStatus(st); buf[0] = 0; }
		else { snprintf(buf, (size_t)len, "%s", name); allocator->Free(allocator, name); }
	}
	return (int)count;
}

/* A tensor holding a copy of data; type is ONNX's (1 float, 7 int64). */
NV_API void *nv_tensor(int type, const int64_t *shape, int rank, const void *data, char *err, int errlen)
{
	OrtValue *value = NULL;
	void *dst = NULL;
	size_t count = 1;
	const size_t elem_size = type == 7 ? 8 : 4;
	if (ort == NULL || (type != 1 && type != 7) || rank < 0 || rank > 8 || (rank > 0 && shape == NULL)) {
		if (err != NULL && errlen > 0)
			snprintf(err, (size_t)errlen, "bad tensor type or shape");
		return NULL;
	}
	for (int i = 0; i < rank; i++) {
		if (shape[i] < 0 || (shape[i] > 0 && count > ((size_t)-1) / (size_t)shape[i])) {
			if (err != NULL && errlen > 0)
				snprintf(err, (size_t)errlen, "bad tensor shape");
			return NULL;
		}
		count *= (size_t)shape[i];
	}
	if (count > 0 && data == NULL) {
		if (err != NULL && errlen > 0)
			snprintf(err, (size_t)errlen, "tensor data is missing");
		return NULL;
	}
	TRY(ort->CreateTensorAsOrtValue(allocator, shape, (size_t)rank, (ONNXTensorElementDataType)type, &value));
	if (count > 0) {
		TRY(ort->GetTensorMutableData(value, &dst));
		memcpy(dst, data, count * elem_size);
	}
	return value;
fail:
	if (value) ort->ReleaseValue(value);
	return NULL;
}

/* Shape (up to 8 dimensions), rank and data of a tensor; returns its element count, -1 on error. */
NV_API long long nv_tensor_data(void *value, int64_t *shape, int *rank, int *type, void **data)
{
	if (ort == NULL || value == NULL || shape == NULL || rank == NULL || type == NULL || data == NULL)
		return -1;
	OrtTensorTypeAndShapeInfo *info = NULL;
	size_t dims = 0, count = 0;
	ONNXTensorElementDataType t;
	OrtStatus *s = ort->GetTensorTypeAndShape((OrtValue *)value, &info);
	if (s == NULL) s = ort->GetDimensionsCount(info, &dims);
	if (s == NULL && dims <= 8) s = ort->GetDimensions(info, shape, dims);
	if (s == NULL) s = ort->GetTensorShapeElementCount(info, &count);
	if (s == NULL) s = ort->GetTensorElementType(info, &t);
	if (s == NULL) s = ort->GetTensorMutableData((OrtValue *)value, data);
	if (info) ort->ReleaseTensorTypeAndShapeInfo(info);
	if (s != NULL || dims > 8) {
		if (s) ort->ReleaseStatus(s);
		return -1;
	}
	*rank = (int)dims;
	*type = (int)t;
	return (long long)count;
}

NV_API void nv_release(void *value)
{
	if (ort && value) ort->ReleaseValue((OrtValue *)value);
}

/* Run a session; outputs are new tensors the caller releases. 0 on success, 1 if stopped. */
NV_API int nv_run(void *session, int n_in, const char **in_names, void **inputs,
                  int n_out, const char **out_names, void **outputs, char *err, int errlen)
{
	if (ort == NULL || session == NULL || !locks_ready) {
		if (err != NULL && errlen > 0) snprintf(err, (size_t)errlen, "ONNX Runtime is not loaded");
		return -1;
	}
	OrtRunOptions *run = NULL;
	OrtStatus *s = ort->CreateRunOptions(&run);
	if (s) { set_error(s, err, errlen); return -1; }
	{
		OrtStatus *sr = ort->AddRunConfigEntry(run, "memory.enable_memory_arena_shrinkage", "cpu:0");
		if (sr) ort->ReleaseStatus(sr);
	}
	EnterCriticalSection(&run_lock);
	if (running_count < MAX_RUNNING) running_list[running_count++] = run;
	if (terminate_pending) {
		/* The speech was stopped between two of its runs. */
		ort->RunOptionsSetTerminate(run);
	}
	LeaveCriticalSection(&run_lock);
	for (int i = 0; i < n_out; i++) outputs[i] = NULL;
	s = ort->Run((OrtSession *)session, run, in_names, (const OrtValue *const *)inputs, (size_t)n_in,
	             out_names, (size_t)n_out, (OrtValue **)outputs);
	EnterCriticalSection(&run_lock);
	for (int i = 0; i < running_count; i++) {
		if (running_list[i] == run) {
			running_list[i] = running_list[--running_count];
			break;
		}
	}
	LeaveCriticalSection(&run_lock);
	ort->ReleaseRunOptions(run);
	if (s) {
		const int stopped = ort->GetErrorCode(s) == ORT_FAIL && strstr(ort->GetErrorMessage(s), "erminate") != NULL;
		set_error(s, err, errlen);
		return stopped ? 1 : -1;
	}
	return 0;
}

/* Speech starts (on != 0) or has ended. Only a stop in between is remembered:
 * a screen reader also stops before almost everything it says, and a stop
 * remembered while idle would silence the phrase that follows it. */
NV_API void nv_speaking(int on)
{
	if (ort == NULL || !locks_ready) return;
	EnterCriticalSection(&run_lock);
	speaking = on != 0;
	terminate_pending = 0;
	LeaveCriticalSection(&run_lock);
}

/* Stop every run in progress (any thread). While speaking, the stop also holds
 * for the runs that speech would still start, so one landing between two runs
 * is not lost. */
NV_API void nv_stop(void)
{
	if (ort == NULL || !locks_ready) return;
	EnterCriticalSection(&run_lock);
	terminate_pending = speaking;
	for (int i = 0; i < running_count; i++) ort->RunOptionsSetTerminate(running_list[i]);
	LeaveCriticalSection(&run_lock);
}

/*
 * Phonemes for a Piper-style voice (records separated by 0x1E, fields by 0x1F:
 * S|C, first code point, end code point, IPA). The voice it switches to is put
 * back, so eSpeak speaks on with the driver's voice. A path in place of the
 * voice's name is a Japanese voice's dictionary (japanese.c). Free with nv_free.
 */
NV_API char *nv_phonemize(const char *espeak_voice, const char *text, int tie)
{
	/* Serialised with other phonemizations: the capture, the voice switch
	 * inside piper_phonemize and the restore must not interleave with a
	 * second phonemizer call on another thread. (eSpeak speech itself is
	 * serialised by the driver, on this same thread in practice.) */
	AcquireSRWLockExclusive(&phonemize_lock);
	/* The identifier is a path (install dir + voices/...): 200 chars was
	 * truncatable, and a truncated restore silently left the phonemizer's
	 * voice active. Generous buffer, and a truncated capture counts as no
	 * capture (below) rather than restoring a wrong name. */
	char saved[1024] = "";
	int truncated = 0;
	espeak_VOICE *v = espeak_GetCurrentVoice();
	if (v && v->identifier) truncated = snprintf(saved, sizeof(saved), "%s", v->identifier) >= (int)sizeof(saved);
	else if (v && v->name) truncated = snprintf(saved, sizeof(saved), "%s", v->name) >= (int)sizeof(saved);
	if (truncated) saved[0] = 0;
	char *out = natural_phonemize(espeak_voice, text, tie);
	if (saved[0]) {
		if (espeak_SetVoiceByName(saved) != EE_OK && espeak_SetVoiceByName(saved) != EE_OK) {
			OutputDebugStringA("espeakAdvanced: nv_phonemize could not restore the previous voice\n");
		}
	} else {
		/* No current voice to restore (none set, or its identifier/name was
		 * truncated away): following eSpeak speech uses the phonemizer's
		 * voice until the driver next sets one. Surface it in the debugger
		 * instead of silently leaving the wrong voice active. */
		OutputDebugStringA("espeakAdvanced: nv_phonemize could not capture the current voice; not restored\n");
	}
	ReleaseSRWLockExclusive(&phonemize_lock);
	return out;
}

/* Japanese as kana for eSpeak to read (japanese.h); needs no lock. Free with nv_free. */
NV_API char *nv_japanese_kana(const char *dictionary, const char *text)
{
	return japanese_kana(dictionary, text);
}

NV_API void nv_free(void *p)
{
	free(p);
}

/*
 * Speech level and peak of float audio: the RMS of the 256-sample frames that
 * hold speech (louder than a twentieth of the peak), so pauses and the silence
 * around speech do not make a voice sound quieter than it is.
 */
NV_API void nv_level(const float *a, int n, float *rms, float *peak)
{
	if (rms) *rms = 0;
	if (peak) *peak = 0;
	if (!a || n <= 0 || !rms || !peak) return;
	enum { FRAME = 256 };
	float top = 0;
	for (int i = 0; i < n; i++) {
		const float x = fabsf(a[i]);
		if (x > top) top = x;
	}
	const double floor = (double)top * top / 400.0;
	double sum = 0;
	long counted = 0;
	for (int f = 0; f < n; f += FRAME) {
		const int m = n - f < FRAME ? n - f : FRAME;
		double e = 0;
		for (int i = 0; i < m; i++) e += (double)a[f + i] * a[f + i];
		if (e / m > floor) {
			sum += e;
			counted += m;
		}
	}
	*rms = counted > 0 ? (float)sqrt(sum / counted) : 0;
	*peak = top;
}

/* First and end sample of speech: leading and trailing silence below threshold dropped, margin kept. */
static void trim_quiet(const float *a, int n, float threshold, int margin, int *start, int *end)
{
	if (!start || !end) return;
	if (!a || n <= 0) {
		*start = 0;
		*end = 0;
		return;
	}
	if (margin < 0) margin = 0;
	if (margin > n) margin = n;
	int s = 0, e = n;
	while (s < n && fabsf(a[s]) < threshold) s++;
	while (e > s && fabsf(a[e - 1]) < threshold) e--;
	*start = s > margin ? s - margin : 0;
	*end = e + margin < n ? e + margin : n;
	if (*end < *start) *end = *start;
}

/*
 * libsonic: speed (beyond what the model does), pitch, volume, and the change
 * from the voice's sample rate to the player's (rate = in / out plays the
 * voice's samples at the player's rate without changing how it sounds).
 */
NV_API void *nv_sonic_open(int sample_rate, float speed, float pitch, float rate, float volume)
{
	sonicStream s = sonicCreateStream(sample_rate, 1);
	if (s == NULL) return NULL;
	sonicSetSpeed(s, speed);
	sonicSetPitch(s, pitch);
	sonicSetRate(s, rate);
	sonicSetVolume(s, volume);
	sonicSetQuality(s, 1);
	return s;
}

/* Write float samples (n may be 0); read up to max 16-bit samples back. */
NV_API int nv_sonic_process(void *s, const float *in, int n, int flush, short *out, int max)
{
	if (n > 0) sonicWriteFloatToStream((sonicStream)s, (float *)in, n);
	if (flush) sonicFlushStream((sonicStream)s);
	return sonicReadShortFromStream((sonicStream)s, out, max);
}

NV_API void nv_sonic_close(void *s)
{
	if (s) sonicDestroyStream((sonicStream)s);
}

/*
 * Speech frame powers and active speech floor (Android PiperAudio parity):
 * 10 ms frames within 30 dB of loudest are speech; returns mean speech power,
 * or 0 on silence / allocation failure.
 */
static double speech_frame_powers(const float *a, int n, int frame, double *power, int frames)
{
	double loudest = 0.0;
	for (int f = 0; f < frames; f++) {
		const int s = f * frame;
		const int e = (s + frame < n) ? (s + frame) : n;
		double sum = 0.0;
		for (int i = s; i < e; i++) sum += (double)a[i] * (double)a[i];
		const double p = sum / (e - s);
		power[f] = p;
		if (p > loudest) loudest = p;
	}
	if (loudest < 1e-16) return 0.0;
	const double floor = loudest * 0.001; /* -30 dB */
	double total = 0.0;
	int speaking = 0;
	for (int f = 0; f < frames; f++) {
		if (power[f] >= floor) {
			total += power[f];
			speaking++;
		}
	}
	return speaking > 0 ? total / speaking : 0.0;
}

/*
 * 10 ms frame-power speech trimming (Android PiperAudio parity): trims
 * leading/trailing silence below -30 dB of speech power with 20 ms margin. Leading
 * breath noise below -18 dB is cut too, up to 30 ms for hissy voices (hissy != 0),
 * for others up to 60 and only when longer than a consonant (QUIET_START_KEPT_MS).
 */
NV_API void nv_trim_speech(const float *a, int n, int sample_rate, int hissy, int *start, int *end)
{
	if (!a || n <= 0) {
		if (start) *start = 0;
		if (end) *end = 0;
		return;
	}
	int frame = sample_rate > 0 ? sample_rate / 100 : 220;
	if (frame < 1) frame = 1;
	if (n > (1 << 28)) {
		trim_quiet(a, n, 0.004f, frame, start, end);
		return;
	}
	const int frames = (n + frame - 1) / frame;
	double *power = (double *)malloc((size_t)frames * sizeof(double));
	if (!power) {
		trim_quiet(a, n, 0.004f, frame, start, end);
		return;
	}
	const double speech = speech_frame_powers(a, n, frame, power, frames);
	if (speech <= 0.0) {
		free(power);
		if (start) *start = 0;
		if (end) *end = 0;
		return;
	}
	const double silence = speech * 0.001;
	int first = 0;
	while (first < frames && power[first] < silence) first++;
	int s = first;
	const double voiced = speech * 0.015848931924611134; /* 10^(-18/10) */
	while (s < frames && power[s] < voiced) s++;
	if (s == frames || (!hissy && s - first <= 8)) s = first;
	int last = frames - 1;
	while (last > first && power[last] < silence) last--;
	const long long margin = (long long)(sample_rate > 0 ? sample_rate : 22050) * 20 / 1000;
	const long long qmargin = (long long)(sample_rate > 0 ? sample_rate : 22050) * (hissy ? 30 : 60) / 1000;
	long long from = (s > first) ? ((long long)s * frame - qmargin) : ((long long)first * frame - margin);
	if (from < 0) from = 0;
	long long to = (long long)(last + 1) * frame + margin;
	if (to > n) to = n;
	free(power);
	if (to <= from) {
		if (start) *start = 0;
		if (end) *end = 0;
	} else {
		if (start) *start = (int)from;
		if (end) *end = (int)to;
	}
}

/*
 * Shorten overly long silent runs inside a chunk to max_pause_ms (clamped >= 120 ms,
 * Android PiperAudio.pauseCuts), returning the compacted sample count.
 */
NV_API int nv_cut_pauses(float *a, int n, int sample_rate, int max_pause_ms)
{
	if (!a || n <= 0 || max_pause_ms <= 0) return n;
	if (max_pause_ms < 120) max_pause_ms = 120;
	if (max_pause_ms > 60000) max_pause_ms = 60000;
	if (n > (1 << 28)) return n;
	int frame = sample_rate > 0 ? sample_rate / 100 : 220;
	if (frame < 1) frame = 1;
	const int frames = (n + frame - 1) / frame;
	double *power = (double *)malloc((size_t)frames * sizeof(double));
	if (!power) return n;
	const double speech = speech_frame_powers(a, n, frame, power, frames);
	if (speech <= 0.0) {
		free(power);
		return n;
	}
	const double silence = speech * 0.001;
	int first = 0;
	while (first < frames && power[first] < silence) first++;
	int last = frames - 1;
	while (last > first && power[last] < silence) last--;
	if (first >= last) {
		free(power);
		return n;
	}
	long long keep_ll = (long long)(sample_rate > 0 ? sample_rate : 22050) * max_pause_ms / 1000;
	if (keep_ll > n) keep_ll = n;
	if (keep_ll < 0) keep_ll = 0;
	const int keep = (int)keep_ll;
	int read_pos = 0, write_pos = 0;
	int f = first;
	while (f <= last) {
		if (power[f] >= silence) {
			f++;
			continue;
		}
		int e = f;
		while (e <= last && power[e] < silence) e++;
		const int run_len = (e - f) * frame;
		if (run_len > keep) {
			const int cut_start = f * frame + keep / 2;
			const int cut_end = cut_start + (run_len - keep);
			if (cut_start > read_pos && cut_end <= n) {
				const int keep_len = cut_start - read_pos;
				if (write_pos != read_pos) memmove(a + write_pos, a + read_pos, (size_t)keep_len * sizeof(float));
				write_pos += keep_len;
				read_pos = cut_end;
			}
		}
		f = e;
	}
	free(power);
	if (read_pos == 0) return n;
	const int tail = n - read_pos;
	if (tail > 0) memmove(a + write_pos, a + read_pos, (size_t)tail * sizeof(float));
	return write_pos + tail;
}

/* The level of what is written next (the voice's level gain times the user's volume). */
NV_API void nv_sonic_volume(void *s, float volume)
{
	sonicSetVolume((sonicStream)s, volume);
}

/*
 * 8 dB high-shelf cut above 6 kHz (RBJ biquad) in place for hissy voices,
 * matching Android PiperAudio.TrebleCut. state: 4 numbers, zero before a
 * chunk's first piece, so that its pieces join without a click.
 */
NV_API void nv_treble_cut(float *a, int n, int sample_rate, double *state)
{
	if (!a || n <= 0 || !state) return;
	if (sample_rate < 8000) sample_rate = 8000;
	const double pi = 3.14159265358979323846;
	const double amp = pow(10.0, -8.0 / 40.0);
	const double corner = 6000.0 < 0.45 * sample_rate ? 6000.0 : 0.45 * sample_rate;
	const double w = 2.0 * pi * corner / (double)sample_rate;
	const double cs = cos(w);
	const double s = 2.0 * sqrt(amp) * sin(w) / (2.0 * sqrt(0.5));
	const double a0 = (amp + 1.0) - (amp - 1.0) * cs + s;
	const double b0 = amp * ((amp + 1.0) + (amp - 1.0) * cs + s) / a0;
	const double b1 = -2.0 * amp * ((amp - 1.0) + (amp + 1.0) * cs) / a0;
	const double b2 = amp * ((amp + 1.0) + (amp - 1.0) * cs - s) / a0;
	const double a1 = 2.0 * ((amp - 1.0) - (amp + 1.0) * cs) / a0;
	const double a2 = ((amp + 1.0) - (amp - 1.0) * cs - s) / a0;
	double x1 = state[0], x2 = state[1], y1 = state[2], y2 = state[3];
	for (int i = 0; i < n; i++) {
		const double x = a[i];
		const double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
		x2 = x1;
		x1 = x;
		y2 = y1;
		y1 = y;
		a[i] = (float)y;
	}
	state[0] = x1;
	state[1] = x2;
	state[2] = y1;
	state[3] = y2;
}

/*
 * "Fuller sound", matching Android VoiceTone: a voice's five gentle filters
 * and its own loudness correction (tone: 6 numbers in dB), then soft sounds
 * brought up to 4 dB nearer to its speech level (rms), in place. state: 13
 * numbers, zero before a chunk's first piece.
 */
NV_API void nv_voice_tone(float *a, int n, int sample_rate, const float *tone, float rms, double *state)
{
	static const double hz[5] = { 180, 600, 1500, 3500, 6500 };
	if (!a || n <= 0 || !tone || !state || rms <= 0) return;
	if (sample_rate < 8000) sample_rate = 8000;
	double k[5][5];
	for (int f = 0; f < 5; f++) {
		const double amp = pow(10.0, tone[f] / 40.0);
		const double w = 2.0 * 3.14159265358979323846 * fmin(hz[f], 0.45 * sample_rate) / sample_rate;
		const double cs = cos(w), sn = sin(w);
		double a0;
		if (f > 0 && f < 4) { /* peaks, Q 0.8 */
			const double q = sn / 1.6;
			a0 = 1.0 + q / amp;
			k[f][0] = (1.0 + q * amp) / a0;
			k[f][1] = k[f][3] = -2.0 * cs / a0;
			k[f][2] = (1.0 - q * amp) / a0;
			k[f][4] = (1.0 - q / amp) / a0;
		} else { /* low and high shelf */
			const double side = f == 0 ? 1.0 : -1.0, q = sqrt(2.0 * amp) * sn;
			const double up = amp + 1.0, down = side * (amp - 1.0);
			a0 = up + down * cs + q;
			k[f][0] = amp * (up - down * cs + q) / a0;
			k[f][1] = 2.0 * side * amp * ((amp - 1.0) - side * up * cs) / a0;
			k[f][2] = amp * (up - down * cs - q) / a0;
			k[f][3] = -2.0 * side * ((amp - 1.0) + side * up * cs) / a0;
			k[f][4] = (up + down * cs - q) / a0;
		}
	}
	const double makeup = pow(10.0, tone[5] / 20.0), loud = 2.0 * rms;
	const double rise = 1.0 - exp(-1.0 / (0.010 * sample_rate)), fall = 1.0 - exp(-1.0 / (0.120 * sample_rate));
	const double glide = 1.0 - exp(-1.0 / (0.020 * sample_rate));
	double env = state[10], lift = state[11], target = state[12];
	for (int i = 0; i < n; i++) {
		double y = a[i];
		for (int f = 0; f < 5; f++) {
			const double x = y;
			y = k[f][0] * x + state[2 * f];
			state[2 * f] = k[f][1] * x - k[f][3] * y + state[2 * f + 1];
			state[2 * f + 1] = k[f][2] * x - k[f][4] * y;
		}
		const double size = fabs(y);
		env += (size > env ? rise : fall) * (size - env);
		if (i % 32 == 0) /* lift is kept as gain - 1, so that a zero state is no lift */
			target = env < 0.03 * loud || env >= loud ? 0.0 : fmin(pow(loud / env, 0.33), 1.584893) - 1.0;
		lift += glide * (target - lift);
		a[i] = (float)(y * (1.0 + lift) * makeup);
	}
	state[10] = env;
	state[11] = lift;
	state[12] = target;
}

/* PiperAudio.limit: what gain would bring above 0.7 bends smoothly towards 1, instead of a whole chunk ducking. */
NV_API void nv_limit(float *a, int n, float gain)
{
	const float knee = 0.7f, room = 1.0f - knee;
	if (!a || gain <= 0) return;
	for (int i = 0; i < n; i++) {
		const float level = fabsf(a[i]) * gain;
		if (level > knee) a[i] = copysignf((knee + room * tanhf((level - knee) / room)) / gain, a[i]);
	}
}

NV_API int nv_set_script_language(const char *script, const char *language)
{
	if (!script) return -1;
	return espeak_SetScriptLanguage(script, language ? language : "") == EE_OK ? 0 : -1;
}

/*
 * eSpeak audio conditioning (Android AudioOptimizer parity): glottal spectral
 * tilt with ZCR sibilant bypass, rate-adaptive tilt scaling, 2.5-5 kHz
 * presence, 180 Hz warmth, dynamic loudness leveler, true-peak clip guard,
 * slew limiter, and 64-sample Hann boundary de-clicker.
 */
enum { AO_DECLICK_SAMPLES = 64 };

typedef struct {
	int sample_rate;
	int profile; /* 1=gentle/subtle, 2=balanced, 3=full/warm */
	int single_char;
	float base_glottal_blend;
	float glottal_tilt_scaled_blend;
	float presence_scaled_blend;
	float warmth_scaled_blend;
	float presence_drive;
	float warmth_drive;
	float leveler_max_gain;
	float presence_hp_alpha;
	float presence_lp_alpha;
	float warmth_alpha;
	float glottal_alpha;
	float zcr_alpha;
	float level_env_alpha;
	float gain_smooth_alpha;
	float fade_in[AO_DECLICK_SAMPLES];
	float fade_out[AO_DECLICK_SAMPLES];
	float prev_input;
	float prev_high_pass;
	float presence_band;
	float prev_presence_band;
	float warmth_low_pass;
	float prev_warmth_low_pass;
	float glottal_low_pass;
	float prev_raw;
	float zcr_env;
	float level_env;
	float leveler_gain;
	float smoothed_gain;
	float prev_output;
	int samples_processed;
} nv_audio_opt_t;

static float ao_fast_tanh(float x)
{
	if (x <= -6.0f) return -1.0f;
	if (x >= 6.0f) return 1.0f;
	const float x2 = x * x;
	const float x4 = x2 * x2;
	const float x6 = x4 * x2;
	const float num = x * (135135.0f + 17325.0f * x2 + 378.0f * x4 + x6);
	const float den = 135135.0f + 62370.0f * x2 + 3150.0f * x4 + 28.0f * x6;
	return num / den;
}

static float ao_one_pole_alpha(double corner_hz, int sr)
{
	return (float)(1.0 - exp(-2.0 * 3.14159265358979323846 * corner_hz / (double)sr));
}

static float ao_scaled_alpha(float ref_alpha, int sr)
{
	float v = ref_alpha * 44100.0f / (float)sr;
	if (v < 0.0f) return 0.0f;
	if (v > 1.0f) return 1.0f;
	return v;
}

NV_API void nv_audio_opt_reset(void *handle, int wpm, int single_char)
{
	nv_audio_opt_t *o = (nv_audio_opt_t *)handle;
	if (!o) return;
	float rate_damping = 1.0f;
	if (wpm > 200) {
		float progress = (float)(wpm - 200) / 400.0f;
		if (progress > 1.0f) progress = 1.0f;
		rate_damping = 1.0f - progress * 0.65f;
	}
	o->glottal_tilt_scaled_blend = o->base_glottal_blend * rate_damping;
	o->single_char = single_char ? 1 : 0;
	o->prev_input = 0.0f;
	o->prev_high_pass = 0.0f;
	o->presence_band = 0.0f;
	o->prev_presence_band = 0.0f;
	o->warmth_low_pass = 0.0f;
	o->prev_warmth_low_pass = 0.0f;
	o->glottal_low_pass = 0.0f;
	o->prev_raw = 0.0f;
	o->zcr_env = 0.0f;
	o->level_env = 0.0f;
	o->leveler_gain = 1.0f;
	o->smoothed_gain = 1.0f;
	o->prev_output = 0.0f;
	o->samples_processed = 0;
}

NV_API void *nv_audio_opt_open(int sample_rate, int profile, int wpm, int single_char)
{
	if (sample_rate <= 0 || profile <= 0) return NULL;
	nv_audio_opt_t *o = (nv_audio_opt_t *)calloc(1, sizeof(nv_audio_opt_t));
	if (!o) return NULL;
	o->sample_rate = sample_rate;
	o->profile = profile;
	float p_blend = 0.08f, w_blend = 0.28f, g_blend = 0.35f, max_gain = 1.4f;
	if (profile == 1) {
		p_blend = 0.04f; w_blend = 0.16f; g_blend = 0.20f; max_gain = 1.2f;
	} else if (profile >= 3) {
		p_blend = 0.12f; w_blend = 0.36f; g_blend = 0.45f; max_gain = 1.6f;
	}
	o->base_glottal_blend = g_blend;
	o->presence_scaled_blend = 32768.0f * p_blend;
	o->warmth_scaled_blend = 32768.0f * w_blend;
	o->presence_drive = 5.0f / 32768.0f;
	o->warmth_drive = 7.0f / 32768.0f;
	o->leveler_max_gain = max_gain;
	const double pi = 3.14159265358979323846;
	double p_low = 2500.0 < 0.35 * sample_rate ? 2500.0 : 0.35 * sample_rate;
	double p_high = 5000.0 < 0.45 * sample_rate ? 5000.0 : 0.45 * sample_rate;
	if (p_high <= p_low) p_high = p_low + 10.0;
	o->presence_hp_alpha = (float)exp(-2.0 * pi * p_low / (double)sample_rate);
	o->presence_lp_alpha = ao_one_pole_alpha(p_high, sample_rate);
	o->warmth_alpha = ao_one_pole_alpha(180.0, sample_rate);
	double glottal_hz = 1200.0 < 0.45 * sample_rate ? 1200.0 : 0.45 * sample_rate;
	o->glottal_alpha = ao_one_pole_alpha(glottal_hz, sample_rate);
	o->zcr_alpha = ao_scaled_alpha(0.04f, sample_rate);
	o->level_env_alpha = ao_scaled_alpha(0.0005f, sample_rate);
	o->gain_smooth_alpha = ao_scaled_alpha(0.0003f, sample_rate);
	for (int i = 0; i < AO_DECLICK_SAMPLES; i++) {
		float f = 0.5f * (1.0f - (float)cos(pi * (double)i / (double)(AO_DECLICK_SAMPLES - 1)));
		o->fade_in[i] = f;
		o->fade_out[i] = 1.0f - f;
	}
	nv_audio_opt_reset(o, wpm, single_char);
	return o;
}

NV_API void nv_audio_opt_process(void *handle, short *samples, int count)
{
	nv_audio_opt_t *o = (nv_audio_opt_t *)handle;
	if (!o || !samples || count <= 0) return;
	for (int i = 0; i < count; i++) {
		float s = (float)samples[i];
		if (o->samples_processed < AO_DECLICK_SAMPLES) {
			s *= o->fade_in[o->samples_processed++];
		}
		if (!o->single_char) {
			float abs_s = fabsf(s);
			o->level_env += o->level_env_alpha * (abs_s - o->level_env);
			float denom = o->level_env < 1.0f ? 1.0f : o->level_env;
			float tgt = 9000.0f / denom;
			if (tgt < 0.85f) tgt = 0.85f;
			if (tgt > o->leveler_max_gain) tgt = o->leveler_max_gain;
			o->leveler_gain += o->gain_smooth_alpha * (tgt - o->leveler_gain);
			s *= o->leveler_gain;
		}
		{
			int cross = (s >= 0.0f && o->prev_raw < 0.0f) || (s < 0.0f && o->prev_raw >= 0.0f);
			o->prev_raw = s;
			o->zcr_env += o->zcr_alpha * ((cross ? 1.0f : 0.0f) - o->zcr_env);
			float bypass = 0.0f;
			if (o->zcr_env >= 0.28f) bypass = 1.0f;
			else if (o->zcr_env > 0.16f) bypass = (o->zcr_env - 0.16f) / (0.28f - 0.16f);
			float eff_blend = o->glottal_tilt_scaled_blend * (1.0f - bypass);
			o->glottal_low_pass += o->glottal_alpha * (s - o->glottal_low_pass);
			s = (1.0f - eff_blend) * s + eff_blend * o->glottal_low_pass;
		}
		{
			float hp = o->presence_hp_alpha * (o->prev_high_pass + s - o->prev_input);
			o->prev_input = s;
			o->prev_high_pass = hp;
			o->presence_band += o->presence_lp_alpha * (hp - o->presence_band);
			float mid = (o->prev_presence_band + o->presence_band) * 0.5f;
			float sat = (ao_fast_tanh(mid * o->presence_drive) + ao_fast_tanh(o->presence_band * o->presence_drive)) * 0.5f;
			s += sat * o->presence_scaled_blend;
			o->prev_presence_band = o->presence_band;
		}
		{
			o->warmth_low_pass += o->warmth_alpha * (s - o->warmth_low_pass);
			float mid = (o->prev_warmth_low_pass + o->warmth_low_pass) * 0.5f;
			float sat = (ao_fast_tanh(mid * o->warmth_drive) + ao_fast_tanh(o->warmth_low_pass * o->warmth_drive)) * 0.5f;
			s += sat * o->warmth_scaled_blend;
			o->prev_warmth_low_pass = o->warmth_low_pass;
		}
		{
			float abs_s = fabsf(s);
			float tgt = abs_s > 30000.0f ? (30000.0f / abs_s) : 1.0f;
			o->smoothed_gain = tgt < o->smoothed_gain ? tgt : (o->smoothed_gain + 0.01f * (tgt - o->smoothed_gain));
			s *= o->smoothed_gain;
		}
		{
			float d = s - o->prev_output;
			if (d > 28000.0f) s = o->prev_output + 28000.0f;
			else if (d < -28000.0f) s = o->prev_output - 28000.0f;
			o->prev_output = s;
		}
		int v = (int)s;
		if (v < -32768) v = -32768;
		if (v > 32767) v = 32767;
		samples[i] = (short)v;
	}
}

NV_API int nv_audio_opt_finish(void *handle, short *out_tail, int max_samples)
{
	nv_audio_opt_t *o = (nv_audio_opt_t *)handle;
	if (!o || !out_tail) return 0;
	if (fabsf(o->prev_output) < 16.0f) {
		o->prev_output = 0.0f;
		return 0;
	}
	/* A buffer too small for the tail returns 0 and keeps the state, so a
	 * later call with room can still emit it (discarding it here would
	 * bring the boundary click back). */
	if (max_samples < AO_DECLICK_SAMPLES) return 0;
	const float last = o->prev_output;
	for (int i = 0; i < AO_DECLICK_SAMPLES; i++) {
		int v = (int)lroundf(last * o->fade_out[i]);
		if (v < -32768) v = -32768;
		if (v > 32767) v = 32767;
		out_tail[i] = (short)v;
	}
	o->prev_output = 0.0f;
	return AO_DECLICK_SAMPLES;
}

NV_API void nv_audio_opt_close(void *handle)
{
	if (handle) free(handle);
}

/* Row-wise argmax for [1, seq, cls] float32 logits (used by ja_yomi decoding). 0 on success. */
NV_API int nv_argmax_rows(const float *data, int seq, int cls, int *out)
{
	if (!data || !out || seq <= 0 || cls <= 0) return -1;
	for (int i = 0; i < seq; i++) {
		const float *row = data + (size_t)i * (size_t)cls;
		int best = 0;
		float bv = row[0];
		for (int j = 1; j < cls; j++) {
			if (row[j] > bv) {
				bv = row[j];
				best = j;
			}
		}
		out[i] = best;
	}
	return 0;
}
