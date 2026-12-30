# NVDA add-on: measurements and history

The rules that hold now are in [CLAUDE.md](../CLAUDE.md), "NVDA add-on".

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
  10-20 ms, 8 (with the LP E-cores) was 1.5x slower. Since 2026-12-29 4 is the most
  everywhere (it was 6 from 12 logical processors up): Kokoro 13.0x real time against 13.9,
  for 0.31 s of processor time per second of speech against 0.42.
- Load of the natural voices (2026-12-29, a report of gibberish after long use and a Galaxy Book 4's
  fan at full speed with Kokoro Heart; Core Ultra 7 258V, watts from Windows' "Energy Meter" counter).
  Reading a page at 2.5x costs little: 0.5 of a core, 2-3 W over idle. Moving down line by line twice a
  second, each line started and cut off, does not: Kokoro 3.7 cores and 23 W, Kitten Vincent 2.8 and 17,
  Kale Earl 1.0 and 8. Nothing runs once speech ends. Tried for less, no gain: Windows' efficiency mode for
  what is rendered ahead (1.47 J per second of speech against 1.53), no spinning (1.47), 2 threads
  (2.04 J, and first sound 461 ms against 366). Kokoro itself is the cost.
- The gibberish: eSpeak starts a text afresh in `espeak_Synth` only. `piper_phonemize` read on from where the
  last eSpeak speech was stopped, so after a long text cut off inside `<say-as interpret-as="characters">`
  a natural voice spelled everything until eSpeak next spoke; other stops left one stray letter, and
  after any SSML "<...>" in plain text was dropped as a tag. It calls `InitText` now
  (`test_natural_voice_reads_afresh_after_espeak_was_stopped`; 50,000 texts and 20 minutes of Kokoro without
  a stopped eSpeak never drifted). A second user's video (Kokoro Heart, 2026-12-29) shows it: after typing,
  whole dialogs are spelled until eSpeak reads a typed letter. One typed letter is enough, as NVDA leaves its
  character mode open there: typing and moving at random in a hidden NVDA, 85 of 199 texts were wrong with the
  published 1.5.0, none of 210 with the fixed DLL.
- The next text ahead (2026-12-29). NVDA hands over an utterance only when the one before has been heard to its
  end, so a natural voice was silent for its whole start between two lines. `pre_speechQueued` tells the driver
  what waits; `Engine.prepare` renders its first chunk on the render thread while the last chunk before it plays,
  as late as the voice's measured `pace` allows (`_Ahead`), so moving line by line does not pay for it. Outside NVDA
  at 2x, between texts: Kokoro 728-813 -> 15-40 ms, Kitten Vincent 468-1105 -> 16-19. In a hidden NVDA with a player
  that takes real time, Kokoro: Say all 397-537 -> 217-230 ms, of which 189 are the pause after a sentence (now fed
  at the sentence's end when more waits: NVDA cuts silence from the start of an utterance); line by line at 2 lines
  a second 2.8 -> 2.6 cores.
- "Keep single letters on eSpeak" off did nothing for typed and spelled letters: they come in NVDA's character mode,
  which always went to eSpeak. A lone mark still does, as natural voices have no sound for it.
- Voice check (2026-12-04): `tests/checkNatural.py` installs voices into a scratch folder, speaks each
kind and compares levels with eSpeak; 2026-12-04 all 10 kinds/languages
tested were transcribed correctly (Parakeet/Omnilingual), renders 5-60x real
time on the PC. The driver was also run on NVDA 2026.3.2's own
`espeak.py`/`_espeak.py` with stub NVDA modules (mixed parts, indexes, one
done, cancel), not yet inside a real NVDA.
- Review of 2026-12-24 (Core Ultra 7 258V). Found by reading, each reproduced and
  now tested: voices never updated; a failed download again deleted the working
  voice; a loaded voice waited for another one's load (651 ms, now 49); the
  settings page waited for a whole download (`language_codes` took its lock);
  the treble cut and gain started anew in every streamed piece; MCI closes a device
  only for the thread that opened it (error 263 from a `threading.Timer`).
  Stress: two runs of 40 s of random speech, stops, deletes, updates and settings
  on the real engine, no error and nothing left open. Inside NVDA 2026.3.3: phrase 37 ms,
  repeat 4 ms, sentence 53 ms, main thread held 1 ms at most.
- ONNX Runtime options measured then, no gain in any: no arena shrinkage (same
  speed, 170-200 MB more memory), memory pattern, denormals as zero, spinning between
  runs, 3 threads (slower). Over 95% of a phrase's time is the model itself.
  A Kitten voice takes 0.5 s to load because its folded copy is not kept on disk (67 MB).
  Tiny-voca under 12 MB is unpacked at load too since 2026-12-28 (`Voice.unpacks_below`): its INT8 weights were
  unpacked on every run. PC, a word / a sentence: F2 19 / 62 -> 16 / 48 ms, Assistant M 21 / 66 -> 18 / 52, German
  15 / 46 -> 13.5 / 45, for 15 MB more memory and a load of 0.3 s, not 0.15. The big ones too, from 8 GB of memory
  up or by choice (`quickBigVoices`, `Engine.unpack_large`): Hindi 62 / 199 -> 42 / 141 (+80 MB, once for all nine
  languages), Tiny Vanya 76 / 236 -> 58 / 180 (+100 MB). On the phone it brought nothing
  (natural-voices.md), so the app runs them packed.

- "The neural voices never work" (a user, 2026-12-25). ONNX Runtime is linked to
  `msvcp140_1.dll`, which NVDA does not ship and a Windows without the Visual C++
  Redistributable lacks: every load failed (error 126), eSpeak read, and only the
  log said so. Reproduced with a copy of the DLL that asks for a file that is not
  there. `buildEngine.py` now puts Microsoft's copy in `x64/`, and
  `natural._load_cpp_library` loads it when Windows has none; a loaded DLL is found by
  its name. `_noteFailure` has NVDA say a voice's first failure (through
  `queueHandler`: a voice can fail before NVDA has its wx.App).
- The natural voices page is added by `globalPlugins/espeakAdvanced.py`, whatever the
  synthesizer (2026-12-25); the driver used to add it, so nobody found it before
  choosing the synthesizer. Without the driver the page is one line of text, and
  `onPanelActivated` builds it again when the synthesizer changed meanwhile.

## How it is built and works

Moved out of CLAUDE.md.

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

`readKanji` (a driver setting) and the Mixed-language options' European phrases
(`detectLatin`) are the app's settings of the same names, both off by default
(2026-12-24). `naturalLanguageData.py` and `naturalRuns.py` are the app's
`LanguageRuns` and `LatinLanguageDetector`; the app's `language_runs.tsv` tests both.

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
  preserving `extra_files` and generating `sample_url`; 270 voices in 67 languages;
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
  `PiperCatalog.CatalogVoice.sampleUrl`, cached in `samples/`) played by Windows MCI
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
  fallback holds eSpeak's done; a failed voice rests 60 s. A setting
  never cancels speech (2026-12-28): NVDA waits for the end of what it asked for, and
  stayed silent until the next key. NVDA's `_execWhenDone` applies it between two
  utterances, on the speech thread, which reloading the dictionaries needs too. Lone characters
  (`_isLoneCharacter`: an Indic syllable with vowel signs/virama counts as
  one) stay with eSpeak.
