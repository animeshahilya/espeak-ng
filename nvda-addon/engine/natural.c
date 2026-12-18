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

#define NV_API __declspec(dllexport)

char *piper_phonemize(const char *espeak_voice, const char *text_utf8,
                      int allow_phoneme_input, int tie);

static const OrtApi *ort;
static OrtEnv *env;
static OrtAllocator *allocator;
static CRITICAL_SECTION run_lock;
static OrtRunOptions *running; /* the run nv_stop() terminates */

static void set_error(OrtStatus *status, char *err, int errlen)
{
	if (err != NULL && errlen > 0) {
		snprintf(err, (size_t)errlen, "%s", status ? ort->GetErrorMessage(status) : "unknown error");
	}
	if (status) ort->ReleaseStatus(status);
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
	if (ort != NULL) return 0;
	HMODULE dll = LoadLibraryExW(path, NULL, LOAD_WITH_ALTERED_SEARCH_PATH);
	if (dll == NULL) {
		snprintf(err, (size_t)errlen, "cannot load ONNX Runtime (error %lu)", GetLastError());
		return -1;
	}
	typedef const OrtApiBase *(ORT_API_CALL *GetBase)(void);
	GetBase get = (GetBase)(void *)GetProcAddress(dll, "OrtGetApiBase");
	const OrtApi *api = get ? get()->GetApi(ORT_API_VERSION) : NULL;
	if (api == NULL) {
		snprintf(err, (size_t)errlen, "this ONNX Runtime is too old (needs API %d)", ORT_API_VERSION);
		FreeLibrary(dll);
		return -1;
	}
	ort = api;
	TRY(ort->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "espeakAdvanced", &env));
	TRY(ort->GetAllocatorWithDefaultOptions(&allocator));
	InitializeCriticalSection(&run_lock);
	return 0;
fail:
	ort = NULL;
	return -1;
}

/*
 * Open a model. With optimized (a path), the graph optimized for this
 * machine is written there at the first open and loaded from there after:
 * loads are several times faster. fold_qdq folds INT8 weights into floats once
 * (Kitten; see PiperVoiceConfig.foldsWeights on Android).
 */
NV_API void *nv_open(const wchar_t *model, int threads, const wchar_t *optimized, int fold_qdq,
                     char *err, int errlen)
{
	OrtSessionOptions *o = NULL;
	OrtSession *session = NULL;
	if (ort == NULL) {
		snprintf(err, (size_t)errlen, "ONNX Runtime is not loaded");
		return NULL;
	}
	TRY(ort->CreateSessionOptions(&o));
	TRY(ort->SetIntraOpNumThreads(o, threads));
	TRY(ort->SetInterOpNumThreads(o, 1));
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
		TRY(ort->SetOptimizedModelFilePath(o, optimized));
	}
	TRY(ort->CreateSession(env, model, o, &session));
done:
	ort->ReleaseSessionOptions(o);
	return session;
fail:
	if (o) ort->ReleaseSessionOptions(o);
	return NULL;
}

NV_API void nv_close(void *session)
{
	if (ort && session) ort->ReleaseSession((OrtSession *)session);
}

/* Name of input (output != 0: output) index into buf; returns how many there are. */
NV_API int nv_io_name(void *session, int output, int index, char *buf, int len)
{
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
	for (int i = 0; i < rank; i++) count *= (size_t)shape[i];
	TRY(ort->CreateTensorAsOrtValue(allocator, shape, (size_t)rank, (ONNXTensorElementDataType)type, &value));
	if (count > 0) {
		TRY(ort->GetTensorMutableData(value, &dst));
		memcpy(dst, data, count * (type == 7 ? 8 : 4));
	}
	return value;
fail:
	if (value) ort->ReleaseValue(value);
	return NULL;
}

