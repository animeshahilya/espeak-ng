# CLAUDE.md

Guidance for AI coding agents working in this repository. This is the only
agent instructions file - keep everything here rather than adding per-folder
copies.

## Project Overview

This repository is dedicated solely to the **eSpeak NG Android application**
(`com.animeshahilya.espeakng`). All non-Android desktop ports, desktop test
suites, editor integrations, and packaging tools have been removed.

- **`android/`** — the Android app: Java TTS service, UI, settings, NDK CMake
  build, JVM unit tests and instrumentation tests.
- **`src/libespeak-ng/`** — core C formant synthesizer, compiled into
  `libttsespeak.so`. **`src/speechPlayer/`**, **`src/ucd-tools/`**,
  **`src/include/`**, **`src/compat/`** — supporting native code and headers.
- **`src/espeak-ng.c`** — CLI binary run on the host during the build to
  compile phoneme and dictionary data.
- **`dictsource/`**, **`phsource/`**, **`espeak-ng-data/`** — pronunciation
  rules, phoneme definitions and voices, packed into the APK.
- **`nvda-addon/`** — the same engine and data as an NVDA synthesizer
  add-on (see "NVDA add-on" below).

**Unless a path says otherwise, paths below are relative to `android/`**
(e.g. `jni/jni/eSpeakService.c` = `android/jni/jni/eSpeakService.c`).

Key invariants:
- **NVDA parity**: every non-Indian eSpeak voice reaches eSpeak with exactly
  the text NVDA would hand it. Extras are opt-in settings that default off.
  Defaults match NVDA's out-of-the-box eSpeak (2026-12-11): rate 191 wpm
  (`VoiceSettings.DEFAULT_RATE`, NVDA's 30%), punctuation "some", capitals
  raised 30 (`DEFAULT_CAPITALS`, NVDA's capPitchChange), variant max, pitch
  40, inflection 75. Settings show only NVDA's own controls until "Show
  advanced options" (`show_advanced`); a new extra row goes in
  `SettingsBuilder.ADVANCED_KEYS` and, if it can be switched on, in
  `EspeakApp.usesExtras` (the one-time migration keeps advanced on for users
  of extras) and `VoiceSettings.NVDA_RESET_KEYS`. Groups of switches are one
  `SwitchSetPreference` row each; the switches stay the stored prefs.
- **Direct Boot**: all settings and engine data live in device-protected
  storage (`EspeakApp.getStorageContext()`) so TTS speaks before unlock, and
  the backup/transfer rules use the `device_sharedpref`/`device_file`
  domains to match (the plain domains are credential-encrypted and backed
  up nothing).
- **Concurrency**: background work goes through `EspeakApp.runAsync()`.
- **Accessibility**: TalkBack-first UI (heading semantics, live regions,
  focus moves on sub-screen navigation, predictive back).

## Build Commands

All from `android/`:

```bash
# Build debug APK
./gradlew assembleDebug

# Build release APK (signed if android/keystore.properties exists, unsigned otherwise)
./gradlew assembleRelease

# Run JVM unit tests (no device required, 59 test classes)
./gradlew testDebugUnitTest

# Run on-device instrumentation tests (requires connected device/emulator, 42 classes / ~210 tests)
./gradlew connectedAndroidTest
# On an x86_64 emulator add -Pemulator (as CI does): eSpeak only, natural voices need arm64
```

Output APKs land in `build/outputs/apk/debug/` and `build/outputs/apk/release/`.

## Build Configuration

- Package/namespace `com.animeshahilya.espeakng`; app label "eSpeak NG Advanced" (`R.string.app_name`, translatable="false" - single source, no per-locale override)
- compileSdk 36, minSdk 26 (Android 8.0+), targetSdk 36
- NDK 30.0.16248370 (r30), CMake 3.22.1
- JDK 17 (Temurin) toolchain across dev and CI
- Native binaries built with 16 KB ELF page alignment for Android 15+ compatibility
- Edge-to-edge Material 3 UI with `WindowInsetsControllerCompat` and predictive back gesture support (`enableOnBackInvokedCallback="true"`, `OnBackPressedCallback`)
- `gradle.properties` enables Gradle's build cache and a larger daemon heap - build-time only, no effect on the shipped app; the native CMake build and the ~30MB multi-language data archive make clean builds slow enough for this to matter locally and in CI

Note: The app ships 154 languages.

The Gradle build has custom tasks that run automatically:
1. CMake builds `libttsespeak.so` (JNI) + generates `espeak-ng-data/` (all 154 languages)
2. `createDataArchive` zips the tree except the compiled dictionaries into
   `res/raw/espeakdata.zip` (~0.5 MB); `createPackedAssets` puts every
   `*_dict` in the APK as `assets/espeak-dicts/<name>_dict.zst` (zstd 19 - 20/22 measured, no smaller,
   zstd-jni at build time, stored uncompressed; variant API) - every
   language ships in the APK, there is no core/extra split; it packs the
   text data in `android/data/` (symbols, chardesc, emoji, hinglish,
   numbers - plain text in git, written by `tools/`) the same way, as
   `assets/data/<path>.zst`, which `text/BundledData` opens for every
   loader (`SpeechSynthesis.unpackAsset`, the same native decoder). JVM
   tests read `android/data/` directly
3. `createDataHash` generates SHA256 for upgrade detection
4. `createDataVersion` writes the hash to `res/raw/espeakdata_version`

`createDataArchive` depends on `externalNativeBuildDebug`/`externalNativeBuildRelease`
so it always zips freshly-generated data; being a `Zip` task, its `from(...)`
source is tracked as a normal Gradle input, so an incremental build that only
touches `espeak-ng-data/` (a new voice file, an updated dictionary) without
touching a C/C++ source still re-zips correctly - no manual input declaration
needed here (unlike the old `splitLanguageData` task this replaced, which did
need one; see git history if resurrecting that split).

Native build disables `USE_ASYNC` (not needed on Android) and
enables `USE_LIBSONIC` for speech rates above `espeakRATE_MAXIMUM`.
MBROLA support was removed entirely from this fork (proprietary binary,
not viable/redistributable on Android); Klatt voices are the alternative. libsonic has
no NDK sysroot package, so it is vendored in `src/sonic/` (sonic.c, sonic.h,
LICENSE; identical to waywardgeek/sonic b93885dc, checked 2026-11-16) and
`jni/CMakeLists.txt` builds `sonic.c` and pre-seeds `SONIC_LIB`/`SONIC_INC`
for `cmake/deps.cmake`.

`libttsespeak.so` exports only its JNI functions (`jni/ttsespeak.map`), so the linker drops engine code JNI never reaches (the dictionary/phoneme compilers among it). If a new `native` method is added, it is exported automatically (`Java_*`). The link also takes `--gc-sections` (exported symbols are GC roots; the bzip2 compressor half is built with function sections so its `abort()` path is not linked in at all - decompression only).

`jni/CMakeLists.txt` also sets `-O3` gated to Release only (`$<$<CONFIG:Release>:-O3>`),
plus Release-only thin LTO (`-flto=thin`, compile and link). Don't make either
unconditional again - `-O3` was for a while, and made native
breakpoints/variable inspection unreliable on debug builds since Gradle
never passes `-DCMAKE_BUILD_TYPE` explicitly here (AGP infers it from the
Debug/Release variant).

### Release signing

`build.gradle` loads `android/keystore.properties` (gitignored, alongside the
`.jks` it points to under `android/keystore/`) if present, and signs
`assembleRelease` with it; without the file, `assembleRelease` silently falls
back to an unsigned APK rather than failing.

The release build type has `minifyEnabled true`. This is safe only because
`proguard-rules.pro` explicitly `-keep`s the whole `SpeechSynthesis` class:
`jni/jni/eSpeakService.c` binds to it by exact unmangled name -
`Java_com_animeshahilya_espeakng_SpeechSynthesis_*` for its 17 `native`
methods, plus explicit `GetMethodID()` lookups in `nativeClassInit()` for
`nativeSynthCallback`/`nativeSynthWordCallback` (private methods invoked
*from* native code, with no Java-side call site R8 can see marking them
used). If that keep rule is ever narrowed or removed, minification will
silently break every JNI call in the release build with no compile-time
warning - verify a real release build's TTS synthesis on a real device after
touching either `proguard-rules.pro` or this class.

The same trap bit natural voices: `PiperModel.SessionGroup.mapped` (and `mappedMid`,
`mappedDecoder`) is never read in Java
(it only keeps the memory-mapped model alive while ONNX Runtime reads weights
from it), so R8 removed it as write-only; the buffer was collected and
unmapped seconds after a voice loaded and the next inference crashed natively
(SIGSEGV in `OrtSession.run`, a crash loop on every release build, first seen
on a Galaxy S25 Ultra). `proguard-rules.pro` keeps it. It bit twice: moving
the fields from `PiperModel` into `SessionGroup` (shared Rasa sessions) left
the rule naming the old class, so it matched nothing. Any field that exists
only to keep native memory alive needs such a rule; check the release dex
(`dexdump -h`) rather than trusting that one exists. Debug builds and short
tests hide this: it takes a garbage collection. A release APK repro: Natural
voices -> Downloaded voices -> Test voice, a few times.

Methods native code calls by name need the same care. Phonon's runner calls
`Phonon.Stop.stopped()` and `Phonon.Frames.frame(float[])`; both are lambdas,
which R8 merged into one class and renamed, so every Phonon request in a
release build aborted the process ("no non-static method Lnp;.stopped()Z",
Galaxy S25, 2026-10-24, until the crash guard suspended the voice).
`proguard-rules.pro` keeps the interface methods, which holds for every
implementation; a rule on implementing classes alone did not.

## Architecture

```
Android TTS Framework
        │
   TtsService (TextToSpeechService) ── TextPreprocessor (same pipeline for both engines)
        │                                   │
        │ eSpeak voice                      │ language switched to a natural voice
        │                                   ▼
        │                          PiperEngine ── PiperModel (ONNX Runtime, VITS)
        │                                   │ phonemes
   SpeechSynthesis (Java JNI wrapper) ◄─────┘ phonemizeForPiper / sonicStream
        │  JNI calls
   eSpeakService.c + piperPhonemizer.c (jni/jni/) — bridge layer
        │  C API (espeak_*)
   libespeak-ng (repo-root src/libespeak-ng/)
```

Both engines write audio through one `TtsAudioDispatcher` per request
(`TtsService.newDispatcher`): it splits PCM to the framework's buffer size,
runs the optional `AudioOptimizer` DSP, and maps synthesizer code-point
positions back through `TextOffsetMap` to the caller's UTF-16 text for word
ranges. `VoiceEngineRegistry` holds `EspeakVoiceEngine` and
`PiperVoiceEngine` (`VoiceEngine` SPI) for lifecycle fan-out only - stop
and trim memory; synthesis routing stays in `TtsService`. The service
registers them in `onCreate` and must unregister them in `onDestroy` (the
registry is process-wide and would otherwise leak the service).

### Natural voices (Piper)

Optional neural voices, chosen per language (Settings → Natural voices).
eSpeak's own voice list is untouched: a language assigned to a Piper voice
is spoken by it whichever eSpeak voice/variant of that language the client
asked for, so NVDA parity for eSpeak voices is unaffected.

**Off by default** (`piper_enabled` defaults false in both
`preferences.xml` and `PiperVoiceStore.isEnabled`): opt-in, for users who
want plain eSpeak. Off means nothing natural-voice runs: `resolve()` returns
null, TtsService's preference listener calls `PiperEngine.unloadAllUnless()` on
the switch, and ONNX Runtime is never even loaded (see Network). The
language, download and screen-reader rows are hidden while off
(`PiperSettings.applyNaturalVisibility`, announced on toggle, like
`showWhile`); "Downloaded voices" does not hide, so voices can still be
deleted to free space.

- **Phonemes come from this fork.** `jni/jni/piperPhonemizer.c` mirrors
  piper-phonemize (`espeak_TextToPhonemesWithTerminator`, IPA, `(lang)` flags
  dropped, clause terminator -> punctuation phoneme) and additionally
  reports each clause's code-point span for word ranges and turns on
  `option_phoneme_input` so user-dictionary `[[...]]` overrides work.
  `PiperPhonemesTest` pins the id encoding to piper-tts 1.8's output for a
  real voice; the fork's own pronunciation changes can yield phonemes a voice
  has no id for - those are skipped and logged once per voice.
- **Having an id is not enough: the voice must have heard the symbol.**
  Every published voice was trained on upstream eSpeak's IPA, and Piper's
  id map is shared by all voices, so a fork-only symbol usually *has* an id
  that the voice never trained. Upstream never defined `r.`/`r.h` in
  `hi_base`, so it wrote ड़/ढ़ as the raw text "r."/"r.h" and the voices
  learned the flap from that; the fork's `ɽ`/`ɽʱ` came out garbled (Whisper
  large-v3-turbo, 14 Hindi sentences x 3 voices: 0/54 ड़/ढ़ words recognised,
  CER 13.2%; spelled upstream's way 34/54, CER 7.1% - better than upstream's
  own phonemes, 8.0%). `PiperPhonemes.trainedSpellings` maps such
  spellings back, per eSpeak voice and per training generation: piper
  1.0-1.2 voices (`PiperVoiceConfig.oldEspeak`, also when `piper_version`
  is missing) were trained on rhasspy's 2023 eSpeak NG snapshot
  (rhasspy/espeak-ng 0f65aa30), 1.3+ on upstream. The 2023-trained voices
  also miss upstream's *own* later changes (Swedish retroflexes, Ukrainian
  в = `β`, Portuguese nasals and r, Catalan, German `ʏ`). Each rule was kept
  only if it raised the share of words spelled exactly as the voice was
  trained (1500 CLDR/dictionary words per language, confirmed on 1500
  held-out ones, e.g. Ukrainian 906 -> 1443, pt-BR 306 -> 1131, Nepali
  540 -> 771; Whisper CER on 15 sentences: pt_BR-faber 28.9% -> 17.9%,
  ne_NP-google 39.8% -> 29.1%). Improvements that only reorder known symbols (schwa
  deletion, vowel length) are kept, not reverted. Checked by ear-proxy
  2026-10-07: Hindi rules undoing them (word-final `iː` -> `i`, no `ˌ` on
  it, stressed `ə` -> `ʌ`) raised held-out exact spellings 882 -> 1133 of
  1500, yet IndicConformer understood fewer lone words (Rohan 41 -> 38 of
  80, Priyamvada 47 -> 29: the short final ई is heard as ि). A spelling
  gain alone is not enough; confirm a rule with an ASR judge. `tools/piper_spellings.py`
  re-measures (`score`, `residual`) and regenerates
  `test/resources/piper_spellings_cases.tsv`, 480 real-word cases the JVM
  test runs through the Java table - its Python `RULES` mirror the Java
  ones. After changing a language's phonemes (fork or upstream merge),
  score it against both reference builds.
  `PIPER_TERMINATOR_MASK` also drops `CLAUSE_OPTIONAL_SPACE_AFTER`: with it,
  danda/Urdu/CJK full stops and paragraph ends reached the model with no
  final punctuation (upstream piper-phonemize still has that gap).
- **eSpeak's clause reader looks one character ahead**, so the offsets it
  leaves behind land inside the next clause's first word;
  `PiperPhonemes.alignToText()` pulls each boundary back. Don't "fix" this in C.
- **Latency.** Chunks, not utterances: the first chunk is cut at the first
  clause past 60 phonemes, later ones at 220 (`PiperPhonemes`), so audio
  starts after one phrase. The next chunk renders on `piper-render` while
  the current one plays - model run *and* post-processing (level, trim,
  libsonic, PCM bytes): the framework blocks the synthesis thread until only
  ~0.5 s of audio is queued, so anything slow left on that thread is a gap.
  Before this, 142 s of Hindi played in 148 s (AudioFlinger: 250835 underrun
  frames); now 0. Measure gaps with `dumpsys media.audio_flinger`'s
  Underruns column or wall vs audio time - word-range callback timing has
  jitter of its own and invents stalls. Leading/trailing model silence is
  trimmed; chunk pauses follow reading pace. No pause after the last chunk.
  Across voices too (`PiperEngine.prepare`/`play`, `TtsService.NaturalAhead`):
  the next run of a mixed-language request starts rendering once the current
  run's last chunk has rendered (or while eSpeak speaks the part before it),
  so a switch waits for no render. Pixel 8, Hindi/Marathi/English mixes:
  no measurable gap before or after (voices there are fast enough); it is
  for slower phones. `stop()` cancels a run prepared ahead.
- **Lead-in (SYSPIN only).** The SYSPIN voices garble the first sound of an
  input, which is exactly what a language switch hands them: one word
  ("Delhi" -> "E", "battery" -> "vatri" on a Pixel 8). `PiperEngine.LEAD_IN`
  blank ids go after BOS and are cut at their exact frames (`cutLeadIn`
  zeroes their durations, so word timing, the phrase cache and the first-piece
  cut stay consistent; the split path decodes from after them, keeping them
  as context). Whisper, 20 English words x 3 renders: Priya Compact 10 -> 32
  of 60, Standard 10 -> 27; Pixel 8 end to end 10 of 20 words (before: 2 of
  9). Rasa and Piper voices said lone words well already and got worse with
  it (Mrunal 9 -> 4 of 12, Priyamvada 6 -> 4), so `needsLeadIn` is SYSPIN
  only (letter voices at 22050 Hz). Harness: lone words through the app's
  tokenization with the Ceil output exposed, scored by Whisper.
