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
- **Hindi**: `res/values-hi` translates every setting. A new or changed
  English string needs its Hindi one, except What's new (it would go stale).

## Build Commands

All from `android/`:

```bash
# Build debug APK
./gradlew assembleDebug

# Build release APK (signed if android/keystore.properties exists, unsigned otherwise)
./gradlew assembleRelease

# Run JVM unit tests (no device required, 64 test classes)
./gradlew testDebugUnitTest

# Run on-device instrumentation tests (requires connected device/emulator, 44 classes / ~230 tests)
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
`Java_com_animeshahilya_espeakng_SpeechSynthesis_*` for its 20 `native`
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
  samples, downloads and the update check. Do not bring back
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
in Mixed languages -> Language detection, off by default; 2026-10-29, a Kurdish tester: with Arabic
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

Detection without natural voices (2026-10-29): European phrase
detection only ran on the natural-voice path, and English requests in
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
- `piper/`: natural voices (docs/natural-voices.md)
- `ui/`: `VoiceSettings`, `LanguageSettings`, `VoiceProfile`, `UserDictionaryScreen`, and the settings screen's parts (`SettingsFragment`, `SettingsBuilder`, `SettingsDialogs`, `SpeechPreview`, `PickedFiles`, `LanguageLabels`, split out of `TtsSettingsActivity` 2026-10-20); `ui/preference/`: custom preference widgets (14, incl. `AccessiblePreferenceCategory`, `VoiceVariantPreference`)
- `util/`: `TolerantPreferences`, `BackupRestoreHelper`, `LogExporter`, `FileUtils`

Manifest components use the package path (`.tts.CheckVoiceData`, etc.) and
`proguard-rules.pro` names `piper.PiperModel$SessionGroup` - moving a class
again means updating both (see Release signing).

- **EspeakApp** — `Application` subclass; owns the device-protected storage context, the one-time migration of pre-2022 preferences into it, the shared daemon executor (`runAsync(Runnable)` daemon thread pool used for background tasks, replacing ad-hoc threads), and the Wear launcher alias state (see below)
- **TtsService** — Android TTS engine service; handles `onSynthesizeText()`, voice selection, parameter setup, and safe ISO-3 / ISO-2 language code fallbacks. Also registers a receiver for `DownloadVoiceData.BROADCAST_LANGUAGES_UPDATED` and reloads the engine's voice list on receipt, so a voice imported through `TtsSettingsActivity` becomes selectable without restarting the process. Text goes through `TextPreprocessor.process()` before the engine sees it. One request is one `Job` (what was asked, its settings, the text as prepared so far): `onSynthesizeTextLocked` checks it, `admitCaller` applies the app's card and the sleep timer, `planJob` prepares the text and gives every part its reader (`planUnits`), then `synthesizeNatural` or `synthesizeWithEspeak` speaks it.
- **TextPreprocessor** — the text pipeline: `Pipeline.run()` lists its steps, and their order matters (each step says why). **NVDA parity rule: every non-Indian voice must reach eSpeak with exactly the text NVDA would hand it.** Handles single-character / character-by-character navigation in TalkBack (`isSingleCharacter`) across supplementary Unicode code points (emojis, mathematical symbols) via code point counting without splitting surrogate pairs. Indian-only steps (lakh/crore and rupee reading, Indic digits, spoken Devanagari matras) are gated on `isIndianLanguage()` (lang/inc, lang/dra voices plus en-in). The lakh/crore/rupee words are English or Devanagari, so since 2026-10-15 other Indian scripts skip them: eSpeak reads "12,34,567" in lakhs in each (checked bn as gu pa or ta te kn ml ur si sd) and names ₹ from the language's symbols, while "1 lakh" made it - and natural voices - switch to English for one word. Extras beyond NVDA are allowed only as opt-in settings that default off: `NumberReading` reads money amounts ("$5.50" -> "5 dollars 50 cents", English voices only), grouped digits (including pairs, pairs with pause, triplets, triplets with pause, with interactive audio preview), and codes near words like OTP/PIN/account digit by digit (every voice), both only in Normal reading mode. Also opt-in: `Abbreviations` (English voices: Prof, vs, govt, units after numbers, months next to numbers), `PhrasePauses` (English/Hindi: a comma before "and"/"और"-type words in long comma-less stretches, added after the symbol pass so it is never announced), and `Earcons` (brackets and quotes the punctuation level would name become private-use markers; `TtsService` splits units at them and writes a short tone instead). Numbers stay as digits so eSpeak still says them itself. Symbols follow NVDA's architecture: `NvdaSymbolProcessor` (a Java reimplementation of NVDA's `characterProcessing` symbol engine - per-symbol levels none/some/most/all, preserve modes, complex symbols like sentence-ending dots vs decimal points, 4+ repeat collapsing) is driven by the punctuation preset and speaks each voice's language: like NVDA it merges that locale's NVDA `symbols.dic`, its CLDR symbol names, this app's English table, NVDA's English `symbols.dic` and English CLDR names, first source to set a field wins (`data/symbols/`, regenerated by `tools/update_nvda_symbols.py`; NVDA's files are GPL v2 or later, compatible). Before, every voice got the English names (an Arabic voice read "comma" with Arabic rules). English ASCII output is unchanged (`NvdaSymbolProcessorTest`); NVDA's Python regexes must also compile on ICU - `NvdaSymbolsDeviceTest` checks every language on a device, and a pattern that fails is skipped alone (`skippedPatterns`). Phonetic letters use NVDA's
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
- **UserDictionaryManager** / **UserDictionary** — `.dic` import/export (`NvdaDic`) is NVDA's own format: a rule is four tab-separated columns (pattern, replacement, case, type 0 anywhere / 1 regex / 2 whole word / 3-6 the newer kinds), its comment a `#` line above it, a literal `#` written `\#`; this app's extra fields (section, language, phonemes) ride in an `#eSpeakAndroid {json}` line, so an export imports back unchanged (`NvdaDicTest`). Older five-column exports still import. Regular expressions are compiled with resilient ICU regex error handling to ensure invalid syntax never crashes speech synthesis. The backtracking-engine fallback (`SafeRegex`, for lookarounds/`\b`) also refuses an exact `{n}` on a group and more than three alternation-containing groups - `(a|aa){30}` and `(a|aa)×4` froze speech through an imported rule - and rule application stops expanding past the request cap (`$0$0` chains). On load, one non-object element no longer fails the whole dictionary, a failed JSON import never overwrites the file, and restore clears the load-failed flag so it can actually persist.
- Perf notes: dictionary search debounces 200ms with precomputed lowercase + lazy row labels (large imports filter per keystroke otherwise); `TtsService` chunks are one `SynthUnit` list, not parallel arrays; debug builds run StrictMode (log-only) to catch main-thread IO regressions; the settings screen shows a loading row until the engine tree lands. Cold start (2026-10-20, Pixel 8, release-like build): `EspeakApp.onCreate` starts two background tasks at process start - `warmUpText` (preprocessor patterns, the system language's NVDA symbols, user dictionary, emoji) and `SpeechSynthesis.prewarm` (native engine + voice list, both process-wide) - so `TtsService.onCreate` finds the engine ready (~16 -> ~2 ms on its main thread) and the first request no longer waits for the symbol tables behind the natural-voice housekeeping (preprocess 32 -> 4 ms). Service start to first audio ~100 -> 74 ms; what is left is mostly the framework's own `TextToSpeechService.onCreate` (~28 ms) and native synthesis (~8 ms). Measure with a non-debuggable, `-O3 -DNDEBUG` debug build (`cmd package compile -m speed -f`), `ANDROID_SERIAL` pinned, app force-stopped before each `EspeakLatencyDeviceTest#aColdStart`
- **VoiceProfile** — Named preset files (variant, rate, pitch, punctuation) via SAF; unknown keys ignored both directions
- **CheckVoiceData** — Intent handler that verifies voice data files exist on device
- **DownloadVoiceData** — Extracts `espeakdata.zip` (every bundled language) to device-protected storage on a single-thread executor (~1 s on a Pixel 8 for the ~14 MB archive; runs on the caller's behalf via `CheckVoiceData.ensureVoiceData()`, which also re-verifies the tree before reporting success)
- **TtsSettingsActivity** — the settings host: edge-to-edge window insets, predictive back, the menu's SearchView, file-picker results, and the `CONFIGURE_ENGINE` target (on Wear, the launcher entry point). The screen itself is `ui/SettingsFragment` (screen stack, sub-screen focus, the whole-tree settings search with scroll+focus to a result, the status-bar backing). `ui/SettingsBuilder` gathers engine data off the main thread, inflates `res/xml/preferences.xml` (list choices in `res/values/arrays.xml`) and wires every row (`buildPreferences()`: engine-dependent rows, Wear-hidden rows dropped, summaries, `showWhile`, sleep-timer arming). `ui/SpeechPreview` plays samples through the preview engine (per-language touch-and-hold samples retarget it per locale and restore the voice after; the routing preview). `ui/SettingsDialogs`: About, what's new, `show()` - every dialog opens through it, which makes its title a TalkBack heading (`markAlertTitleHeading`; preference dialogs do it in `ButtonDialogFragment.onStart()`, built-in list/multi-choice ones in `HeadingListDialogFragment`/`HeadingMultiSelectDialogFragment`; a title-less dialog focuses its message instead) - and `column()`, the padded content layout of dialogs with text fields. Dismiss buttons: "Close" (`dialog_close`) when nothing came before, "Back" (`dialog_back`) when it returns to the previous dialog. `ui/PickedFiles`: dictionary/backup/profile/voice-data import and export off the main thread. `ui/LanguageLabels`: voice-picker labels - the system-language name first (`Locale.getDisplayName()`), the voice data's English name in parentheses. `UserDictionaryScreen` holds the user dictionary editor (sub-dialogs mirror Back/Cancel onto hardware Back, restore scroll and row focus on return, and the edit dialog is non-cancelable with a discard confirm - typed work is never lost to a stray Back). Sub-screen navigation moves TalkBack focus to the first row (announcement alone leaves focus behind); conditionally revealed rows announce on reveal. Settings search indexes hidden rows too: following a result turns advanced options on (recreate, then lands there), typing never announces the rebuilt results title, and clearing search returns to the row it started from. One-shot announcements go through hidden live regions (`SettingsDialogs.hiddenLiveRegion`/`announceLive`), not the deprecated `announceForAccessibility`; the remaining deprecated `Locale(...)` constructors are the voice-matching ones only, where canonicalization would change matching
- **Voice / VoiceVariant** — Data models for voice metadata and variant parsing, with robust locale resolution
- **Piper\*** — natural voices (see docs/natural-voices.md): `PiperEngine` (model cache + text->audio), `PiperModel` (ORT sessions and inference), `ModelFiles` (optimized and shared model copies on disk), `PiperPhonemes` (records -> chunks -> ids), `PiperAudio` (PCM post-processing, word timing), `PiperVoiceConfig` (`.onnx.json`), `PiperVoiceStore` (installed voices + per-language prefs), `PiperDownloads`/`PiperDownloadReceiver` (catalog, DownloadManager, verify/install), `PiperSettings` (the settings page). Everything except the store/downloads/settings is Android-free and unit-tested on the JVM.
- **NumberReading (everyday + STEM)** — besides money/digit grouping/codes, opt-in rows for phone numbers, dates, maths, fractions, sub/superscripts, dimensions and Roman numerals (`espeak_read_*`, all default false, on the Numbers page with a live preview)
- **TechWordsNormalizer** — spells tech acronyms and brand names (OTP -> "O T P", ATMs -> "A-T M's", PhonePe -> "Phone Pay"); always on for natural voices, opt-in for eSpeak (see "Acronyms, app names, phone numbers")
- **HinglishReader** — Latin-script Hindi read as Hindi on English voices (Dakshina lexicon, `data/hinglish/`), decided per sentence by its Hindi grammar words (flag 2 in `hi.tsv`), as names and borrowed words are in the list too; a name of several words is converted whole or not at all; never a lone word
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

20 JNI functions mapping `SpeechSynthesis.native*()` Java methods to `espeak_*()` C API calls (two of them for Piper: `nativePhonemizeForPiper`, `nativeSonicOpen`/`Write`/`Close`; `nativeUnpackAsset` for packed assets; `nativeBarqOpen`/`Mark`/`Close` for Arabic vowel marks, vendored C++ in `src/barq/`, whose README lists our two fixes) (plus `JNI_OnLoad`/`JNI_OnUnload`, which aren't Java-callable). Audio flows back via `SynthCallback` → `nativeSynthCallback()` → `SynthesisCallback.audioAvailable()`.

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

Klatt 6 is `src/speechPlayer/`, cut down on 2026-12-24 to the one file eSpeak
uses (vibrato, turbulence, frication and the parallel formants were always
zero). Its loop runs once per sample: skip work whose result is known, and
never call `rand()` there without need (Android's takes a lock). Its sums must
stay as they are, so the sound stays NVDA's. Checked on a Pixel 11 Pro with
Edward 2's own frames: 2.86 -> 1.71 ms per second of speech, bit for bit the same;
breathy variants differ only in the order of their random noise.

The Character voices category holds 248 entries (2026-11-14). 79 of them
were added by `b34f8ab1`, whose commit message calls them "79 Klatt 6 voice
variants": they are ordinary `voices/!v/` files exposed through new
`VariantData` entries and `variant_*` strings in
`android/res/values/donottranslate.xml`. Klatt itself is unchanged at six
models. Keep the three in sync (voice file, `VariantData`, string); the
catalog test compares the picker against the shipped `!v/` files.

### Engine history

Which upstream fixes are in, how to check for new ones (there is no shared git
history), and why core pronunciation differs:
[docs/engine-history.md](docs/engine-history.md).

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
`scons` packages `espeakAdvanced-<version>.nvda-addon` (needs `pip install scons
markdown babel`; Babel compiles `addon/locale/<lang>/LC_MESSAGES/nvda.po`).
A new or changed add-on string needs its Hindi in `locale/hi` too (a test
checks), and settings the app also has use the app's names.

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
- `naturalRuns.py`: which script and language each part of a text is (the tables
  above); `naturalCache.py`: the phrase cache. `natural` re-exports both.
- `naturalStore.py`: `naturalVoices.json` (written by `buildEngine.py` from
  `android/assets/piper`: kept_voices order plus English tiny-voca,
  preserving `extra_files` and generating `sample_url`; 231 voices in 67 languages;
  gitignored), MD5-checked downloads with `.part`/partial-folder cleanup into a
  content-addressed `shared/`, cumulative byte progress, `Store.language_name()`, and
  ONNX Runtime 1.32.0's DLL alone from the NuGet package via HTTP range
  requests (7 MB of 184 MB, SHA-256 pinned). Everything lives in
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
- Loading (2026-12-24): voices load on the engine's one loader thread
  (`Engine.load`, a queue; `first=True` for what speech wants now). `Engine.lock`,
  like `Store._lock`, is only held for a moment; `Store._files_lock` is held for a whole
  download, so never take it on NVDA's main or speech thread. Speech waits for a
  load 1.2 s from when it was asked for (5 s with "Natural voices only"), then
  eSpeak reads (`NotLoaded`, no rest for the voice); Listen waits as long as it takes.
  A voice that speaks is never closed under it: `_close` retires it until it ends.
- Updates: `naturalUpdate.Updater` runs 30 s after the start: `Store.tidy()`, then
  every voice in `Store.outdated()` (the catalog has other MD5s, or a file is gone) is
  downloaded again, hourly while that fails. `install()` builds the voice in
  `incoming/` and swaps the folder, so a failure keeps the old copy; `Engine.reload`
  then replaces the loaded one. Nothing is written or fetched on secure screens.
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
  panel; a phrase cache (`naturalCache.PhraseCache`, raw model output of chunks up
  to 3 s, 16 MB, keyed on voice/speaker/model speed/style/chunk; PC: Amy repeat
  59 -> 1 ms, Kitten 90 -> 2 ms). Kitten's style pack is read once per voice.
- Not ported: word timing, number words for letter voices (digits go to
  eSpeak), Lithuanian.
- `tests/testNaturalUnit.py` checks chunking, script/alias routing, catalog
  counts (`231` voices / `67` languages), `extra_files` byte sizes, download
  cancellation cleanup, `nv_treble_cut`, and `espeakOPTIONS` bit 1 (`Better pronunciation`,
  13 languages in `dictsource/better/` since 2026-12-23 (Russian is only a word list, `ru-yo.bin`: е typed for ё, `RestoreYo` in dictionary.c) - keep the count in `setting_better_pronunciation_summary` right - verified by `android/tools/update_better_dicts.py --check`,
  reloaded across translators via `ReloadDictionariesForOptions`).
- `tests/testNaturalLoading.py`: loading, updates, tidying and damaged settings.
- `tests/runInNvda.py STORE_DIR` runs `nvdaHarness.py` inside the installed NVDA,
  silently, on a Windows desktop of its own: the user's NVDA keeps running. Do this
  after every change to the driver, instead of replacing the user's NVDA. It also
  opens NVDA's own Speech page: NVDA looks a choice setting's values up as
  `available` + `id.capitalize()` + `s` (`availableAudiooptimizers`), and a wrong name
  broke NVDA's whole settings window in 1.2.0 and 1.3.0. On the natural voices
  page each shortcut letter is used once, C and A being NVDA's.
- `tests/checkNatural.py` installs voices into a scratch folder, speaks each
kind and compares levels with eSpeak. Download timings, the runs inside a real
NVDA and what they found are in [docs/nvda-addon.md](docs/nvda-addon.md): use 4
threads, and check `stopped()` before every feed.

## Source Layout

```
android/
├── src/com/animeshahilya/espeakng/   # Java: 6 root classes + text/ tts/ piper/ ui/ util/ (see Key Classes)
│   └── ui/preference/                # Custom preference widgets (13 classes)
├── test/                             # Host JVM unit tests (64 classes)
│   ├── src/                          # Same subpackages as the sources
│   └── resources/                    # Fixtures (TSV cases, Devanagari corpus)
├── eSpeakTests/                      # On-device instrumentation tests (44 classes, ~230 tests)
│   ├── src/                          # Root package plus test/ subpackage
│   └── res/                          # Test resources
├── jni/
│   ├── CMakeLists.txt                # Native build (links espeak-ng + JNI, builds libsonic)
│   ├── jni/eSpeakService.c           # JNI bridge (20 native methods)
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

`./gradlew testDebugUnitTest` - 64 classes (~550 tests in total) in `test/src/`, mirroring the source subpackages:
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

`./gradlew connectedAndroidTest` - 44 classes, ~230 tests, in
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
