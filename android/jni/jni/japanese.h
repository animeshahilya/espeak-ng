/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef JAPANESE_H
#define JAPANESE_H

/*
 * Japanese text to the phonemes of the Japanese tiny-voca voices. eSpeak
 * reads kana but no kanji; this reads both with the voice's own dictionary
 * (japanese.dic, built by builders/build_japanese_dict.py of the voices'
 * repository from Open JTalk's, whose readings it follows).
 */

/* UTF-8 path of japanese.dic; NULL when it cannot be read or is damaged. */
void *japanese_open(const char *path);

/* The same records as piper_phonemize (piperPhonemizer.h), malloc'd; NULL on
 * failure. Latin words the dictionary lacks are read as English by eSpeak, so
 * the caller holds the lock piper_phonemize needs and expects its voice change. */
char *japanese_phonemize(const void *japanese, const char *text_utf8);

void japanese_close(void *japanese);

/* Japanese text as kana for eSpeak's own Japanese voice, which has no kanji:
 * pieces of "<place>\x1F<text>\x1E", the place being the code point of the
 * text the piece stands for. Kana, a space after each phrase; Latin words,
 * marks and what the dictionary lacks stay as written. Uses no eSpeak state.
 * malloc'd; NULL when the dictionary cannot be read. */
char *japanese_kana(const char *dictionary, const char *text_utf8);

/* piper_phonemize, or for an absolute path in place of an eSpeak voice the
 * dictionary there, open for this call only (mapped, not read: ~0.1 ms), or
 * for READER_KOREAN, READER_CHINESE and READER_KAZAKH what hangulPinyin.h says. */
char *natural_phonemize(const char *reader, const char *text_utf8, int tie);

#endif
