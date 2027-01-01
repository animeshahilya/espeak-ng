# Natural voices: design notes and measurements

Moved out of [CLAUDE.md](../CLAUDE.md), which keeps the rules in short. Read
the entry for the part you are changing: each says why it is as it is, what
was measured, and what was tried and dropped. Paths are relative to
`android/`; "see above" and "see below" may point into CLAUDE.md.

## Natural voices (Piper)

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
  GEMM-bound; on for the unpacked kinds since 2026-12-25, see Kokoro), `session.dynamic_block_base` (0-10% slower) and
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
- **Settings closed is not low memory** (2026-12-22): `TRIM_MEMORY_UI_HIDDEN`
  used to unload every voice but the newest, so after leaving the settings
  other languages went to eSpeak until they loaded again.
- **Kannada r** (2026-12-22): eSpeak here writes ರ as ɾ; rhasspy's
  `kn_IN-google-medium` (not in our list, people import it) learned ɹ and never
  heard ɾ, 4% of all its sounds. The `kn` rule puts ɹ back: IndicConformer,
  18 texts, 12.1 -> 1.7% (speakers 1 and 20: 1.9, 0.9). The Google te/ta/gu voices
  heard almost no commas; Telugu's comma pause is 80 ms against Kannada's 100.
- **Sentences without a space** (2026-12-22, Telugu tester): eSpeak ends a
  sentence only before a space, so "వెళ్ళాను.తర్వాత" ran on with no pause.
  `IndianText.separateIndicSentences` puts the space back for Indian
  scripts (natural voices, and Indian languages on eSpeak); one-syllable words
  before the stop are initials or abbreviations and stay.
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
  fits).
  **Natural voices only** (`piper_natural_only`, 2026-12-22, user; advanced, off
  by default) turns eSpeak off wherever a natural voice can read: letters,
  capitals, "eSpeak only" apps and cards, and words of a language with no natural
  voice (the voice around them reads them, `RunPlan.withoutEspeak`). The request
  then starts the load itself and waits up to 5 s. It works only while the phone's
  own language has a usable natural voice (`PiperVoiceStore.naturalOnly`, checked
  on every request, so a deleted or suspended voice brings eSpeak back); the row is
  locked otherwise. eSpeak still reads SSML, whole texts in a language with no
  natural voice, what a letter-reading (SYSPIN/Rasa) voice cannot, and anything a
  natural voice fails on. The add-on has it in the Voice engines dialog
  (`naturalOnly`), tied to the synthesizer's language. Voices kept loaded (LRU)
  follow `PiperDevice`'s tier: 3 on flagships (Media Performance Class or
  7+ GB), 2 mid-range, 1 on low-RAM phones; `onTrimMemory` keeps only the
  current one. A failed load is not retried for 60 s. Loads (including the
  settings screen's test) all run on the one loader thread.
- **Kitten's fold needs ONNX format** (2026-12-23): ONNX Runtime skips every
  optimization, silently, for a model in ORT format, so `disable_quant_qdq` on
  the compact `.ort` copy did nothing from 2.17 on: phrase / sentence first
  audio 85/190 -> 155/285 ms on the Pixel 11 Pro. `ModelFiles.makeFoldable`
  now re-saves that copy in ONNX format, in place and with no download (17 MB;
  load ~0.3 s longer on the PC). The add-on opens the downloaded model itself
  and keeps no copy. Guards: `KittenFoldDeviceTest`, and before every release
  `voice-eval/engine_bench.py LABEL check`, which fails on a slower engine.
  Tried on the PC and left out, no gain: `session.dynamic_block_base` = 4,
  `session.set_denormal_as_zero`, `session.intra_op.allow_spinning` = 0.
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
  (`PiperCatalog.mayBeSlow`). Samsung declares no media performance class,
  even on the Galaxy S25 Ultra (8 Elite, 12 GB), so every heavy Enhanced
  voice there said "may pause" (screen check, 2026-11-19);
  `PiperDevice.effectiveClass` counts an undeclared
  `PiperDevice.FLAGSHIP_CHIPS` chip as class 33, so they no longer do.
  **One "recommended" per language** (2026-11-29, user's plan): the best
  graded voice (first in `kept_voices.json`, whose order is the ranking -
  `parseKept` keeps it) that is not slow on this phone says "<quality>,
  recommended" (`PiperCatalog.recommended`, `PiperSettings.recommendedKey`);
  if it is slow, the next graded one; ungraded languages recommend none.
  Enhanced voices no longer say "recommended for this phone" themselves.
  **Voice engines** (2026-12-22, user: a better graded voice gets the
  recommended spot, nothing is removed, engines can be switched off to keep the
  lists short): Natural voices -> Voice engines, a `SwitchSetPreference` over
  `piper_engine_<engine>` (`PiperCatalog.ENGINES`, all on by default).
  `PiperCatalog.engine` tells a voice's engine from its key and model path;
  the add-on's `naturalStore.engine` must match. Off only leaves the voice out
  of the download lists: a downloaded one stays listed and keeps speaking, every
  language stays listed, "Show N more voices" brings the rest back for that
  visit, and "recommended" goes to the best graded voice of the engines that are
  on. Kept voices are listed in their graded order, not by name. A new engine
  needs an entry in `ENGINES`, `arrays.xml`, the message text (Hindi too) and the
  add-on. English order from one run of 80 labels and sentences
  (character errors): tiny-voca 2.7 / 3.2%, Kitten Vincent 4.0, HFC 5.6, Amy
  5.8. Pocket was not in that run, so it keeps its place among the Kitten voices.
  Tamil (Rasa male 1.9% vs female 4.5%) and Kannada (Chetan 1.9 vs Spoorthi
  2.4) were reordered by that day's IndicConformer grading
  (scratch/voice-eval refresh/ninada.json).
  **Short voice lists** (2026-12-28, user: "show top 5 and put the rest in show more"): a language's page opens with
  `PiperCatalog.shortList` - the five best graded voices that keep up here, one of them from the phone's country, plus
  any that is downloading; the others the user has are on the Downloaded voices page - and a "Show N more voices" row; the rest then follow under their country headings and
  focus lands on the first new one. Not when it would hide only one or two. `piper_short_lists`, on by default. The
  add-on: a button after the list (`naturalStore.short_list`), its switch in the Voice engines dialog. The add-on
  also keeps every downloaded voice in the short list, as that list is its only place to choose one, and knows no slow voices.
- **No NNAPI** (removed 2026-10-08 with its opt-in switch, user's call):
  on a Pixel 8 it took ~10 of ~2700 VITS nodes, ran them on Android's
  reference CPU driver (15% slower) and failed the run for the unoptimized
  graph. The QNN route that replaced it went too (see "No NPU").
- **Stop.** `onStop()` -> `PiperEngine.stop()` -> ORT `RunOptions.setTerminate`,
  plus the chunk loop checks between chunks.
- **Customization.** `piper_style` (Steady/Natural/Lively) multiplies the
  voice's own `noise_scale`/`noise_w` (0.5/0.5, 1/1, 1.3/1.25; measured on
  a Pixel 8 with Priyamvada: mean utterance length 112.6k/117.3k/120.6k
  bytes). tiny-voca (2026-12-28, after what its other apps offer) moves its `pitch_range` to 0.6 or 1.4
  instead: the melody's spread goes from 4.1 to 2.5 or 5.9 semitones (Assistant M), likewise in every
  hosted model, with the same pitch, length and reading errors (en, es, ru at 0.5-1.5). Tone languages
  keep 1, and pocket-voices' Korean and Chinese graphs do not read the input. Its `pitch_shift` read no better than libsonic at 0.8, 1.25 and 1.41, so pitch stays libsonic's. Per voice, under Downloaded voices: `piper_speed_<key>` overrides
  `piper_speed`, and `piper_speaker_<key>` picks the speaker of multi-speaker
  voices (names from `speaker_id_map`; the pref was read but had no UI
  before). Test voice uses all of these.
- **Fuller voice sound** (`piper_fuller_sound`, 2026-12-26, user; on by
  default). `VoiceTone` (the add-on's `nv_voice_tone`): five gentle filters
  per voice, half way to the average tone of human speech (Byrne 1994), at
  most 4 dB each, then soft sounds up to 4 dB nearer to loud ones. The
  numbers are `assets/piper/voice_tone.json` ({low shelf 180 Hz, peaks 600,
  1500 and 3500 Hz, high shelf 6500 Hz, loudness correction} in dB), made by
  scratch/voice-eval `tone_table.py`: run it for a new voice. A voice with no
  entry, or another speaker than the default, keeps its own sound. Runs after
  the trims, which go by the voice's own sound (a lifted breath would pass for
  speech), and before the limiter. Six voices read by speech recognition: error
  3.7% with it, 3.8% without.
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
  scripts a "character" is an akshara (`IndianText.isSingleIndicCluster`:
  a letter with its vowel signs, nukta, and virama-joined consonants), as
  TalkBack types, deletes and moves over them; counted as code points,
  कि/क्ष/क्/ड़ reached the natural voices, which garble a lone syllable
  (user report, 2026-10-08). A lone letter run inside a mixed request
  (TalkBack's "क्ष, deleted" with an English UI) stays with eSpeak too
  (`RunPlan.isLoneLetter`) - but not a word of one syllable in a sentence
  ("है" in "Meeting है", `isWordOfOneSyllable`; tester report, 2026-12-22) - and a half letter is named ("क हलन्त") where
  eSpeak alone said a 0.07 s click. Verified on a Pixel 8 by logging the
  route each request took. Capitals (2026-12-11, user report): eSpeak's
  Capitals parameter lives in its wavegen, so a capital read by a natural
  voice (characters pref off) got no pitch raise/beep/"capital". For a
  single capital letter `TtsService` now applies it itself: pitch modes
  shift the natural pitch by eSpeak's raise (3 = 20 points) in 1/100 octaves, beep mode writes the switch-cue
  tone first, say mode prefixes "capital " once the voice is loaded
  on an English natural voice; on any other language's natural voice the
  lone capital goes to eSpeak (`TtsService.prefersEspeak`), which says "capital"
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
  Priyamvada 35 -> 18 MB, Hetal 93 -> 49, Kareem 137 -> 74). Every
  downloaded model moves into the shared store, so until 2026-12-26 only
  its link went and the store kept the original (S25 Ultra: 21 voices,
  468 MB); `dropSharedOriginal` now deletes it there, first linking voices
  not used yet to the optimized copy. Pocket keeps its original. `source` (the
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
  `SharedModels.dedupOnLoader` folds older duplicate copies on install and on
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
  `PiperCatalog.keptFirst` lists them first in their language; since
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
  `PiperCatalog.CatalogVoice.sampleUrl()` / `nvda-addon/buildEngine.py` map pinned
  `rhasspy/piper-voices` entries to `rhasspy.github.io/piper-samples`.
  Since 2026-12-23 these six and `ku_TR-kurmanci-medium` ship from `int8-v8`: 63-77 MB -> 17-27 MB
  (ta, gu and af with `build_small.py --half-text`), same configs, log-mel 0.58-1.09 dB from the originals.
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
  (`Tashkeel`, Barq in `src/barq`, since 2026-12-22; before that
  piper-phonemize's libtashkeel). Whisper character errors plain / old / Barq:
  Kareem 19.6 / 12.3 / 8.4%, ClArTTS 22.3 / 13.4 / 10.1%; on a PC 0.1 ms a
  sentence instead of 219. Text the writer already vowelled (a mark on at least
  every second letter) is left alone; clause spans are mapped back
  (`PiperPhonemes.remap`) so word ranges stay on the caller's text. Its 5 MB
  model (pinned commit, MD5-checked) is fetched beside the voice by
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
  `ModelInputs` passes as `sid`, so the shared file downloads once
  per voice). Hosted on animeshahilya/sherpa-onnx-respin-syspin releases
  (`PiperCatalog.RESPIN_SYSPIN_RELEASES`, the one non-Hugging-Face
  `base_url` allowed; paths carry the tag, MD5s pin the bytes); configs
  and catalog entries come from that repo's `build_piper_configs.py`.
  `_`/`^`/`$` map to the model's blank, which reproduces its add_blank
  training input (one extra blank at each end). Text voices tokenize as
  NFC letters lower-cased, decomposing only letters the voice lacks
  (`PiperPhonemes.textTokens`): plain NFD split Bengali/Tamil vowel signs
  the voices were trained on composed. Digits become words in the voice's
  language (`PiperEngine.numberWords`), a decimal point included ("3.14" is
  "तीन दशमलव एक चार"; "1.2.3" keeps its dots): Indian languages through CLDR's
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
  text processing (`LanguageTags.languageTag`). They must be added in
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
  build_tinyvoca.py's `tokenize` mirrors it. `ModelInputs.TINY_VOCA` splits
  them into `tokens`/`stress` and feeds `voice` = the config's
  `default_speaker_id` and `speed` = 1/length scale (pitch stays libsonic's).
  Its vocabulary is the config's `phoneme_id_map` (`_ ^ $` = pad/start/end),
  so warm-up and lead-in code work unchanged. Durations are int64 frames of
  256 samples (`Tensors.floats` reads them). `TinyVocaTest` pins the ids to the PC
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
  (`PiperCatalog.ONLY_KEPT`, user: "for Urdu just keep the tiny voca");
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
  **Kartoffel** (German, 2026-12-29, keys `de_DE-tiny_voca_m2`/`f2`/`m3-medium`, release `community-v3`):
  SebastianBodza/Kartoffel-TinyVoca-Piko (CC BY 4.0, 74 voices, synthetic training speech), its own
  network, so `build_kartoffel.py` exports the maker's program as one graph with tiny-voca's inputs (same noise in: 68-104 dB
  of the maker's; INT8, 2.3 MB for three voices). In the graph: 4 frames of silence at each end, a 20 ms fade in over the
  first frame's click, the maker's 10 ms fade out. Neutral style only. Wrong characters in 100, app's engine, 12 lists, one
  run: m12 (M2) 6.6, f02 (F2) 7.5, s10 (M3) 6.5, m16 7.5, f16 8.6, Kitten Mia 10.0; INT8 as good as full size (7.5/7.4,
  7.5/7.7). S25: first sound 30-60 ms, a sentence 60-100, 15-50 times real time.
  **TinyVocaAndroid v1.7.0 scan & ASR grading** (2026-12-30/31, releases `community-v4`, `community-v5`):
  44 clean-license, eSpeak-compatible voices were converted to slim-ORT INT8 (5.6-19.8 MB each,
  `fast_tinyvoca` + `small_tinyvoca`, `short_pause` 4/4, `ReduceMin` rewritten as `Neg(ReduceMax(Neg(x)))`,
  `ScatterElements` and `AveragePool` rewritten exactly; seeded diff `0.0e+00`, all pass `check_ops`),
  then graded apples-to-apples via `espeak-ng.dll` (`build-nvda/data`) + `natural.py` (`TinyVocaVoice.ids`,
  including `reader: "kazakh"`) with `asr_light` (Parakeet for EN/RU/PL/NL/ES, Omnilingual for FI/TR/UZ/KK)
  against each language's current baselines on `voice-eval/corpus/<lang>.json`:
  - **28 kept** (26 `community-v4` + 2 `community-v5`), ranked into `kept_voices.json` and measured in `voice_tone.json`:
    - **English** (5): `fiato_m` (1.9%, #2 EN behind `assistant_m` 1.7% / `ada` 1.8%), `adam_hd` (2.4%, 19.3 MB Vocos),
      `fiato_f` (2.6%), `parlando_m1` (2.8%), `parlando_f2` (2.9%). Dropped: `sarah` (3.8%), `mx1` (4.3%),
      `parlando_f1` (4.5%), `heart` (4.6%), `jessica_hd` (5.9%), `fenrir` (6.4%), `lj` (6.4%).
    - **Russian** (1): `elena_soboleva` (4.7%, #1 open-license RU vs `tiny_voca_f` 5.2%, `irina` 5.6%, `natasha` 5.7%;
      raw audio runs hot at -9.6 dB, tamed by `voice_tone.json` loudness -1.7 dB / EQ).
    - **Polish** (7, first tiny-voca voices): `gosia` (6.6%, new #1 PL vs `mc_speech` 7.4%, `gosia-medium` 8.4%),
      `celina` (7.0%), `ewa` (7.2%), `fela` (7.3%), `mc` (7.4%), `iza` (7.6%), `agata` (7.7%). Dropped:
      `daria` (8.1%), `bogna` (8.2%), `jola` (8.8%), `zosia` (9.2%), `poziomka` (9.3%).
    - **Dutch** (2, first tiny-voca voices): `f` (11.2%, 30.8x, tied #1 with `pim` 11.2% at 3.5x speed), `m` (12.7%).
    - **Finnish** (1, first tiny-voca voice): `m` (15.5% vs `harri` 15.0%, promoted to `kept_voices.json`),
      `f` (19.1%) taken out 2027-01-01 by the user: almost no voice pitch (14 in 100 frames voiced), the maker's own
      file too. Recognition scores do not show this; `librosa.pyin` does.
    - **Spanish** (6): `mv_f2` (3.0%), `mv_f1` (3.1%), `mv_m1` (3.4%), `mv_m2` (3.6%), `es_MX-mx1` (3.7% vs
      `claude-high` 6.2%), `es_US-latam_f` (3.7%). All beat `sharvard` (5.9%) and `claude-high` (6.2%).
    - **Uzbek** (4): `lumo_bekzod` (9.3%, new #1 UZ vs old `bekzod` 11.4%, `nilufar`/`cv30fd02` 14.1%),
      `lumo_jasur` (12.1%), `lumo_nilufar` (12.2%), `lumo_madina` (12.9%). Dropped: `navoiy_m` (37.6%, broken).
    - **Kazakh** (1): `raya_hd` (9.8%, 19.5 MB Vocos, `reader: "kazakh"`, #2 behind `tiny_voca_f` 8.8%, ahead of
      `issai-high` 10.3%). Dropped: `iseke_hd` (13.9%).
    - **Turkish** (0): dropped `zerre_a` (18.1%) and `zerre_b` (18.1%) vs `clarvia_m` (10.8%) / `clarvia_f` (11.1%).
  - Skipped during scan: custom-G2P-helper packages (`ja-yomi`, `ar-diacritizer`, `de-g2p`, `fa-g2p`, `be-g2p`,
    `he-g2p`, `arz-g2p`, `da-g2p`, `sr-accents`), non-eSpeak letter models (`pt-broca`, `pt-voco`, `es-alpa`), and
    NC/no-license/restricted packages (`small_tts`, `en-phoebe`, `en-phoebe-hd1..5`, `be-advanced`, `ku-badini`,
    `pl-glosy` v1, `en-little`, `ar-jata`, `ru-voca`).
  **TinyVocaAndroid round 2 (`community-v6`, 2026-12-31, `builders/build_community6.py`)**:
  Remaining 16 compatible single-model clean-license packages graded against baselines (Parakeet, Omnilingual,
  IndicConformer-CTC). **16 winners across 8 slim-ORT INT8 models kept (42.2 MB total, `diff=0.0e+00`, all pass
  `check_ops`, all measured in `voice_tone.json` with 0 peaks > 1)**:
  - **English** (7): `en-micro` (`3.4 MB`, Apache-2.0): `micro_story_m` (2.1%), `micro_story_f` (2.3%, 46.7x),
    `micro_news_m` (2.4%, 31.0x), `micro_assistant_f` (2.9%), `micro_assistant_m` (3.0%); `en-hd48` (`8.2 MB`,
    48 kHz, Apache-2.0): `hd48_m2` (2.5%), `hd48_f2` (3.2%). Dropped: `micro nf2` (4.1%), `en-sobbie` (9.7-10.3%),
    `en-hansda` (11.2%).
  - **Spanish** (2): `es-latam` (`5.6 MB`, Apache-2.0): `latam_m2` (2.6%, new #1 ES), `latam_f2` (3.3%).
    Dropped GPL `ae-F1` (10.4%) / `ae-M1` (6.5%).
  - **Bengali** (2): `bn-swara` (`5.6 MB`, Apache-2.0): `swara_m` (3.5%, 12.9x, new #1 BN), `swara_f` (3.9%,
    13.3x) vs `anirban` (4.6%, 2.2x).
  - **Sinhala** (2): `si-tinyvoca` (`5.6 MB`, GPL-3.0): `f` (26.0%, sentences 8.0%, 19.0x, new #1 SI), `m`
    (44.2%, sentences 15.5%) vs `google` (52.6%, sentences 44.2%) / `dilu` (57.3%).
  - **Gujarati** (2): `gu-voca` (`5.6 MB`, CC BY-SA 4.0, fixed palatal/aspiration map): `yash` (9.2%, new #1 GU)
    vs `nita` (10.0%) / `google` (10.2%); `gu-hansda` (`4.6 MB`, Apache-2.0): `jahnavi` (10.6%, 8.6x).
  - **Malayalam** (1): `ml-hansda` (`4.6 MB`, Apache-2.0): `jahnavi` (5.8%, 11.4x, female) vs `arjun` (5.1%).
  - Dropped: `nl-tinyvoca` (15.8% vs 11.1%), `pt-semfence` (9.2-9.8% vs 2.5-4.7%), `hi-tinyvoca`/`hi-voca10m`
    (13.8% fixed vs `priyamvada` 9.0% / `rohan` 9.2%), `hi-hansda` (24.7%), `ml-tui` (`F2` 10.4%, `M2` 98.6%).
  - Skipped incompatible architectures/frontends: `en-aula-emma`, `en-aula-george`, `es-aula`, `pt-aula` (custom
    3-input), `sa-alpa` (SLP1 + `weight`), `bn-shobdo` (ASCII schema), `te-tinyvoca` (no `<bos>/<eos>`),
    `it-lorenzo-chiara` (8 inputs), `uz-gapiring` (Latin letters).
  **Japanese `chibi-yomi` on-demand frontend (`community-v7`, 2026-12-31, `builders/build_community7.py`)**:
  Evaluated all 78 Japanese packages in `TinyVocaAndroid` (`ja-pocket`, `chibi`/`koto`/`jvnv`) using the real
  `simulacra-inc/chibi-yomi` ONNX frontend (`reading.onnx` + `accent.onnx` + `yomi.json`, Apache-2.0). To avoid
  APK bloat, the frontend is downloaded on demand as shared `extra_files` / `tiny_voca.files` (**10.3 MB** total
  slim-ORT INT8: `reading.onnx` 7.8 MB, `accent.onnx` 2.4 MB, `yomi.json` 62 KB; smaller than `japanese.dic`
  13.8 MB). Dequantized `reading.onnx`'s `Gather -> MatMulInteger` embedding and stripped trailing `ArgMax`
  outputs so both models pass `check_ops` (`reading.onnx`: `kana_acc=1.000, mem_corr=0.9999`; `accent.onnx`:
  `accs=[1.0, 1.0, 1.0]`). Kept only the top 2 voices beating shipped `gachimoto` (`f` 38.1%, `m` 40.8%;
  articles 27.9–28.5%), leaving `gachimoto` beside them for speed (6–8x faster):
  - `ja_JP-tiny_voca_professor-medium` (`ja-professor.onnx`, 5.6 MB, Apache-2.0, male): **36.6%** CER
    (articles 24.4%, `diff=0.0e+00`, 17.3x).
  - `ja_JP-tiny_voca_sae-medium` (`ja-uchinoko.onnx`, 5.6 MB, Apache-2.0, female): **36.9%** CER
    (articles 23.3%, `diff=0.0e+00`, 11.8x).
  - Both emit `TinyTonal.readIds` / `natural.read_ids` format (`none=0`, pitch 0..3 as `A..D`, moraic `N`
    aliased to lowercase `"ɴ"` so `readIds` never confuses it with a pitch marker, `","` and `"."` mapped to
    `ids["_"]`). Both measured in `voice_tone.json` (`0` peaks > 1, distance `4.81 -> 4.01`).
  - Dropped: `ja-uchinoko:kai` (38.0%), `ja-koto-m01` (38.5%), `ja-professor-f` (38.7%), `ja-koto-f01` (38.9%),
    `ja-chibi:yamato` (39.0%), `ja-oneesan` (39.1%), `ja-chibi:mio` (43.3%), `ja-jvnv-*` (92.9–99.6%,
    incompatible `ja_ms`), `ja-pocket` (92.3–98.7%).
  **TinyVocaAndroid v1.8.0, the best of what was new (`community-v8`, 2027-01-01, `builders/build_community8.py`)**:
  the friend behind it allows all of its voices; only those that beat ours, or open a language, were taken. Wrong
  characters in 100, scratchpad `grade.py`, our voices in the same run:
  - **English** `tiny_voca_pico_f` (2.8 MB, Apache-2.0): 2.4, beside Assistant M 1.5, Micro story M 1.8, F2 3.4.
    Dropped: pico M2 3.8, pico 2 (4.6 / 3.0), pico 3 (4.0 / 3.1), k2-3481 3.4, narrator 2.8 (non-commercial).
  - **Belarusian** `tiny_voca_m` (ZYHAMONT) and `tiny_voca_f` (BELKORPUS, the only woman), MIT, one 5.6 MB model of seven
    voices: 2.4 and 3.0 on sentences through the add-on's engine. The judge writes lone words in other alphabets, so the
    word lists say nothing. Its symbols are eSpeak's Belarusian but for a small `replace`. **Stress**: eSpeak is right for
    62 of 139 words of two syllables or more in running text, with `WordStress` for 138: a word list in the config
    (`tiny_voca.word_stress`), else `be_stress.onnx` (StressML, LGPL-3.0, 4.8 MB, 94 in 100 of random dictionary
    words), a companion file. It takes a word at its own length since `community-v9` (the one in `community-v8` filled
    every word up to 48 letters): a word of 9 letters 4.6 -> 1.4 ms on the PC, the same places. Spoken and written words are matched by their number of vowels; a number or a foreign
    word may be any number of spoken ones.
  - **Hebrew** `tiny_voca_m` (AH, Apache-2.0, 5.6 MB) with `reader: "renikud"`: `HebrewReader` runs `renikud.onnx` (CC BY
    4.0, 19.8 MB), which gives each letter its consonant, vowel and stress; numbers from CLDR (`data/numbers/he.txt`).
    9.5 on sentences, the same as with TinyVoca's own reader (20.6 and 20.5 over all lists).
  - **German** `tiny_voca_m4` (s04 of Kartoffel Nano 0.3.4, CC BY 4.0, 7.8 MB): 5.3, ours 7.9-9.3. The gain is in lone
    words, which a screen reader says most: 13-17 in three runs, ours 25-31. Of its 74 voices, all screened, the
    next best (m22, s09) stay at 21-22. Its acoustic model and vocoder became one graph (`build_nano`; 120 dB from
    the maker's two with the noise off), with Piko's reading of eSpeak's German.
  - **These readers open with the voice** (`PiperModel.openReader`), not at the first sentence, which waited for them;
    voices that link to one file share one (`ReaderModel.use`, `close`). Text without a mark for 200 letters is read in
    pieces, each with its own place in the text. `ReaderVoicesDeviceTest` tries hard texts, quick moves and voices
    dropped while they speak: `-e voices KEY,KEY`.
  - On the S25 Ultra (450 wpm): first sound after 57-138 ms for a sentence; sentences as good as on the PC. The release
    build speaks all five.
  - Companion names must match `[a-z_]+` (`PiperVoiceConfig.putFiles`), or the voice is refused.
  - Not better, not added: Urdu v2 7.6 / 6.6 (ours 6.3 / 6.1), Malayalam Jahnavi 6.1 (ours, the same voice, 6.2), Japanese
    40.8-43.6 (ours 36.4 / 37.0), Chinese
    10.8-19.2 (ours 9.9 / 12.2). Non-commercial: Nepali and English Sakhiya.
  - **Thai**, open: Kangwan reads well (the judge's errors are mostly spelling) and the app has no Thai natural voice,
    but eSpeak's Thai cannot feed it: it needs a syllable reader and a word list (0.7 MB) of its own, in app and add-on.
  **Phoebe & personal catalog** (2026-12-30/31, releases `phoebe-v1`, `personal-v1`):
  - `assets/piper/personal_voices.json` (Android app only, hidden until `piper_show_personal` is turned on,
    never auto-recommended, grouped under a separate heading when expanded, removed from `kept_voices.json`, and
    never synced to the NVDA add-on): `en_US-emma_f2/m2-medium` (4.5%), `ru_RU-emma-medium` (5.7%, `emma-v1`),
    `en_US-phoebe_hd-medium` (3.5%, latest `en-phoebe-hd6`, stitched model+Vocos decoder, `19.3 MB` INT8),
    `ru_RU-phoebe-medium` (5.8%, `5.6 MB` INT8), and `personal-v1`: `en_US-tiny_voca_anastasia` (3.0%),
    `en_US-tiny_voca_john` (2.8%), `ru_RU-tiny_voca_nastya` (4.1%), `ru_RU-tiny_voca_denis` (5.2%). All 6 new
    personal voices have `voice_tone.json` entries. Separate from the app's GPL license.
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
  **Faster graphs** (2026-12-23, release `fast-v1`, sherpa-onnx-respin-syspin
  `build_fast.py`): the tiny-voca family, Paradee and Pocket's flow rewritten to make the same
  sound with less work; voices from before keep their configs in their first release, and installed
  copies update by themselves. tiny-voca (`fast_tinyvoca.py`): the head's Fourier transforms,
  written as convolutions with whole DFT matrices, are folded twice (a full FFT was quicker on
  the PC but its transposes were slow on the phone); masks that are always true are gone; the
  frame-owner search is a running count. Paradee (`fast_engines.py`): the same transforms at
  600 points, and its 64 summed sines per sample are one quotient of sines (the published file had
  2 pi k rounded by fp16; against exact ones the new graph is within 9e-6). Pocket
  (`fast_pocket.py`): shapes and position tables worked out once instead of in each layer (2610 ->
  1091 nodes), the word table looked up packed instead of unpacked whole on every step. Checks,
  noise seeded or off, lengths always equal: tiny-voca within 1.3e-6 (pt 2.2e-2, its fp16-stored
  kernels against exact ones), Vanya, Indic and Pocket bit-identical. Pixel 11 Pro, 4 threads, model
  time at 45 / 180 tokens: English 45.9/207 -> 36.2/154 ms, Spanish 56.9/230 -> 37.0/159, Indic
  125/613 -> 118/533, Vanya 117/544 -> 93/469, Paradee 61.6/208 -> 41.2/122. In the app, medians of
  three rounds (first sound of a sentence / whole paragraph): Paradee 131/493 -> 98/343 ms, Pocket
  69/1668 -> 64/1533 (short phrases 63 -> 54); tiny-voca English, 75/241 -> 70/211.
  Dropped: Kitten (each AdaIN + snake 8 passes instead of 13, one noise mix instead of nine: 13% in
  the model alone but 978 -> 957 ms in the app, not worth 17 MB again; sin^2 as a polynomial was no
  better); Piper and SYSPIN/Rasa, whose time is nearly all convolution (upsampling as Conv + reshape
  gave Amy 5% at 180 tokens and nothing on shorter text); Pocket's decoder (no gain); tiny-voca with
  int8 weights unpacked at load (no gain). `eSpeakTests` `ModelSpeedDeviceTest` compares graphs on a
  phone. For old against new in the app, build one APK per catalog: with the newer catalog the app
  links a side-loaded old voice to the new shared file, so check `shared/` for what was loaded.
  Also in `fast-v1`: rhasspy Natasha (ru, CC BY 4.0, INT8 5.3% vs Irina 6.9/5.6) and the
  retrained Rapunzelina (el, INT8 28.4% vs 42.2 for our old copy).
  **tiny-voca, 2026-12-23** (in `fast-v1`, INT8 weights): every tiny-voca model published by
  then graded through the app's IPA (scratch/voice-eval grade_1223_tv.py; `tv1223_fetch.py` pins
  the commits). Added, round 1/2 where a second corpus was used: fr ymelka v2 F 7.1/9.2, M 8.0/8.4
  vs our F 9.0/10.7 (`tiny_voca_light_*`, 2.5M parameters); tr wite-tech Clarvia F 11.8/10.2, M
  15.9/8.1 vs DFKI 20.3/13.4, our F 23.7/19.9; el ComputationalLinguisticsPlatform M 6.3, F 6.6 vs
  Joy 25.3 (lone words 6.7 vs 78); ur oddadmix F 4.4, M 5.3 vs tiny-urdu 10.3; pt-BR Haple F
  3.3/4.9, M 5.4/6.9 vs Kitten Juliana 3.3/3.5, Larissa 3.3/5.7, Caio 4.4/6.1, Gustavo 5.3/6.6 (F
  second, M last of these). Not better, not added: en enhd, Kenosis (the voices we have), Sobbie; nl
  alex 18.3 vs Pim 12.7; de Fraunhofer best 13.6 vs Kitten Lukas 9.3; fa 23.0 vs Ganji Adabi 21.4;
  ar 7001/7003 11.9, MSA 8.1, Saudi 7.8 vs ours 5.4. Need a front end of their own, which the app
  lacks (graded with it, grade_1223_own.py): zh 18.0 vs Huayan 24.9, sa F 2.3 vs Vedant 4.2, te best
  1.5-8.9 vs Google 2.0; ja and Egyptian (its own eSpeak) not graded. uz: 86% either way, so
  either the voice or the judge fails; undecided. No usable licence: zh mix, ms.
  **Community voices, 2026-12-23** (release `community-v1`, sherpa-onnx-respin-syspin
  `build_community.py`, INT8 weights): it OfficinePixel/vocina v1.0 (Apache-2.0), fa
  cyberali32112/tiny-ava v2 (CC BY 4.0), vi datmt24/pocket-voices v0.2.4 and v0.2.1 (Apache-2.0).
  Italian and Persian read eSpeak's IPA through a `replace` table. Vietnamese needs tones:
  `"tones"` in the `tiny_voca` block switches `TinyVoca.ids` to `TinyTonal.ids` (add-on:
  `tiny_tonal_ids`), which cuts words into syllables and packs tone * 4 + place where stress goes;
  the graph takes them apart again. Against the model's own text rules: 14,857 of 15,104 syllables
  the same; most of the rest is iu/ưu, which eSpeak merges, so natural voices get "ưu" respelled
  "ưo" (`TinyTonal.respell`, `tiny_tonal_text`; eSpeak's own speech keeps NVDA's). Graded as the app reads them
  (scratch/voice-eval grade_community.py), round 1 Wikipedia / round 2 NVDA's user guide and
  TalkBack's strings (corpus_reader.py): it F 3.9/3.1, M 4.8/3.1 vs Serena 7.3/4.8, Kitten Davide
  5.7/6.1; fa Mana 19.4/12.4, Parisa 21.7/18.5 vs Ganji Adabi 21.4/20.9; vi M 31.6/36.2, F
  32.0/36.2, Quynh Anh 33.1/40.1 vs vais1000 44.9/55.7 (lone Vietnamese words are too hard for this
  judge: vais1000 100%; sentences 17-21 vs 26-30). Not better, not added: pl 10.2 vs mc_speech 9.7,
  de 14.0 vs Kitten Lukas 9.6, vi TrucLy.
  **Community voices, 2026-12-26** (release `community-v2`, `builders/build_community2.py`): Chinese and
  Korean (datmt24/pocket-voices), Uzbek (repli-ai/nano-uzbek-tts), Indonesian (kudaliar/tiny-voca-id), all
  tiny-voca, Apache-2.0; Bulgarian (monydochev/bgmtts3-fast, CC BY 4.0), rewritten to Paradee's inputs.
  Character errors, mean of 40 screen-reader labels and 40 FLEURS sentences, the shipped files: zh F 2.2, M 2.8
  (Huayan 8.6), ko M 3.9, F 4.0 (KSS 7.4), id M 7.1, F 8.0 (News 13.4), uz 2.0 and 3.0 (7.6, sentences only),
  bg M1 13.9, M2 14.6, F1 18.6 (Dimitar 20.9). Tried and no better than ours: es, ru, en, it, pt, tr. German
  Kartoffel f02 is (7.5; Kitten Mia 9.6, Lukas 9.9, Thorsten 10.0) but needs a second model, a vocoder.
  Chinese and Korean were not trained on eSpeak's IPA: `tiny_voca.reader` in the config ("pinyin", "hangul")
  sends eSpeak's reading through `hangulPinyin.c`, one symbol and one capital letter (tone * 4 + place in the
  syllable) a sound; `TinyTonal.readIds` / `read_ids` split them again. An unknown reader makes a voice
  unsupported, so an older app does not list it.
  These models open with 0.1-0.5 s of silence, up to a third of a word's frames: `builders/short_pause.py` caps
  the first and last token's length in the graph (same errors, 5-20% less model time).
  `PiperAudio.QUIET_START_KEPT_MS` cuts what hiss is left there, for every voice.
  Pixel 11 Pro, 450 wpm, first sound of a phrase / a sentence (`engine_bench.py`): zh 51/78 ms, ko 47/81, id
  38/105, uz 29/89, bg 63/169. `VoiceStressDeviceTest` reads odd texts and a page without a full stop, changes
  language 100 times and swipes 100 times: three voices take turns in 74 ms, memory stays level.
  Galaxy S25 Ultra (Android 17, 2026-12-26), first sound of a word / a sentence: Amy 32/62 ms, Thorsten 58/119, Chetan
  78/181, tiny-voca 23/67, Kitten 48/170, Paradee 25/81, Pocket 35/46. Seven languages in turn: 158 ms. Four threads are
  15-25% slower there than six; seven and eight are no faster.
  Same phone, 2026-12-28, 450 wpm: the seven as before or a little faster; the 36 new voices 11-27 ms a word, 45-119 a
  sentence. Unpacking tiny-voca's int8 weights at load, which speeds up the add-on, gains 5-10% at best there, loses
  15% on the Indic one and loads five times slower: the app keeps them packed.
  **Japanese, 2026-12-23** (same release): gachimoto/tiny-voca-ja, `tiny-voca-ja.onnx` (6.3 MB
  INT8), voices `ja_JP-tiny_voca_f/m`. eSpeak reads no kanji, so `android/jni/jni/japanese.c`
  (app and add-on) reads with `japanese.dic` (13.8 MB, 698,547 words), a companion file of the
  voice (`tiny_voca.files`): word costs and readings from Open JTalk's dictionary, phrase joins and
  counter changes learnt from Open JTalk itself (sherpa-onnx-respin-syspin
  `build_japanese_dict.py`). The phonemizer takes its absolute path in place of an eSpeak voice's
  name and maps it for each call (0.07 ms a sentence on a PC, nothing kept open); Latin words it
  lacks go to eSpeak as English. A `ja` voice without the dictionary is refused. Against
  pyopenjtalk-plus: sounds the same in 99.4% of 3000 sentences not learnt from, phrases too in
  98.8%; numbers 99.9% / 90.6%, counters 99.8% / 98.0%. Heard by Whisper through the add-on, sounds
  wrong: screen texts F 1.7% M 1.9%, sentences 2.6% / 2.2%, long ones 2.0% / 1.2%.
  `JapaneseDeviceTest` checks it on a device.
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
  block), pinned to `build_tinyindic.tokenize` on 275 corpus chunks in 11 languages
  (`TinyIndicTest`, resources `tiny_indic_cases.tsv` from voice-eval
  tinyindic_cases.py, tinyindic_cases2.py); NVDA's natural.py has the same port (`tiny_indic_ids`, parity
  test). IndicConformer, voice-eval grade_tinyindic.py, two rounds where a second corpus
  exists: hi 4.3/2.0 vs Rohan 6.9/8.9, Priyamvada 10.5/3.8; te 1.4 vs Padmavathi 2.6; ta
  1.1/1.4 vs Rasa F 2.3/3.7, M 3.2/4.1; kn 1.0 vs Chetan 1.7; ml 2.2/3.1 vs Arjun 4.9/5.3;
  bn 3.4/2.3 vs Anirban 3.1/9.6; gu 2.4/5.3 vs Nita 9.7/20.1; mr 2.2 vs Mrunal 3.5; pa
  2.2 vs Simran 5.9. First in kept_voices for te ta kn ml gu mr pa bn; Hindi second,
  after Kitten Ananya (never graded in one run). Not added: sa (4.6 vs Vedant 4.2),
  ur (not graded against tiny-urdu). **Odia, Sindhi, Manipuri** (2026-12-30, release
  `tinyindic-v2`, configs only, the model is fast-v1's): Odia 5.2 vs Ninada 8.9 and 9.6,
  Ananya 20.0, after eSpeak's ୱ fix (18.2 before); first in kept_voices. Manipuri 3.8 in
  Meetei Mayek, 6.1 in Bengali letters, with the new eSpeak language `mni`. Sindhi 10.7 by its
  consonants (the judge writes Devanagari), after the work on `sd_rules` and `sd_list`: 451 of
  584 Wiktionary words exact, 165 before; no Sindhi speaker has heard it. Sindhi and Manipuri
  have their own `canon` and `split` in the config (`VOWELS` in build_tinyindic.py). The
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
  **Ninada** (2026-12-30, user: more Indian voices; keys `or_IN-ninada_m`, `or_IN-ninada_f`,
  `sa_IN-ninada_f`, `gu_IN-ninada_m`, `pa_IN-ninada_m`, release `ninada-v1`): gnumanth/ninada
  v5.1.2 (CC BY 4.0, trained on AI4Bharat Rasa; its SYSPIN start is MIT, no Meta weights), 24 kHz
  letter voices, 22 MB, `build_ninada.py` (same sound, Piper's inputs, an `If` the slim
  runtime lacks at opset 17 replaced). The mobile files: PC, 2 threads, 4.8x real time (Rasa's Vedant
  4.1); the full ones only 1.1 to 1.7x and graded about the same. IndicConformer on the PC
  (voice-eval indic_judge.py, `ind30_grade.py`), wrong characters in 100: Odia 8.7 man, 9.4 woman
  (Ananya 18.9), Sanskrit woman 5.1 (Vedant 4.5), Punjabi man 7.0 (Harpreet 7.8, Simran 9.5),
  Gujarati man 14.7 (Google 11.5, Jay 17.9). New config key `"final_stop": true`
  (`PiperVoiceConfig.finalStop`, the add-on's `final_stop`): lone words with a "." after them, Odia
  man 18.4 -> 8.3 to 13.1, Sanskrit 11.6 -> 8.5, Gujarati 42.6 -> 32.7 to 35.2; `text_fold` reads the
  danda as one. Odia numbers in words: CLDR rules (`data/numbers/or.txt`); `values-or` has the
  Odia `sample_text`. `PiperPhonemesTest.ninadaHasBlanksAndAFinalStop`. Its map has no "^" and
  "$" (blanks only): `isSupported` refused the download for that until the phone test found it
  (2026-12-30), so TEXT asks for both or neither. The same test: letter voices had no limit on one
  model run (eSpeak does not cut their text), 3100 letters without a full stop took 12 to 14 s to the
  first sound on the S25; `VoiceKind.TEXT` now takes 270 at most, the add-on's number.
  `longLetterTextIsCutBetweenWords`.
  **Kitten Nano Hindi** (2026-11-30, `"phoneme_type": "kitten"`, keys
  `hi_IN-kitten_<ananya|priya|arjun|vikram>-medium`, release `kitten-v1`):
  KittenML/kitten-tts-2-nano (Apache-2.0, StyleTTS 2 student, 24 kHz), the
  17 MB int8 file unchanged (SHA-256 = HF commit 0843ae61), one shared model,
  a config plus a raw `style.bin` pack (510 x 256 float32) per voice, made by
  sherpa-onnx-respin-syspin `build_kitten.py`. Reads this fork's eSpeak hi
  IPA: `Kitten.ids` gives 0, one id per IPA character (NFD fallback), 10, 0
  as kittenml 0.9.8 `kittentts2_tiny` does; no tie joining (Hindi has none,
  and joining every "ts" merged मत्स्य's t-s). Inputs `input_ids`, `style` =
  the pack's row min(tokens - 1, 509), `speed` (`ModelInputs.KITTEN`);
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
  **Kokoro** (2026-12-24, release `kitten-v3`, keys `en_US-kokoro_<heart|bella|
  michael|fenrir>-medium`, `en_GB-kokoro_<emma|fable>-medium`): the voices
  marked "good for long reading" (`PiperCatalog.isForLongReading`), last in
  English's kept list as they start later than the others. The model is
  kirillvh/Kokoro-Turbo (Apache-2.0): Kokoro-82M's text, timing and pitch with
  an iSTFT vocoder in place of its slow generator, about 10 times real time in
  the add-on (PC; first sound of a word 120 ms, of a page 430) and 5-6 packed
  against the original's 2, the same to the user's ear. `export_kokoro.py` writes it with
  Kitten's inputs, so `Kitten` reads it; "$" is 0 (no end token) and the style
  pack sits two rows down. INT8 weights, 393 -> 102 MB: the vocoder and decoder
  stay within 0.2 dB, the text side moves a sound by a frame (25 ms) now and
  then; the Fourier tables stay fp16. Weights are unpacked at load as Kitten's
  are (`VoiceKind.foldsWeights`): packed it unpacked them on every run and still took
  417 MB in use against 554, "Yes" in 209 ms against 113 (PC, 4 threads). It
  runs whole: the vocoder's norms average over the whole clip.
  Pixel 11 Pro (2026-12-25, `engine_bench.py`, 450 wpm): phrase 112 ms, sentence 235,
  paragraph done 0.88 s; the speech service peaks at ~320 MB. `ModelSpeedDeviceTest`,
  45 tokens: INT8 packed 427 ms, unpacked 300; a half-precision build 398 and 282, for
  35% more download: INT8 unpacked stays. `mlas.enable_gemm_fastmath_arm64_bfloat16`
  (`PiperModel.foldWeights`, so Kitten too): sentences and paragraphs 3-10% sooner in
  both orders of an A/B/B/A run, transcripts as good (Heart 7.5 -> 7.2% character errors,
  Vincent 7.4 -> 7.7, 50 texts); it changes a sound's length by a frame now and then.
  **LiteRT tried and not taken (2026-12-25):** Google's own Kokoro for this very phone
  (litert-community/Kokoro-82M, MediaPipe tasks-audio 1.5.0, vocoder compiled for the
  Tensor G6 TPU, text side on the CPU; load 0.1 s) started a word after 575 ms and a
  sentence after 607; on the GPU 702 and 748; the smaller TPU file 656 and 674. Ours at
  a like pace: 139-157 ms and ~250. A 12-14 s paragraph took 2.4 s there, 0.92 s here.
  Its model works in fixed windows, so a word costs what a sentence does. The files are
  295-360 MB against 102. Compiling our own model for the TPU needs Google's sign-up SDK.
  Character errors, sentences/complex: Heart 1.4/3.2, Bella 1.4/3.4, Michael
  4.4/0.7, Fenrir 1.7/3.0, Emma 3.6/3.4, Fable 3.3/3.4.
  Tried and dropped, by the user's ear: Kokoro's Hindi voices (bad), the
  7M distill (no better than Paradee), the original generator streamed in
  pieces (3 times slower). Kitten 2 Mini: too slow. British voices ask eSpeak
  for "en": it has no voice named "en-gb" and refuses it, which was silence
  (`PiperVoiceConfig` and the add-on's `Config` read "en-gb" as "en").
  **Kale** (2026-12-28, release `kitten-v4`, keys `en_US-kale_<name>_<style>-medium`, British `en_GB-kale_amy_news`,
  `en_GB-kale_jack_news`): KaleComputer/kale-tts-1-tiny (Apache-2.0), ten studio voices designed from written
  descriptions with Maya-1, none a copy of a person. `export_kale.py` gives it Kitten's inputs, so `Kitten` reads it as
  it reads Kokoro (`build_kale.py`): its word reader (Ettin, 28 of 80 MB) is replaced by what it says for an empty
  text, the voices' numbers sit inside and are picked by the style row, and sound lengths come out as `duration`.
  Without the word reader the melody follows the original's a little less (correlation 0.89/0.92/0.68 for three voices,
  0.95/0.95/0.75 with it) and the reading errors are no higher. 52 MB.
  First sound of a word / a sentence (PC, add-on engine): Kale 26/96 ms, Kitten Vincent 61/231, Kokoro Heart 118/363.
  Not measured on a phone yet.
  **Ada and the English tiny-voca styles** (2026-12-28, in `community-v2`): abishek-aiml/ada-tts-english-4.5m, warm
  mood only, and four more voices of oddadmix/tiny-voca-english over the model that `fast-v1` already hosts.
  Character errors through the app's path, mean of two rounds (scratch/voice-eval/studio-en-2026-12-28): Assistant M
  4.2, Assistant F 4.6, Kale Earl 4.7, Promo M 4.8, Frankie 5.1, Magnus 5.2, Darlene 5.3, Owen and Toby
  5.4, Ada and Story F 5.6, Kokoro Heart 5.8, Kitten Vincent 5.9, Simone 6.0, News F 6.3, News M 6.5,
  Kitten Max 7.7; Kenzie, Amy and Jack had one round (8.6-9.1, Max 9.2 there). Assistant F won round one alone, so
  Assistant M stays the recommended voice. The kept list has this order.
  Story M and Promo F of that model scored 5.1 and 6.7 and were taken out by the user's ear: too loud, over the top.
  Our playback had them level with the others; the model itself makes them its two loudest voices (peaks above full
  scale, the maker's file too), so it is how they speak, not their volume.
  **German and Kazakh tiny-voca** (2026-12-28, in `community-v2`): marselnenaj/tiny-voca-de v0.2 (Apache-2.0), its
  emotions left at neutral (the graph's `style` input is fixed), its inaudible AI-made mark kept (the maker's check
  finds it in the shipped file, 14 of 14 clips), and Smit-TV/tiny-voca-kazakh (CC BY 4.0). Character errors through the
  app's path: de M 10.2, F 12.2 (Mia 9.8, Paul 10.4, Lukas 11.2, Anna 13.1; three corpora), kk F 8.8, M 12.8 (ISSAI
  17.2; one corpus of 49 texts). PC, a sentence: 44-78 ms, Kitten 320, ISSAI 550. Not run on a phone yet.
  Kazakh was trained on spelling, not on IPA, and eSpeak's IPA does not tell its soft consonants: reader "kazakh" in
  `hangulPinyin.c`, checked against the maker's on 8,634 texts (2 differ on purpose: Latin words go through eSpeak's
  English, and "+" is said). `short_pause.py` is not for this model: with its first or last token cut, short texts went
  from 1.5 to 9% errors. Danish gowombat/tiny-voca-da: 22.4 against Talesyntese 21.6, not added.
  **F2 and M2 stored small** (2026-12-28, `community-v2/tiny-voca-f2-m2.onnx`): the first tiny-voca file was the only
  one left in full float; INT8 weights make it 6.4 MB, not 19.7. Character errors over 178 texts F2 4.0 -> 3.9, M2 3.8 ->
  4.0; log-mel distance to the full file 2.63 dB, two runs of the full file 2.52. Separately trained tiny-voca files share
  only about 1 MB of fixed tables, so they cannot be merged into one per language without new training.
  **Tables stored once** (2026-12-28, `builders/small_tinyvoca.py`): the Fourier tables of the two source-filter heads are
  one another turned over or times a power of two, so the file keeps one and the runtime makes the others while it loads:
  bit for bit the same audio (noise seeded), 0.4 MB less for F2/M2 (now 5.9 MB), Ada, Uzbek and Kazakh. Published models
  stay as they are: not worth a new download. Portugal's (`community-v2/tiny-voca-pt.onnx`) also had its per-voice weights
  still in fp16: INT8 with a scale per voice and channel, 15.2 -> 10.4 MB, 44-53 dB from the old audio; character errors
  over four runs with the same noise 5.8 -> 5.5; PC 18 / 71 -> 16 / 57 ms (word / sentence: under 12 MB the add-on
  unpacks it). To compare two files, set the `seed` of RandomNormalLike in both: the runtime seeds it by place in the graph.
  `builders/check_release.py ESPEAK_NG` (voices repo) tells whether every file the lists name is online or waits in work/.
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
  61 of 139 ms of a lone word on the PC. `VoiceKind.foldsWeights`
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
  `VoiceKind.maxChunkPhonemes` (400 for both) makes
  `PiperPhonemes.chunk` cut such a clause at word boundaries (`capped`; text
  spans shared in proportion, only the last piece ends the sentence) and
  close a chunk before a clause would pass it. S25: a 200-word run-on
  sentence, 33 s of audio, Parakeet 198/200 words (1.2%).
- **Phonon 31M on the CPU** (2026-12-29, `"phoneme_type": "phonon"`, keys
  `*-phonon_*-q8`; Gradium, Apache-2.0). The NPU version of 2026-10 is gone
  (above); its keys ended in `-medium`, which is how the one-time cleanup still
  tells them from today's. Gradium's own Rust engine (`ptts` 0.10.2) behind a
  small JNI library: source and build script in `android/tools/phonon`, the built
  `libphonon.so` (7.4 MB) in `android/libs/phonon`, natural-voice builds only. No
  target-cpu: the engine looks for dot product instructions at run time, so one
  library serves every arm64 phone.
  - Text goes in unchanged (`Phonon.ids` are its code points, for the phrase
    cache); the engine makes the tokens and reads numbers. `TextRuntime` is what
    Pocket and Phonon share, and `VoiceKind` names the loader.
  - `quantize_mimi` + `inline_decode` (S25 Ultra, one core: a word 112 -> 42 ms,
    190 -> 143 MB; 33 dB signal to noise, clarity unchanged). Two threads: more
    gave no sooner first sound. Seed 0, so a text sounds the same every time.
  - Clarity (49 texts, Whisper, wrong characters in 100): Hadley 5.3, Trevor 4.9,
    Tiny Voca Assistant M 2.4. So it is offered for long reading, not ranked.
  - The model and voices come straight from Gradium's Hugging Face repositories,
    pinned to commits and MD5s (`tools/phonon/catalog.py` writes the list); the
    voice configs are inside the list, so nothing of ours is hosted.
  - "May pause on this phone": the phone's class decides until a Phonon voice was
    timed here (`stream.speed` in its folder, from the sentence said at load);
    then under 3 times real time says so.
  - Import takes a voice file on its own (`speaker_wavs`, 512 channels, encoder
    `ba7a5a45@300`): `VoiceImport.prepareState` gives it the catalog's model. A voice
    of another encoder is refused, as the engine would not load it.
  - **Other languages** (2027-01-01): Gradium's `phonon-40m-<lang>`, 14 languages besides English,
    123 voices (`assets/piper/phonon_languages.json`, written by `catalog.py`). The models are
    CC BY-NC 4.0, so the voices are `personal`: hidden until "Personal and non-commercial voices"
    is on. Hugging Face gives the models only to people who log in and accept the terms; the licence
    lets anyone pass them on, and they come from ModelScope's open copy (`PiperCatalog.phononUrl`),
    pinned to a commit and MD5. Its Hindi config.json, tokenizer.json and README are Gradium's byte for
    byte (git checksums), its models have the same size. The voices are Gradium's own
    (`phonon-voices`, Apache-2.0, not gated).
  - **Import** (`PhononImport`): the encoder is the same for every language, so any voice fits any
    model; the lists say what language a voice's file is for (by MD5), and that language's model is
    downloaded with it. A file nobody lists asks, among the 15. A model picked with its `config.json` and
    `tokenizer.json` is used instead (known by what the files hold, opened once to see that it works,
    moved to the shared store; its configs have no path, so nothing is fetched over it), with Gradium's
    first woman and man of the language when no voice was picked.
  - The engine gets the language with every text (`Lang`: how symbols are read); a model with a "lang"
    conditioner is opened again when the language changes.
  - Checked 2027-01-01. One woman and one man of each language on the PC, ten sentences (Hindi: all six,
    13 sentences, IndicConformer; the rest Qwen3-ASR, which guesses fi, nl, no, pl and sv by itself), wrong
    characters in 100: ko 0, it 0.5, es 0.7, de 1.3, pt 1.6, pl 1.9, ar 1.9, hi 2.0, nl 2.3, no 2.7, fi 2.8,
    fr 4.9, ja 5.1, sv 6.9. S25 Ultra, downloaded from the list and spoken: hi, ar, no, ko; a Hindi
    word starts after 27-31 ms (Kitten Ananya 59). Single Hindi words: Siddharth 3.8, Neha 7.5, Ananya 2.5,
    so Ananya stays first and these are not ranked in kept_voices.
  - Not in the NVDA add-on.
- **Pocket in Phonon's engine** (2026-12-29, release `pocket-v3`; voices on
  phones move to it by the daily update, checked on the S25).
  Pocket and Phonon are the same architecture, so `tools/phonon/src/pocket.rs` runs Pocket too.
  An "engine" entry in pocket.json chooses it; without one ONNX Runtime runs the model, so
  voices already on phones keep working.
  - The model is one 24.6 MB `.gguf` (Kyutai's weights, packed by `tools/phonon/examples/pack_pocket.rs`):
    text model in 8 bits, audio decoder at full precision (in 8 bits it was no faster on the
    S25 and read worse, 6.6 against 5.6 wrong characters in 100). Voice states and tokenizer
    are pocket-v2's.
  - At full precision it gives Kyutai's own audio (43 to 66 dB below the speech, same
    lengths). Clarity over 3 voices, 4 takes each: ONNX 5.9, engine 5.6.
  - S25 Ultra, debug build: first sound of a sentence 36-42 -> 13-22 ms, long text 9 -> 17-27
    times real time. Memory 302 -> about 338 MB; purging the allocator and a smaller cache
    did not lower it.
  - Pocket's other languages (French, German, Spanish, Italian, Portuguese, Dutch; open licence) are
    not offered: they exist only at 100M. French, packed the same way, was 129 MB and five
    times slower than the English 18M on the PC (1.6 against 8.0 times real time, two threads;
    first sound 570-840 against 30-80 ms). Look again if Kyutai makes an 18M for them.
  - `build_pocket_engine.py ../espeak-ng` writes the app's list. The NVDA add-on has no such engine,
    so it keeps the ONNX files below, listed in its own `nvda-addon/pocket_voices.json`.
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
  latents); each voice knows its level at load
  (`PiperEngine.knowLevel`: the saved one, else a sentence said for it). Pixel 11 Pro (CPU, 450 wpm, `engine_bench.py`): lone word /
  sentence first audio 153/477 -> 64/70 ms, paragraph done 2.1 -> 2.3 s (Amy 52/82 ms,
  0.54 s). Through the framework at ~175 wpm (`device_kitten.py 100`, Parakeet): Alba
  3.4% (PC 3.1), lone words 2.8%. 30 stops mid-stream clean
  (`PiperLatencyDeviceTest#stopDuringFirstChunkPieces -e stoplang en`), PiperE2E 10/10.
  **Loads (2026-12-01):** both graphs keep an optimized ORT-format copy beside the
  shared file (`Pocket.optimizedCopy`: `shared/<md5>.<runtime>.ort`, 18.4 + 4.2 MB, one
  for every Pocket voice), written at the first load and memory-mapped after (mappings
  kept in `Pocket.mapped`, proguard-rules.pro); before, both graphs were optimized at
  every load (767 ms). The level probe's result is kept in the voice's own folder
  (`PiperEngine.LEVEL_FILE`; not the shared model object's folder, which is the
  first voice's), saving its 293 ms sentence. Every kind saves its level there since
  2026-12-25 (`noteLevel`, again when it moved by a quarter), so after a restart a
  long first sentence streams at once instead of waiting to be measured whole. Pixel 11 Pro: load 1257 -> 629-693 ms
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
  eponine 5.3, jane 5.5, caro_davy 5.7, javert 5.8, azelma 5.9; the other 14 (6.7-16.7%,
  cosette worst) were taken out 2027-01-01 by the user, with SYSPIN's Gujarati Jay (17.9; lone
  words 62). Installed copies keep speaking, and the files stay in the releases.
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
  114-128 -> 43-47 MB, below); `PiperCatalog.mergeExtras` lets a bundled entry replace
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
  **The rest of Piper's own voices, `int8-v9`** (2027-01-01; `build_piper_rest.py`). Until then only ranked voices
  were hosted by us; 125 others came from rhasspy at full size. 104 of them are now bundled: 6.7 -> 1.9 GB in all,
  unranked as before (behind the kept ones). Compared through `voice-eval/piper-all/same.py`: same phonemes, noise
  scales 0, log-mel always aligned by DTW and floored 60 dB under the peak (`size/compare.py` skips the alignment
  when both clips have one length, which read as 5 dB where a sound had only moved by a frame). Voices people already
  use measure 0.55-0.76 dB, worst text 1.21; the bar was 0.78 / 1.3 and timing within 1.5%. A recogniser read both
  copies of the 39 furthest ones (`clear.py`): 7.9% and 8.1% wrong characters; three that read over 1.5% worse
  were stored more gently (then level). In the end 81 are INT8, 16 have the text side in fp16 (`HALF_TEXT`) and 7 every weight
  (`HALF`: five x_low, ryan-high, Ingute; half the size). `quantize` also drops the exporter's stack traces
  (7-13 MB in old exports).
  S25 Ultra, 8 of them through the TTS framework: all speak, 3.9 (high) to 34 (x_low) times real time.
  Left at rhasspy, not ours to re-host (`NOT_OURS`): lessac (Blizzard licence), alan (all rights reserved),
  magnoliasis, gyro, kareem-low, vi 25hours, huayan x_low (no or unknown licence), xiao_ya (own terms), arctic (11 of 18
  speakers without one). Left because the app cannot phonemize them: he saspeech, ja, th, zh chaowen and the three
  `"phoneme_type": "rules"` voices (st, tn, xh). Also `int8-v9`: tiny-urdu-tts 19.8 -> 6.4 MB and the Hansda Jahnavi
  voices 4.8 -> 2.2 (missed before; 0.34, 0.17 and 0.16 dB, `tiny3.py`), configs unchanged.
  Samples (same day, a user report): the six Phoebe / John / Anastasia / Denis / Nastya ones had never been uploaded, as
  `check_release.py` did not read `personal_voices.json` (it does now), and five English Phonon voices have none from
  Gradium: `sampleUrl` now falls back to ours in `samples-v1`.
- **What the readers leave out** (2.24, 2027-01-01). chibi-yomi gave nothing for 16 lone Latin letters, nor for "URL",
  and read "OK" as "ko" and "CPU" as "kpa": `JaYomi.plain` (`_ja_plain` in the add-on, shared cases in `ja_plain.txt`)
  names lone letters, one to three capitals, Greek signs and accented letters in kana first. Words the model knows (USB in
  a phrase, iPhone, 10GB) stay with it; "Enter" and "TalkBack" are still read poorly. renikud's reader dropped words in a
  third alphabet: `HebrewReader.other` now takes eSpeak's sounds for them as for English. `JaYomi` counts the loaded voices
  that use it (`use`/`close`), so closing an old copy of a voice no longer closes the reader under the new one.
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
  first audio 5 ms cached vs ~540 ms rendered. Second tier on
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
  Import natural voices): a voice the user downloaded elsewhere - a sherpa-onnx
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
  (`ModelInputs.MMS`, found by the input names at load), the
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
  **Pocket, and every engine's own files** (2026-12-24, both importers): a voice of
  any engine in the app imports from the files we publish. Companion files (style,
  decoder, tokenizer, `japanese.dic`) may keep our release names or carry the
  voice's, and a missing one is downloaded if a release of ours has it.
  A Pocket voice is the `.safetensors` that the makers' `pocket-tts export-voice`
  writes: `pocketState` keeps the filled part of each layer's cache as float16,
  byte for byte what our `voice.bin` holds (checked with Kyutai's Alba and Vera).
  Only `english_18m_refl_2026-10` runs here; the 100M, 7M and other-language models
  have other shapes and are refused with that reason. A voice made for
  `english_18m_2026-10` has the same shape and cannot be told apart.
  Kokoro, Matcha, MeloTTS, Supertonic, ZipVoice, CosyVoice and F5 stay refused: the
  app has no engine for them. Pixel 11 Pro: Pocket (three ways), Kitten, Paradee,
  tiny-voca Indic and Japanese, Google, Natasha and Vekol import and speak
  (`VoiceImportDeviceTest`).
  **By content, not name** (2026-12-29): `nameByContent` gives a file picked on its own
  the ending its first bytes call for (safetensors, ONNX, JSON; an .npz by its first
  entry) and refuses recordings, PyTorch files and RAR, 7-Zip or XZ archives by name; one
  refused file no longer stops the rest. "Open voice" is `PiperSettings.openImported`.
  Pocket reads ASCII digits only, so `Pocket.asciiDigits` runs before the text is cut.
- Not on Wear (`PiperSettings.KEY_SCREEN` is dropped there).
- **Lite build** (`./gradlew assembleRelease -Plite` -> `espeak-lite-release.apk`,
  2026-10-31): armeabi-v7a for 32-bit phones, eSpeak only (18.5 MB vs 28.4).
  Our ONNX Runtime is arm64 only, so the AAR is `compileOnly` there and
  `BuildConfig.NATURAL_VOICES` is false: `PiperVoiceStore.isEnabled` is
  always false, the Natural voices page and switching row are dropped
  (`SettingsBuilder`), `VoiceImport.install` refuses (`piper_import_lite`),
  `ImportVoiceActivity` is disabled (`${naturalVoices}` manifest
  placeholder), and `AppUpdater` reads `liteApkUrl`/`liteSha256` from
  latest.json (none listed means no update offered; `liteVersionCode`,
  `liteVersionName` and `liteNotes` give a 32-bit beta its own version there).
  Its version name ends in "-32bit", and a beta adds "-beta1" (`versionNameSuffix`):
  no spaces, the problem reports' server drops them. A next beta needs a higher
  `versionCode`, taken from the same count as the standard APK. Also natural-voice wording is left out
  (`import_voice_description_lite`; in "What's new", put natural-voice lines in
  `whats_new_natural`, which this APK does not show).
  `./gradlew assembleDebug assembleDebugAndroidTest -Plite -Pemulator` builds it for a
  32-bit x86 emulator (Android 10, 2026-12-25): the device tests pass, and eSpeak gives the
  same phonemes as on arm64 in every language. The ARM library itself has not run yet:
  no phone here is 32-bit, and an emulator needs the Android 11 x86 image for it.
