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

Only dictionary changes can be switched this way. PRs that also change the
engine (Roman numerals, Turkish ordinals, Swedish times and abbreviation
lookup) or a language's phonemes (Danish, Japanese, Russian soft sign) are not
here.

| Language | Pull requests |
|---|---|
| Belarusian | 1509 |
| Dutch | 2648-2664 (12; 2649 merged) |
| Finnish | 2390 |
| French | 2821, 2850 |
| Haitian Creole | 2510 |
| Lithuanian | 2629 |
| Oromo | 2830 |
| Pashto | 2466 |
| Persian | 2554 |
| Polish | 2631, 2695, 2697 |
| Swedish | 2729 |
| Turkish | 2827, 2831, 2847 |
