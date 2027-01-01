# Engine history: what was taken from upstream, and why

Moved out of [CLAUDE.md](../CLAUDE.md). Check it before porting an upstream
eSpeak NG fix or changing core pronunciation. Paths are relative to `android/`
unless they start with `src/`, `dictsource/`, `phsource/` or `tests/`.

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
checks (that file was removed on 2026-12-24 with the threaded playback code), the voice-name suffix check), the fork's version stays and only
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

### Safety fixes (2026-12-22)

Upstream #2862, #2863, PRs 2858, 2856, 2851 and #2748, each with a vector in
`tests/crash_vectors/` or a case in `tests/translate.test`:

- A clause holds `N_CLAUSE_WORDS` words (translate.h), sized from the source
  buffer: 300 was too few for 800 characters of one-letter words, and the rest
  were dropped without a word. `N_PHONEME_LIST` grew with it.
- `compat/stdio.h` mapped `snprintf` to `_snprintf` on every Visual C++. That
  leaves a cut-short text without its final 0, so the length checks did not hold
  in the NVDA add-on's DLLs. Only compilers before 2015 get it now.
- The pre-pause overrun (PR 2858) could not be reproduced here, even with
  upstream's own file under AddressSanitizer; its guard is taken as a precaution.

### Upstream check (2026-12-23)

- PR 2755: a word neither translator can read ("ꜰ" and other phonetic small
  capitals) left the second language's phoneme table selected, so the rest of
  the clause was spoken with the wrong phoneme numbers. `TranslateWord2` now
  puts the table back before it returns `FLAG_SPELLWORD`.
- PR 2859: `LoadFrame` counted in a `short`.
- PRs 2821, 2850 (French), 2827, 2831, 2847 (Turkish) and 2830 (Oromo) are in
  `dictsource/better/`, off by default.
- Left out: 2857, 2826, 2822 (only eSpeak's own punctuation naming, unused
  here), 2824 (a whole German copy for four words), 2820, 2713, and the engine
  changes 2828 and 2825.
- 815 `test_phon` cases passed on Windows through `-f`.

`TextOffsetMap.diff` cuts long slices at stretches found once on both sides
before the exact comparison. The old 32-character split gave up on ordinary
paragraphs with several edits and mapped nearly every word to the end of the
text (101 of 109 in the test paragraph).

### Digits and numbers (2026-12-24)

- A digit of another script was read only by voices with a `.replace` rule for it;
  the others skipped the number without a word. `TranslateChar` now turns it into
  the ASCII digit (`NonAsciiNumber`; N'Ko, Khmer and Mongolian were added).
- A number whose tens, hundred or thousand word is missing from the dictionary was
  said without that part: 45 as "five". Its digits are read one by one now
  (`number_word_missing`, numbers.c), and whole tens (`_40`) serve where `_4X` is
  not listed.
- Number words were added to the `*_list` of ab, chr, cop, cv, gn, haw, ht, lb, ps,
  quc, qya, shn, sjn and uk. Those of gn, haw, ps, qya, quc and shn need a native
  speaker's check.
- Checked against the engine before it: of 160 voices only mto, nci and qya read
  text with ASCII digits otherwise, because they lack number words.
  `PipelineSnapshotTest` differs from its line with Devanagari digits on (the noise
  generator carries over).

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

### Tajik (`tg`, 2026-12-25, the fork's own, GitHub issue 2)

`dictsource/tg_rules` and `tg_list`, `phsource/ph_tajik`, `lang/ira/tg`. Stress is on
the last syllable; the izofat -и, -ро, -у, the verb endings and ме-/наме- follow
Wikipedia's description, letter names and 1 to 10 were checked against Wikipedia and
Wikibooks, larger numbers were not. Verbs outside the listed forms get final stress.
Status `testing` until a speaker has listened. NVDA has no Tajik symbol file, so
symbols ("%") are named in English, as in Uzbek. Tests: `tests/language-pronunciation.test`.

### Telugu t before s (2027-01-01, GitHub issue 8)

In త్స ("utsavam") the phonemes were right, but base1's release of [t] before [s] was nearly
inaudible. `ph_telugu` has its own `t`: before [s] the release is `ustop/t_dnt` at 100, about
9 dB louder; elsewhere it is unchanged, and no other language changes. The issue's second
point, a final న్ heard as మ్, is open: [n] and [m] measure clearly apart (second formant
1800 and 1080 Hz), and moving the vowel's end towards [n] changed little. Needs Telugu ears.

### Upstream and open pull requests (2026-12-30)

Everything merged upstream was here already except Dutch compound stress (2648, merged
2026-12-26). NVDA pins c6c19ba8 (2026-11-19). From open pull requests:

- For every voice, as plain faults: 2898 (frame bound in synthdata.c), 2868 (huge numbers in SSML),
  2885 (word pointer in dictionary.c), 2760 (last letters of a spelled word of 50 or more), 2812
  (character codes read with the English alphabet's phonemes), 2758 (Czech and Slovak capital after a
  joined preposition), 2752 (final punctuation with `--punct`), 2785 (the end of a long clause took the
  voice of the `<voice>` after it).
- Only with Better pronunciation: 2872, 2894, 2765 and the dictionary parts, see
  `dictsource/better/README.md`.
- Not taken: 2880 (moves stress in many languages), 2902 and 2903 (not settled upstream), 2866 and
  2771 (no clear gain), 2741, 2754, 2759 and 2786 (nothing for this fork), 2897 (its fault does
  not occur at our buffer lengths; measured).

`char` is unsigned on ARM. `TranslateRules` compared one with a space, so the Android app
spelled out words with foreign letters (English voice, "tšellomängija") that NVDA reads as words.
The comparison is now signed everywhere, NVDA's way; a `/J` build of 141 languages gives the same phonemes as
a normal one. Compare bytes above 127 with an explicit sign.

Dictionaries of languages just left are kept ("parked" in dictionary.c: 4, 12 MB at most), with their
hash tables. Going back to Russian took 4.2 ms on the PC and takes 1.5, Faroese 2.3 and 0.7; the first
sound of an English text with one Russian word 4.4 and 0.2. The sound is the same, byte for byte.
On a Galaxy S25 Ultra (2026-12-30) going back to Russian takes 5 ms in place of 24, Mandarin 0.5 in place of 2.7;
`PipelineSnapshotTest` gives the same 234 hashes as 2.21.
`FreeParkedDictionaries` must run before a dictionary file can change (compiledict.c, a new data path).

### Random text through every voice (2026-12-30)

161 voices, random text of 45 scripts, an AddressSanitizer build of the CLI. Faults that stock eSpeak has too:

- `TranslateLetter` mixed up the phoneme tables of the voice (`translator`) and of the language a word was
  handed to (`tr`): its letters were switched back to the wrong table, the character code was encoded with
  the other one. `phontab_1` is now always `tr`'s, and the code is said in the voice's own table.
- A first letter after a hyphen with a phoneme the table lacks was a NULL read (`TranslateWord2`).
- `CalcPitches_Tone` looked a foreign word's tone up in the voice's table: Punjabi in Cantonese or Hakka crashed.
- A capitalized word that ended up spelled raised the pitch twice and lowered it once, so the rest of the
  request was too high; the leftover flag could also read past `embedded_list` (`UndoCapitalPitch`).
- A word the second language could not read either was said in part and then spelled.

Ordinary text is unchanged: the audio of 150 voices is the same as 2.21, byte for byte.
