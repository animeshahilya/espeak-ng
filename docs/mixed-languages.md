# Mixed languages and per-language speech: how it works and what was measured

Moved out of [CLAUDE.md](../CLAUDE.md), which keeps the rules in short. Read the
part you are about to change. Paths are relative to `android/`.

## Mixed languages (per-script languages)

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

Tajik (2026-12-25): its own letters ғ ӣ қ ӯ ҳ ҷ decide (`LanguageRuns`, script
"tg"); ғ қ ҳ are Uzbek or Kazakh Cyrillic too, and a tie goes to the language
already speaking. The add-on's `naturalRuns.py` does the same.

Refinements (2026-10-29, later): sentences whose letters do not decide are
judged by common words only one language of a pair uses
(`LanguageRuns.WORDS`, `byWords`; Cyrillic: Russian and Ukrainian only,
Belarusian shares "як"). Ukrainian without і ї є ґ was read as Russian:
held-out set 13 -> 16 of 20, Russian inside Ukrainian 7 -> 15 of 20, no
Russian sentence lost (`ukrainianAndRussianByWords`, tuning and held-out
sets kept apart). A piece without letters (an emoji or number after "?")
joins the sentence before it instead of falling to the script's default.
Emoji (`espeak_emoji_language`, Mixed languages): the voice's language
(default, NVDA's way), the words around them (`EmojiText.nameEmoji`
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
without skin tones" (`EmojiText.skinTones`) and a per-language
choice on the Speech by language cards (`LanguageCards.EMOJI`). Tasker
keys `detect_languages`, `detect_european`, `numbers_language`, `emoji`,
`emoji_language`. `DetectionWithoutNaturalVoicesDeviceTest`.

### Steadier switching (2026-12-24)

Asked for by users of several engines (eSpeak NG issues 1066, 2373, NVDA 2990):
a voice should not flip back and forth inside a sentence.

- With detection on, a sentence that nothing decides follows the decided ones around
  it in the same script (`LanguageRuns.settle`): "Так." between two Ukrainian
  sentences was read as Russian. Latin text needs decided neighbours on both sides.
  `naturalRuns.py` follows the same rules, and both are checked with
  `test/resources/language_runs.tsv`: change one, change both, and add the case there.
- `LatinLanguageDetector` also works inside a voice of one of its languages, and finds
  English there. English words the speaking language writes too ("was", "in" in
  German) count for nothing (`ALSO_ENGLISH`), and English needs one word that is only
  English.
- A voice for another part of the text loads only where there is room or a loaded one
  has not been used lately (`PiperEngine.preloadBeside`): two voices of one text used
  to evict each other in turn, and eSpeak read in between.
- European phrases stay a switch of their own, off by default, in the app and the
  add-on (`detectLatin`): it changes English text, which NVDA parity does not allow
  by itself.

### Japanese kanji on eSpeak's voice (2026-12-24)

eSpeak's Japanese voice knows kana only and says "Chinese letter" for each kanji.
With "Read Japanese kanji" (`espeak_read_kanji`, off by default) Japanese text goes
through the natural Japanese voices' dictionary (`japanese_kana` in
`jni/jni/japanese.c`, shared with the add-on's `natural.c`), and eSpeak gets kana.
Each piece says where in the original it stands (`KanjiReader.Spoken.places`), and
`TtsAudioDispatcher.setPlaces` maps word ranges back. The dictionary is one file in
the natural voices' shared store, kept while the setting is on or a voice uses it.
Without natural voices, text with kana counts as Japanese. `JapaneseDeviceTest`.

## Per-language speech (language cards)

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
