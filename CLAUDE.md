# CLAUDE.md

Guidance for AI coding agents working in this repository. This is the only
agent instructions file; do not add per-folder copies. It holds what is true now
and the rules to keep. Long reasoning, measurements and history go in `docs/`,
linked from here.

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
  `SwitchSetPreference` row each; the switches stay the stored prefs, and
  settings search lists every option by name. Since 2026-12-23 also Cleanup
  (`espeak_cleanup_set`), brackets/quotes/repeats (`espeak_symbol_set`) and
  Language detection (`espeak_detect_set`). `espeak_repeated_chars` became the
  boolean `espeak_count_repeated` ("At most 3" only ever shortened emoji);
  `EspeakApp.migrateSettings` converts it at start and after a restore.
- **Direct Boot**: all settings and engine data live in device-protected
  storage (`EspeakApp.getStorageContext()`) so TTS speaks before unlock, and
  the backup/transfer rules use the `device_sharedpref`/`device_file`
  domains to match (the plain domains are credential-encrypted and backed
  up nothing).
- **Concurrency**: background work goes through `EspeakApp.runAsync()`.
- **Accessibility**: TalkBack-first UI (heading semantics, live regions,
  focus moves on sub-screen navigation, predictive back). Everything is said
  **once**, and `SettingsTalkBackTest` checks these: a page is announced by the
  toolbar's title alone; dialog titles are headings but never take focus
  (TalkBack says the title as the window's name and starts on the first
  control); no `contentDescription` on a text field or dropdown (it hides the
  value; the hint is the label); no message over a sample that is playing; live
  regions only for what TalkBack does not already say. A row with one number
  is a slider for TalkBack (`SeekBarPreference`). Extra actions on ListView
  rows go through `ListRowActions`. The settings list sets its own row
  delegate after binding, so use `ViewCompat.replaceAccessibilityAction`, not
  a delegate, on its rows.
- **Translations**: Arabic, Brazilian Portuguese, French, German, Hindi,
  Russian, Spanish and Turkish translate every text (`FULL` in
  `tools/translations.py`). A new or changed English string needs all of them,
  except What's new (it would go stale); `python tools/translations.py check`
  says what is missing or broken, and CI runs it. Other locales keep a few old
  texts and fall back to English. No `values-es-rXX`: it would hide the full one.

## Build Commands

All from `android/`:

```bash
# Build debug APK
./gradlew assembleDebug

# Build release APK (signed if android/keystore.properties exists, unsigned otherwise)
./gradlew assembleRelease

# Run JVM unit tests (no device required, 67 test classes)
./gradlew testDebugUnitTest

# Run on-device instrumentation tests (requires connected device/emulator, 45 classes / ~235 tests)
./gradlew connectedAndroidTest
# On an x86_64 emulator add -Pemulator (as CI does): eSpeak only, natural voices need arm64
```

Output APKs land in `build/outputs/apk/debug/` and `build/outputs/apk/release/`.

## Build Configuration

- Package/namespace `com.animeshahilya.espeakng`; app label "eSpeak NG Advanced" (`R.string.app_name`, translatable="false" - single source, no per-locale override)
- compileSdk 37, minSdk 26 (Android 8.0+), targetSdk 37
- NDK 30.0.16248370 (r30), CMake 3.22.1
- JDK 17 (Temurin) toolchain across dev and CI
- Native binaries built with 16 KB ELF page alignment for Android 15+ compatibility
- Edge-to-edge Material 3 UI with `WindowInsetsControllerCompat` and predictive back gesture support (`enableOnBackInvokedCallback="true"`, `OnBackPressedCallback`)
- `gradle.properties` enables Gradle's build cache and a larger daemon heap - build-time only, no effect on the shipped app; the native CMake build and the ~30MB multi-language data archive make clean builds slow enough for this to matter locally and in CI

Note: The app ships 155 languages.

The Gradle build has custom tasks that run automatically:
1. CMake builds `libttsespeak.so` (JNI) + generates `espeak-ng-data/` (all 155 languages)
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