- Stability round (2026-12-28), all of it found in a real NVDA:
  - Paths are UTF-8 in the engine (`fopen` in `common.h` is `OpenUtf8Path` on Windows,
    `GetFileLength`, `GetVoices`; `N_PATH_BUF` 1024 there). The C library read them in the
    system's code page, so below `C:\Users\José` the synthesizer did not load at all.
    `runInNvda.py` now always uses such a folder.
  - No sound device: NVDA's player raises `OSError` from feed, idle, stop and pause, and
    forgets the indexes of what it could not play. `_Player` lets speech go on unheard and
    reports those indexes at the end (`_due`), or NVDA waits for them for ever.
    Feed natural audio through `_Player.play`, never `_player.real`.
  - Another sound device (2026-12-30, NVDA issue 21374): `WasapiPlayer::open(true)` drops its
    pointers to the old stream without releasing it, and on some sound drivers headphones that come back
    then refuse every new stream, for all programs. `engine/outputDevice.c` counts the
    changes that matter to the player (default or chosen device); at each, `_Player`'s own thread
    stops NVDA's player before its feed() reopens it (it waits up to 200 ms for room) and drops
    it, and the next audio makes a new one. NVDA's keep-awake silence is restarted for the
    same reason, through `WavePlayer._silenceDevice`. `nv_output_changed()` acts a change in
    tests. Not covered: NVDA's own beeps and sounds, and never tried with real headphones.
    Once NVDA itself releases the stream, this can go.
  - The optimized copy of a model is written as `.part`, then renamed; when it cannot be
    written, the model is opened without one. Settings that cannot be saved still apply.
  - Deleting voices closes them on the worker thread (`Engine.unload_and_wait`), as one
    may be loading or speaking at that moment; the choices come back if it fails.
  - Checked, no fault found: settings opened and closed 58 times on changing pages,
    91 synthesizer changes while speaking or loading, NVDA ending while a voice loads,
    speaks or plays a sample, 75 s of random keys (879 steps). Handles, threads and memory
    stay level. Changing the synthesizer in mid-speech without a key press can leave NVDA
    waiting, with its own eSpeak too.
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
  counts (`270` voices / `67` languages), `extra_files` byte sizes, download
  cancellation cleanup, `nv_treble_cut`, and `espeakOPTIONS` bit 1 (`Better pronunciation`,
  21 languages in `dictsource/better/` since 2026-12-30 (Russian is only a word list, `ru-yo.bin`: е typed for ё, `RestoreYo` in dictionary.c) - keep the count in `setting_better_pronunciation_summary` right - verified by `android/tools/update_better_dicts.py --check`,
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
NVDA and what they found are in [docs/nvda-addon.md](#nvda-add-on-measurements-and-history): use 4
threads, and check `stopped()` before every feed.