/* Shape (up to 8 dimensions), rank and data of a tensor; returns its element count, -1 on error. */
NV_API long long nv_tensor_data(void *value, int64_t *shape, int *rank, int *type, void **data)
{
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
	OrtRunOptions *run = NULL;
	OrtStatus *s = ort->CreateRunOptions(&run);
	if (s) { set_error(s, err, errlen); return -1; }
	EnterCriticalSection(&run_lock);
	running = run;
	LeaveCriticalSection(&run_lock);
	for (int i = 0; i < n_out; i++) outputs[i] = NULL;
	s = ort->Run((OrtSession *)session, run, in_names, (const OrtValue *const *)inputs, (size_t)n_in,
	             out_names, (size_t)n_out, (OrtValue **)outputs);
	EnterCriticalSection(&run_lock);
	running = NULL;
	LeaveCriticalSection(&run_lock);
	ort->ReleaseRunOptions(run);
	if (s) {
		const int stopped = ort->GetErrorCode(s) == ORT_FAIL && strstr(ort->GetErrorMessage(s), "erminate") != NULL;
		set_error(s, err, errlen);
		return stopped ? 1 : -1;
	}
	return 0;
}

/* Stop the run in progress (any thread). */
NV_API void nv_stop(void)
{
	if (ort == NULL) return;
	EnterCriticalSection(&run_lock);
	if (running) ort->RunOptionsSetTerminate(running);
	LeaveCriticalSection(&run_lock);
}

/*
 * Phonemes for a Piper-style voice (records separated by 0x1E, fields by 0x1F:
 * S|C, first code point, end code point, IPA). The voice it switches to is put
 * back, so eSpeak speaks on with the driver's voice. Free with nv_free.
 */
NV_API char *nv_phonemize(const char *espeak_voice, const char *text, int tie)
{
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
	char *out = piper_phonemize(espeak_voice, text, 1, tie);
	if (saved[0]) {
		if (espeak_SetVoiceByName(saved) != EE_OK) {
			OutputDebugStringA("espeakAdvanced: nv_phonemize could not restore the previous voice\n");
		}
	} else {
		/* No current voice to restore (none set, or its identifier/name was
		 * truncated away): following eSpeak speech uses the phonemizer's
		 * voice until the driver next sets one. Surface it in the debugger
		 * instead of silently leaving the wrong voice active. */
		OutputDebugStringA("espeakAdvanced: nv_phonemize could not capture the current voice; not restored\n");
	}
	return out;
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
NV_API void nv_trim(const float *a, int n, float threshold, int margin, int *start, int *end)
{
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

NV_API int nv_sonic_available(void *s)
{
	return sonicSamplesAvailable((sonicStream)s);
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
 * leading/trailing silence below -30 dB of speech power with 20 ms margin; for
 * hissy voices (hissy != 0), also skips leading breath noise below -18 dB and
 * keeps a 30 ms margin.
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
	const int frames = (n + frame - 1) / frame;
	double *power = (double *)malloc((size_t)frames * sizeof(double));
	if (!power) {
		nv_trim(a, n, 0.004f, frame, start, end);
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
	if (hissy) {
		const double voiced = speech * 0.015848931924611134; /* 10^(-18/10) */
		while (s < frames && power[s] < voiced) s++;
	}
	int last = frames - 1;
	while (last > first && power[last] < silence) last--;
	const long long margin = (long long)(sample_rate > 0 ? sample_rate : 22050) * 20 / 1000;
	const long long qmargin = (long long)(sample_rate > 0 ? sample_rate : 22050) * 30 / 1000;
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
	const int keep = (int)((long long)(sample_rate > 0 ? sample_rate : 22050) * max_pause_ms / 1000);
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
 * matching Android PiperAudio.TrebleCut.
 */
NV_API void nv_treble_cut(float *a, int n, int sample_rate)
{
	if (!a || n <= 0) return;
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
	double x1 = 0.0, x2 = 0.0, y1 = 0.0, y2 = 0.0;
	for (int i = 0; i < n; i++) {
		const double x = a[i];
		const double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
		x2 = x1;
		x1 = x;
		y2 = y1;
		y1 = y;
		a[i] = (float)y;
	}
}