The engine only synthesizes to a callback: the threaded playback and audio
output code (pcaudio, the event, fifo and command queues) was removed
2026-12-24. The native build enables `USE_LIBSONIC` for speech rates above `espeakRATE_MAXIMUM`.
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
`Java_com_animeshahilya_espeakng_SpeechSynthesis_*` for its 21 `native`
methods, plus explicit `GetMethodID()` lookups in `nativeClassInit()` for
`nativeSynthCallback`/`nativeSynthWordCallback` (private methods invoked
*from* native code, with no Java-side call site R8 can see marking them
used). If that keep rule is ever narrowed or removed, minification will
silently break every JNI call in the release build with no compile-time
warning - verify a real release build's TTS synthesis on a real device after
touching either `proguard-rules.pro` or this class.

The same trap bit natural voices: `PiperModel.SessionGroup.mapped` (and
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
(`TtsService.Job.start`): it splits PCM to the framework's buffer size,
runs the optional `AudioOptimizer` DSP, and maps synthesizer code-point
positions back through `TextOffsetMap` to the caller's UTF-16 text for word
ranges. `VoiceEngineRegistry` holds `EspeakVoiceEngine` and
`PiperVoiceEngine` (`VoiceEngine` SPI) for lifecycle fan-out only - stop
and trim memory; synthesis routing stays in `TtsService`. The service
registers them in `onCreate` and must unregister them in `onDestroy` (the
registry is process-wide and would otherwise leak the service).

### Natural voices (Piper)

Optional neural voices, one per language, **off by default**. eSpeak's own voice
list is untouched, so NVDA parity holds. The details, measurements and dropped
ideas are in [docs/natural-voices.md](docs/natural-voices.md), one entry per
topic: **read the topic's entry before changing it.** The rules that must hold:

- **Never silent.** `TtsService` uses only a model already loaded; otherwise
  eSpeak speaks while it loads. The one wait, for a load already in flight, is
  capped at 1200 ms (`PiperEngine.awaitLoaded`), or 5 s when the user turned
  eSpeak off ("Natural voices only", which needs a natural default voice).
- **Off means off**: `resolve()` returns null and ONNX Runtime is never loaded.
- **Never on the speech path: the network.** `INTERNET` is for the voice list,
  samples, downloads, the update check and problem reports. Do not bring back
  `REQUEST_INSTALL_PACKAGES`: Play Protect blocked the app for it.
- **A voice must have been trained on a phoneme**, not just have an id for it:
  `PiperPhonemes.trainedSpellings`. After changing a language's phonemes run
  `tools/piper_spellings.py`, and confirm a new rule with an ASR judge.
- **Locks.** Phonemizing takes `sSynthLock` and clears `sLastVoiceKey`;
  inference holds `PiperModel`'s read lock, eviction the write lock.
- **Crash guard.** `PiperCrashGuard` suspends a voice after two native crashes
  in 10 minutes. It is deliberately not reset on success.
- **No NPU, no NNAPI** (removed on the user's call): one APK, CPU only.
- **INT8 weights** for every listed model, under the voice's own key.
- Not on Wear, and not in the 32-bit Lite build (`-Plite`).
- Anything about how a voice sounds needs a listen, not only numbers.

### Mixed languages and per-language speech

How parts of a text in another language or script are read. Details,
measurements and tests: [docs/mixed-languages.md](docs/mixed-languages.md).

- `espeak_SetScriptLanguage(script, voice)` (fork extension, `speak_lib.h`)
  overrides eSpeak's language for one script; unset keeps eSpeak's choice, so
  default output is unchanged. `ScriptLanguages` lists the choices offered; check
  a new one with the CLI (`--script=cyr:ru`) that it reads words, not letters.
- Language detection (`espeak_detect_script_languages`) is off by default.
  `LanguageRuns` decides sentence by sentence; `LatinLanguageDetector` handles
  European phrases. Its word lists leave out words two languages share, and tuning
  and held-out test sentences are kept apart.
- Who reads which part is one decision, `tts/RunPlan`, for the natural and the
  eSpeak path alike. A language's card (`lang_<lang>_<field>`: speed, pitch, volume,
  switch cue, voice inside other text, switching, numbers, emoji) applies by the
  reader's language; unset means unchanged (NVDA parity).
- A dictionary rule's "Read in" wraps the match in private-use marks
  (`text/ReadIn`), which `TtsService.buildUnits` drops while counting them, so word
  ranges stay aligned.
- The routing preview (Try your own text) shows the plan speech used, not a new one.

### Key classes (`src/com/animeshahilya/espeakng/`)

The map; what each class does and why is in [docs/classes.md](docs/classes.md):
**read a class's entry before changing it.** Tests mirror the packages, so
package-private access works.

- root: `EspeakApp` (storage context, `runAsync`, start-up warm-up, settings
  migration), `SpeechSynthesis` (JNI wrapper), `TtsService` (one request is one
  `Job`: `admitCaller`, `planJob`, then `synthesizeNatural` or
  `synthesizeWithEspeak`), `TtsSettingsActivity`, `Voice`, `VoiceVariant`
- `text/`: `TextPreprocessor` runs the pipeline (`Pipeline.run()` lists the steps;
  their order matters, and each says why) and cuts long text into chunks. The steps:
  `LanguageTags` (what a language tag means), `IndianText` (lakh and crore, rupees,
  digits, aksharas), `Spelling` (letter by letter, phonetic), `EmojiText`,
  `MarkdownText`, `NumberReading`, `Abbreviations`, `PhrasePauses`, `Earcons`,
  `TechWordsNormalizer`, `HinglishReader`, `UnicodeNormalization`, the `Nvda*`
  symbol, emoji and character tables, `UserDictionary`/`UserDictionaryManager`;
  `LanguageRuns`, `ScriptLanguages` and `DevanagariClassifier` for mixed languages;
  `TextOffsetMap` maps positions back to the caller's text
- `tts/`: `TtsAudioDispatcher`, `AudioOptimizer`, `PcmResampler`, `RequestSettings`,
  `RunPlan`, `VoiceEngineRegistry`, and the framework's `CheckVoiceData`,
  `DownloadVoiceData`, `GetSampleText`
- `piper/`: natural voices (docs/natural-voices.md). `PiperCatalog` is what is on
  offer, `PiperDownloads` fetches, installs and updates, `SharedModels` keeps one copy
  of a model used by several voices, `PiperVoiceStore` what is installed and chosen;
  `PiperEngine`, `PiperModel`, `PiperPhonemes` and `PiperAudio` speak, the same way for
  every kind; `VoiceKind` and `ModelInputs` hold what differs, so a new engine is a row
  there (never a check for one kind elsewhere). `EngineGoldenTest` runs every kind and
  compares the audio sample for sample (`test/resources/engine_golden.txt`): record it
  again only for a change that is meant to be heard;
  `PiperSettings` is the page
- `ui/`: `VoiceSettings` (every stored setting), `SettingsFragment` (screens, focus,
  search), `SettingsBuilder` (wires every row), `SettingsDialogs` (every dialog opens
  through `show()`), `SpeechPreview`, `PickedFiles`, `LanguageLabels`, `LanguageCards`,
  `AppCards`, `VoicePresets`, `RecentSpeech`, `UserDictionaryScreen`;
  `ui/preference/` custom widgets
- `util/`: `TolerantPreferences`, `BackupRestoreHelper`, `LogExporter`, `FileUtils`,
  `ProblemReporter` (anonymous crash reports)

Rules:
- **NVDA parity**: extras beyond NVDA are opt-in and off by default. Indian-only steps
  are gated on `LanguageTags.isIndianLanguage()`. Symbols, emoji names and character
  descriptions come from NVDA's own files (`data/`, written by `tools/`), first
  source to set a field wins.
- Read settings through `TolerantPreferences`: a wrong stored type must not silence
  speech. A regex from a user's rule goes through `SafeRegex`.
- Manifest components use the package path (`.tts.CheckVoiceData`), and
  `proguard-rules.pro` names `piper.PiperModel$SessionGroup`: moving a class means
  updating both.
- `PiperDownloads.class` is the lock for starting, finishing and cancelling a
  download: keep those three in that class.
- An empty `catch` says why nothing is needed, or logs.
- **A problem report never holds an exception's message**, which can quote what was
  being read: names from the code only. A failure the user could hear or see goes to
  `ProblemReporter.error`.
- New work on hot paths uses `AsciiUtils` (`replaceMatches`, `singularOrPlural`).

### Launcher icon

`TtsSettingsActivity` carries a `MAIN`/`LAUNCHER` intent-filter (launcher icon)
plus the `CONFIGURE_ENGINE` entry used from the system Text-to-speech settings.
This single declaration serves both phones and Wear OS watches cleanly without
redundant aliases or runtime PackageManager modifications.

### JNI Layer (`jni/jni/eSpeakService.c`)

22 JNI functions mapping `SpeechSynthesis.native*()` Java methods to `espeak_*()` C API calls (two of them for Piper: `nativePhonemizeForPiper`, `nativeSonicOpen`/`Write`/`Close`; `nativeUnpackAsset` for packed assets; `nativeNoteCrashes` in `crashNote.c` for problem reports; `nativeBarqOpen`/`Mark`/`Close` for Arabic vowel marks, vendored C++ in `src/barq/`, whose README lists our two fixes) (plus `JNI_OnLoad`/`JNI_OnUnload`, which aren't Java-callable). Audio flows back via `SynthCallback` → `nativeSynthCallback()` → `SynthesisCallback.audioAvailable()`.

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

- `en-in` is this fork's own voice. Tune it only in `phsource/ph_english_in` (phonemes
  base `en` lacks) and the `replace` lines of `espeak-ng-data/lang/gmw/en-in`; never
  copy a whole phoneme table.
- A voice variant is three things kept in sync, checked by
  `VoiceVariantCatalogTest`: the `voices/!v/` file, its `VariantData` entry in
  `VoiceVariantPreference`, and its string.
- Klatt 6 (`src/speechPlayer/`) runs once per sample: no needless work and no
  `rand()` there, and its sums stay as they are, so it sounds like NVDA's.

More: [docs/engine-history.md](docs/engine-history.md), last section.

### Engine history

Which upstream fixes are in, how to check for new ones (there is no shared git
history), and why core pronunciation differs:
[docs/engine-history.md](docs/engine-history.md).

## NVDA add-on (`nvda-addon/`)

The fork's engine and data as an NVDA synthesizer, "eSpeak NG Advanced"
(`espeakAdvanced`), with natural voices on 64-bit NVDA. How it is built and works,
and what was found inside NVDA: [docs/nvda-addon.md](docs/nvda-addon.md); **read it
before changing the driver.** Build: `python buildEngine.py` (MSVC), then `scons`.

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
An urgent add-on fix can go out alone (first: 1.3.1, 2026-12-24): its own
`### NVDA add-on X.Y.Z` section in ChangeLog.md, tag `nvda-X.Y.Z`, and a GitHub
release NOT marked Latest, so the app's release stays the one people land on.
`latest.json` and the app's What's new stay as they are.

Rules:
- NVDA's built-in eSpeak stays untouched: the driver runs private copies of NVDA's own
  `_espeak` and `espeak` modules. Recheck them when NVDA's `_espeak.py` changes.
- `_Player.feed` must take a `c_void_p` with a size, bytes, and `None` with size 0.
- **Locks.** `Engine.lock` and `Store._lock` are held for a moment only;
  `Store._files_lock` for a whole download, so never take it on NVDA's main or
  speech thread. Never call `_ssml` on the speech thread.
- A setting's list is found by NVDA as `available` + `id.capitalize()` + `s`; a wrong
  name breaks NVDA's whole settings window (1.2.0 and 1.3.0 did).
- Shortcut letters on the natural voices page are used once; C and A are NVDA's.
- Off by default; nothing is written or fetched on secure screens; a failed download
  keeps the old copy of a voice.
- Settings the app also has use the app's names. A new or changed string needs its
  Hindi in `locale/hi` (a test checks).
- When a natural-voice rule changes in the app (`PiperPhonemes`, `SentenceChunks`,
  `VoiceImport`), port it to `natural*.py`.
- Test: `tests/testNaturalUnit.py` and `tests/testNaturalLoading.py`; and after every
  driver change `tests/runInNvda.py STORE_DIR`, which runs the build inside the
  installed NVDA silently, on a desktop of its own; before a release also with
  `--first-use`, `--language hi`, and an unpacked 32-bit NVDA (2024.1). Unit tests cannot see what breaks
  only there. Keep the count in `setting_better_pronunciation_summary` right
  (`python android/tools/update_better_dicts.py --check`).

## Source Layout

```
android/
├── src/com/animeshahilya/espeakng/   # Java: 6 root classes + text/ tts/ piper/ ui/ util/ (see Key Classes)
│   └── ui/preference/                # Custom preference widgets (13 classes)
├── test/                             # Host JVM unit tests (67 classes)
│   ├── src/                          # Same subpackages as the sources
│   └── resources/                    # Fixtures (TSV cases, Devanagari corpus)
├── eSpeakTests/                      # On-device instrumentation tests (45 classes, ~235 tests)
│   ├── src/                          # Root package plus test/ subpackage
│   └── res/                          # Test resources
├── jni/
│   ├── CMakeLists.txt                # Native build (links espeak-ng + JNI, builds libsonic)
│   ├── jni/eSpeakService.c           # JNI bridge (21 native methods)
│   ├── jni/piperPhonemizer.c         # eSpeak -> Piper phonemizer (clause records)
│   ├── jni/bzip2Stream.c             # bzip2 decoding for imported voice archives (src/bzip2)
│   └── include/                      # Log.h
├── res/                              # Resources (75 locale translations, plus night/v29/watch)
├── assets/                           # Bundled as-is: piper catalog JSON
├── data/                             # Packed (zstd) by the build: symbols, chardesc, emoji, hinglish, numbers
├── tools/                            # Data regenerators (NVDA symbols, emoji, piper spellings, ort-voices)
├── build.gradle                      # Gradle config (AGP 9.4.1, Gradle 9.8.1, Java 17 toolchain)
└── AndroidManifest.xml               # Services, activities, intents
```

## Testing

### JVM Unit Tests

`./gradlew testDebugUnitTest` - 67 classes (~590 tests in total) in `test/src/`, mirroring the source subpackages:
- root: `TtsRoutingPreviewTest` (routing preview merge over the planned runs)
- `text/`: pipeline steps and fuzzing (`TextSanitizeTest`, `TextStepsFuzzTest`, `TextOffsetMapTest`), NVDA symbols/character descriptions, `NumberReadingTest`, `AbbreviationsTest`, `TechWordsNormalizerTest`, `EarconsTest`, `PhrasePausesTest`, language runs/switching, `DevanagariClassifierTest` + `DevanagariCorpusTest`, `ScriptLanguagesTest`, `UserDictionaryTest`, `AsciiUtilsTest`
- `tts/`: `TtsAudioDispatcherTest` (slice clamping, sample alignment), `VoiceEngineRegistryTest`, `AudioOptimizerTest`, `AcousticSampleGeneratorTest`, `PcmResamplerTest`
- `piper/`: phonemes/id encoding, split, alignment, audio, catalog, compact policy, phrase cache, shared models, model files
- `ui/`: `UserDictionaryScreenTest`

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

`./gradlew connectedAndroidTest` - 45 classes, ~235 tests, in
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
   Placement (2026-12-11): there is no Advanced page. The first page is only for what most people change (voice, speed, rate boost, pitch, punctuation, one row per topic page); a topic page (Natural voices, Sound, Voice list, Text and symbols, Numbers, Mixed languages, Speech by app, Backup and about) holds everything about that topic, expert or not, so a setting is found by what it is about, never by how expert it looks. Expert rows that used to sit under Advanced moved to their topic (pitch range/volume/smoother sound/audio optimizer/pauses -> Voice -> Sound; camel-case splitting and Unicode normalization -> Text and symbols -> Cleanup; switching sensitivity, Latin detection and keyboard language -> Mixed languages; force-rate/pitch/volume, the sleep timer, allow-other-apps and recent speech -> Speech by app). Pages are at most two taps deep. Navigation is part of the placement: `SettingsFragment` remembers the row that opened each page and returns TalkBack focus to it on Back, saves the open-page chain across rotation, debounces search typing (focus moves only on submit), and a dialog closes back to its row. A switch gets ONE short `android:summary`, an example where it helps ("$5.50 as 5 dollars 50 cents") - no `summaryOn`/`summaryOff` (TalkBack already says on or off; only the natural-voices switch keeps them, where off changes what the page does). Rows that only matter under another choice are hidden with `showWhile`, not greyed out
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
