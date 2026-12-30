# Better pronunciation dictionaries

The "Better pronunciation" setting (Android: Pronunciation; NVDA: Voice settings; engine:
`espeakOPTIONS` bit 1; CLI: `--better-pronunciation`) makes a language load
`<name>-better_dict` instead of `<name>_dict` where one exists. Off, every
voice reads exactly as NVDA's eSpeak does.

Each file here is this fork's own source for that language with the dictionary
part of upstream eSpeak NG pull requests that are not merged yet
(`patches/<PR>.diff`, applied in PR-number order with `git apply -C1`).
`cmake/data.cmake` compiles every language that has a file here, using the
normal source for the parts it doesn't change.

Do not edit these copies. After changing the base source of a language listed
here, or adding a patch, regenerate them:

    python android/tools/update_better_dicts.py            # rebuild
    python android/tools/update_better_dicts.py --check    # stale copies?
    python android/tools/update_better_dicts.py --add 2731 # take a PR's dictionary part

When upstream merges one of these PRs and the fork takes it, delete its patch
and rebuild. Each PR's own `test_phon` cases passed with the option on when it
was added (2026-12-04: 31 PRs, 208 cases); one case per PR is in
`tests/translate.test`.

2026-12-08: upstream merged 2391, 2419, 2509, 2649, 2682, 2696, 2720, 2722
and 2730; they are now in the base and their patches are gone.

Russian has no dictionary copy here, only `ru-yo.bin`: 85,318 words that must
have ё but are usually typed with е (самолет, елка), from TTSBard/ruaccent
(MIT, `android/tools/build_ru_yo.py`). `RestoreYo` in dictionary.c puts the ё
back before a word is looked up. Words that are also right with е (все, небо,
осел) are not in it. 12,000 sampled words: none read right before, all after.

2026-12-30: upstream merged 2648 (Dutch compounds); it is in the base. 23 more PRs,
for eight more languages, were added. 2881's patch was fitted by hand to apply after
2782: `--add 2881` would need that again.

Only dictionary changes can be switched this way. PRs that also change the
engine (Roman numerals, Turkish ordinals, Swedish times and abbreviation
lookup) or a language's phonemes (Danish, Japanese, Russian soft sign) are not
here. Exceptions, all bound to the same option bit in the engine: decimals with a leading zero
("0.125", 2872), "1.º" (2894) and the hyphen before a word after a bracket, quote or
hyphen (2765, needed by the "minus" fixes). 2652 needs four English vowels in
`phsource/ph_dutch`; no other Dutch word uses them.

| Language | Pull requests |
|---|---|
| Amharic | 2813 |
| Arabic | 2753 |
| Belarusian | 1509 |
| Dutch | 2650-2653, 2656-2658, 2661-2664 |
| English | 2768, 2877 |
| Finnish | 2390 |
| French | 2821, 2850, 2878, 2899 |
| German | 2772, 2781, 2782, 2816, 2824, 2881, 2882, 2888 |
| Greek | 2867 |
| Haitian Creole | 2510 |
| Hebrew | 2773 |
| Kazakh | 2876 |
| Lithuanian | 2629 |
| Oromo | 2830 |
| Pashto | 2466 |
| Persian | 2554 |
| Polish | 2631, 2695, 2697 |
| Spanish | 2873, 2874, 2892, 2893, 2895, 2896 |
| Swedish | 2729 |
| Turkish | 2827, 2831, 2847 |
