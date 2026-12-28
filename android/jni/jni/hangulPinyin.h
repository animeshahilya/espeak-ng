/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef HANGUL_PINYIN_H
#define HANGUL_PINYIN_H

/*
 * What the Korean, Chinese and Kazakh tiny-voca voices read, which eSpeak's IPA does
 * not say: Korean needs the sound changes between syllables, Chinese whole
 * tones (eSpeak's IPA writes tone 1 and tone 4 alike), Kazakh which consonants
 * are soft.
 *
 * The same records as piper_phonemize (piperPhonemizer.h), but in place of IPA
 * each sound is a symbol of the voice and a capital letter, its second input:
 * 4 * tone + place in the syllable, from A. The place is 0 for an onset, 1 for a
 * glide or vowel, 2 for a coda; the tone 1 to 5 on Chinese glides and vowels,
 * else 0. Words have a space between them: "nAiJxAaʊN." is ni3hao3, said ni2hao3.
 * In Kazakh the letter is B on the vowel with the stress, else A.
 *
 * malloc'd; NULL on failure. eSpeak reads Chinese, and foreign words in all,
 * so the caller holds the lock piper_phonemize needs and expects its voice change.
 */
char *korean_phonemize(const char *text_utf8);
char *chinese_phonemize(const char *text_utf8);
char *kazakh_phonemize(const char *text_utf8);

/* The names these have as readers (natural_phonemize, "reader" in a voice's config). */
#define READER_KOREAN "hangul"
#define READER_CHINESE "pinyin"
#define READER_KAZAKH "kazakh"

#endif