- **Streaming split** (2026-09-30, from piper1-gpl PR #302 and Sonata's
  "fast"/RT voices). `PiperSplit` cuts each voice into encoder (text
  encoder, durations, flow - the whole chunk, so prosody is unchanged) and
  decoder (HiFi-GAN) at the tensors "/dec/" nodes read from outside it.
  The decoder is convolutional, so pieces decoded with 12 frames of context
  per side (`PiperModel.DECODE_OVERLAP`) join exactly: measured 12 exact,
  8 leaves -26 to -69 dB of error, Sonata's 3 -13 to -33 dB. Only the first
  chunk of each text is rendered in two pieces (`PiperEngine.Pass`), cut at
  a word start (so word timing stays exact) placed by the voice's measured
  decoder speed: the rest must decode before the first piece has played,
  so a slow (Enhanced) voice gets a longer first piece instead of a gap.
  Pieces are trimmed only at the chunk's ends. Both pieces are at least
  1 s (`MIN_PIECE_S`) or the chunk renders whole, and the second piece is
  levelled from the whole chunk (`PiperAudio.speechPower` of both), so
  everything after the first second matches rendering whole exactly; only
  the first second has its own level (0.6 dB off on average). The first
  version levelled the rest from a first piece as short as one word: a
  Hindi run inside English text came out ~3 dB quieter and
  `PiperE2EDeviceTest.j_*` failed - keep that test passing. Same-draw
  audio is otherwise identical (1e-6); the user heard no difference.
  Pixel 8, long first sentence (`PiperLatencyDeviceTest`, which also
  stops 30 times mid-chunk): first audio Hindi Priyamvada 748 -> 281-490
  ms, English LibriVox 577 -> ~300 ms (cool phone with 0.25 s pieces; 1 s
  pieces, warm phone, for the upper Hindi figure); total render the same
  to +7%. Encoder share of a run: ~30% for
  medium voices, ~5% for high, so Enhanced gains most (PC sim at the
  Pixel's ~2x: 1377 -> 706 ms, no gap). Compare builds with the same
  random draw: two runs of one build already differ audibly.
  **Growing pieces (2026-10-15).** Once a voice has rendered a chunk in
  this process its usual level is known (`PiperEngine.mVoiceLevel`, a
  log-average of whole chunks), and the first chunk is cut into growing
  pieces instead (`pieceEnds`): the first ends at the first word start
  0.3 s in (`FIRST_PIECE_S`) from which every later piece, each as long as
  possible, still decodes - with its 12+12 frames of context - while the
  ones before it play; all pieces take the voice's level, so a short first
  piece is no loudness risk. Later pieces decode in one renderer task
  queued at once (before the next chunk), handed over through
  CompletableFutures; `Rendered.restTask` is what a stop awaits. Only for
  a decoder faster than real time with the margin; otherwise the 1 s
  two-piece rule above. Fresh text (said once, so the phrase cache never
  answers; `PiperLatencyDeviceTest.freshTextFirstAudio`), median first
  audio, two runs each: Pixel 8 Kannada Chetan (Rasa, CPU) phrases
  496/521 -> 253/235 ms, sentences 624/513 -> 280/266 ms; Mamta (SYSPIN)
  sentences 254/234 -> 224/232; Priyamvada 73-84/128-139 -> 80-90/144-148
  (noise). Galaxy S25 Ultra (NPU decoder) Priyamvada phrases 69 -> 54 ms,
  sentences 93 -> 80 ms.
  **A playing voice is never evicted** (`PiperEngine.mPlaying`): a voice
  loading in the background (startup preload of recent voices) evicted the
  LRU voice even while it spoke, closing it, and the rest of the text went
  silent (found by `PiperE2EDeviceTest.b_*` in the full suite: 0.5 s of a
  sentence). It goes at a later load instead.
  **Service rebinds** (2026-10-19): the engine is process-wide, so only the
  last `TtsService` instance frees the voices, and its unload re-checks when
  it runs (`PiperEngine.unloadAllUnless`): a client that rebound right after
  the last one left got a new instance whose preload found the voices still
  loading and skipped them, and the old instance's queued unload then emptied
  them - its requests were read by eSpeak (`PiperE2EDeviceTest.i_*` in the
  full suite on the S25). `onDestroy` unregisters only its own engines.
- **Model loading** (`PiperModel`, numbers from `PiperBenchDeviceTest` on a
  Pixel 8): the first load writes `model.<ORT version>.enc.ort` and
  `.dec.ort` beside the model (`.whole.ort` for a voice that doesn't split;
  the older `.opt.ort` is deleted and rebuilt once, ~3 s) - ORT-format,
  graph-optimized once, with the duration output exposed
  (`PiperAlignment`, the in-Java equivalent of piper1-gpl's
  patch_voice_with_alignment.py). Later loads memory-map them and use their
  weights in place (~15 MB private memory per voice instead of ~80; 1.1-1.3 s
  loads instead of 2.1-3.5 s). Each run shrinks ORT's arena (it otherwise
  keeps ~160 MB of peak per voice); a tiny warm-up run follows every load.
  Re-measured 2026-09-29 (Priyamvada, 3 rounds): this setup renders 11.4x
  real time, the same as copying the weights into memory (11.1-11.6x, +77
  MB); only skipping the arena shrink is faster (12.7x, +160 MB per loaded
  voice - not worth it). Earlier notes of 20-40% lower throughput for the
  mapped weights did not reproduce. Chunking was checked too: every
  sentence ends a chunk, so render-ahead keeps up without gaps down to 2.5x
  real time (0.3 s of gaps in 135 s at 1.8x, an Enhanced voice here).
  XNNPACK was 3x slower; NNAPI was removed (see below).
  ARM session options were measured too (Pixel 8, 2026-09-29), with no gain:
  `mlas.enable_gemm_fastmath_arm64_bfloat16` (same speed, VITS is not
  GEMM-bound), `session.dynamic_block_base` (0-10% slower) and
  `session.intra_op.allow_spinning=0` (Hindi 11x -> 8x, first clause 80 ->
  390 ms). `session.force_spinning_stop=1` (2026-10-29, kept): threads
  still spin during a run but stop at its end, instead of spinning on after
  every run. Pixel 8, 30 TalkBack-like phrases on natural voices, phrase
  cache cleared, A/B/A/B: CPU 8.44/8.40 -> 7.33/7.34 s (-13%), runtime pool
  threads 4.8 -> 3.7 s; first audio unchanged or better (Hindi phrase
  145/149 -> 127/139 ms). Idle measured too: 60 s after speaking, the
  process used 80-90 ms CPU, all ART's own daemons: nothing in the app
  wakes or spins while silent. One shared ONNX Runtime pool for all sessions
  (`ThreadingOptions` + `disablePerSessionThreads`) was measured too and
  rejected: 41 -> 27 threads but more CPU (phrases 7.36/7.85 -> 7.98/8.33 s)
  and contention (3 sentences once 1.6 -> 2.45 s). Galaxy S25 Ultra, Rohan (encoder on
  6 CPU threads, decoder on the NPU), same A/B: CPU 2.47/2.78 -> 1.95/2.30 s
  (-21%/-17%), wall unchanged. NPU, measured on the S25 and rejected (its
  battery draw cannot be read while it charges over USB, so only speed
  counted): ORT QNN run options `qnn.htp_perf_mode` burst +
  `qnn.htp_perf_mode_post_run` power_saver (Priyamvada, 30 phrases 749/872
  -> 790/903 ms, sentences 254/259 -> 273/358 ms, same CPU); Phonon's
  `rpcPollingTimeConfig` 9999 -> 1000 us (30% slower, CPU unchanged). The
  NPU path's remaining CPU is Qualcomm's own RPC queue read loop
  (`libcdsprpc` dspqueue_read_nonblocking + pthread_mutex_unlock, simpleperf
  --app), not a setting of ours. The NPU path is already cheap: Priyamvada
  ~30 ms wall and ~40 ms CPU per TalkBack phrase vs ~250 ms CPU on a Pixel 8
  CPU. Method: a throwaway device test reading
  /proc/self/task/*/stat before and after (clear files/piper/phrase-cache
  first: it survives the process and turns renders into replays). eSpeak's own code already builds -O3 + ThinLTO; no -mcpu flag,
  since the arm64 baseline (armv8.0) is all Android guarantees.
- **Word timing.** Exact from the model's durations when the IPA words pair
  up one to one with the text's words, else proportional
  (`PiperAudio.alignedWordFrames` / `estimateWordFrames`).
- **Never silent.** `TtsService` only uses a model that is already loaded
  (`PiperEngine.getLoaded`); otherwise it speaks with eSpeak and calls
  `preload()`. One bounded exception (2026-12-11, user reports): a request
  may wait up to 1200 ms total (`PiperEngine.awaitLoaded`, shared deadline
  across the planning pass) for a voice whose load is *already in flight* -
  speaking the first seconds, or a whole first mixed-language utterance,
  with eSpeak and switching only on the next read tested as a bug. Never
  starts a load, never waits past the deadline or a stop. Models preload
  on `onLoadLanguage/onLoadVoice`, on settings change and at service start
  (system language, recent voices, then every other assigned language that
  fits). Voices kept loaded (LRU)
  follow `PiperDevice`'s tier: 3 on flagships (Media Performance Class or
  7+ GB), 2 mid-range, 1 on low-RAM phones; `onTrimMemory` keeps only the
  current one. A failed load is not retried for 60 s. Loads (including the
  settings screen's test) all run on the one loader thread.
- **Engine speed check** (2026-11-30, `scratch/voice-eval engine_bench.py`):
  one voice per engine through the TTS framework (`EnglishVoicesDeviceTest`
  records request -> first audio -> done per item; the setup test now waits
  for companion files, or a voice that needs them silently ran as eSpeak).
  S25 Ultra, its saved 450 wpm, lone word / sentence first audio, paragraph
  done: Phonon 18/18 ms, 0.6 s; tiny-voca 37/79 ms, 0.25 s; Amy 39/42 ms,
  0.65 s; Thorsten high 56/47 ms, 0.8 s; Chetan 56/74 ms, 0.75 s; Kitten
  (folded) 64/186 ms, 0.7 s; Supertonic 306/548 ms, 2.0 s (its 8 NPU flow
  steps, kept by ear). Tried and rejected: ORT `session.dynamic_block_base`
  = 4 (two alternating rounds, 5 engines: no consistent gain - tiny-voca
  -40 ms, Thorsten's paragraph possibly slower; same within noise for the
  rest). KleidiAI is already on in the slim build (build.py's default).
  **Pixel 11 Pro** (Tensor G6, 1+4+2 Arm C1 cores, SME2 present in
  /proc/cpuinfo; 2026-12-01, standard build, CPU only, 450 wpm via
  `EB_RATE=257`): lone word / sentence first audio, paragraph done -
  tiny-voca ~28/64 ms, 0.21 s; Amy ~49/77 ms, 0.54 s; Kitten ~69/190 ms,
  0.70 s; Thorsten high ~78/120 ms, 1.45 s; Chetan (Rasa) ~77/162 ms,
  2.05 s (S25 with its NPU decoder: 0.75 s). SME2 A/B on the same build
  (`mlas.disable_kleidiai` per session, off/on/off/on): no difference
  beyond noise for any of the five - these models' hot ops do not reach
  KleidiAI's SME2 kernels, so SME2 phones gain nothing as is.
  Re-run 2026-12-09 (ORT 1.32, same phone and rate, two rounds, release-key
  debug build): tiny-voca 37-40/71-74 ms, 0.22 s; Amy 55-58/68-70 ms, 0.51 s;
  Kitten 84-86/188-196 ms, 0.70 s; Thorsten high 76-80/103-121 ms, 1.38-1.41 s;
  Chetan 81/129-143 ms, 1.89-1.94 s; Pocket 60-65/64-68 ms, 1.86-2.09 s. Same
  as 12-01 within ~10 ms; Kitten's whole-sentence render is the slowest start.
  Threads (2026-12-09, non-debuggable build, file override, 4/5/6/7 x2): all 7
  cores pass the half-capacity test (627/800/1024), so the rule gives 6.
  Kitten sentence 186-191 (4) -> 174-178 (6) -> 166-170 (7) ms, Chetan
  paragraph 1.96-2.06 -> 1.86-1.88 -> 1.78-1.79 s, Amy flat (7 had a 615 ms
  paragraph). 6 is right; 7 is a few % at best, not worth the risk.
  Compiled vs not (`cmd package compile -m verify` vs `speed`, two rounds):
  eSpeak first audio 0.27 ms median either way, cold init 25-46 ms noise -
  a baseline profile would not speed speech up.
- **Device fit.** Intra-op threads = cores with at least half the top
  core's `cpu_capacity`, max 4 (`PiperEngine.threadsFor`): 4 on a Pixel 8,
  2 on a 2+6 phone. The catalog offers Piper "medium" as Standard, "high"
  as Enhanced and "low"/"x_low" as Light. **No voice is hidden** (user,
  2026-11-16: "no voice should be hidden, just add a warning on the phones
  where it may be slow"): Enhanced says "may pause" on LOW tier (and
  heavy ones without a fast CPU); SYSPIN/Rasa letter voices on a phone
  below performance class 33 say "may pause on this phone"
  (`PiperDownloads.mayBeSlow`). Samsung declares no media performance class,
  even on the Galaxy S25 Ultra (8 Elite, 12 GB), so every heavy Enhanced
  voice there said "may pause" (screen check, 2026-11-19);
  `PiperDevice.effectiveClass` counts an undeclared
  `PiperDevice.FLAGSHIP_CHIPS` chip as class 33, so they no longer do.
  **One "recommended" per language** (2026-11-29, user's plan): the best
  graded voice (first in `kept_voices.json`, whose order is the ranking -
  `parseKept` keeps it) that is not slow on this phone says "<quality>,
  recommended" (`PiperDownloads.recommended`, `PiperSettings.recommendedKey`);
  if it is slow, the next graded one; ungraded languages recommend none.
  Enhanced voices no longer say "recommended for this phone" themselves.
  Tamil (Rasa male 1.9% vs female 4.5%) and Kannada (Chetan 1.9 vs Spoorthi
  2.4) were reordered by that day's IndicConformer grading
  (scratch/voice-eval refresh/ninada.json).
- **No NNAPI** (removed 2026-10-08 with its opt-in switch, user's call):
  on a Pixel 8 it took ~10 of ~2700 VITS nodes, ran them on Android's
  reference CPU driver (15% slower) and failed the run for the unoptimized
  graph. The QNN route that replaced it went too (see "No NPU").
- **Stop.** `onStop()` -> `PiperEngine.stop()` -> ORT `RunOptions.setTerminate`,
  plus the chunk loop checks between chunks.
- **Customization.** `piper_style` (Steady/Natural/Lively) multiplies the
  voice's own `noise_scale`/`noise_w` (0.5/0.5, 1/1, 1.3/1.25; measured on
  a Pixel 8 with Priyamvada: mean utterance length 112.6k/117.3k/120.6k
  bytes). Per voice, under Downloaded voices: `piper_speed_<key>` overrides
  `piper_speed`, and `piper_speaker_<key>` picks the speaker of multi-speaker
  voices (names from `speaker_id_map`; the pref was read but had no UI
  before). Test voice uses all of these.
- **Startup preload.** `piper_recent` (device-local, not backed up) keeps
  the last 3 voices used; the service preloads them after the system
  language's, up to the tier's loaded-voice budget. Before, after a service
  restart the first Hindi words were eSpeak's while the voice loaded (~1 s).
- **Speed/pitch.** Model speed via `length_scale` clamped to 0.5-1.8x; the
  rest (rate boost) and pitch via `SpeechSynthesis.sonicStream` (the
  libsonic already linked into espeak-ng), one stream per chunk across its
  pieces (`PiperEngine.Pass.Effects`, with the treble cut): until 2026-10-24
  each piece was stretched and flushed alone, leaving 3-6 ms of digital
  silence and a click at every piece join. Pitch settings 40 (this app's
  default) to 50 (eSpeak's, carried over from older installs) all keep the
  voice's own pitch (`RequestSettings.naturalPitch`); centred on 50 alone,
  the default 40 pitched every voice 7% down through libsonic (Kannada user:
  "annoying sound"). SSML stays on eSpeak; single
  characters too unless `piper_espeak_for_characters` is off. In Indian
  scripts a "character" is an akshara (`TextPreprocessor.isSingleIndicCluster`:
  a letter with its vowel signs, nukta, and virama-joined consonants), as
  TalkBack types, deletes and moves over them; counted as code points,
  कि/क्ष/क्/ड़ reached the natural voices, which garble a lone syllable
  (user report, 2026-10-08). A lone letter run inside a mixed request
  (TalkBack's "क्ष, deleted" with an English UI) stays with eSpeak too
  (`TtsService.isLoneLetter`), and a half letter is named ("क हलन्त") where
  eSpeak alone said a 0.07 s click. Verified on a Pixel 8 by logging the
  route each request took. Capitals (2026-12-11, user report): eSpeak's
  Capitals parameter lives in its wavegen, so a capital read by a natural
  voice (characters pref off) got no pitch raise/beep/"capital". For a
  single capital letter `TtsService` now applies it itself: pitch modes
  shift the natural pitch by eSpeak's raise (3 = 20 points) in 1/100 octaves, beep mode writes the switch-cue
  tone first, say mode prefixes "capital " once the voice is loaded
  on an English natural voice; on any other language's natural voice the
  lone capital goes to eSpeak (`espeakSaysCapital`), which says "capital"
  in that language, as it does without natural voices. Scope "all" in running text still only gets
  eSpeak's per-word treatment.
- **Threading.** Phonemizing goes through `sSynthLock` like every other
  espeak_* call and switches the native voice, so it clears `sLastVoiceKey`.
  Inference holds `PiperModel`'s read lock; eviction takes the write lock.
- **Storage/download.** Voices live in device-protected
  `files/piper/voices/<key>/model.onnx{,.json}` plus the optimized copy,
  deleted with the voice (`PiperVoiceStore`). Once the optimized copy has
  loaded, `ModelFiles.dropOriginal` deletes model.onnx (and a shared
  original): the phone kept both, twice the space (Pixel 8, 2026-10-08:
  Priyamvada 35 -> 18 MB, Hetal 93 -> 49, Kareem 137 -> 74). `source` (the
  model MD5) then stands for it: it marks the voice installed, keys the
  phrase cache and session sharing (`ModelFiles.stamp`), and a second Rasa
  voice installs from the shared optimized copy alone
  (`ModelFiles.hasSharedOptimized`, 28 kB, loads in 2 ms beside the first).
  After an ONNX Runtime update the older copy is adopted
  (`adoptOlderOptimized`; ORT format loads in newer runtimes); if it fails
  it is deleted and `PiperDownloads.restoreMissing` downloads the voice
  again at the next service start. Since 2026-10-15 the Snapdragon build
  drops originals too: its NPU graphs come hosted, not cut from them. Direct
  Boot works). Models sharing one upstream file (all 20 Rasa voices share
  `vits-rasa-13-piper-model.onnx`) keep a single content-addressed copy in
  `files/piper/shared/<md5>.onnx`, symlinked into each voice directory
  (`linkOrCopy`, copy fallback; hardlinks are denied by Android's SELinux
  policy in app storage, so the first version silently copied everything); a voice whose bytes are already shared
  installs with no download (`tryInstallShared`, `-1` from `start()`),
  `dedupSharedModels` folds older duplicate copies on install and on
  `reconcile()`, and deleting the last voice using bytes garbage-collects
  them. Copies another ONNX Runtime version wrote (`<md5>.<version>.*`) go
  once the current runtime's copy exists - the Snapdragon build keeps
  originals, so a runtime update re-optimized and left the old copies (S25:
  1.29 and 1.31 beside 1.30, ~50 MB); the version comes from
  `PiperModel.loadedRuntimeVersion()`, null until a voice loaded the runtime
  (asking would load it). `PiperDownloads`: catalog = rhasspy/piper-voices `voices.json`
  (cached 7 days); the small config is fetched first and refused unless
  `phoneme_type` is espeak/text; the model goes through `DownloadManager` to
  app-specific external storage, is MD5-checked, then moved in by
  `PiperDownloadReceiver` (exported for the system's DOWNLOAD_COMPLETE; acts
  only on ids it enqueued). The first voice of a language is auto-assigned
  (`assignIfFirst`) - only the first: with another of its voices installed,
  "none chosen" means the user chose eSpeak, and before 2026-10-12 a second
  download overrode that.
  `piper_dl_*` bookkeeping prefs are excluded from backups. `complete()` is
  synchronized: the receiver and the page's `reconcile()` can race on it.
- **Community voices.** `assets/piper/extra_voices.json` (voices.json format
  plus `base_url`, `source`, `license`) adds languages rhasspy lacks: Tamil
  (tinisoft rasa female/male, CC BY 4.0; Jeyaram-K hemalatha female / valluvar male, Apache-2.0) and Sinhala (chan4lk, MIT);
  Emirati Arabic female (vadimbelsky, MIT, 22.05 kHz, eSpeak ar phonemes) providing a premier natural female voice alongside the official Kareem male voice; and,
  added 2026-09-29 from a scan of ~2000 Hugging Face repos, Kurmanji (90 speakers,
  Common Voice 24, MIT, default speaker 54), Latvian Rudolfs (Latvian Library
  for the Blind audiobooks with permission, CC0) and Sinhala Dilu (MIT).
  Added 2026-09-29 from the SherpaVoices catalog, each rendered through
  this fork's phonemes and heard first: Indian English SPICOR
  (NavGurukul, AGPL-3.0), Tracy ManyVoice (Bryce Beattie, 16 LibriVox
  speakers, public domain), British assistant Jarvis (jgkawell, MIT),
  HAL 9000 (campwill, Apache-2.0) and Nepali Seto Bagh (Wiseyak, 18 speakers,
  OpenRAIL). Removed 2026-09-30: en_AU LibriVox (DataCraftsmanAustralia),
  which garbles a word spoken on its own ("office" alone -> "in the
  wallpits", Whisper, 3/3) and so every English word switched out of Hindi
  text; whole sentences were fine. Test a candidate on isolated words too
  (SPICOR and Tracy pass). Of SherpaVoices' other 44 Piper voices not carried here, 35
  are named-person/character clones and the rest lack a license or
  provenance, are synthetic-data or non-commercial (OpenVoiceOS Dii/Miro),
  low quality (Sinhala Weerawardhana, 16 kHz), or duplicates. Its Mimic3
  Gujarati would need a Mimic3 input mode ("#" word separator, own id map).
  Rejected in that scan: clones of named people or game/film characters,
  voices named after Azure voices, proprietary or no-provenance models.
  Sinhala voices lack the fork's prenasal `ⁿ` id (skipped, logged). Each
  `base_url` is pinned to a commit so its MD5s always match; only this
  bundled list may set `base_url` (the remote catalog cannot redirect
  downloads - `PiperCatalogTest`). Vet before adding: public, licensed,
  `phoneme_type` espeak, not trained on another company's TTS output, and
  listened to. Their configs name things loosely, so `PiperVoiceConfig`
  takes the display name and region from the catalog key.
- **Kept voices** (2026-10-05). `assets/piper/kept_voices.json` lists, per
  language Whisper large-v3 can transcribe, the two voices it understood
  best (character error rate over six levels: lone words, random words,
  rare words, short and long sentences, a paragraph; close calls rerun on
  a second corpus; harness and full results in scratch/voice-eval).
  `PiperDownloads.keptFirst` lists them first in their language; since
  2026-11-16 the rest stay listed after them (they were hidden before). The
  other bundled extras and NPU decoders were removed.
  2026-10-06: Norwegian keeps only talesyntese (nvcc garbled plain
  sentences: 171 words only it missed vs 5). Whisper cannot judge Indian
  languages (it writes Malayalam in Devanagari or English, Assamese in
  Devanagari), so the Indian voices were re-judged with AI4Bharat's
  IndicConformer (59 voices x 30 lone words + 30 sentences; harness
  scratch/voice-eval big_*.py, big_report.md): Bengali Riya -> Tithi (lone
  words 13 -> 20 of 30), Malayalam Aparna -> Meera (19 -> 24), Nepali Google
  -> Chitwan (8 -> 19); the other Indian choices held. SYSPIN voices garble
  lone words (Telugu Aditya 1/30, Gujarati 4-8/30) and no tried fix helped
  (final '।', longer lead-in, 30% slower). 2026-10-07: English also keeps
  Indian English Rahul (user's choice, after the long-sentence fix below),
  his extras, Compact and NPU entries restored from 8ff10277^.
  2026-10-08: Catalan adds Rviure/ca_ES-ona-high (UPC-FestCat Ona, piper 1.5,
  CC BY-SA 3.0, pinned 6283b705; INT8 in int8-v1, 114 -> 28 MB, log-mel
  0.75 dB): Whisper CER 7.3% vs upc_ona-medium 8.8%, user listened. Turkish
  ozgurguler antalia was rejected (55% CER).
  2026-10-24: Kannada keeps four - SYSPIN Vikram/Ananya back beside Rasa
  Spoorthi/Chetan at a Kannada user's request (they liked them; the ASR
  ranking had dropped them). Since 2026-10-26 they ship int8-v1 like the
  other SYSPIN voices (44 -> 30 MB; PC log-mel to the original 1.91/2.71 dB
  vs 1.45/2.51 for the old Compact, ASR CER unchanged) under the `-medium`
  key and config; an installed old copy is replaced by the daily update
  check. NPU files since 2026-10-27: the INT8 decoders npu-v1 already had
  (vits-syspin-kn-*-npu.onnx), encoder/flow built by build_npu_set.py and
  compiled for the three chips (Galaxy S25 Ultra, Vikram, fresh text, first
  audio: phrases 407 -> 70 ms, sentences 313 -> 65 ms vs the CPU).
  2026-11-16: rhasspy retrained 21 kept voices (piper 1.5, 2026-10-30..11-15).
  Each was made INT8 (`build_small.py`) and graded against its int8-v1 copy
  through the app's own pipeline (scratch/voice-eval/refresh_*.py, report in
  refresh/report.md). The 13 that scored better ship from release `int8-v2`
  with rhasspy's new configs: hu anna/imre, et news, sw lanfrica, sk lili, es
  sharvard, bg dimitar, fi harri, en_US hfc_female, no talesyntese, ne
  chitwan, nl_NL pim, it paola. pt_BR Cadu and Faber also scored better at
  first, but they learned upstream's January Portuguese update; after the fork
  took upstream's revert of it (below) their int8-v1 copies, trained on the
  older Portuguese, won clearly (Cadu 9.5 vs 15.1%, Faber 13.1 vs 17.0%, two
  rounds) and stay. Their int8-v2/npu-v3 assets are published but unused. NPU graphs from `npu-v3`
  (same file names as npu-v2: `build_npu_ctx.py` finds sources by release
  tag), compiled contexts added to `npu-ctx-v1-*`. Kept as they were: amy,
  siwis, jirka, nathalie, mihai (even), and Urdu Fasih (lone words 33 -> 67%;
  its new export is opset 18 with Greater/Max/ScatterElements, which the slim
  runtime lacks). Never replace an int8-v1 asset: older app versions pin its
  MD5s. piper 1.5+ trains on upstream eSpeak NG 724808c (1.3-1.4: 212928b);
  respelling its ɾ / iʲ quirks raised exact spellings but not ASR, so there
  are no rules for it.
  2026-11-26: rhasspy retrained more (11-17..11-24). Of the 14 that differ
  from what the catalog serves, 5 scored better and ship from `int8-v4`
  (NPU parts `npu-v5`, contexts added to `npu-ctx-v1-*`): cs jirka 16.4 ->
  11.8%, fr siwis 13.0 -> 10.5, ko kss 15.4 -> 13.1, pl gosia 12.3 -> 8.1, vi
  vais1000 50.5 -> 44.1 (scratch/voice-eval grade_refresh.py,
  refresh/retrained.json). Worse and kept as they were: eu antton, pt cadu
  and faber, ro mihai, ur fasih v2; even: ca upc_ona, amy, eu maider, nl_BE
  nathalie. Pixel 8: Gosia downloads, loads (1.7 s) and reads Polish
  word for word. NPU contexts not yet run on a Snapdragon phone.
  2026-12-08: rhasspy's 11-17..12-07 retrains, graded the same way
  (refresh_fetch.py / refresh_eval.py, two rounds), better in both: te maya
  4.9 -> 2.6 / 3.1 -> 2.7%, ml meera 4.7 -> 3.7 / 7.2 -> 5.5, pl mc_speech
  10.2 -> 9.3 / 7.5 -> 5.9, ru irina 8.5 -> 7.3 / 6.8 -> 6.1; they ship from
  `int8-v5` with rhasspy's new configs (their phoneme maps changed). Worse or
  even, kept: eu x2, ca ona (13.2 -> 18.0), hi rohan, ml arjun, pl gosia, vi.
  All four pass `build_tinyvoca.check_ops` (opset 15, ORT 1.32).
  2026-12-18 (release `int8-v7`, voice-eval grade_1218*.py, stage_check.py; two rounds
  unless said): rhasspy's retrains of cy bu_tts 40.7/40.3 -> 27.4/26.8% and sr
  serbski_institut 16.8/15.6 -> 13.8/14.0 replace the old models; new
  `te_IN-google-medium` (39 speakers, CC BY-SA 4.0) 2.3/2.0 (INT8 2.4, one run) vs
  Padmavathi 4.7/4.1 and Maya 5.0/3.7, listed second behind the Indic voice (1.4).
  Welsh order kept: gwryw_gogleddol 27.6 (one run) is a tie. Not taken: sq edon's retrain
  (32.8/33.5 -> 32.2/35.3), ml google (6.6).
  2026-12-08: added 6 vetted commit-pinned rhasspy voices (`kept_voices.json`:
  58 languages, 128 voices; `extra_voices.json`: 152 entries): `af_ZA-google-medium`
  (default speaker 7), `ku_TR-berfin_renas-medium` (default speaker 1),
  `ar_JO-clartts-medium` (ranked #1 Arabic, `TASHKEEL`), `si_LK-google-medium`
  (default speaker 1, ranked #1 Sinhala), `gu_IN-google-medium` (#2 behind Nita),
  and `ta_IN-google-medium` (#3 behind Rasa). `PiperVoiceConfig.DEFAULT_SPEAKER`
  sets their best speaker IDs on both Android and NVDA (`natural.py`), and
  `PiperDownloads.sampleUrl()` / `nvda-addon/buildEngine.py` map pinned
  `rhasspy/piper-voices` entries to `rhasspy.github.io/piper-samples`.
  `PiperVoiceStore.languageKey` bridges `cmn->zho` and `nob->nor` so direct
  Norwegian/Mandarin lookups hit kept natural voices.
- **Lithuanian voices** (2026-11-16, `"phoneme_type": "lithuanian"`: rhasspy's
  lt_LT ingute and reginute1). piper1-gpl's phonemize_lithuanian.py (GPL-3.0,
  main branch, not yet in piper-tts 1.8.0) keeps eSpeak's IPA per word and moves
  the stress to the syllable its dictionary names, with one of three pitch-accent
  marks (ˈ ˌ and ˋ, id 166 in these voices' maps); plus letter-name fixes and a
  vocative rule. `LithuanianPhonemes` ports it; `PiperEngine.prepare` re-phonemizes
  each eSpeak clause from its own text span word by word, so spans and word
  timing stay eSpeak's. `usesEspeak()` is true for it. Data in
  `android/data/lithuanian/` (SOURCE.txt; the stress dictionary is CC BY 4.0,
  credited in About). `LithuanianPhonemesTest` checks the port against piper's
  own output for the same per-word IPA (`tools/lithuanian_fixture.py`, 69
  sentences); the fork's eSpeak gives the same per-word IPA as piper's for all
  354 fixture words. Other rhasspy voices with their own phonemizers (thai,
  hebrew, japanese, pinyin) stay refused (`isSupported`).
  Not every rhasspy voice may be re-hosted: fa_IR-magnoliasis has no licence
  at all (its model card says so), so it is not bundled or ranked, only listed
  from rhasspy like any other voice.
- **Per-voice fixes** (2026-10-06, from a per-voice diagnosis: words one
  voice misses that the language's other voices say fine; scratch/voice-eval
  findings.md, diag.py, exp_fix.py). Applied only where Whisper showed a gain,
  never globally (a final '.' for every voice moved the average by nothing and
  broke some voices). `PiperVoiceConfig.FINAL_STOP`: '.' ends an unpunctuated
  sentence (`PiperPhonemes.chunk`), Rapunzelina 38.6 -> 29.8% (short phrases
  71 -> 30%). `PiperVoiceConfig.TASHKEEL`: Arabic vowel marks before eSpeak
  (`Tashkeel`, a port of piper-phonemize's libtashkeel, same output as the
  Python reference), Kareem 16.6 -> 9.7%; text the writer already vowelled is
  left alone; clause spans are mapped back (`PiperPhonemes.remap`) so word
  ranges stay on the caller's text. Its 10 MB model (MIT, rhasspy/piper-
  phonemize pinned commit, MD5-checked) is fetched beside the voice by
  `PiperDownloads.fetchVoiceExtras`, so the APK does not
  grow; without it Kareem reads unvowelled as before. Emirati was trained
  without vowel marks and gets worse with them (15 -> 19%).
  `PiperVoiceConfig.SHORT_CHUNKS` (2026-10-07): Indian English Rahul collapses
  past ~110 letters per model run (audio stops growing, the rest mumbled), so
  its long sentences become one clause per word and `chunk` cuts them at
  `PiperPhonemes.SHORT_CHUNK` (70) letters: Parakeet 37.7 -> 5.9% (Compact
  37.0 -> 6.6%). Its 2026-10-05 Whisper score (39.1, paragraph 100%) was this
  bug. Every other text voice keeps its length on long sentences. Whisper artifacts
  that looked like voice faults: Gujarati Jay "stopping mid-sentence" (Whisper
  dropping long audio: the same text per sentence 18%, like Hetal) and lone
  Gujarati words; Malayalam/Assamese written in Devanagari, Latin or English.
- **Acronyms, app names, phone numbers** (2026-10-08, US English Amy/HFC
  diagnosis, scratch/voice-eval/en_diag). The voices were not at fault:
  eSpeak itself reads OTP "ot-p", UPI "yoopi", KYC "kick", FAQ "fack", and
  "9876543210" as "nine billion...". When a natural voice reads the
  request's language, `TextPreprocessor` always runs `TechWordsNormalizer`
  (the setting now only adds it for eSpeak, which keeps NVDA's reading)
  and `NumberReading.spellLongNumbers` (10+ digit runs digit by digit).
  The normalizer spells letters with spaces ("O T P"): its old hyphens
  joined them into one eSpeak word ("F-A-Q" -> "ɛfɐkjuː", the A lost); a
  lone "A" is the article to eSpeak, so it is hyphened to the next letter
  ("A-T M", "F A-Q"), and plurals are "O T P's" ("O T Ps" reads "P S").
  Parakeet, 4 renders: OTP/UPI/KYC/FAQ 0/16 -> 16/16 per voice; Pixel 8
  end to end confirmed. PhonePe -> "Phone Pay", Zomato -> "Zo-mato",
  Swiggy -> "Swig-ee" (small gains); WhatsApp is heard as "What's up"
  whatever the spelling. Lone short words ("End" -> "And", "All" -> "Oh",
  "On" -> "Um") were NOT changed: Parakeet mishears eSpeak's lone words
  the same way, so an ASR cannot judge them; routing them to eSpeak was
  tried and reverted. Indian names stay anglicized on US voices (Rahul is
  the Indian English choice).
- **Character voices (SYSPIN + Rasa, 2026-10-01).** 42 voices that read
  script letters, not eSpeak phonemes (`phoneme_type` "text"): 22 SYSPIN
  (IISc, Coqui VITS, MIT, 22050 Hz) and 20 AI4Bharat Rasa (CC BY 4.0,
  24000 Hz, one 20-speaker file; each voice is its own entry with
  `num_speakers` 1 and `default_speaker_id` = its speaker, which
  `PiperModel.putInputs` passes as `sid`, so the shared file downloads once
  per voice). Hosted on animeshahilya/sherpa-onnx-respin-syspin releases
  (`PiperDownloads.RESPIN_SYSPIN_RELEASES`, the one non-Hugging-Face
  `base_url` allowed; paths carry the tag, MD5s pin the bytes); configs
  and catalog entries come from that repo's `build_piper_configs.py`.
  `_`/`^`/`$` map to the model's blank, which reproduces its add_blank
  training input (one extra blank at each end). Text voices tokenize as
  NFC letters lower-cased, decomposing only letters the voice lacks
  (`PiperPhonemes.textTokens`): plain NFD split Bengali/Tamil vowel signs
  the voices were trained on composed. Digits become words in the voice's
  language (`PiperEngine.numberWords`): Indian languages through CLDR's
  spell-out rules bundled in `data/numbers/` (bn gu hi kn ml mr ne pa ta te;
  `tools/update_number_words.py`, CLDR main 8ed39456 - the Indian rules came
  after release 48.2; read by `RuleBasedNumberFormat`, checked by
  `NumberWordsTest` with desktop icu4j), the Devanagari languages eSpeak
  lacks (bho brx doi hne mag mai sa) with Hindi's, as eSpeak's Hindi
  stand-in already read them; other languages through the phone's ICU
  (Android's own had only hi/gu/ta/ne/en, Pixel 8, 2026-10-02). Since
  2026-10-15 only Assamese is left: where there are no rules
  `TtsService.naturalRuns` moves the digits to a run
  eSpeak reads in the request's language (`LanguageRuns.splitDigits`, run
  language "zxx", which no natural voice is ever chosen for). Before
  2026-10-02 the voice skipped them: "ಸಮಯ 10:30" was read as "ಸಮಯ". Languages eSpeak lacks (Bhojpuri,
  Chhattisgarhi, Magahi, Maithili, Sanskrit, Bodo, Dogri) keep their own
  language and, like SherpaVoices, become TTS voices of their own once a
  natural voice is chosen for them (`PiperVoiceStore.naturalOnlyVoices`,
  `Voice.naturalOnly`): eSpeak stands in with the rules of the script's
  language (`LanguageRuns.standIn`, Devanagari -> Hindi), which also drives
  text processing (`TextPreprocessor.languageTag`). They must be added in
  `CheckVoiceData` too: Android Settings' TTS language list comes from
  CHECK_TTS_DATA, not `onGetVoices`. Native `sample_text` in
  `values-b+hne` etc. Android has no name for "hne" (its lists say
  "hne (India)"); the app falls back to the catalog's English name
  (`PiperVoiceConfig.englishName`). `PiperSplit` also cuts Coqui
  (`/waveform_decoder/`) and transformers (`/decoder/`) decoders, keeping
  fp16 weights' upcast nodes with the decoder; checked on both: 12-frame
  overlapped decoding matches whole within 2e-6, 256 samples per frame.
  Device-verified on a Pixel 8 and a Galaxy S25 Ultra. Speed is their
  weakness: whole-model ORT on a Pixel 8 CPU, Priyamvada 12x real time vs
  SYSPIN/Rasa 0.8-1.7x (their HiFi-GAN decoders are 7-15x heavier), so
  long text stalls on CPU-only phones.
- **No NPU (2026-12-01, user's call).** The Snapdragon APK (Qualcomm's QNN
  plugin for ONNX Runtime, NPU graphs compiled on the PC per chip, releases
  `npu-v*` and `npu-ctx-v1-*`), Gradium Phonon (English, NPU only) and
  Supertone Supertonic 3 (a beta that needed the NPU to keep up) were removed:
  there is one APK, every voice runs on the CPU. Why: once the voices became
  INT8 and small, the CPU engines started speaking within 30-80 ms on the
  Galaxy S25 Ultra and the Pixel 11 Pro alike (Phonon's NPU 18 ms; nobody
  hears the gap), while QNN cost a second 88 MB APK, per-chip compiled files
  for every voice change, 13-17 s first-use compiles (later hosted), ~250 ms
  of QNN start-up per process, Qualcomm-confidential headers in the build and
  a class of NPU-only bugs (silent wrong ops, DSP restarts, R8 renames in the
  runner). The CPU path loses most on the heavy Rasa/SYSPIN voices (Chetan's
  paragraph 0.75 s on the S25 NPU, 2.05 s on the Pixel 11 Pro CPU - still well
  ahead of speech). Pocket (below) replaces Phonon for English.
  **The update** (`PiperDownloads.removeRetiredVoices`, service start, cheap
  when there is nothing left): installed Phonon and Supertonic voices
  (`isRetiredKey`; `PiperVoiceStore.list` already skips them, their phoneme
  types being unknown) are deleted; a language one of them spoke moves to its
  best other installed voice by kept_voices order, else to eSpeak; Phonon's
  model folder (`piper/phonon/`), the `piper_supertonic_beta` pref and every
  voice's NPU files (`isNpuLeftover`: hosted sources, compiled graphs, markers)
  go; shared files only they used go with the delete's shared-store collection.
  `PiperDevice.FLAGSHIP_CHIPS` (8 Gen 3, 8 Elite, 8 Elite Gen 5) still count as
  performance class 33 when undeclared (Samsung declares none), so heavy voices
  do not say "may pause" on a Galaxy S25. Pocket's sentence chunking moved from
  Supertonic into `SentenceChunks`. The hosted NPU releases stay: 2.13 and
  older still download them.
  **Releases:** signed locally; attach `espeak-release.apk` as
  `espeak-ng-<version>.apk`, then update the repo-root `latest.json`
  (versionCode, versionName, URL, SHA-256, one plain-text `notes` line) and
  push it: that file is what the in-app updater reads (`util/AppUpdater`,
  below), so a release without it is invisible to installed apps. Until every
  Snapdragon install has moved over, also set `snapdragonApkUrl` /
  `snapdragonSha256` to that same standard APK: 2.13 and older Snapdragon
  builds read those keys, and the standard APK installs over them (same
  package and key, voices kept).
- **tiny-voca** (2026-11-19, `"phoneme_type": "tiny_voca"`, keys
  `en_US-tiny_voca_<f2|m2>-medium`, release `tinyvoca-v1`, samples in
  samples-v1): n4ze3m/tiny-voca (Apache-2.0, 4.5M parameters, 24 kHz, two
  voices over one shared model). Added beside the English voices, not instead
  of any: kept_voices is unchanged. A deliberate exception to the community
  vetting rule above: its training audio is all Qwen3-TTS output (Apache-2.0);
  the user listened and chose to keep both. Its phonemes are eSpeak-style
  American IPA plus a stress input, so it reads this fork's en-us IPA as is
  (`usesEspeak()`, but no trained-spelling rules; its own phonemizer, dizione,
  is not used): `TinyVoca.ids` matches greedily, puts eSpeak's ˈ/ˌ on the next
  vowel, adds `<sp>` between words and a closing '.', and packs the stress
  above bit 16 of each id. A few sounds eSpeak's en-us writes have no token
  (en_list, 4463 words: r, x, ç, ɬ, ʲ, ɑ̃, e, u in Kyrgyz, Ahmed, Utrecht,
  blanc, Bologna...): `TinyVoca.FALLBACK` gives the nearest American one
  (r->ɹ, x/ç->k, ɬ->l, ʲ->j, ɑ->ɑː, e->eɪ, u->uː) instead of dropping the sound;
  build_tinyvoca.py's `tokenize` mirrors it. `PiperModel.putInputs` (`tinyVocaInputs`) splits
  them into `tokens`/`stress` and feeds `voice` = the config's
  `default_speaker_id` and `speed` = 1/length scale (pitch stays libsonic's).
  Its vocabulary is the config's `phoneme_id_map` (`_ ^ $` = pad/start/end),
  so warm-up and lead-in code work unchanged. Durations are int64 frames of
  256 samples (`floats` reads them). `TinyVocaTest` pins the ids to the PC
  adapter the voices were graded with (scratch/voice-eval/tinyvoca.py).
  The published export uses operators the slim runtime lacks (Abs, Flatten,
  Floor, Greater, IsNaN, Mod, Or, Round, Xor, and LessOrEqual at opset 17's
  kernel version 16 - the list has 12/13/15) and ORT fused its
  MatMul+bias+Gelu into BiasGelu, which it lacks too: sherpa-onnx-respin-syspin
  `build_tinyvoca.py` rewrites them exactly (and gives the Gelu biases shape
  [1, 1, C] so the fusion does not fire) instead of growing the runtime;
  output bit-identical to the original over 48 inputs. Two traps the Galaxy
  S25 found (the voice failed to load, "no implementation for Or(7)"): a
  missing kernel *version* makes ORT expand ONNX's function body instead
  (LessOrEqual -> Or(Less, Equal)), and ORT 1.30 folds Not(And(Not, Not))
  back into Or - so "or" is done as numbers, and the script checks every
  operator at its exact kernel version, as written and after ORT 1.30's
  optimizer (run it with ONNX Runtime 1.30, the app's; 1.29 hid both).
  **Model speed stops at 1.25** (`TinyVoca.MAX_SPEED`, like Supertonic; libsonic
  does the rest). S25, the user's 450 wpm, English check set rendered through
  the TTS framework (EnglishVoicesDeviceTest) at Amy's length (per-voice speed
  70%), Parakeet: at the 1.8 cap M2 29/68 lone words, phrases 7/17, sentences
  8.0% CER; at 1.25 M2 38/68, 12/17, 5.8%; F2 41/68, 12/17, 5.8%, paragraph
  1.1% - Amy 37/68, 13/17, 5.8%, 1.9%. **Piper's pace** (2026-11-19, user's
  call): tiny-voca keeps the asked rate exactly, while VITS durations bottom
  out at one frame per phoneme (Amy/HFC asked 1.8 make ~1.58), so at the same
  setting it read much faster (450 wpm paragraph 12.6 s vs Amy 17.8 s).
  `TinyVoca.pace` scales the asked speed by the Amy/HFC mean's shortfall per
  Piper model speed (0.876 at 1.0 - tiny-voca is 14% quicker there - to 0.772
  at 1.8; scratch/voice-eval tinyvoca_pace.py, noise off), applied where
  Supertonic applies its RATE_FACTOR. S25 at 450 wpm, sentences + paragraph:
  M2 33.9 s, F2 35.8 s vs Amy 37.6, HFC 34.6 (was 26.1); sentence CER
  5.9/5.8% vs 5.8/7.6%, lone words 31/30 of 68 vs 37/37. S25:
  loads in ~0.3 s (first load ~3 s to optimize), first audio ~18 ms. PC: ~66x
  real time on one thread. ASR at normal pace (PC, two rounds): M2 2.9/3.4%,
  F2 3.8/4.9% vs Amy 6.4/5.3, HFC 7.9/4.8. No NPU files (CPU everywhere).
  **tiny-urdu-tts** (2026-11-26, key `ur_PK-tiny_urdu-medium`, release
  `tinyurdu-v1`): zafar205's tiny-voca fine-tune on 8 h of UrduTTS (model
  Apache-2.0, data CC BY-NC 4.0), voice M2, made by sherpa-onnx-respin-syspin
  `build_tinyurdu.py` (build_tinyvoca's rewrites; bit-identical over 48 runs).
  It was trained on its own Roman Urdu front end, so its config's `tiny_voca`
  block (`PiperVoiceConfig.tinyVocaReplace/Fallback/Stress`) respells eSpeak's
  Urdu IPA first (ʌ ə ɐ ɑ -> a, ɾ ɹ -> r, w v -> ʋ, ɪ̃ ʊ̃ -> ĩ ũ, breathy ʱ -> ʰ),
  stands h in for an aspiration it has no token for (ɽʰ), and sends no
  stress. `TinyVocaTest.urduFineTuneRespellsAndDropsStress` pins the ids to
  `build_tinyurdu.tokenize`, which gives the graded adapter's phonemes on all
  49 corpus items (scratch/voice-eval grade_tinyurdu.py). IndicConformer: 7.0%
  (lone words 15.8%) vs Fasih 12.9% (25.0%) and Fasih v2 21.6% (73.7%; its
  opset-18 export also lacks slim-runtime kernels). Urdu now lists only it
  (`PiperDownloads.ONLY_KEPT`, user: "for Urdu just keep the tiny voca");
  Fasih and Aegis stay bundled so installed copies stay pinned and working.
  Pixel 8 through the TTS framework: 4 Urdu sentences, IndicConformer 0%.
  **tiny-voca-ru** (2026-12-08, keys `ru_RU-tiny_voca_<f|m>-medium`, release
  `tinyru-v1`): egnch/tiny-voca-ru @40653881 (vlapky/tiny-voca-ru is a byte-identical copy; Apache-2.0, data CC BY 4.0,
  Qwen3-TTS teacher), one shared model, made by sherpa-onnx-respin-syspin
  `build_tinyru.py` (build_tinyvoca's rewrites, 48 runs bit-identical). Its own
  rule-based Russian IPA, so the config's `tiny_voca` block respells eSpeak's
  (y -> ɨ, ʃ ʒ ʑ -> ʂ ʐ zʲ, ɭ -> l, ɪ -> i, ʌ -> ɐ for F and ə for M, ˌ dropped);
  stress 1 on the vowel (`TinyVoca.isVowel` gained ɨ for ы).
  `TinyVocaTest.russianRespellsAndStressesYery` pins the ids to
  `build_tinyru.tokenize`. Parakeet, same run (scratch/voice-eval
  grade_tinyru.py), rounds 1/2: F 5.7/4.7%, M 5.7/7.2% vs Irina (int8-v5)
  6.1/7.7%, Ruslan 15.7/18.1%; stress off 6.1/8.1%. Added after Irina and
  Ruslan in kept_voices (nothing replaced). `build_tinyvoca.check_ops` now
  keys ops by the model's opset, as the 2026-12-01 reduced-build list is
  written (since-version keys flagged every tiny-voca model falsely).
  **Community tiny-voca** (2026-12-08, release `tinyvc-v1`, one shared model per
  language `tiny-voca-<family>.onnx`, a config per voice; sherpa-onnx-respin-syspin
  `build_tinyvc.py`, build_tinyvoca's rewrites plus GreaterOrEqual -> Not(Less), 48 runs
  bit-identical each): es marcosmaceo F2/M2 (Castilian, trained on eSpeak NG es IPA),
  fr DanielSuncost F1/M1, ar oddadmix v2.1 assistant F / story M / story F (keys
  `tiny_voca_assistant_f` etc., named by the card's styles), en oddadmix assistant M /
  story F. All Apache-2.0, synthetic training speech. Graded through the app's path
  (scratch/voice-eval grade_tvc.py, same run as the current voices): es F2 4.0/2.0%, M2
  3.8/2.3 vs Claude 6.2/5.2; fr F1 8.3, M1 8.5 vs Siwis 10.5, Tom 13.0; ar 7.8 / 8.0 /
  9.0 vs ClArTTS 12.3 and Kareem 15.8 *with* their vowel marks (ar_recheck.py; the
  tiny-voca Arabic gets worse with tashkeel, 11.8, so it is not in `TASHKEEL`).
  Arabic's replace map then got three fixes found in review, each A/B'd in one run
  (ar_fix.py, ar_emph.py): eSpeak's back a is written "a." and its dot reached the
  model as a full stop mid-word (44 in 1027 words) -> ɑ; geminates "dː" (no token
  for ː, dropped) -> "dd" as the model's front end writes shadda (`build_tinyvc.
  geminates`); and ص ط, which eSpeak marks only with the dental sign (s̪ t̪), were
  plain s t once the sign was dropped -> sˤ tˤ. Assistant F / story M / story F
  7.5 -> 5.9, 7.3 -> 6.3, 9.5 -> 8.1%. grade_tvc.py uses the shipped map. en am6
  2.0/3.0, sf1 2.4/3.7 vs Amy 4.1/5.0, HFC 7.1/4.5. es/fr/ar list them first; English
  puts them just before HFC (never graded against Kitten/Pocket in one run). Not added:
  Turkish (worse), Danish (tie), pt-BR (Cadu better), Sinhala (GPL-3.0, everything
  near 30%+). These five light models (es fr ar en, and Russian's) ship with INT8
  weights (`build_small.quantize`, ~31 -> 7.8 MB each), graded fp32 vs INT8 in one run
  (voice-eval int8_tvc.py, int8_ru.py): es/ar matched, fr 8.4 -> 8.1, en 2.2 -> 2.2,
  ru 5.3 -> 5.7 (noise).
  near 30%+). `TinyVoca.isVowel` gained ø œ y for French stress
  (`TinyVocaTest.frenchStressesRoundedFrontVowels`).
  **RL10x Indic** (2026-12-08, keys `<code>-tiny_voca_indic-medium`, release
  `tinyindic-v1`): RL10x/tiny-voca-indic-30m (CC BY 4.0, trained on AI4Bharat Rasa,
  one female voice for each of 14 languages), one shared model `tiny-voca-indic.onnx`
  (115 -> 30 MB INT8 weights), made by sherpa-onnx-respin-syspin `build_tinyindic.py`:
  build_tinyvoca's rewrites plus a Floor on doubles, TopK (a full ascending sort, values
  only: rank by comparisons, then select) and AveragePool (three Slices), bit-identical
  over 45 runs before INT8; erf-form Gelu biases as [1, 1, C] against BiasGelu. Its
  inputs: `nasal` in stress's place, `langs` (the config's language id per token),
  `style` 0, and speed/pitch as 0-d scalars. `TinyIndic` ports the model's own eSpeak
  front end (text_m22.canon_espeak; its tables ride in the config's `tiny_voca.indic`
  block), pinned to `build_tinyindic.tokenize` on 200 corpus chunks in 8 languages
  (`TinyIndicTest`, resources `tiny_indic_cases.tsv` from voice-eval
  tinyindic_cases.py); NVDA's natural.py has the same port (`tiny_indic_ids`, parity
  test). IndicConformer, voice-eval grade_tinyindic.py, two rounds where a second corpus
  exists: hi 4.3/2.0 vs Rohan 6.9/8.9, Priyamvada 10.5/3.8; te 1.4 vs Padmavathi 2.6; ta
  1.1/1.4 vs Rasa F 2.3/3.7, M 3.2/4.1; kn 1.0 vs Chetan 1.7; ml 2.2/3.1 vs Arjun 4.9/5.3;
  bn 3.4/2.3 vs Anirban 3.1/9.6; gu 2.4/5.3 vs Nita 9.7/20.1; mr 2.2 vs Mrunal 3.5; pa
  2.2 vs Simran 5.9. First in kept_voices for te ta kn ml gu mr pa bn; Hindi second,
  after Kitten Ananya (never graded in one run). Not added: sa (4.6 vs Vedant 4.2), or
  (the judge fails on Odia: every voice ~45%), ur (not graded against tiny-urdu). The
  Rasa voices stay: male voices, and as brx doi mai ne they are the only ones.
  **Pace** (`TinyIndic.pace`, Pixel 11 Pro through the TTS framework, Tamil, voice-eval
  device_kitten.py): at ~175 wpm 1.1% vs Rasa male 1.9%; at the phone's 450 wpm it kept
  the asked rate (paragraph 8.6 s vs Rasa's 9.6 s) and lost, 30.8 vs 23.9%. A model
  speed cap of 1.8 instead of 1.25 was worse (34.7%); slowing up to 11% above normal
  speed (9.7 s) gave 16.8%. Speed (`engine_bench.py`, 450 wpm): phrase first audio
  ~50 ms vs Rasa ~59, paragraph done 446 vs 527 ms; first load 1.3 s (optimizing).
  **Tiny Vanya** (2026-12-09, keys `ru_RU-tiny_vanya_<f|m>-medium`, release
  `tinyvanya-v1`, a user's request): region23/tiny-vanya (OpenRAIL - Dialogs, use
  restrictions in the release's LICENSE; code Apache-2.0; Qwen3-TTS teacher), a model per
  voice, made by sherpa-onnx-respin-syspin `build_tinyvanya.py` (build_tinyvoca's rewrites
  plus AveragePool, InstanceNormalization and ScatterND done exactly; audio max diff 4e-5;
  INT8 weights, 42 MB each). Reads eSpeak's ru IPA nearly as is (small replace map; 3 of
  435 corpus words differ from its own front end) and takes a `pitch_offset` input [1, T]
  (config `tiny_voca.pitch_offset`, -0.173 as published; `PiperModel` feeds it when the
  graph has it). `TinyVoca.isVowel` gained ɵ. Parakeet, two rounds: F1 4.0/3.8% vs
  tiny-voca-ru F 6.0/5.7, Irina 7.0/6.3; M1 5.3/7.4 (lone words 30%). F1 is Russian's
  first (recommended), M1 last. `TinyVocaTest.tinyVanyaReadsEspeakRussianAsIs`, NVDA
  parity cases. PC one thread ~8x real time (tiny-voca-ru 18x).
  **Central Kurdish (Sorani) Vekol** (2026-12-09, key `ckb_IQ-vekol-medium`, release
  `ckb-v1`, a Kurdish user's request): RevgeAI/vekol-tts-ckb-edge (CC BY-NC 4.0; distilled
  from an XTTS teacher), a 22050 Hz letter voice (`phoneme_type` text), INT8 weights
  (20 MB), `build_vekol.py`. Its config adds `text_fold` (Arabic-keyboard ك ي ى ة ھ ۀ ہ
  -> Sorani letters, applied in `PiperPhonemes.textTokens` through `ipaReplace`) and
  `"lead_in": false` (`PiperVoiceConfig.leadIn`, `needsLeadIn`): judge
  rzgar/whisper-large-v3-sorani-kurdish-ckb-v2 (as CTranslate2 INT8, language "fa"),
  FLEURS ckb test/dev corpora (voice-eval grade_ckb.py): speaker 0 with the lead-in
  22.4/18.6%, without 14.3/15.0%, speaker 1 27.7/26.8%, eSpeak ckb 28.7/29.2%. Speaker 0
  is the config's. `values-b+ckb` has a Sorani `sample_text` (a letter voice cannot read
  the English one). `PiperPhonemesTest.letterVoiceFoldsArabicKeyboardLetters`.
  **Kitten Nano Hindi** (2026-11-30, `"phoneme_type": "kitten"`, keys
  `hi_IN-kitten_<ananya|priya|arjun|vikram>-medium`, release `kitten-v1`):
  KittenML/kitten-tts-2-nano (Apache-2.0, StyleTTS 2 student, 24 kHz), the
  17 MB int8 file unchanged (SHA-256 = HF commit 0843ae61), one shared model,
  a config plus a raw `style.bin` pack (510 x 256 float32) per voice, made by
  sherpa-onnx-respin-syspin `build_kitten.py`. Reads this fork's eSpeak hi
  IPA: `Kitten.ids` gives 0, one id per IPA character (NFD fallback), 10, 0
  as kittenml 0.9.8 `kittentts2_tiny` does; no tie joining (Hindi has none,
  and joining every "ts" merged मत्स्य's t-s). Inputs `input_ids`, `style` =
  the pack's row min(tokens - 1, 509), `speed` (`PiperModel.putInputs`);
  the style pack is a companion file (`hasCompanions()`, fetched from
  `KITTEN_RELEASE_PREFIX` folders). Model speed stops at 1.25
  (`Kitten.MAX_SPEED`), libsonic does the rest. Needed slim-runtime kernels
  (LSTM, Resize, Atan, Floor, Greater, Round at opset 17; FastGelu): the
  AAR was rebuilt for them - a catalog entry must never ship ahead of its
  kernels. Ananya is Hindi's first kept voice (recommended) over Rohan.
  Galaxy S25 Ultra through the TTS framework (scratch/voice-eval
  device_hi_kitten.py, hi corpus, IndicConformer): loads in ~0.6 s; at
  ~175 wpm Ananya 3.7% CER (lone words 5.0, sentences 1.2; PC 3.5) - the
  app reproduces the graded model. At the user's 450 wpm (their saved rate:
  on that phone `-e rate 100` is 450 wpm and higher asks are capped): Priya
  25.4%, Ananya 31.3, Arjun 31.3, Vikram 41.5 vs Rohan 29.7; lone words
  35-43% vs Rohan 50%; paragraph 5.6-6.4 s vs Rohan 6.6 s. Paced since
  2026-12-08 like the Indic model (`TinyIndic.pace`, NVDA `slow_above_normal`):
  Pixel 11 Pro, Ananya at 450 wpm 19.5 -> 11.5% (paragraph 6.0 -> 6.8 s; Rohan
  23.2%, 6.5 s). S25 CPU benchmark: ~10x real time on phrases, ~18x on
  sentences. KittenML publishes no NPU build; Kitten Mini (better by ear)
  runs only ~2.2x on the S25 CPU, too slow for screen-reader use.
  **kitten-v2** (2026-11-30): the same Nano models for English (10 voices),
  German, Portuguese (pt-BR) and Italian (4 each), keys
  `<code>-kitten_<voice>-medium`, `build_kitten.py ... kitten-v2 en de pt it`
  (it reproduces kitten-v1 byte for byte). French (Tom 11.5% vs Kitten
  16.7%) and Russian (Irina 6.1% vs Olga 7.7%) lost and were not added;
  Spanish tied (scratch/voice-eval grade_kitten2_multi.py). Their configs
  carry misaki's folds as `kitten.replace` (`PiperVoiceConfig.ipaReplace`,
  shared with tiny-voca's list): EspeakG2P's for de/pt/it (a^ɪ -> I, t^s ->
  ʦ...), EspeakFallback's for English, whose model learned misaki's US
  dictionary phonemes (flap T, ᵊ, A/I/O/W/Y, no ː). A non-empty list makes
  `wantsTies()` true and the phonemizer asks eSpeak for "^" inside
  multi-letter phonemes (`piper_phonemize(..., tie)`, espeakPHONEMES_TIE, as
  `espeak-ng --tie=^`); every other voice still gets untied IPA. Joining
  untied text by pattern instead merged real pairs (German "Deutschland"
  t-ʃ, "bereits" t-s; English "Carolina" ə-l). `KittenTest.
  tiedIpaMatchesTheGradedAdapter` pins 48 cases to the grader's ids. Kept:
  each language's Kitten voices first, ranked by score (recommended: en
  Vincent, de Lukas, pt Juliana, it Davide), then the Piper voices.
  Kept voices have no per-language cap (user, 2026-11-30): the first one is
  the recommended one. Character errors, PC (S25 through the TTS framework,
  ~175 wpm, `scratch/voice-eval device_kitten.py`): Vincent 2.5% (3.8),
  Lukas 9.6 (11.1), Juliana 3.3 (3.3), Davide 5.7 (5.9). Score phone clips
  with 0.3 s of silence added each side: the app trims a lone word to its
  speech and Omnilingual misreads such clips (German words 56% unpadded,
  39% padded; PC renders carry their own silence).
  **Speed (2026-11-30):** ORT kept Kitten's 222 weight DequantizeLinear
  nodes and ran them every call (ALBERT's shared weights once per layer):
  61 of 139 ms of a lone word on the PC. `PiperVoiceConfig.foldsWeights`
  (Kitten only) opens with `session.disable_quant_qdq`, so they fold into
  float once at session creation (`PiperModel.open`). The optimized copy
  saved on disk stays compact INT8 since 2026-12-11 (a folded copy made an
  18 MB voice 67 MB; the fold now happens on the by-path open instead of
  at save, trading ~100 ms of load time and the float weights in RAM for
  the disk). Session sharing across Kitten voices of one model goes
  through `PiperModel.withConfig`, which must keep the *new* voice's file:
  its style.bin lives beside it, and keeping the first voice's file made
  every switched-to Kitten voice speak with the first voice's style.
  S25 through the TTS framework (`scratch/voice-eval engine_bench.py`,
  the phone's 450 wpm, fresh optimized copy each): lone word first audio
  170 -> 64 ms, sentence 302 -> 186, paragraph done 1095 -> 692; +41 MB
  while loaded (PC). Scores unchanged (PC, `KITTEN_FOLD=1`: Vincent 2.9 vs
  2.5, Lukas 9.5/9.6, Juliana 3.3/3.3, Davide 6.0/5.7); waveforms differ
  only as much as the graph's own RandomNormalLike noise allows. Not for
  Piper/SYSPIN/Rasa: their INT8 decoders run integer kernels and folding
  made Enhanced/Compact 2x slower (Amy medium gained ~10%, not worth it).
  Tried and rejected (2026-12-08): a lone word renders ~50% silence, and the
  decoder is ~49% of a run, so capping the predicted silence durations
  (after Round/Clip, scratch/voice-eval kitten_caps.py) was A/B'd: lone-word
  errors 0 -> 7.4% (caps 6/5/2 frames) and 14.8% (4/4/1) for only 5-8% speed.
  Streaming its decoder (2026-12-09, voice-eval kitten_stream.py, rejected by
  ear): the text side runs once and the audio side (91% of a run at ~70% of the
  time: generator 161, source 37 of 289 ms on the PC) decodes in pieces; the
  source's running phase (/CumSum_1, double) is passed exactly. ~45% sooner
  first audio, but nearly every generator layer is AdaIN (instance norm over
  the whole sentence), so a piece decoded alone differs: first 0.6 s 1.0-2.1 dB
  log-mel from the whole render (two renders differ 0.2 dB), not a level
  difference; the user heard it. The only clean fix seen (a Kokoro streaming
  export) retrains those norms as fixed ones on a GPU; user chose to leave
  Kitten as is. sherpa-onnx (12-2026) also renders Kitten whole; nothing to take.
  **Long clauses:** Kitten fails past 512 ids ("/bert/Expand: invalid
  expand shape"), tiny-voca takes 512 tokens, and one eSpeak clause can run
  to ~800 characters (an unpunctuated list, OCR text).
  `PiperVoiceConfig.maxChunkPhonemes` (400 for both) makes
  `PiperPhonemes.chunk` cut such a clause at word boundaries (`capped`; text
  spans shared in proportion, only the last piece ends the sentence) and
  close a chunk before a clause would pass it. S25: a 200-word run-on
  sentence, 33 s of audio, Parakeet 198/200 words (1.2%).
- **Pocket TTS 18M** (2026-12-01, `"phoneme_type": "pocket"`, keys
  `en_US-pocket_<voice>-medium`, release `pocket-v2`):
  Kyutai's English 18M (english_18m_refl_2026-10, CC BY 4.0; 21 voices, 13 CC BY, 6
  CC0, cosette and jean CC BY-NC - NOTICE.txt in the release), every phone, CPU only.
  sherpa-onnx-respin-syspin `build_pocket.py` exports the flow LM as one step graph
  (its KV cache as inputs/outputs, the one-step sampler inside) and Mimi's decoder,
  both INT8-weight (16.2 + 3.6 MB; PC grading INT8 3.1% vs fp32 6.0%, noise);
  `build_pocket_catalog.py` writes the configs and `assets/piper/pocket_voices.json`.
  Each voice is a ~2 MB fp16 KV cache (`voice.bin`, Kyutai's precomputed state) beside
  the shared flow model and companions (decoder, tokenizer, pocket.json). `piper/Pocket`
  ports pocket-tts 4.0.1's text preparation and SentencePiece tokenizer (`PocketTest`
  pins them to its output) and its generation loop. Text in, model speed 1 (libsonic
  does rate and pitch), noise seeded per chunk (the phrase cache relies on it).
  **Streamed** (`PiperModel.streamFrames`, `Pass.renderStream`): Mimi is
  causal, so decoding a chunk's first n latents from a fresh state gives exactly its
  first n frames of audio (2+ frames, within 1e-6 on the PC; one alone differs), and
  `Pocket.synthesize` hands out audio after prefix decodes at 2, 4, 8... frames
  (`FIRST_STREAM_FRAMES`, doubling, so the whole stream decodes about twice the
  latents); each voice says a sentence at load to learn its level
  (`learnStreamLevel`). Pixel 11 Pro (CPU, 450 wpm, `engine_bench.py`): lone word /
  sentence first audio 153/477 -> 64/70 ms, paragraph done 2.1 -> 2.3 s (Amy 52/82 ms,
  0.54 s). Through the framework at ~175 wpm (`device_kitten.py 100`, Parakeet): Alba
  3.4% (PC 3.1), lone words 2.8%. 30 stops mid-stream clean
  (`PiperLatencyDeviceTest#stopDuringFirstChunkPieces -e stoplang en`), PiperE2E 10/10.
  **Loads (2026-12-01):** both graphs keep an optimized ORT-format copy beside the
  shared file (`Pocket.optimizedCopy`: `shared/<md5>.<runtime>.ort`, 18.4 + 4.2 MB, one
  for every Pocket voice), written at the first load and memory-mapped after (mappings
  kept in `Pocket.mapped`, proguard-rules.pro); before, both graphs were optimized at
  every load (767 ms). The level probe's result is kept in the voice's own folder
  (`PiperEngine.STREAM_LEVEL_FILE`; not the shared model object's folder, which is the
  first voice's), saving its 293 ms sentence. Pixel 11 Pro: load 1257 -> 629-693 ms
  (first ever 1.78 s); phone grading identical (3.4%, every level). Stuart Bell's
  level is ~50x below Alba's: his recording is that quiet (PC peak 0.14 vs 0.89).
  **Where the rest goes** (Pixel 11 Pro, per chunk): flow ~8 ms a frame; Mimi decoding
  as much again or more (76 frames 518 ms, growing faster than linear), and streaming
  decodes each growing prefix from a fresh state (a 12-frame phrase decodes ~25
  frames).
  **Stateful decoder (2026-12-01, release pocket-v2):** sherpa-onnx-respin-syspin
  `build_pocket_stream.py` exports Mimi's decoder with its streaming state as inputs and
  outputs (`latents, state [1, 157632], offset` -> `audio, state_out`): the transposed
  convolutions' overlap tails, the causal convolutions' left context, and each of the 12
  decoder-transformer layers' keys/values for the last 50 positions (its attention
  `context`, so that window is all the past it reads; unfilled slots sit at negative
  positions and are masked, so zeros are a fresh start). `Pocket.Decode` feeds each call
  only the frames not decoded yet; `offset` advances 16 per frame (12.5 Hz latents ->
  200 Hz transformer). PC: pieces of 2, 2, 4, 8... frames equal a fresh decode of the
  whole chunk within 6e-6 (float); INT8 is as close to float as the old INT8 decoder
  (log-mel 0.9-1.0 dB both). It replaces the old decoder outright (one call from zeros =
  the old fresh decode); pocket.json's `stream_decoder` gives the state size. pocket-v2 is
  the whole set (flow, that decoder, tokenizer, pocket.json, voice states, configs);
  pocket-v1 was deleted the same day (user's call) - no released app had used it, Pocket
  postdates 2.13. Pixel 11 Pro: paragraph 2.0-2.2 -> 1.89-1.96 s (Alba),
  3.3-3.5 -> 3.12-3.15 s (Stuart Bell), Stuart's phrases 182-190 -> 155-159 ms done; only
  the first, streamed chunk gains (later chunks decode once either way). Phone grading
  unchanged (3.4%, every level), PiperE2E 10/10, 30 stops clean.
  **Load breakdown, other voices** (same phone): Piper medium/high encoder session
  ~450 ms of a ~550-610 ms load (decoder 2-37 ms, warm-up ~55 ms); not its INT8
  weights - folded to float (57 MB encoder) it still took 437 ms - and Microsoft's
  1.30 is as slow, ORT 1.32 ~3x faster (see "APK size"). Rasa encoder 136 ms; Kitten
  ~620 ms to open its one graph; tiny-voca ~260 ms.
  All 21 graded on the PC (voice-eval `grade_pocket_onnx.py`, INT8, 0.3 s tail,
  refresh/pocket_onnx.json): the seven that beat HFC (6.2%) are merged into English's
  kept list by score - alba 3.1 (second, after Kitten Vincent 2.5), stuart_bell 4.5,
  eponine 5.3, jane 5.5, caro_davy 5.7, javert 5.8, azelma 5.9; the rest (6.7-16.7%,
  cosette worst) stay listed after the kept voices.
- **Compact tier** (quality "compact", keys `<lang>-<name>-compact`, release
  `compact-v1` on sherpa-onnx-respin-syspin, made by its `build_compact.py`):
  the same voice with only its HiFi-GAN decoder in INT8 (static QDQ,
  per-channel, Conv/ConvTranspose), keeping the decoder's last upsampling
  stage and conv_post float (where INT8's noise floor showed: pause noise
  -50.6 -> -55.2 dBFS). Text encoder, durations and flow stay float, so word
  timing is unchanged (whole-model dynamic INT8 had shifted durations).
  Pixel 8 CPU, 4 threads: Kavya 1.9 -> 2.9x real time, Kaveri 1.2 -> 2.3x,
  LJSpeech high 1.3 -> 2.3x; 42-49 MB instead of 58-62 (114 for Piper
  high). User listened: "compact sounds ok". Offered for all 42 SYSPIN/Rasa
  voices and 10 Piper "high" voices whose licences allow re-hosting (not
  lessac: Blizzard licence; ryan: NC; es_MX-claude and en_US-libritts:
  older exports with unnamed graph nodes, so no decoder to find - they
  don't stream-split either).
  `PiperSplit` finds the latent as conv_pre's input (INT8 Rasa lists its
  speaker "cond" Conv first; node order alone fed it the speaker vector).
  Downloaded-voices storage totals count shared inodes once
  (`PiperVoiceStore.diskBytes`), plus the shared store's files derived
  from a voice's model (Supertonic's NPU graphs, linked from no voice
  folder). A downloaded voice shows its whole size and "shared with N
  other voices"; a catalog row shows what downloading it would add now
  (`CatalogVoice.downloadBytes`: model and Supertonic companions - listed
  as `extra_files` in its catalog entry - only where the shared store
  lacks them; a second Rasa or Supertonic voice is well under 1 MB).
  **SYSPIN/Rasa: one version since 2026-10-11** (user's call - the 2.9
  INT8 voices were well liked, the big Standard not needed). Each kept
  SYSPIN/Rasa voice is one catalog entry: the Standard key (`-medium`,
  quality "medium", its `piper-v2` config) with the Compact model
  (`int8-v1/...-compact.onnx`); no `-compact` entries, no `heavy` flag (so
  plain "Standard" labels and no Compact steering).
  **Piper "high" too since 2026-10-12** (user: "everything should be more
  unified"): de thorsten, kk issai, uk mykyta/oleksa are their `-high` key
  and config with the Compact model; the twin machinery (Compact-first
  catalog order, swap offers, `heavy` flag, `PiperDevice.heavyFit`) is
  gone. Their configs differ from Compact's in quality and indentation, so
  `mergeInto` patches the quality to the Standard's own and records the
  catalog's config MD5 (no second download). Installed copies move
  over: an old Standard through `checkForUpdates` (its model MD5 changed),
  an installed Compact through `PiperDownloads.mergeCompactTwins` at service
  start - folder renamed to the Standard key, config quality patched (the
  released configs then match the catalog's byte for byte, checked for all
  28), assignments/speed/speaker/recent prefs moved, a Standard copy beside
  it deleted. Its rule: the Compact key is no longer listed and its Standard
  twin is (`mergedTwin`). `PiperSplit` puts a Compact latent's
  QuantizeLinear/DequantizeLinear pair (and Rasa's speaker vector's, copied
  since the flow reads it too) in the decoder, so the boundary keeps the
  Standard names (`/Mul_7_output_0`, `/Add_output_0`); checked on PC: enc+dec
  equals the whole model exactly.
- **INT8 weights** (2026-10-08, release `int8-v1` on sherpa-onnx-respin-syspin,
  its `build_small.py`): every model the app lists is stored with INT8
  weights - per output channel, the clip with the least squared error,
  widened back to float by a DequantizeLinear in front of its consumer, so
  compute stays float (no activation clipping, no noise floor). Piper and
  community voices are bundled under their own keys (63 -> 17 MB; Piper high
  114-128 -> 43-47 MB, below); `PiperDownloads.mergeExtras` lets a bundled entry replace
  rhasspy's of the same key, and `checkForUpdates` moves installed copies to
  it. There is no second version of these: the user heard them as the same.
  Heavy voices kept Standard + Compact until 2026-10-11 (SYSPIN/Rasa now
  ship only Compact, see above; Piper high since 2026-10-12): Standard computes its HiFi-GAN
  decoder in fp16 (`_half_decoder`; conv_pre stays float so the split and
  the NPU decoders still read the float latent) - Pixel 8, SYSPIN decoder
  2.0 -> 2.4-2.7x real time, 62-78 dB SNR vs float32, 58 -> 43 MB (Rasa
  62 -> 48.5); Compact keeps its INT8 decoder (4.0-4.6x) and shrinks
  (SYSPIN 44 -> 30, Rasa 49 -> 34). Measured and rejected (2026-10-08, user's call): the
  fp16 decoder's weights stored INT8 and widened to fp16 per run
  (com.microsoft DequantizeLinear, fp16 scale; ORT keeps it unfolded, so
  the phone copy is small too): 43 -> 30 MB, 23 dB SNR, but the Pixel 8
  CPU decoder 6-7% slower, and it needs that kernel added to the slim
  runtime. Slow phones get the 30 MB Compact anyway. Measured (scratch/voice-eval/size,
  compare.py, noise scales 0): log-mel distance to the original 0.74-1.15
  dB over 11 voices (es_MX-claude 1.64; the first Compact was 1.43); ASR
  error rates unchanged within noise. Pixel 8, native ORT 1.29 bench
  (`/data/local/tmp`): whole Priyamvada 10x real time either way, so the
  per-run DequantizeLinear costs nothing; a Piper medium decoder is 17-18x
  in float32, INT8 or fp16 alike - nothing left to gain there; fp16 for
  Compact's float last stage: no clear gain. ONNX Runtime keeps the
  DequantizeLinear nodes when it optimizes, so the `.ort` copies stay small
  too. An fp16-stored weight's widening Cast is folded into its
  DequantizeLinear: through the Cast, `PiperSplit` passed every decoder
  weight across the split. INT4 (block-wise, opset 21): 4.3 dB, no size gain.
- **Phrase cache** (`PiperPhraseCache`, in `PiperEngine.Pass.render`):
  screen readers repeat short phrases ("Button", "Double-tap to activate"),
  so a chunk's raw model output is kept and replayed through the normal
  post-processing (level, trim, speed, pitch - so those settings still
  apply). Keyed on the voice's model file (key + size + mtime), speaker,
  model speed, style and the chunk's phoneme ids: a dictionary edit or voice
  update just misses. Chunks up to 3 s, kept from their first sighting, 8 MB
  of 16-bit audio, LRU, memory only (gone with the process - which is what
  makes first-sighting admission acceptable); forgotten on unload. Measured
  with `PhraseCacheReplayDeviceTest` (replays `tools/talkback_trace.py`'s
  TalkBack-like trace of real screens through the TTS API, render-to-file,
  ~1 min; driving real TalkBack over adb was unreliable - injected swipes and
  Alt+arrow keys moved focus only sometimes): Pixel 8, Priya Compact, 258
  utterances: second-sighting/float 46% of chunks (its ceiling), 35 entries
  in 5.7 MB; first-sighting/16-bit 60% (ceiling 64%), 92 entries in 7.1 MB;
  first audio 5 ms cached vs ~540 ms rendered. Counts only (never text) go
  to the log every 25 chunks and accumulate in prefs
  `piper_cache_hits_total` / `piper_cache_chunks_total`. Second tier on
  storage (`PiperPhraseCache.setDisk`, `files/piper/phrase-cache`,
  device-protected and outside the backup rules): 32 MB, a phrase written
  once heard twice (hits count as sightings - memory keeps it from the first,
  so its repeats are hits), each file `<voice key>-<hash>.pcm` holding its
  full key (checked on read: a hash collision never plays another phrase),
  oldest out past the cap (trimmed every 20 writes), a deleted voice's files
  deleted with it. Pixel 8, replay in two processes: run 2 (memory empty, as
  after the service restarts) 78% of chunks from the cache vs 60% cold, 45
  read back from storage at ~8 ms, whole session 46 vs 90 s. Idle
  pre-rendering not done: storage already covers restarts; only a style,
  speed or voice change starts the cache over.
  Android performance hints (ADPF) were measured and dropped (2026-10-01):
  a hint session over ORT's pools ("piper-loader" threads), the renderer and
  the synthesis thread, 100 ms target, reporting each chunk render. Pixel 8,
  the replay test inside 150 s Perfetto power-rail traces, off/on/off/on:
  CPU energy 192.7 vs 181.3 J (within the run-to-run drift, which fell
  200 -> 183 -> 186 -> 179 J as the phone settled), render to first audio
  614 vs 600 ms (two "off" runs alone differed 540 vs 687 ms). No gain, no
  measurable cost. Perfetto configs must be in /data/misc/perfetto-configs;
  rails are power.rails.cpu.big/.mid/.little in uWs.
- **Voice-file auto-update** (`PiperDownloads.checkForUpdates`, from the
  service's warm-up thread, at most daily, natural voices on): each voice
  keeps a `source` file (catalog model + config MD5; hashed once, streamed,
  for older installs); a changed catalog entry re-downloads through the
  normal path at once, on any network and without waiting for charging
  (the user asked for neither restriction),
  and `complete()` swaps it in only after the checksum matches. The voices
  -changed broadcast unloads that key so the new files load on next use.
  The bundled list changes with app updates, rhasspy's with its voices.json.
- **Language switching.** Like eSpeak switching language by alphabet,
  `LanguageRuns` splits each unit by script (Devanagari -> hin, Latin ->
  eng, ...; a script the speaking language is written in stays with it)
  and each run goes to its language's natural voice when one is chosen and
  already loaded - the first use starts loading it and the current voice
  reads that run meanwhile. Preloading
  only on phones that keep several voices (`keepsSeveralLoaded`), so a
  one-voice phone does not evict and reload on every switch. A run in a
  language with no loaded natural voice (Gujarati with only Hindi and
  English natural voices, or English words with only Hindi - the user's
  choice) is read by eSpeak in that language: `TtsService.espeakReadsPart`
  sends such a request down the eSpeak path, where `withNaturalRuns` gives
  the voice's own runs back to its natural voice. Before 2026-09-30 such
  runs stayed with the current natural voice (Priyamvada read Gujarati
  from eSpeak's Gujarati phonemes). A request has one sample rate, so a
  voice at another rate is resampled to it (`PcmResampler`, windowed sinc,
  in `TtsService`). Until 2026-10-02 such voices were skipped
  instead: the 24 kHz Rasa voices (Kannada Spoorthi/Chetan, Tamil Kaveri...)
  never spoke inside English or Hindi requests - a tester reported them as
  "not responding" - and a 24 kHz primary voice read English itself. Numbers and
  times (`VoiceSettings.PREF_NUMBERS_LANGUAGE`, on the Mixed-language page,
  replacing the "Numbers in English text" switch, whose "on" reads as
  "around"): automatic (unchanged), the words around them, the voice's
  language (digits become their own run, `LanguageRuns.split(..., numbers)`)
  or English (written out as English words for non-Latin voices,
  `NumberReading.englishNumbers`, 10:30 as "ten thirty").
  The same holds when an eSpeak voice is speaking (`withNaturalRuns`):
  English on eSpeak with a Hindi natural voice chosen hands each Devanagari
  run to it as its own unit, resampled to eSpeak's 22050 Hz where its rate
  differs. Before this, only a natural primary voice switched,
  so eSpeak-English users never heard their Hindi voice in mixed text.
  `PiperE2EDeviceTest.j_*` checks it (the render must differ from eSpeak's own with the Hindi voice unset; peaks stopped telling them apart with the INT8 voices).
  Script tables (`LanguageRuns.LANGUAGE_SCRIPT` + `ALSO_WRITTEN_IN`) decide
  what is "another language": a language's text in any of its scripts stays
  with it. Kurdish `ku` is Kurmanji (Latin) - it was listed as Arabic, so the
  Kurmanji natural voice never got Kurmanji text (fixed 2026-10-04, with
  missing grc/hyw/hak/cmn/nog/ab/shn/bpy/chr entries and two-script
  languages: Serbian, Kazakh, Uzbek, Sindhi, Santali...). eSpeak voices for
  their language in another script (`fa-latn`, `cmn-latn-pinyin`, `en-shaw`;
  `Voice.isScriptVariant`) never use natural voices, which were trained on
  the usual script. Devanagari text is split by sentence among Hindi,
  Marathi, Nepali, Sanskrit and the SYSPIN/Rasa dialects
  (`DevanagariClassifier`): one language per sentence (no voice switch
  mid-sentence), leaving the default Devanagari language only on clear
  evidence (`SWITCH_MARGIN`); Hindi vs Marathi also uses fused Marathi case
  endings and each language's own words. `DevanagariCorpusTest` runs
  `test/resources/devanagari/` (50 Hindi + 50 Marathi tuned, 20 + 20 held
  out, 1 held-out Marathi miss) with Hindi, Marathi and English voices: keep the tuned set at zero misroutes
  and add a failing sentence there before changing the rules.
  A language the user chose for a script (see "Mixed languages" below)
  replaces the script's default here too, and `piper_switch_languages`
  (on by default) turns natural-voice switching off.
  Within a script, a run's language comes from letters only that language
  uses (`LanguageRuns.identify`, 2026-10-05): Cyrillic is Russian unless
  Ukrainian/Belarusian/Serbian/Macedonian/Kazakh/Tatar/Bashkir letters say
  otherwise; Arabic script is Urdu/Pashto/Sindhi/Sorani/Uyghur by their own
  letters, else Persian or Arabic by the weaker ی ک پ گ vs ة ي ك markers;
  Bengali script with ৰ/ৱ is Assamese; Han is Japanese when the text has
  kana, Korean when it has Hangul. A script the user chose a language for
  is never second-guessed. Since 2026-10-29 Cyrillic, Arabic and Bengali
  script are decided per sentence, in the request's own script too (a
  Ukrainian sentence in a Russian request, an Arabic quotation in Urdu):
  before, one marker letter moved the whole run ("Слава Україні" read a
  Russian request in Ukrainian; one Urdu sentence an Arabic one in Urdu).
  `NOT_WRITTEN` lists letters a language never uses (ё is not Ukrainian):
  a sentence never goes to such a language, and a request language with a
  list stays unless the sentence has one of them (Belarusian ы stays
  Belarusian). Weak shared letters (Persian ی ک) move a sentence only out
  of the script's default language, or to Arabic with two of its letters,
  so a short Urdu "کیا؟" stays Urdu. `languageIsToldApartPerSentence`. On the eSpeak path (natural voices on), a run
  eSpeak would not switch to by itself (`LanguageRuns.espeakReadsItself`:
  it spells Cyrillic, Telugu, Thai... letter by letter and reads Marathi or
  Urdu with the wrong rules) gets that language's eSpeak voice;
  `ScriptSwitchingDeviceTest` checks a Ukrainian sentence under an English
  voice reads exactly as long as the Ukrainian voice. Two traps found
  there: a request that is one unit in another voice took the direct path
  in the request's voice (fixed), and eSpeak recomputes speed only when the
  rate is set, so a voice file's `speed` (uk 80) stuck for that unit and the
  next one - the unit loop sets the rate after each voice. With natural
  voices off nothing changes (NVDA parity).
- **Crash guard.** A native crash inside ONNX Runtime kills the process and
  Android restarts the service, which reloads the voice: a crash loop that
  silences TalkBack. `PiperCrashGuard` records voices whose native work is in
  progress (a file, written around every load and inference); if the last
  process died of a native crash (`ApplicationExitInfo`) with a voice in that
  file twice within 10 minutes, the voice is suspended - `resolve()` skips it,
  its language row says so, and choosing it again clears it. Deliberately not
  "reset on success": GC-timed crashes let several inferences succeed first.
- **Network.** `INTERNET` exists only for the catalog, samples and voice
  downloads, and app updates - never on the speech path. Keep it that way.
  **App updates** (`util/AppUpdater`, 2026-10-15, modelled on Tarang's): the
  settings screen fetches `latest.json` from raw.githubusercontent.com at most
  daily (and About -> Check for updates on demand), offers a newer versionCode
  with its notes (Update / Later / Skip this version), and Update opens the
  APK of the running build's kind (`BuildConfig.SNAPDRAGON`) in the browser;
  Android's installer takes it from there. 2.10 downloaded and installed the
  APK itself (`REQUEST_INSTALL_PACKAGES`, DownloadManager, SHA-256 check,
  FileProvider) and Play Protect blocked it as an unsafe app; Tarang has the
  same in-app installer and is not blocked, so most likely it is the pairing with a
  speech engine that hears everything the screen reader says (and Recent
  speech) that looks like spyware. Confirmed 2026-10-29 on a Galaxy S25 Ultra
  (installed through My Files, as users sideload): the published 2.10
  Snapdragon APK says "Harmful app blocked"; this build, the same apart from
  the updater, says "App scan recommended" and after Google's scan "This app
  looks safe". Do not add the permission back. Never from
  the speech service. Microsoft's
  onnxruntime-android merged in a `TelemetryInitializer` content provider
  and `ACCESS_NETWORK_STATE` (the provider ran at every process start and
  set up telemetry networking); our own ORT build and Qualcomm's QNN plugin
  merge in neither, so the manifest no longer removes them (2026-10-13).
  Check the merged manifest on every ORT or QNN bump.
- **APK size.** ONNX Runtime is this app's own build (2026-10-08,
  `libs/onnxruntime-voices-1.30.0.aar`, recipe and operator list in
  `tools/ort-voices/`): arm64 only, only the operators the voices use, no
  NNAPI/XNNPACK/WebGPU/ML ops/telemetry. `libonnxruntime.so` 16 MB instead
  of Microsoft's 33 (6 MB compressed in the APK instead of 12; APK 34.7 ->
  28.4 MB, and 17 MB less unpacked on install). The operator list comes from
  every kind of voice model the app loads, as published and as ONNX Runtime
  optimized it on a Pixel 8 - ARM-only fused kernels (NhwcFusedConv,
  QLinearConv, QLinearLeakyRelu) appear only there; a model kind missing
  from it fails to load (missing kernel), so regenerate the list (see the
  script) before shipping a new kind of model or a new runtime version.
  Pixel 8: same speed as Microsoft's build (SYSPIN fp16 decoder 2.7-3.2x
  for all; Priyamvada whole equal); a session takes ~80 ms longer to create.
  **Supertonic's ops removed (2026-12-01):** the entries only its commit had
  added go unless a later model kind uses them (create_reduced_build_config
  over Kitten, tiny-voca, tiny-urdu, Pocket and an MMS export): .so 16.97 ->
  16.91 MB. The PC check sees models only as published: `MatMulNBits` had to
  stay because ORT fuses Pocket's INT8 MatMuls into it on the phone ("Failed
  to find kernel for com.microsoft.MatMulNBits", Pocket fell back to eSpeak)
  - after any trim, load every model kind on a device. Pixel 11 Pro: all six
  engines, an MMS import (VoiceImportDeviceTest) and PiperE2E 10/10.
  **ONNX Runtime 1.32 (2026-11-13)** - Pixel 11 Pro, six engines, two
  alternating rounds against our build and Microsoft's 1.30: render speed the
  same; voice loads 2-3x faster (median ms ours/MS-1.30/MS-1.32: Amy
  728/735/280, Thorsten 598/622/304, Kitten 721/773/364, tiny-voca
  331/415/136, Chetan 308/316/223, Pocket ~1240/1858/964). Microsoft's 1.30
  loads as slowly as ours, so the gain is 1.32's, not the build's. Not
  adopted: github.com/microsoft/onnxruntime has been a 404 since about
  2026-11-17 (packages still on Maven/PyPI), so there is no source to build
  the slim runtime from; Microsoft's AAR is 36 MB unpacked (vs ours 17) and
  merges `ai.onnxruntime.TelemetryInitializer` and ACCESS_NETWORK_STATE back
  into the manifest.
  **Adopted 2026-12-08**: the repo is back, `libs/onnxruntime-voices-1.32.0.aar`
  built by `tools/ort-voices/build.sh` from v1.32.0 with NDK 30 and the same
  `voices_ops.config` (libonnxruntime.so 16.1 -> 17.6 MB). Pixel 11 Pro, same
  phone and voices, `PiperEngine` "loaded in" log (one line per model load):
  Amy ~555 -> 184-220 ms, Thorsten ~620 -> 214-272, Kitten ~680 -> ~300,
  Pocket ~685 -> 411-442, tiny-voca 273 -> 107-117, Chetan ~300 -> 263-271.
  Both paths checked: voices optimized by 1.30 (adopted under the new name)
  and voices installed fresh (optimized by 1.32) load equally fast. No
  missing kernels: all seven engines spoke, PiperE2E 10/10, full device suite
  205/205 (Snapshot and Bench excluded). Release R8 mapping keeps all 71
  `ai.onnxruntime` classes by name. `PiperBenchDeviceTest` no longer finds
  installed voices (they are stored only as `model.<ver>.enc/dec.ort` now);
  use the log line instead.
  **Ops for imports (2026-12-18)**: opset 17 gained Abs, AveragePool, Flatten,
  GreaterOrEqual, Identity, InstanceNormalization, IsNaN, Mod, Or, ScatterElements,
  ScatterND, Softplus, Xor, and com.microsoft BiasGelu, so makers' tiny-voca and
  Kitten 2 files run unchanged (.so 18.40 -> 18.89 MB, AAR +0.12). Checked by op
  list on the PC only; load every model kind on a phone before shipping it.
- **Imported voices** (2026-10-27, `piper/VoiceImport`, Natural voices ->
  Import a voice file): a voice the user downloaded elsewhere - a sherpa-onnx
  archive (`vits-piper-*.tar.bz2`, `vits-coqui-*.tar.bz2`), a .zip or .tar.gz
  of one, or the files themselves (multiple selection: the .onnx with its
  .onnx.json or tokens.txt). Two kinds run like catalog voices: Piper voices
  (eSpeak phonemes) and Coqui VITS letter voices (sherpa-onnx metadata
  `frontend` "characters", `add_blank` 1), MMS among them (below). Without a Piper config one is
  written from tokens.txt and the model's sherpa-onnx metadata the way
  build_piper_configs.py made the SYSPIN/Rasa ones (`_ ^ $` -> the blank; CR
  stripped from tokens.txt, SYSPIN's is CRLF). The model is opened once with
  this app's ONNX Runtime and must take Piper's inputs (`input`,
  `input_lengths`, `scales`) or MMS's: Kokoro, Matcha... are refused with a
  reason. When the config, its eSpeak voice, the metadata and the file name
  (`en_US-name...`) do not tell its language, the user picks it from a list
  and the import runs again with it (`PickedFiles.askLanguage`; VoxSherpa's
  import asks every time, here only then). Key
  `<code>-<name>-imported`, quality "imported" (label "Imported"), which no
  catalog lists, so updates and restores pass it by; the `imported` file
  marks the folder and `ModelFiles.dropOriginal` keeps its model (it could
  not be downloaded again: twice the space, Amy low 127 MB). No NPU files:
  CPU only. Archives are read by bytes, not names (content providers rename
  files); only .onnx, .onnx.json and tokens.txt are kept, 1 GB at most.
  bzip2 decodes natively (`util/Bzip2InputStream`, the vendored bzip2 1.0.8
  in `src/bzip2`, `jni/bzip2Stream.c`), tar in `VoiceImport.unpackTar`:
  with commons-compress in Java a first import took 65 s on a Pixel 8 (ART
  had not compiled the decoder; 15 s once it had), natively 9 s.
  `VoiceImportDeviceTest -e archives a.tar.bz2,b.tar.bz2` (files in the
  app's external files folder) imports and speaks each, and checks through
  the routing record that the imported voice read it. Checked with
  sherpa-onnx's Amy low (Piper) and Bengali custom_female (Coqui), and
  (2026-10-30) a MultiVoice export (`MultiVoice-Sherpa-ONNX-vits-piper-...zip`,
  files in `voice/` beside `multivoice.json` and espeak-ng-data): the
  language and name come from the model's file name first
  (`Hint.of(model, picked)`), the picked file's only when the model's says
  none (Coqui's `model.onnx`); before, that export got the key
  `en_GB-multivoice_sherpa_onnx_vits_piper_en_gb_jenny_dioco-imported`.
  **Configs by content** (2026-10-30): every .json up to 4 MB is kept and a
  Piper config is the one with a `phoneme_id_map` (`pickConfig`), so
  Hugging Face's `model.onnx` + `config.json` and a browser's
  "voice (1).onnx.json" import; with no name in the files the key takes the
  config's `dataset`. A survey of 200 "piper" repos found 184 voices with
  `<model>.onnx.json`; the 25 text-to-speech repos with only config.json were
  Kokoro, Kitten, CosyVoice... Two voices in one pick are refused
  (`piper_import_several`), not half imported. Messages say what is wrong:
  the model's settings file by name, only a config picked, the model kind
  when its names tell (`otherKind`: Kokoro, Kitten, MMS, Matcha, MeloTTS...,
  and Hugging Face's Kokoro config by its `istftnet` key), a file the app
  may not read (`piper_import_unreadable`, not "damaged"), and "turn on
  Natural voices" when they are off.
  **Open or share from other apps** (`ui/ImportVoiceActivity`, "Import as
  natural voice"): VIEW/SEND of archive types, and SEND_MULTIPLE of
  `application/*` (a file manager sends a voice's .onnx + .onnx.json as
  that; it also lists the entry for several PDFs - accepted). Asks first,
  imports over the sending app, result dialog with Open settings. Only
  content:// URIs from other apps (not file://, not this app's own
  FileProvider); no recreation on rotation (the sender's read grant lives
  with the instance). `am start -a SEND --eu android.intent.extra.STREAM`
  grants nothing (apps' shares do, through ClipData): test with VIEW and
  `--grant-read-uri-permission`, a MediaStore downloads URI.
  **MMS voices** (2026-10-30, Facebook's Massively Multilingual Speech as
  sherpa-onnx exports it: `vits-mms-<iso3>` archives, and willwade/
  mms-tts-multilingual-models-onnx's ~800 languages, the only source of
  the Indian ones; CC BY-NC 4.0, so imports only, never hosted). The same
  VITS reading letters (metadata `frontend` characters, `add_blank` 1,
  `comment` mms), so the Coqui letter path writes its config; what differs:
  inputs `x`/`x_length` and the three scales as separate one-value inputs
  (`PiperModel.hasMmsInputs`, `SessionGroup.mmsInputs`, read at load), the
  audio named `y` (`PiperSplit.audioOutput`: "output" if present, else the
  first graph output - before this MMS silently did not split), languages
  as ISO 639-3 (`VoiceImport.twoLetter`: "eng" -> "en"; willwade's Hindi
  says "unknown", so the archive name or the user's pick decides; a bare
  code in a name, "vits-mms-hin", is a language), 16 kHz, key
  `<lang>-mms-imported` shown "MMS" (`PiperVoiceConfig.titleCase` ACRONYMS).
  willwade's copies tap the durations through an Identity (opset 13) as a
  graph output, which the slim runtime lacked: `voices_ops.config` gained
  `Identity` at 13 (AAR +581 bytes; old one kept at
  C:/tmp/onnxruntime-voices-1.30.0.before-mms.aar). Measured: the app's id
  layout (one extra blank at each end, as SYSPIN) vs MMS's own
  intersperse, PC, Omnilingual/Parakeet, 64 Hindi renders: 11.3% vs 12.4%
  CER, English equal - no special case. The lead-in does not help MMS
  (Hindi first word 3/32 -> 1/32, English 26 -> 23/32), so `needsLeadIn`
  stays off for it (16 kHz). Split halves equal the whole model exactly
  (noise 0, PC). Speed is the model's: decoder twice Piper medium's width
  (conv_pre 512), PC 5.7x vs Jenny 25.8x real time; Pixel 8 first audio,
  fresh text, Hindi MMS phrases 432 / sentences 482 ms vs Priyamvada
  140 / 199 ms; renders ~2x real time. Pixel 8: Hindi and English MMS
  import, split and speak (Parakeet: the English sentence word for word);
  PiperE2E 10/10 on the new runtime. Galaxy S25 Ultra (Snapdragon build of
  the same tree, release-key debug over 2.11): NpuAudit as before (every
  hosted voice's decoder on the NPU, encoder too except Rohan; Phonon
  loads), PiperE2E 10/10, fresh-text first audio Priyamvada 40/39 ms,
  Ananya 63/79 ms, Phonon Juniper 40 ms; imported voices load with "decoder
  on the CPU (no NPU decoder for this voice)", MMS Hindi on its CPU 214/220
  ms first audio, ~4.3x real time.
  **tiny-voca and Kitten** (2026-12-18, both importers): the files their makers
  publish. Both read `assets/piper/import_maps.json` (buildEngine copies it to the
  add-on as naturalImportMaps.json plus language names; gitignored there).
  tiny-voca: the .onnx with a .json holding its symbols (a `symbols` list, a
  `vocab` map, or a bare id/symbol list). `VoiceImport.respell` takes the graded
  respellings of the language (`by_voice`), then the nearest sound the voice has a
  symbol for (`nearest`); a sound inside a longer symbol goes to `fallback`. Against
  the hand-graded configs of voices we ship from the same makers (es fr ar en tr
  ru sw): the same ids but for 1 of 229 texts. Variants with more inputs
  (noise, voice_boost: pt 2.1) are refused. Kitten TTS 2: the .onnx with its
  `voices_*.npz`, written as one `style.bin`, a table per voice after another
  (`Kitten.Style.row(tokens, speaker, speakers)`); 0.8 and older (output `duration`)
  are refused, int4 exports lack kernels. Every voice in a file is a speaker. The
  language comes from the settings, then the names, else the user is asked (it used
  to pass for English). `tiny_voca_import_cases.json` keeps Java and Python alike.
- Not on Wear (`PiperSettings.KEY_SCREEN` is dropped there).
- **Lite build** (`./gradlew assembleRelease -Plite` -> `espeak-lite-release.apk`,
  2026-10-31): armeabi-v7a for 32-bit phones, eSpeak only (18.5 MB vs 28.4).
  Our ONNX Runtime is arm64 only, so the AAR is `compileOnly` there and
  `BuildConfig.NATURAL_VOICES` is false: `PiperVoiceStore.isEnabled` is
  always false, the Natural voices page and switching row are dropped
  (`SettingsBuilder`), `VoiceImport.install` refuses (`piper_import_lite`),
  `ImportVoiceActivity` is disabled (`${naturalVoices}` manifest
  placeholder), and `AppUpdater` reads `liteApkUrl`/`liteSha256` from
  latest.json (none listed means no update offered).
  Never run on a 32-bit device yet (the Pixel 8 and S25 are 64-bit only).

### Mixed languages (per-script languages)

eSpeak switches language by alphabet with fixed choices
(`alphabets[]` in `tr_languages.c`): Devanagari -> hi, Latin inside a
non-Latin voice -> en, and scripts without `AL_WORDS` (Cyrillic, Hebrew,
Telugu, Odia, CJK, Ethiopic) spelled letter by letter.
`espeak_SetScriptLanguage(script, voice)` (fork extension, `speak_lib.h`)
overrides one script; unset keeps eSpeak's choice, so default output is
unchanged (checked: 21 voices x 12 mixed texts, phonemes and audio identical
to the previous build). The override translator is built from the voice
*file* (`LoadSwitchTranslator` in `voices.c`), not `SelectTranslator(name)`,
so a variant like en-in gets its dictionary rules, phoneme table and
`replace` rules - the latter apply to switched words only
(`switch_replace_phonemes`, `phonemelist.c`). Clause-level options
(intonation, tunes, word gaps) stay the speaking voice's.
`ScriptLanguages` lists the offered choices; each was checked with the CLI
(`--script=cyr:ru`) to read words, not letters (Thai, Burmese, Hakka,
Ancient Greek and Western Armenian did not, so they are not offered).
`TtsService` applies them per request through the memoized
`SpeechSynthesis.setScriptLanguages`. `ScriptLanguagesDeviceTest` checks the
engine end to end.

**Detect the language of each sentence** (`espeak_detect_script_languages`,
top of that page, off by default; 2026-10-29, a Kurdish tester: with Arabic
script set to Central Kurdish they could not have Arabic too). Measured on a
Pixel 8 before it, seconds: English voice with Arabic script as eSpeak's
default, Arabic 1.48 but Sorani 15.69 (letters named); set to Kurdish,
Sorani 1.38 but Arabic 4.73; the Arabic voice reads Sorani in 10.11; each
language's own voice 1.61 / 1.34. On, `LanguageRuns.identify` runs for
Arabic, Cyrillic and Bengali script even where a language is chosen, which
then only settles sentences whose letters fit both (`bySentence`
`preferred`); Sorani's `NOT_WRITTEN` letters (Arabic's ي ك ة ى ث ذ ض ظ أ إ,
vowel marks) and its rule that no word starts with a bare ا tell Arabic
from it. With natural voices off such a request is planned anyway
(`TtsService` `detectOnly`, `LanguageRuns.detectedRuns`): only those
scripts' parts get their own eSpeak voice, the rest reads as before.
`espeakReadsItself` trap found by length, not by the routing preview (which
shows each part's text language, not its reader): a chosen language was
taken as "eSpeak switches into it", but never inside the voice's own
script - the Arabic voice spelled Sorani out. `ScriptDetectionCorpusTest`
(18 Sorani, 15 Arabic, Persian and Urdu sentences under English, Arabic and
Kurdish voices) and `SoraniArabicDeviceTest` (routing + lengths: everything
within 15% of its own voice).

Refinements (2026-10-29, later): sentences whose letters do not decide are
judged by common words only one language of a pair uses
(`LanguageRuns.WORDS`, `byWords`; Cyrillic: Russian and Ukrainian only,
Belarusian shares "як"). Ukrainian without і ї є ґ was read as Russian:
held-out set 13 -> 16 of 20, Russian inside Ukrainian 7 -> 15 of 20, no
Russian sentence lost (`ukrainianAndRussianByWords`, tuning and held-out
sets kept apart). A piece without letters (an emoji or number after "?")
joins the sentence before it instead of falling to the script's default.
Emoji (`espeak_emoji_language`, Mixed languages): the voice's language
(default, NVDA's way), the words around them (`TextPreprocessor.nameEmoji`
splits as speech will, `LanguageRuns.languageTag` maps ISO 639-2 to the
emoji files' codes), or English. NVDA's CLDR data has no Central Kurdish
emoji names (ckb.txt is empty), so those stay English. The routing preview
now records each part's reader (`PlanPart.readerLanguage`) and says
"eSpeak, Arabic voice" when it differs from the text's language.

Detection without natural voices (2026-10-29): "Recognise European
languages" only ran on the natural-voice path, and English requests in
Latin script took `isPurelyOwnScript`'s fast path, so it never ran for
them at all; a Latin run is now also judged sentence by sentence when it
has several ("See you soon. Muchas gracias..." judged whole went one way
or the other). `TtsService` `detectOnly` now covers it and Devanagari
(Marathi/Nepali sentences in Hindi text kept Hindi rules):
`LanguageRuns.detectedRuns(..., scripts)`. `LatinLanguageDetector` is set
once per request in `onSynthesizeText` (the text steps split too) and also
knows Dutch, Polish, Turkish, Indonesian and, since 2026-10-31, Kurmanji (`kur`, read by eSpeak's ku voice; lists leave out words English
or another list writes; `LatinLanguageDetectorTest`). Emoji: "Announce,
without skin tones" (`TextPreprocessor.skinTones`) and a per-language
choice on the Speech by language cards (`LanguageCards.EMOJI`). Tasker
keys `detect_languages`, `detect_european`, `numbers_language`, `emoji`,
`emoji_language`. `DetectionWithoutNaturalVoicesDeviceTest`.

### Per-language speech (language cards)

Settings -> Mixed languages -> Speech by language (`ui/LanguageCards`):
per language (ISO 639-2, the `piper_voice_<lang>` key space) a speed,
pitch and volume as 50-200% of the main settings, stored as
`lang_<lang>_<field>` = "80"; unset or empty is 100%, so output is
unchanged until a user sets one (NVDA parity). Each `SynthUnit` carries its
reader's language (the eSpeak voice's, or the natural voice's) and
`RequestSettings.setProsody` / `NaturalAhead.start` apply its card - the
request's own language included. Who reads which part is one decision,
`tts/RunPlan` (JVM-tested), for both the natural-voice and eSpeak paths.
Limit: a run eSpeak switches into by itself inside one unit (Hindi words in
an English eSpeak unit, natural voices off) keeps the unit's settings.
`LanguageCardsDeviceTest`: Hindi at 50% on eSpeak 3.22 -> 6.48 s with
English unchanged; Priyamvada at 150% 3.97 -> 3.06 s.
Step 2: `lang_<lang>_cue` ("" / "pause" 250 ms / "tone", `Earcons.switchCue`)
plays where speech switches into the language from another, written before
the next unit's chunk context so word ranges stay aligned
(`RequestSettings.writeSwitchCue`, both paths); a cue on both languages gives one
each way. Test: Ukrainian inside English +0.25 s pause, +0.11 s tone.
eSpeak lengths drift ~15 ms with the utterances before them (its generator
keeps state): device tests warm up once and compare within 25 ms.
Step 3: `lang_<lang>_mixed` = "" (its usual voice) / "espeak" /
"surrounding" (no switch: the request's voice reads it) / a natural voice
key, for that language's runs inside another language's text only
(`RunPlan.Readers.whenMixed`); "surrounding" falls back to the usual rule
when the request's natural voice reads letters only (SYSPIN/Rasa would drop
the words), a deleted or crash-suspended voice likewise. Test: English
"meeting" inside Hindi, natural pieces 3 (usual) / 2 (eSpeak) / 1
(surrounding).
Step 4: `lang_<lang>_switch` (words/phrases/sentences, "" = the main
`espeak_switching_sensitivity`) applies to that language's runs inside
other text (`LanguageRuns.split` takes a per-language lookup; the one-value
form wraps it), and `lang_<lang>_numbers` ("" = main, "auto" = automatic,
else the `VoiceSettings.NUMBERS_*` values) to numbers in that language's
text, through `VoiceSettings.getNumbersLanguage(language)` in both
`TextPreprocessor` and `TtsService`. Tests: English set to phrases, 1
natural piece instead of 3; Hindi numbers in English, "10:30" 1.79 -> 1.93 s.
Step 5, routing preview (Mixed languages -> Try your own text): the
user's text is spoken through the engine with `TtsService.PARAM_SHOW_PLAN`
in the request params; that request records its units
(`TtsService.takeShownPlan`) and the dialog lists each part's text,
language and reader. It shows the plan speech used, not a re-computation.
Parts follow the language runs (`RunPlan.Segment.runs`, kept per merged
segment), so eSpeak's English voice reading a Hindi word shows "Hindi,
eSpeak"; a natural voice still loading shows eSpeak (true for that play).
Display only: cards still apply by the reader's language. Test:
`routingPreviewShowsWhoReadEachPart`.
Step 6, dictionary "Read in" (`UserDictionary.setReadIn`, ISO 639-2,
"" = the usual voice, JSON/.dic extra `readIn`): a match is wrapped in
private-use marks naming the language (`text/ReadIn`: U+E110, three letter
marks U+E120+, the word, U+E111; with no replacement the match itself is
kept, where an empty replacement otherwise deletes). `TtsService.buildUnits`
makes the span a unit of its own in that language's eSpeak voice
(`findVoiceForLanguage`, even where eSpeak would read it itself: French in
English) and drops the marks while counting them in `base`, so word ranges
stay aligned; a span can cross watchdog chunks. On the natural path the
unit is one forced run of that language: its natural voice when loaded,
its card's prosody/cue, and its card's "Voice when inside other text" is
ignored (the entry is the more specific choice). Recent speech keeps the
caller's text, which never has the marks. Tests: `ReadInTest`,
`dictionaryEntryReadsItsWordInItsLanguage`. All six planned steps are done.

### Key Classes (`src/com/animeshahilya/espeakng/`)

Packages (split 2026-10-10, 89c1dcaa; tests mirror them so package-private
access still works):
- root: `EspeakApp`, `SpeechSynthesis`, `TtsService`, `TtsSettingsActivity`, `Voice`, `VoiceVariant`
- `text/`: the text pipeline - `TextPreprocessor`, `TextOffsetMap`, `UnicodeNormalization`, `Nvda*`, `NumberReading`, `Abbreviations`, `PhrasePauses`, `Earcons`, `TechWordsNormalizer`, `HinglishReader`, `LanguageRuns`, `DevanagariClassifier`, `ScriptLanguages`, `Tashkeel`, `UserDictionary`/`UserDictionaryManager`, `AsciiUtils`
- `tts/`: audio and framework entry points - `VoiceEngine`/`VoiceEngineRegistry`/`EspeakVoiceEngine`/`PiperVoiceEngine`, `TtsAudioDispatcher`, `AudioOptimizer`, `PcmResampler`, `RequestSettings` (rate, volume, per-language prosody and natural-voice parameters of one request), `CheckVoiceData`, `DownloadVoiceData`, `GetSampleText`, `PiperDownloadReceiver`
- `piper/`: natural voices (see above)
- `ui/`: `VoiceSettings`, `LanguageSettings`, `VoiceProfile`, `UserDictionaryScreen`, and the settings screen's parts (`SettingsFragment`, `SettingsBuilder`, `SettingsDialogs`, `SpeechPreview`, `PickedFiles`, `LanguageLabels`, split out of `TtsSettingsActivity` 2026-10-20); `ui/preference/`: custom preference widgets (14, incl. `AccessiblePreferenceCategory`, `VoiceVariantPreference`)
- `util/`: `TolerantPreferences`, `BackupRestoreHelper`, `LogExporter`, `FileUtils`

Manifest components use the package path (`.tts.CheckVoiceData`, etc.) and
`proguard-rules.pro` names `piper.PiperModel$SessionGroup` - moving a class
again means updating both (see Release signing).

- **EspeakApp** — `Application` subclass; owns the device-protected storage context, the one-time migration of pre-2022 preferences into it, the shared daemon executor (`runAsync(Runnable)` daemon thread pool used for background tasks, replacing ad-hoc threads), and the Wear launcher alias state (see below)
- **TtsService** — Android TTS engine service; handles `onSynthesizeText()`, voice selection, parameter setup, and safe ISO-3 / ISO-2 language code fallbacks. Also registers a receiver for `DownloadVoiceData.BROADCAST_LANGUAGES_UPDATED` and reloads the engine's voice list on receipt, so a voice imported through `TtsSettingsActivity` becomes selectable without restarting the process. Text goes through `TextPreprocessor.process()` before the engine sees it.
- **TextPreprocessor** — the text pipeline. **NVDA parity rule: every non-Indian voice must reach eSpeak with exactly the text NVDA would hand it.** Handles single-character / character-by-character navigation in TalkBack (`isSingleCharacter`) across supplementary Unicode code points (emojis, mathematical symbols) via code point counting without splitting surrogate pairs. Indian-only steps (lakh/crore and rupee reading, Indic digits, spoken Devanagari matras) are gated on `isIndianLanguage()` (lang/inc, lang/dra voices plus en-in). The lakh/crore/rupee words are English or Devanagari, so since 2026-10-15 other Indian scripts skip them: eSpeak reads "12,34,567" in lakhs in each (checked bn as gu pa or ta te kn ml ur si sd) and names ₹ from the language's symbols, while "1 lakh" made it - and natural voices - switch to English for one word. Extras beyond NVDA are allowed only as opt-in settings that default off: `NumberReading` reads money amounts ("$5.50" -> "5 dollars 50 cents", English voices only), grouped digits (including pairs, pairs with pause, triplets, triplets with pause, with interactive audio preview), and codes near words like OTP/PIN/account digit by digit (every voice), both only in Normal reading mode. Also opt-in: `Abbreviations` (English voices: Prof, vs, govt, units after numbers, months next to numbers), `PhrasePauses` (English/Hindi: a comma before "and"/"और"-type words in long comma-less stretches, added after the symbol pass so it is never announced), and `Earcons` (brackets and quotes the punctuation level would name become private-use markers; `TtsService` splits units at them and writes a short tone instead). Numbers stay as digits so eSpeak still says them itself. Symbols follow NVDA's architecture: `NvdaSymbolProcessor` (a Java reimplementation of NVDA's `characterProcessing` symbol engine - per-symbol levels none/some/most/all, preserve modes, complex symbols like sentence-ending dots vs decimal points, 4+ repeat collapsing) is driven by the punctuation preset and speaks each voice's language: like NVDA it merges that locale's NVDA `symbols.dic`, its CLDR symbol names, this app's English table, NVDA's English `symbols.dic` and English CLDR names, first source to set a field wins (`data/symbols/`, regenerated by `tools/update_nvda_symbols.py`; NVDA's files are GPL v2 or later, compatible). Before, every voice got the English names (an Arabic voice read "comma" with Arabic rules). English ASCII output is unchanged (`NvdaSymbolProcessorTest`); NVDA's Python regexes must also compile on ICU - `NvdaSymbolsDeviceTest` checks every language on a device, and a pattern that fails is skipped alone (`skippedPatterns`). Phonetic letters use NVDA's
per-language `characterDescriptions.dic` the same way
(`NvdaCharacterDescriptions`, `data/chardesc/`, same tool; locale, base
language, then English, lower-cased): German "b, Berlin", CJK example words.
The fork's Hindi primer words ("क से कबूतर") still come first, NATO covers
a-z without assets, and "always" mode skips CJK characters (their example
words would replace running text). The native engine is forced to `PUNCT_NONE` outside SSML so symbols never announce twice. Emoji: `NvdaEmoji` names each emoji from NVDA's own per-language CLDR dictionaries (`data/emoji/`, regenerated by `tools/update_emoji_names.py` from nvda-cldr's main-out branch), looked up like NVDA: full locale, base language, then English; the name is padded with spaces as NVDA pads a replacement. `PipelineSnapshotTest` logs the text sent to eSpeak plus an audio hash for a fixed corpus across 18 voices - diff two runs to prove a change leaves non-Indian voices alone (see its class comment).
- **ScriptLanguages** — Resolves script-to-language mappings for mixed-script text; uses an atomic `CacheHolder` reference for thread-safe caching, eliminating race conditions across concurrent TTS requests.
- **SpeechSynthesis** — JNI wrapper; loads `libttsespeak.so`, exposes native functions as Java API; handles native punctuation list resets safely when null/empty.
- **UnicodeNormalization** — NFKC normalization of synthesis input (stylized Unicode → plain text) with a normalized→original offset map for `rangeStart()` word boundaries
- **VoiceSettings** — SharedPreferences wrapper for rate, pitch, volume, punctuation, variant; also the sleep timer's stop time (reading apps stop, the screen reader never does), what's-new seen version. Reads through **TolerantPreferences**: a setting stored with the wrong type reads as its default instead of throwing ClassCastException out of `onSynthesizeText` (which silenced every utterance). TtsService and EspeakApp's startup reads use it too
- **LanguageSettings** — Filters available voices by user-selected languages; favorite voices pin to the top of `onGetVoices()` order
- **UserDictionaryManager** / **UserDictionary** — `.dic` import/export follows NVDA's columns (pattern, replacement, comment, case, type 0 anywhere / 1 regex / 2 whole word); this app's extra fields (section, language, phonemes) ride in the comment as `eSpeakAndroid {json}`, so an export imports back unchanged (`DicFormatTest`). Regular expressions are compiled with resilient ICU regex error handling to ensure invalid syntax never crashes speech synthesis. The backtracking-engine fallback (`SafeRegex`, for lookarounds/`\b`) also refuses an exact `{n}` on a group and more than three alternation-containing groups - `(a|aa){30}` and `(a|aa)×4` froze speech through an imported rule - and rule application stops expanding past the request cap (`$0$0` chains). On load, one non-object element no longer fails the whole dictionary, a failed JSON import never overwrites the file, and restore clears the load-failed flag so it can actually persist.
- Perf notes: dictionary search debounces 200ms with precomputed lowercase + lazy row labels (large imports filter per keystroke otherwise); `TtsService` chunks are one `SynthUnit` list, not parallel arrays; debug builds run StrictMode (log-only) to catch main-thread IO regressions; the settings screen shows a loading row until the engine tree lands. Cold start (2026-10-20, Pixel 8, release-like build): `EspeakApp.onCreate` starts two background tasks at process start - `warmUpText` (preprocessor patterns, the system language's NVDA symbols, user dictionary, emoji) and `SpeechSynthesis.prewarm` (native engine + voice list, both process-wide) - so `TtsService.onCreate` finds the engine ready (~16 -> ~2 ms on its main thread) and the first request no longer waits for the symbol tables behind the natural-voice housekeeping (preprocess 32 -> 4 ms). Service start to first audio ~100 -> 74 ms; what is left is mostly the framework's own `TextToSpeechService.onCreate` (~28 ms) and native synthesis (~8 ms). Measure with a non-debuggable, `-O3 -DNDEBUG` debug build (`cmd package compile -m speed -f`), `ANDROID_SERIAL` pinned, app force-stopped before each `EspeakLatencyDeviceTest#aColdStart`
- **VoiceProfile** — Named preset files (variant, rate, pitch, punctuation) via SAF; unknown keys ignored both directions
- **CheckVoiceData** — Intent handler that verifies voice data files exist on device
- **DownloadVoiceData** — Extracts `espeakdata.zip` (every bundled language) to device-protected storage on a single-thread executor (~1 s on a Pixel 8 for the ~14 MB archive; runs on the caller's behalf via `CheckVoiceData.ensureVoiceData()`, which also re-verifies the tree before reporting success)
- **TtsSettingsActivity** — the settings host: edge-to-edge window insets, predictive back, the menu's SearchView, file-picker results, and the `CONFIGURE_ENGINE` target (on Wear, the launcher entry point). The screen itself is `ui/SettingsFragment` (screen stack, sub-screen focus, the whole-tree settings search with scroll+focus to a result, the status-bar backing). `ui/SettingsBuilder` gathers engine data off the main thread, inflates `res/xml/preferences.xml` (list choices in `res/values/arrays.xml`) and wires every row (`buildPreferences()`: engine-dependent rows, Wear-hidden rows dropped, summaries, `showWhile`, sleep-timer arming). `ui/SpeechPreview` plays samples through the preview engine (per-language touch-and-hold samples retarget it per locale and restore the voice after; the routing preview). `ui/SettingsDialogs`: About, what's new, `show()` - every dialog opens through it, which makes its title a TalkBack heading (`markAlertTitleHeading`; preference dialogs do it in `ButtonDialogFragment.onStart()`, built-in list/multi-choice ones in `HeadingListDialogFragment`/`HeadingMultiSelectDialogFragment`; a title-less dialog focuses its message instead) - and `column()`, the padded content layout of dialogs with text fields. Dismiss buttons: "Close" (`dialog_close`) when nothing came before, "Back" (`dialog_back`) when it returns to the previous dialog. `ui/PickedFiles`: dictionary/backup/profile/voice-data import and export off the main thread. `ui/LanguageLabels`: voice-picker labels - the system-language name first (`Locale.getDisplayName()`), the voice data's English name in parentheses. `UserDictionaryScreen` holds the user dictionary editor (sub-dialogs mirror Back/Cancel onto hardware Back, restore scroll and row focus on return, and the edit dialog is non-cancelable with a discard confirm - typed work is never lost to a stray Back). Sub-screen navigation moves TalkBack focus to the first row (announcement alone leaves focus behind); conditionally revealed rows announce on reveal. Settings search indexes hidden rows too: following a result turns advanced options on (recreate, then lands there), typing never announces the rebuilt results title, and clearing search returns to the row it started from. One-shot announcements go through hidden live regions (`SettingsDialogs.hiddenLiveRegion`/`announceLive`), not the deprecated `announceForAccessibility`; the remaining deprecated `Locale(...)` constructors are the voice-matching ones only, where canonicalization would change matching
- **Voice / VoiceVariant** — Data models for voice metadata and variant parsing, with robust locale resolution
- **Piper\*** — natural voices (see "Natural voices (Piper)" above): `PiperEngine` (model cache + text->audio), `PiperModel` (ORT sessions and inference), `ModelFiles` (optimized and shared model copies on disk), `PiperPhonemes` (records -> chunks -> ids), `PiperAudio` (PCM post-processing, word timing), `PiperVoiceConfig` (`.onnx.json`), `PiperVoiceStore` (installed voices + per-language prefs), `PiperDownloads`/`PiperDownloadReceiver` (catalog, DownloadManager, verify/install), `PiperSettings` (the settings page). Everything except the store/downloads/settings is Android-free and unit-tested on the JVM.
- **NumberReading (everyday + STEM)** — besides money/digit grouping/codes, opt-in rows for phone numbers, dates, maths, fractions, sub/superscripts, dimensions and Roman numerals (`espeak_read_*`, all default false, on the Numbers page with a live preview)
- **TechWordsNormalizer** — spells tech acronyms and brand names (OTP -> "O T P", ATMs -> "A-T M's", PhonePe -> "Phone Pay"); always on for natural voices, opt-in for eSpeak (see "Acronyms, app names, phone numbers")
- **HinglishReader** — Latin-script Hindi read as Hindi on English voices (Dakshina lexicon, `data/hinglish/`), decided per sentence; never a lone word
- **LanguageRuns** fast path and sensitivity — text wholly in the speaking language's own (unambiguous) script skips the resolver/classifier; `espeak_switching_sensitivity` = words (default, unchanged behaviour) / phrases (absorbs one-word foreign runs) / sentences
- **AudioOptimizer** — opt-in DSP on PCM in `TtsAudioDispatcher` (`espeak_audio_optimizer_level`, default "off"; per-module `espeak_opt_*` toggles: glottal tilt, ZCR sibilant bypass, warmth, presence, leveler, limiter, de-clicker; in-app preview). Changes audio, so a profile is a listening decision, never a default - NVDA parity
- **AppCards** (Speech by app, 2026-10-21) — per calling app (`SynthesisRequest.getCallerUid()` -> `callerPackage`; this app's own uid is never a caller) speed/pitch/volume 50-200%, punctuation preset and "eSpeak only", stored `app_<package>_<field>` like the language cards and applied through `VoiceSettings.setCaller` (`appFactor`, punctuation getters, `isAppEspeakOnly`) in `RequestSettings.effectiveRate/effectiveVolume` and both pitch sites. Unset = unchanged (NVDA parity). A shared uid's card is "android" if listed, else the first package alphabetically (uid 1000's first package on a Pixel is Pixel Camera Services; Settings' "Play" comes from it). Apps that spoke are listed from `espeak_apps_seen` (device-local, not backed up). Pixel 8: the Settings sample with a 200% card 33785 -> 20370 frames
- **RecentSpeech** / `RecentSpeechTile` / `RecentSpeechActivity` (2026-10-21) — the last 15 things other apps had the engine say, kept in memory for 5 minutes, and only while the Quick Settings tile is added (`espeak_recent_speech_tile`, set by the tile's add/remove callbacks); Say again / Say slowly / Spell (one request per character) / Copy (marked sensitive). The tile opens it after unlock only. What is said after the panel opens is left out (`onStartListening` marks the time)
- **VoicePresets** / `VoicePresetTile` (2026-10-21) — named voice setups in `espeak_presets` (JSON, name -> `VoiceProfile.capture`: variant, rate, rate boost, pitch, range, volume, intonation, reading mode, punctuation; a key at its default is JSON null, so applying puts the default back). "In use" = the settings match a preset now (never stored). Switched from Backup and about -> Presets, the tile (each tap = next preset, name as tile state) or Tasker (`preset` extra). `VoiceProfile` now writes every value as a string: it used to putInt the punctuation level, which the settings could not read back (punctuation silently reset on every profile load)
- **ImportedVariants** (2026-10-21) — a voice variant file (NVDA users share them) imported through Import is kept in `files/variants/` and copied into the data's `voices/!v/`, again after every data extraction (an app update deletes that tree); `VoiceVariantPreference` lists them under "Imported". Detection: text only, every line a keyword, at least one sound line (formant, pitch, klatt...)
- **Intonation** — one choice: Natural / Flat / Expressive, each optionally "clearer questions" (`<style>_questions`; was the separate Emphasize questions switch, migrated at start by `EspeakApp.migrateSettings`, also from an older backup)
- **SettingsReceiver** (2026-10-21, espeak-ng #2085) — explicit broadcast `com.animeshahilya.espeakng.SET_SETTINGS` (rate/pitch/volume absolute or "+n"/"-n", punctuation, reading_mode, natural_voices); ignored unless `espeak_allow_other_apps` is on
- **AsciiUtils** — shared allocation-free helpers; use `replaceMatches()` for regex rewrite loops (replacements always quoted) and `singularOrPlural()` instead of new Matcher/appendReplacement loops or per-class plural logic

### Launcher icon

`TtsSettingsActivity` carries a `MAIN`/`LAUNCHER` intent-filter (launcher icon)
plus the `CONFIGURE_ENGINE` entry used from the system Text-to-speech settings.
This single declaration serves both phones and Wear OS watches cleanly without
redundant aliases or runtime PackageManager modifications.

### JNI Layer (`jni/jni/eSpeakService.c`)

17 JNI functions mapping `SpeechSynthesis.native*()` Java methods to `espeak_*()` C API calls (two of them for Piper: `nativePhonemizeForPiper`, `nativeSonicOpen`/`Write`/`Close`; `nativeUnpackAsset` for packed assets) (plus `JNI_OnLoad`/`JNI_OnUnload`, which aren't Java-callable). Audio flows back via `SynthCallback` → `nativeSynthCallback()` → `SynthesisCallback.audioAvailable()`.

### Voice Data Lifecycle

On first launch (or version mismatch), `DownloadVoiceData` extracts `res/raw/espeakdata.zip` (phoneme data, voices, language files; ~0.8 MB) to device-protected storage. `CheckVoiceData` validates required files: `version`, `intonations`, `phondata`, `phonindex`, `phontab`.

Compiled dictionaries (29.9 of the 30.7 MB) are never extracted (2026-10-08): `LoadDictionary` (dictionary.c), the one place eSpeak opens a `*_dict`, falls back to `espeak_SetDictionaryReader` (fork extension, speak_lib.h) when the file is not on disk, and the JNI layer maps `espeak-dicts/<name>_dict.zst` from the APK with `AAssetManager` and decompresses it (`readDictionaryAsset` in eSpeakService.c, set in `nativeCreate`; zstd's vendored single-file decoder, `src/zstd/`). zstd since 2026-10-12: dictionaries 14.1 MB (APK deflate) -> 11.0 MB; xz was 10.3 MB but decodes 9x slower (PC, Russian 146 ms). Every load goes through it, eSpeak's own mid-sentence language switches included, and eSpeak keeps a loaded dictionary in memory as before (no extra RAM). Pixel 8: user data 452 -> 422 MB; a switch into a language costs (median, `DictionaryAssetsDeviceTest.dictionaryLoadTimes`, zstd) Russian 41 ms (9.1 MB), Faroese 19, Pashto 9, Chinese 4, Hindi 0 (deflate was 56/37/15/11). The decoder builds at -O2 even in debug builds (`zstddec` in jni/CMakeLists.txt): unoptimized it took Russian 225 ms. The CLI and desktop builds set no reader: files only. `DictionaryAssetsDeviceTest` checks every voice reads and that no `*_dict` sits in app storage.

All languages are bundled directly in the APK and selectable from first
launch - there is no core/extra split and no network-fetched language pack
(the only network access in the app is the optional Piper natural-voice
download - see above; eSpeak data never comes from the network).
`LanguageSettings.getSelectedLanguages()` still lets a user narrow which of
the bundled languages show up in the voice picker via the "Supported
languages" preference, but that's a display filter over data already on
disk, not a download gate - an unset/empty selection means all languages,
which is the default.

### Indian English (`en-in`) and voice variants

`espeak-ng-data/lang/gmw/en-in` (added on this fork; upstream espeak-ng ships
no Indian English voice at all) uses its own `en-in` phoneme table
(`phsource/ph_english_in`: retroflex `t.`/`d.` stops, monophthongal `eI`/`oU`,
clear `l`) plus `replace` directives in the voice file: `w`/`v` to the
labiodental approximant `v#`, dental `t[`/`d[` stops for `T`/`D`, retroflex
`t.`/`d.` (including the `t2`/`t#`/`d#` allophones `en_rules` emits),
rhotic `r.`/`r-`, `Z` to `dZ`, `eI`/`oU` to `e:`/`o:`, with `dictrules 1 2 8`
for syllable-timed rhythm with unreduced full vowels. Keep phonetic tuning
in these two files (table for phonemes missing from base `en`, `replace`
rules for remapping) rather than copying a whole phoneme table - an upstream
attempt at en-IN that did the latter ([espeak-ng#1981](https://github.com/espeak-ng/espeak-ng/pull/1981))
was closed unmerged and covers less ground than this setup does.

`espeak-ng-data/voices/!v/klatt*` (`klatt`, `klatt2`-`klatt6`) are the
upstream cascade-parallel formant models, exposed as "Klatt 1"-"Klatt 6" in
the Klatt category of `VoiceVariantPreference`'s picker
(`android/src/.../ui/preference/VoiceVariantPreference.java`), each needing a
matching `variant_klatt_N` string in `res/values/strings.xml` and a
`VariantData` entry - `VoiceVariantCatalogTest` (see Testing) catches a
mismatch between the two. The "NVDA" variant category was renamed to
"Character voices" (`R.string.variant_character`); code comments crediting
NVDA as the source of specific fixes (control-character stripping, symbol
expansion, the Sonic-engagement rate cap) stay, since those are provenance
notes, not user-facing branding.

The Character voices category holds 248 entries (2026-11-14). 79 of them
were added by `b34f8ab1`, whose commit message calls them "79 Klatt 6 voice
variants": they are ordinary `voices/!v/` files exposed through new
`VariantData` entries and `variant_*` strings in
`android/res/values/donottranslate.xml`. Klatt itself is unchanged at six
models. Keep the three in sync (voice file, `VariantData`, string); the
catalog test compares the picker against the shipped `!v/` files.

### Core text, dictionary and voice updates (2026-11-14)

Four commits since the 2026-10-31 revision (`b34f8ab1`, `dc99ac21`,
`a0786998`, `9b6f6eb4`): core pronunciation and bounds fixes, voice and
dictionary integration, and the tests around them. No Android service or
UI behaviour changed except the new character voices.

- **Stylized Latin** (`translate.c`). `NormalizeStyledLatin` maps
  Mathematical Alphanumeric Symbols (`U+1D400`-`U+1D7FF`: 13 styles of
  A-Z/a-z plus five sets of digits), the Letterlike Symbols that fill the
  holes in that block (`U+2102`-`U+2134`), the compatibility script letters
  `ℓ` (`U+2113`) and `℘` (`U+2118`), and fullwidth Latin/digits
  (`U+FF10`-`U+FF5A`) to ASCII in `TranslateChar`. `𝐇𝐞𝐥𝐥𝐨`, `ℍ𝕖𝕝𝕝𝕠` and
  `Ｈｅｌｌｏ` therefore reach the dictionary as "hello" instead of being
  spelled codepoint by codepoint. Greek mathematical styles are left
  unchanged, as are the other fullwidth forms.
- **Clause and punctuation bounds** (`readclause.c`). Phoneme scratch
  buffers use `N_PHONEME_BYTES` (160); decoded mnemonics and the
  bracket-wrapped character name use `N_DECODED_PHONEMES`
  (`N_PHONEME_BYTES * 4 + 4`) and `N_CHARNAME_BUF` (+40). `AnnouncePunctuation`
  now receives the clause's `n_buf`, reduces repeated long emoji names to
  one name and then to nothing rather than writing past the clause, and
  `ReadClause` copies a symbol name only when it fits. Long Marathi,
  Telugu, Malayalam and Georgian names had overflowed the old 74-byte
  stack buffer and the 800-byte clause (`N_TR_SOURCE`).
- **Dictionary and word building** (`dictionary.c`, `translateword.c`).
  `LookupDict2` checks the untransposed `word1` for the end of a
  one-letter word (the old code re-pointed `word` first), so `FLAG_MAX3`
  lands on the word actually looked up. `TranslateWord3` keeps the original
  `word_with_prefix` pointer through the spelled-leading-letters path, so
  the retry lookup that includes the prefix no longer starts at the letter
  that was just spoken.
- **Decimal fractions** (`numbers.c`). The `NUM_DFRACTION_*` branch used
  `atoi` on the whole fraction and expected `LookupNum3` to make sense of
  any length; long fractions overflowed `atoi` and produced nonsense
  hundreds. The suffix now comes from only the last two digits, fractions
  up to five digits keep `LookupNum3`, and longer ones use the new
  `LookupDecimal`, which walks them in groups of three through
  `LookupThousands`/`LookupNum3` (fraction gender preserved, up to
  `thousandplex` 10) with explicit size checks; if the result cannot fit,
  eSpeak falls back to speaking single digits. Covered for Russian,
  Italian, Hungarian and Kazakh. `ESPEAK_FALLTHROUGH` replaces the comment
  fallthrough in the same switch. `LookupNum2`/`LookupThousands` take the
  destination size like `LookupNum3` (their `sprintf` joins could write past
  the 50/100-byte caller buffers for a dictionary with long number words),
  and `TranslateNumber_1`'s opening join is `snprintf` bounded by
  `ph_out_end` with the cursor clamped. Kurdish Kurmanji gains
  `NUM_DECIMAL_COMMA`; Belarusian's `vowels_be` is `unsigned char` like
  `consonants_be`, so byte-wise `SetLetterBits` reads the entries instead
  of the padding of a `wchar_t` array.
- **Dictionary compiler** (`compiledict.c`). `output_rule_group` strips the
  group name only when the match string really starts with it (a rule
  reported by `compile_rule()` may be shorter). `compile_lettergroup`
  parses with `strtol` and clamps to `N_LETTER_GROUPS` instead of `atoi`
  (overflow produced a negative group that passed the range check), stops
  the directive scan at `NUL` for a last line without a newline, and breaks
  the item loop at `NUL` instead of stepping past the input.
- **Screen-reader pronunciation** (`dc99ac21`). Hindi and Marathi name
  their matras when a vowel sign is read alone (`hi_list`, `mr_list`);
  `ScriptOfLetter` plus `FLAG_NOSPACE` split at an apostrophe between two
  scripts (`कुलदीप's`), so each side keeps its own language instead of the
  word being spelled, and `dictionary.c` does not treat that leading
  apostrophe as a bracket pause. Kurdish `_dpt` is `behn'ok` (the decimal
  separator, not `xal`); Polish adds `ul. al. tel. godz. nr ok` and
  `AGD RTV SMS MMS PKP`; Bosnian `nj` stays a digraph except across the
  listed morpheme boundaries (`konjunktiv`, `injekcija`, `anjon`, while
  `kanjon`, `konj`, `tanjir` keep `n^`).
- **Voices and dictionaries** (`b34f8ab1`, `a0786998`). Swiss German
  (`lang/gmw/de-CH`, `phsource/ph_german_ch`, `dictsource/de_ch_*`, with
  both `language de_ch` and `dictionary de_ch`), Sardinian
  (`lang/roa/sc`, `phsource/ph_sardinian`, `sc_{list,rules}`, Roman
  ordinals), and Catalan Algherese/Rossellonese (`ca-al`, `ca-ro`, both
  `phonemetable ... ca`). Hindi/Marathi add candra-a `ॲ` -> `E` and the
  anusvara naming fixes. Upstream dictionary updates land for ku, nl, pl,
  sl, it, en and cmn. `de_ch` and `sc` must stay in
  `_dict_compile_list` (`cmake/data.cmake`), or the data tree has no
  compiled `_dict` for them.
- **Tests.** `tests/common` honours `ESPEAK_BIN` and `ESPEAK_DATA_PATH`, so
  the shell cases can run against a host build outside the source tree.
  New coverage: Bosnian `nj`, the Indic matras, Polish abbreviations,
  cross-script possessives (`translate.test`), `tests/belarusian_vowels.c`,
  Russian decimal fractions, English prefix/stylized-Latin cases, and a
  crash vector for punctuation-name overflow. CMake registers the
  `tests/*.test` shell cases only on UNIX (`tests/CMakeLists.txt`:
  `if (SHELL AND UNIX)`); on Windows only the C test binary runs.

### Upstream engine fixes (2026-11-16)

This fork shares no git history with espeak-ng/espeak-ng (`git merge-base`
is empty), so "commits behind upstream" counts are meaningless. Check upstream
by content: for each upstream commit, `git show <c> -- src dictsource phsource
espeak-ng-data | git apply --check -R` (present) or `--check` (missing). Leave
out MBROLA, Windows-only and deleted-test files.

Taken on 2026-11-16 from upstream's 2026-10/11 fixes: `a21e5a6e` (harden the
library against unchecked copies, bad parameters and hangs, with its C bounds
tests), `cb7ad996`, `6b96deb4`, `241ab9c6`, `446e860b`, `1555c5a9`,
`23c44017`, `5b8a7d45`, `4aec427c`, `9eda585f`, `70091c20`, `6be74343`, the
SSML fixes `b1327ef9`, `0cbe1340`, `b0c4ca3a`, `34de100c`, and the leak half of
`6739057b` (`WcmdqFreePendingVoices` on stop and shutdown). Not taken from
`6739057b`: `WcmdqReplaceLastVoice`, which collapses a new voice change into
the last queued one. `piperPhonemizer.c` rolls back what it queued with
`WcmdqTail`/`WcmdqDropFrom`, and a collapse into an entry from before its
mark would survive that rollback. Where the fork already had its own,
stricter version (dictionary loader keeping the old dictionary on a bad file,
`InitGroups` skipping a group past `N_RULE_GROUP2`, `espeak_command.c` NULL
checks, the voice-name suffix check), the fork's version stays and only
upstream's extra bound was added (`length > 0x8000000` on `_dict` files).
`ungot_string` (readclause.c) is `wchar_t` now, because `swprintf` fills it;
as `char` with `sprintf` it cut non-ASCII characters after an `&name;`
sequence. Also fixed on top: `AnnouncePunctuation` shortened a too-long name
only while announcing (it had also replaced the clause-end space with a
name), and `NUM_DFRACTION_1/5/6` stop on an empty fraction. The
Dutch/Italian/Hindi/Kurmanji list edits were already hand-ported; only their
test cases were added (Hindi pinned to the fork's schwa, @4).

**Portuguese reverted like NVDA (2026-11-16, user's call).** Upstream
reverted its January Portuguese update (`3fa99a2d`, #2620) after Brazilian
users found eSpeak's Portuguese much worse, and NVDA took that revert
(nvaccess/nvda#21077, eSpeak tag release-2026.3.1rc1). The fork's pt_list,
pt_rules, ph_portugal, ph_pt_brazil and lang/roa/pt-BR are now upstream
master's, byte for byte. Natural voices: the reverted rules write what
rhasspy's 2023 eSpeak did, so the `pt-br:old`/`pt:old` respellings were
removed (they cost exact matches, pt-br 956 -> 942 of 1479, and Faber by ASR
11.5/12.2% without vs 13.3/12.4% with); piper 1.5 Portuguese voices, trained
on the updated rules, now hear mismatched phonemes (1127 -> 231 of 1500
exact), which is why the bundled Cadu and Faber are their int8-v1 copies.

Host check, Windows: build with MSVC (`vcvarsall.bat x64`, `cmake -G "NMake
Makefiles"`) and run the shell suites with `ESPEAK_BIN` pointing at a wrapper
that passes the text through a UTF-8 file (`-f`): Windows converts argv to the
ANSI code page, so non-ASCII test text arrives mangled. Exact WAV hashes
(`language-phonemes`) differ on Windows (floating point) and multi-line
expectations differ through `-f`; compare against a build of the previous
commit rather than against the expectations.

## NVDA add-on (`nvda-addon/`, 2026-12-03)

The fork's engine and data as an NVDA synth driver, "eSpeak NG Advanced"
(`espeakAdvanced`), built with NV Access's AddonTemplate files (sconstruct,
site_scons, manifest templates, buildVars.py), as the nvdaaddons devGuide
recommends. `buildEngine.py` (MSVC via vswhere + vcvarsall, NMake) compiles
the data once (root CMake, x64, target `data`) into
`addon/synthDrivers/espeak-ng-data` - the same layout as NVDA's program folder
- and the DLL for x64 (NVDA 2026.1+) and x86 (older NVDA) through
`engine/CMakeLists.txt`: shared library, vendored libsonic linked in (rate
boost), static C runtime (`MultiThreaded`), no CLI, no data step. Outputs go
to `addon/synthDrivers/espeakAdvanced/<arch>/espeak-ng.dll` (gitignored);
`scons` packages `espeakAdvanced-<version>.nvda-addon`.

**Released with the Android app (from 2026-12-09).** Every app release also
ships the add-on: while working, add-on changes go under an `**NVDA add-on**:`
group in ChangeLog.md's `### Unreleased (Android and NVDA add-on)` section
(same short user-facing style). At release: bump `addon_version` in
`buildVars.py` (own numbering, 1.0.0 first) and set `addon_changelog` to that
group's lines; run `python buildEngine.py` then `scons` in `nvda-addon/`; run
`tests/` there; install the built `.nvda-addon` in the local NVDA and check
speech, stop and natural voices; attach it (with its sha256) to the same
GitHub release as the APK. The released section keeps the group, headed
`### X.Y (Android and NVDA add-on)`. A release with no add-on changes still
rebuilds it (same engine and data) and says so only if users would notice.
Then submit it to the NVDA Add-on Store (accepted there since 2026-12-19): the
"Add-on registration" issue form of nvaccess/addon-datastore, in a browser,
with the release asset's URL, publisher `animeshahilya`, channel stable, GPL v3.
Not through `gh` or the API: the form adds the label that starts the checks.
Never replace a submitted asset; the store pins its sha256.

The driver (`addon/synthDrivers/espeakAdvanced/__init__.py`) is NVDA's own
eSpeak driver: it re-executes NVDA's `synthDrivers._espeak` and
`synthDrivers.espeak` modules (from NVDA's library.zip, through their own
loader) as private copies, gives the engine copy a `globalVars` whose
`appDir` is the add-on folder and a `cdll` that loads the add-on's DLL, and
subclasses the copied `SynthDriver` with a new name. So it tracks NVDA's driver
release by release, and NVDA's built-in eSpeak is untouched. It depends on
`_espeak` finding the DLL, data and `!v` variants through `globalVars.appDir`
and `cdll.LoadLibrary`; recheck that when NVDA's `_espeak.py` changes.
NVDA's callback feeds the player a `c_void_p` with its size in bytes, and
`None` with size 0 at an index, never bytes: `_Player.feed` must take all three
(2026-12-18: `len(data)` raised there, so the audio enhancer silenced eSpeak).
Unit tests cannot see this kind of fault; run the build inside NVDA.

UTF-16 surrogates (`encoding.c` `string_decoder_getc_wchar`): NVDA passes text
as `espeakCHARS_WCHAR`, which is UTF-16 on Windows; eSpeak returned each half
of a surrogate pair, so every character above U+FFFF was dropped (NVDA's own
2026.3.2 eSpeak: "😀 smile" 0.46 s, the emoji silent - 1.06 s once it is
read; 𝐇𝐞𝐥𝐥𝐨 silent). The
decoder now joins the pair where `WCHAR_MAX <= 0xFFFF`; compiled out where
wchar_t is 32-bit, so Android is unchanged. After it, 𝐇𝐞𝐥𝐥𝐨 reads as "hello"
through NormalizeStyledLatin in both encodings. `tests/checkEngine.py` checks
the x64 DLL outside NVDA (64-bit Python).

**Natural voices** (2026-12-04, 64-bit NVDA only, off by default): the
Android app's graded voices - every kind (Piper, SYSPIN/Rasa letter voices,
Kitten, tiny-voca/tiny-urdu, Pocket) - kept lean:
- `engine/natural.c`, compiled into the x64 DLL with
  `android/jni/jni/piperPhonemizer.c`: a thin ONNX Runtime binding loaded at
  run time (LoadLibrary + OrtGetApiBase, opaque tensor handles, `nv_stop` =
  RunOptionsSetTerminate), the phonemizer (puts the driver's eSpeak voice
  back), libsonic for speed/pitch/volume and the voice-rate -> player-rate
  change, and the level/trim helpers. Audio and Pocket's KV cache never pass
  through Python as numbers; no NumPy.
- `natural.py`: Python ports of the input building (PiperPhonemes ids and
  trained spellings, Kitten, TinyVoca, Pocket's tokenizer and stream loop),
  chunking (`sentence_chunks`, ported from `SentenceChunks`), treble cut (`nv_treble_cut`),
  SYSPIN lead-in trim (`LEAD_IN = 8` via `durations`), `DEFAULT_SPEAKER`
  (`af_ZA-google-medium: 7`, `ku_TR-berfin_renas-medium: 1`, `si_LK-google-medium: 1`),
  levelling to eSpeak's speech RMS (0.15 at NVDA's default
  volume), and expanded script/alias routing (`_FAMILY_ALIASES`, `LANGUAGE_SCRIPT`,
  `ALSO_WRITTEN_IN`, `SCRIPT_LANGUAGE`).
- `naturalStore.py`: `naturalVoices.json` (written by `buildEngine.py` from
  `android/assets/piper`: kept_voices order plus English tiny-voca,
  preserving `extra_files` and generating `sample_url`; 153 voices in 59 languages;
  gitignored), MD5-checked downloads with `.part`/partial-folder cleanup into a
  content-addressed `shared/`, cumulative byte progress, `Store.language_name()`, and
  ONNX Runtime 1.32.0's DLL alone from the NuGet package via HTTP range
  requests (20 MB of 184 MB, SHA-256 pinned). Everything lives in
  `<NVDA config>/espeakAdvanced`. buildEngine fetches the C API headers the
  same way.
- `naturalImport.py` (2026-12-18): imports the same files as Android's `VoiceImport`
  (archives, configs by content, sherpa-onnx tokens.txt, MMS, tiny-voca, Kitten 2).
  Reads the model's inputs and metadata from its protobuf, so it needs no ONNX
  Runtime; raises `LanguageNeeded`, which the panel answers with a list. 19
  original files imported and spoken on the PC, refusals included.
- The driver plans each sequence into eSpeak SSML parts (NVDA's own speak(),
  captured) and natural parts, queued as one `_speak` call so NVDA's stop()
  drops it; `_Player` holds back eSpeak's idle/done between parts. Natural
  off, or nothing natural in a sequence: NVDA's own path, unchanged.
- The on/off switch and language -> voice choices are in
  `<NVDA config>/espeakAdvanced/settings.json`, set from the panel, NOT a
  driver setting: NVDA's Voice panel would save its stale copy over the
  panel's change on OK. `naturalPanel.py` downloads run at module level (the
  dialog may close; NVDA announces the end); the first download for a
  language assigns it and turns natural voices on. Listen: installed ->
  `preview()` (the voice reads the Android `sample_text`); not installed ->
  the voice's recording (catalog `sample_url`, same URLs as Android's
  `PiperDownloads.sampleUrl`, cached in `samples/`) played by Windows MCI
  (`mpegvideo`, Windows' default output device, not NVDA's).
  Voices are not deleted in onUninstall (NVDA runs it on every update).
- Robustness: a natural text entry carries eSpeak's SSML for it, made on
  NVDA's thread at plan time (the fallback when the voice fails; `_ssml`
  swaps `_engine.speak`, so never call it on the speech thread); the
  fallback holds eSpeak's done; a failed voice rests 60 s. The
  "Better pronunciation" setter cancels speech, then takes `_SPEAK_LOCK`
  (held by `_speakPlan`) before `setParameter`, because changing bit 1
  reloads dictionaries under the speech thread otherwise. Lone characters
  (`_isLoneCharacter`: an Indic syllable with vowel signs/virama counts as
  one) stay with eSpeak.
- NVDA's built-in eSpeak NG is untouched: private module copies (not in
  sys.modules), own DLL/data/player/settings; the scratch harness asserts
  NVDA's `_espeak`/`espeak` modules are identical before, during and after.
- Android parity (2026-12-09): speaking style (`STYLES`, noise multipliers,
  VITS only), "Switch natural voices" (`switchLanguages`; off = only the
  speaking language's natural voice), per-voice speed (`VOICE_SPEEDS`, percent of
  NVDA's rate) and speaker (`Config.speaker_names`), all in settings.json and the
  panel; a phrase cache (`natural.PhraseCache`, raw model output of chunks up
  to 3 s, 16 MB, keyed on voice/speaker/model speed/style/chunk; PC: Amy repeat
  59 -> 1 ms, Kitten 90 -> 2 ms). Kitten's style pack is read once per voice.
- Downloads (2026-12-09): `naturalStore` asks IPv4 and IPv6 addresses at once
  (`_resolve`, its own urllib opener, nothing global): on the user's network the
  AAAA lookup for GitHub hosts (they have none) took 11.6 s, so a 20 KB sample
  took 24 s (github.com + release-assets) and a 17 MB voice 24.7 s; now 0.6-1.1 s
  and 1.9 s. ONNX Runtime's place in its NuGet package is pinned (`ORT_AT`, beside
  the SHA-256) and read in 4 parallel ranges (`_fetch_range`): 11.3 -> 3.8 s.
  Voice files are hashed while they download.
- Tested inside real NVDA 2026.3.2 x64 (2026-12-09, a throwaway config with a
  harness global plugin: `nvda.exe -r -c <cfg>` via Start-Process/ShellExecute -
  Git Bash cannot start the uiAccess exe; the harness restarts the normal NVDA
  with ShellExecuteW "-r"). Core Ultra 7 258V, first audio: eSpeak 4 ms; Amy
  phrase 48 ms, repeat 5 ms (cache); Kitten phrase 75 -> 3 ms; sentences Amy 102,
  Kitten 153, Hindi Kitten 136 ms; index callbacks, mixed scripts, lone letters,
  style, voice speed, switching off all as expected, log clean. It found a stop
  bug, fixed: after a cancel the rest of a chunk was still fed to NVDA's stopped
  player, which restarted it (audio after Control); `Engine._speak` now checks
  `stopped()` before every feed. Threads: 4 (= the P-cores here) is right; 6 gained
  10-20 ms, 8 (with the LP E-cores) was 1.5x slower.
- Not ported: word timing, number words for letter voices (digits go to
  eSpeak), Lithuanian, tashkeel.
- `tests/testNaturalUnit.py` checks chunking, script/alias routing, catalog
  counts (`153` voices / `59` languages), `extra_files` byte sizes, download
  cancellation cleanup, `nv_treble_cut`, and `espeakOPTIONS` bit 1 (`Better pronunciation`,
  9 languages in `dictsource/better/` since 2026-12-08, when 9 of its PRs merged upstream and moved into the base, verified by `android/tools/update_better_dicts.py --check`,
  reloaded across translators via `ReloadDictionariesForOptions`).
`tests/checkNatural.py` installs voices into a scratch folder, speaks each
kind and compares levels with eSpeak; 2026-12-04 all 10 kinds/languages
tested were transcribed correctly (Parakeet/Omnilingual), renders 5-60x real
time on the PC. The driver was also run on NVDA 2026.3.2's own
`espeak.py`/`_espeak.py` with stub NVDA modules (mixed parts, indexes, one
done, cancel), not yet inside a real NVDA.

## Source Layout

```
android/
├── src/com/animeshahilya/espeakng/   # Java: 6 root classes + text/ tts/ piper/ ui/ util/ (see Key Classes)
│   └── ui/preference/                # Custom preference widgets (14 classes)
├── test/                             # Host JVM unit tests (59 classes)
│   ├── src/                          # Same subpackages as the sources
│   └── resources/                    # Fixtures (TSV cases, Devanagari corpus)
├── eSpeakTests/                      # On-device instrumentation tests (42 classes, ~210 tests)
│   ├── src/                          # Root package plus test/ subpackage
│   └── res/                          # Test resources
├── jni/
│   ├── CMakeLists.txt                # Native build (links espeak-ng + JNI, builds libsonic)
│   ├── jni/eSpeakService.c           # JNI bridge (17 native methods)
│   ├── jni/piperPhonemizer.c         # eSpeak -> Piper phonemizer (clause records)
│   ├── jni/bzip2Stream.c             # bzip2 decoding for imported voice archives (src/bzip2)
│   └── include/                      # config.h, Log.h
├── res/                              # Resources (75 locale translations, plus night/v29/watch)
├── assets/                           # Bundled as-is: piper catalog JSON
├── data/                             # Packed (zstd) by the build: symbols, chardesc, emoji, hinglish, numbers
├── tools/                            # Data regenerators (NVDA symbols, emoji, piper spellings, ort-voices)
├── build.gradle                      # Gradle config (AGP 9.4.1, Gradle 9.8.1, Java 17 toolchain)
└── AndroidManifest.xml               # Services, activities, intents
```

## Testing

### JVM Unit Tests

`./gradlew testDebugUnitTest` - 59 classes (513 tests in total) in `test/src/`, mirroring the source subpackages:
- root: `TtsRoutingPreviewTest` (routing preview merge over the planned runs)
- `text/`: pipeline steps and fuzzing (`TextSanitizeTest`, `TextStepsFuzzTest`, `TextOffsetMapTest`), NVDA symbols/character descriptions, `NumberReadingTest`, `AbbreviationsTest`, `TechWordsNormalizerTest`, `EarconsTest`, `PhrasePausesTest`, language runs/switching, `DevanagariClassifierTest` + `DevanagariCorpusTest`, `ScriptLanguagesTest`, `UserDictionaryTest`, `AsciiUtilsTest`
- `tts/`: `TtsAudioDispatcherTest` (slice clamping, sample alignment), `VoiceEngineRegistryTest`, `AudioOptimizerTest`, `AcousticSampleGeneratorTest`, `PcmResamplerTest`
- `piper/`: phonemes/id encoding, split, alignment, audio, catalog, compact policy, phrase cache, shared models, model files
- `ui/`: `DicFormatTest`

They read `data/` from the source tree, declared as the test task's input
(build.gradle `unitTests.all`) so a data-only change reruns them;
`NvdaCharacterDescriptionsTest.everyBundledFileIsUtf8` guards the encoding
(NVDA's de_CH characterDescriptions.dic is Windows-1252 - its git blob,
checked at 7e3f795; Swiss German read "C�sar" until 2026-10-12, and
`tools/update_nvda_symbols.py` re-encodes it).
These run on the desktop JDK, not Android's ICU/platform classes: a regex the
JDK accepts can still be rejected on a device (an unbounded look-behind did
exactly that and silenced all synthesis, d56ba251). Anything touching
regexes, Locale or platform APIs needs a device run.

### Device Instrumentation Tests

`./gradlew connectedAndroidTest` - 42 classes, ~210 tests, in
`eSpeakTests/src/com/animeshahilya/espeakng/` (plus its `test/` subpackage):
voice enumeration, settings and `PreferenceStorageTest`, variant parsing and
`VoiceVariantCatalogTest` (hardcoded picker vs shipped `voices/!v/` files -
upstream #2376), locale translation (`testJavaToIanaCountryCode`), synthesis,
dictionaries (`DictionaryDeviceTest`, `DictionaryAssetsDeviceTest`), the text
pipeline (`TextPipelineDeviceTest`: paragraph breaks survive preprocessing),
`PipelineSnapshotTest` (NVDA-parity diff), language/script switching,
Indian features, natural voices (`PiperE2EDeviceTest` - keep `j_*` passing,
`PiperLatencyDeviceTest`, `PiperBenchDeviceTest`), latency
(`EspeakLatencyDeviceTest`), word ranges (`RangeFramesDeviceTest`) and A/B
harnesses (`EnUsProbeDeviceTest`,
`PhraseCacheReplayDeviceTest`).

Lint (`./gradlew lintDebug`) reports 0 errors (2026-10-12) and
`abortOnError` is true, so a new error fails the build; deliberate
findings (androidx.preference internals, TalkBack focus on sub-screens, the
startup-provider manifest entry) are suppressed in `android/lint.xml` with
the reason, so a new error is a real one.

Performance work on the native engine must stay bit-exact: compare
`PipelineSnapshotTest` hash dumps before and after (18 voices, zero diff).
A sound change to the generator goes behind an option, off by default:
"Smoother sound" (`espeak_smooth_harmonics`, Voice -> Sound) sets
`espeakOPTIONS` bit 0 (`option_wavegen_flags`, wavegen.c: interpolation over
every harmonic, Nyquist taper, sign switch following pitch). Off is the old
output bit for bit (Pixel 8, 2026-11-22: 234/234 hashes); on, all 234 differ.
`-e options 1` snapshots it on. Bounds checks that only fire where the old
code overran memory stay unconditional; a zero peak width divides to 0 as
ARM did (`ShapeIx`).
Run that class on its own (`am instrument -e class ...PipelineSnapshotTest`),
never inside the full suite: eSpeak's audio generator carries state from one
utterance to the next, so after any earlier synthesis in the same process
every hash differs (checked 2026-10-12: resetting all parameters, script
languages and the voice did not help; only test classes that synthesize
affect it). Stock eSpeak behaves the same, so it is not a parity issue.

On a tester's phone, build the debug app and test APKs with `-PreleaseKey`
(signed with the release key from keystore.properties): they install over
the release app and keep its voices and settings, and `run-as` can then back
up `/data/user_de/0/<package>/shared_prefs` before tests (restore by writing a
temp file and renaming it). Galaxy S25 Ultra over wireless debugging: Windows'
default mDNS resolves the phone to 0.0.0.0; `ADB_MDNS_OPENSCREEN=1 adb
start-server` then `adb connect <ip:port>`.

Tests that clear the app's settings carry `@ClassRule KeepUserSettings` (eSpeakTests `test/`), which puts the phone's own settings back afterwards: before 2026-10-12 a suite run switched natural voices off and dropped every voice assignment on the tester's phone, and later `PiperE2EDeviceTest` runs skipped. Run single classes with `adb shell am instrument` to keep app data. Note `connectedAndroidTest` reinstalls the app (wiping extracted data), so data-dependent tests must ensure extraction first - see `CheckVoiceDataTest.ensureVoiceData()` and the `ensureVoiceData()` calls in the direct-engine test setups. CI runs API 34; also run on API 35+ when possible (Locale canonicalizes legacy codes like `in`&#8594;`id` there - see `VoiceData.expectedEngineLanguage()`).

## Common Workflows

### Modifying JNI bindings

1. Add/change native method declaration in `SpeechSynthesis.java`
2. Implement in `jni/jni/eSpeakService.c` (function name follows JNI convention: `Java_com_animeshahilya_espeakng_SpeechSynthesis_<methodName>`)
3. `./gradlew assembleDebug` rebuilds native libs automatically

### Updating voice data

Voice data comes from the parent project's `dictsource/` and `phsource/`. The Gradle build runs CMake which rebuilds `espeak-ng-data/`, then zips it. Just run `./gradlew assembleDebug`.

### Adding a new preference/setting

1. Add preference key constant in `VoiceSettings.java`
2. Add it to `res/xml/preferences.xml` (the key must match the constant; `PreferenceStorageTest.settingsScreenHasEverySetting` checks).
   Placement (2026-12-11): there is no Advanced page. The first page is only for what most people change (voice, speed, rate boost, pitch, punctuation, one row per topic page); a topic page (Natural voices, Sound, Voice list, Text and symbols, Numbers, Mixed languages, Speech by app, Backup and about) holds everything about that topic, expert or not, so a setting is found by what it is about, never by how expert it looks. Expert rows that used to sit under Advanced moved to their topic (pitch range/volume/smoother sound/audio optimizer/pauses -> Voice -> Sound; camel-case splitting and Unicode normalization -> Text and symbols -> Cleanup; switching sensitivity, Latin detection and keyboard language -> Mixed languages; force-rate/pitch/volume, the sleep timer, allow-other-apps and recent speech -> Speech by app). Pages are at most two taps deep. Navigation is part of the placement: `SettingsFragment` remembers the row that opened each page and returns TalkBack focus to it on Back, saves the open-page chain across rotation, debounces search typing (focus moves only on submit), and dialog titles take accessibility focus when a screen reader is on. A switch gets ONE short `android:summary`, an example where it helps ("$5.50 as 5 dollars 50 cents") - no `summaryOn`/`summaryOff` (TalkBack already says on or off; only the natural-voices switch keeps them, where off changes what the page does). Rows that only matter under another choice are hidden with `showWhile`, not greyed out
   Regrouped 2026-12-14: Volume and Pitch variation sit on the first page beside Pitch (NVDA's own controls); Voice -> Presets (`sub_presets`: NVDA defaults, saved presets, files); Reading -> Pronunciation (`sub_pronunciation`: user dictionary, better pronunciation, reading style, every pause setting, Indian languages); Sound keeps only smoother sound and enhancement (`sub_sound` is in `ADVANCED_KEYS`); "Switch natural voices" is on the Natural voices page; the old Speech by app page is "Apps and speech control" (same key). Headings never repeat a page title.
3. Wire it through `TtsService.onSynthesizeText()` to the appropriate `SpeechSynthesis` parameter

Settings and data paths strictly live in device-protected storage so that `TtsService` can read them
before the device is unlocked (Direct-Boot invariant, available since Android 7.0/API 24 - this
app's minSdk 26 floor is comfortably above it). Key invariants:
- `ui/SettingsFragment` switches its `PreferenceManager` to device-protected storage.
- All helpers (`CheckVoiceData.getDataPath()`, `TtsSettingsActivity`) consistently resolve through `EspeakApp.getStorageContext()`.
- Never call `PreferenceManager.getDefaultSharedPreferences()` on a plain `Context`: the
  value lands in a credential-encrypted file that `EspeakApp` discards at the
  next process start, so the setting silently does nothing (#2536).
- `PreferenceStorageTest` fails if opening the settings screen creates a CE storage file.
