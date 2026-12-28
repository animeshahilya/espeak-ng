/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * See hangulPinyin.h.
 *
 * Korean: numbers, letters and signs become Hangul, then the rules of
 * Standard Pronunciation change the sounds where syllables meet. The rules and
 * their word lists follow the reader the voices were trained with, that of
 * pocket-voices (datmt24, Apache-2.0), step by step: tests compare the two.
 *
 * Chinese: eSpeak reads the characters (its changes of tone included) and its
 * phoneme names, not its IPA, are turned into initials and finals.
 *
 * Kazakh: from the letters, as the voices were trained (Tiny Voca Kazakh by
 * Smit-TV, Apache-2.0); eSpeak's IPA does not tell its soft consonants.
 *
 * Foreign words in all: eSpeak's English in the nearest sounds of the voice.
 */

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

#include "hangulPinyin.h"
#include "piperPhonemizer.h"

typedef struct {
  char *data;
  size_t len, room;
  int failed;
} out_t;

static void put(out_t *o, const char *s, size_t n) {
  if (o->failed) return;
  if (o->len + n + 1 > o->room) {
    const size_t room = (o->len + n + 1) * 2 + 64;
    char *data = realloc(o->data, room);
    if (data == NULL) {
      o->failed = 1;
      return;
    }
    o->data = data;
    o->room = room;
  }
  memcpy(o->data + o->len, s, n);
  o->len += n;
  o->data[o->len] = '\0';
}

static void puts_(out_t *o, const char *s) { put(o, s, strlen(s)); }

/* A sound, and its tone and place in the syllable as one letter: 4 * tone + place, from A */
enum { ONSET, VOWEL, CODA };
static void put_sound(out_t *o, const char *symbol, int tone, int place) {
  const char letter = (char)('A' + tone * 4 + place);
  puts_(o, symbol);
  put(o, &letter, 1);
}

/* A space between words, never two */
static void put_gap(out_t *o) {
  if (o->len > 0 && o->data[o->len - 1] != ' ') puts_(o, " ");
}

static char *finish(out_t *o) {
  if (o->failed) {
    free(o->data);
    return NULL;
  }
  return o->data != NULL ? o->data : calloc(1, 1);
}

/* ---- pinyin ---- */

typedef struct {
  const char *name, *symbol;
} pair_t;

/* A pinyin syllable in the voice's sounds: glide, vowel, coda */
typedef struct {
  const char *name, *glide, *vowel, *coda;
} final_t;
static const final_t FINAL_SOUNDS[] = {
  {"a", "", "a", ""}, {"o", "", "o", ""}, {"e", "", "ɤ", ""}, {"ai", "", "aɪ", ""}, {"ei", "", "eɪ", ""},
  {"ao", "", "aʊ", ""}, {"ou", "", "oʊ", ""}, {"an", "", "a", "n"}, {"en", "", "ə", "n"}, {"ang", "", "ɑ", "ŋ"},
  {"eng", "", "ə", "ŋ"}, {"ong", "", "o", "ŋ"}, {"er", "", "ɚ", ""}, {"ii", "", "z̩", ""}, {"iii", "", "ʐ̩", ""},
  {"i", "", "i", ""}, {"ia", "j", "a", ""}, {"ie", "j", "e", ""}, {"iao", "j", "aʊ", ""}, {"iou", "j", "oʊ", ""},
  {"ian", "j", "ɛ", "n"}, {"in", "", "i", "n"}, {"iang", "j", "ɑ", "ŋ"}, {"ing", "", "i", "ŋ"}, {"iong", "j", "o", "ŋ"},
  {"u", "", "u", ""}, {"ua", "w", "a", ""}, {"uo", "w", "o", ""}, {"uai", "w", "aɪ", ""}, {"uei", "w", "eɪ", ""},
  {"uan", "w", "a", "n"}, {"uen", "w", "ə", "n"}, {"uang", "w", "ɑ", "ŋ"}, {"ueng", "w", "ə", "ŋ"}, {"v", "", "y", ""},
  {"ve", "ɥ", "e", ""}, {"van", "ɥ", "ɛ", "n"}, {"vn", "", "y", "n"},
};
static const pair_t INITIAL_SOUNDS[] = {
  {"zh", "ʈʂ"}, {"ch", "ʈʂʰ"}, {"sh", "ʂ"}, {"b", "p"}, {"p", "pʰ"}, {"m", "m"}, {"f", "f"}, {"d", "t"}, {"t", "tʰ"},
  {"n", "n"}, {"l", "l"}, {"g", "k"}, {"k", "kʰ"}, {"h", "x"}, {"j", "tɕ"}, {"q", "tɕʰ"}, {"x", "ɕ"}, {"r", "ʐ"},
  {"z", "ts"}, {"c", "tsʰ"}, {"s", "s"},
};
#define FIND(table, s, n) find(table, sizeof(table) / sizeof(*table), s, n)

static const char *find(const pair_t *t, size_t count, const char *s, size_t n) {
  for (size_t i = 0; i < count; i++) {
    if (strlen(t[i].name) == n && memcmp(t[i].name, s, n) == 0) return t[i].symbol;
  }
  return NULL;
}

/* A syllable by its initial (or "") and final; r_ended: with the r of erhua, which takes a coda's place. */
static void put_syllable(out_t *o, const char *initial, const char *final, int tone, int r_ended) {
  const final_t *f = FINAL_SOUNDS;
  while (strcmp(f->name, final) != 0) {
    if (++f == FINAL_SOUNDS + sizeof(FINAL_SOUNDS) / sizeof(*FINAL_SOUNDS)) return;
  }
  const char *vowel = f->vowel, *coda = f->coda, *glide = f->glide;
  if (*initial) {
    if (strchr("bpmf", *initial) != NULL && strcmp(final, "o") == 0) glide = "w"; /* bo is said buo */
    if (strcmp(final, "i") == 0) {
      if (strchr("zcs", *initial) != NULL && initial[1] == '\0') vowel = "z̩";
      else if (strchr("zcsr", *initial) != NULL) vowel = "ʐ̩";
    }
    put_sound(o, FIND(INITIAL_SOUNDS, initial, strlen(initial)), 0, ONSET);
  }
  if (r_ended) {
    if (strcmp(vowel, "aɪ") == 0) vowel = "a";
    else if (strcmp(vowel, "eɪ") == 0 || strcmp(vowel, "z̩") == 0 || strcmp(vowel, "ʐ̩") == 0) vowel = "ə";
    if (*coda == 'n') coda = "";
  }
  if (*glide) put_sound(o, glide, tone, VOWEL);
  put_sound(o, vowel, tone, VOWEL);
  if (*coda) put_sound(o, coda, 0, CODA);
  if (r_ended) put_sound(o, "ɻ", 0, CODA);
}

/* ---- foreign words ---- */

/* An English sound: Chinese initial and what it is without a vowel; Korean the
 * same. A vowel has a class for the Chinese finals and Korean sounds. */
typedef struct {
  const char *name, *zh, *zh_alone, *ko, *ko_alone;
} consonant_t;
typedef struct {
  const char *name;
  char zh; /* a e i o u @, I (ai), U (au) */
  const char *ko;
} vowel_t;

static const consonant_t CONSONANTS[] = {
  {"tS", "ch", "ch iii", "tɕʰA", "tɕʰAiB"}, {"dZ", "zh", "zh iii", "tɕA", "tɕAiB"},
  {"p", "p", "p u", "pʰA", "pʰAɯB"}, {"b", "b", "b u", "pA", "pAɯB"},
  {"t", "t", "t e", "tʰA", "tʰAɯB"}, {"d", "d", "d e", "tA", "tAɯB"},
  {"k", "k", "k e", "kʰA", "kʰAɯB"}, {"g", "g", "g e", "kA", "kAɯB"},
  {"f", "f", "f u", "pʰA", "pʰAɯB"}, {"v", "w", "f u", "pA", "pAɯB"},
  {"T", "s", "s ii", "sA", "sAɯB"}, {"D", "z", "z ii", "tA", "tAɯB"},
  {"s", "s", "s ii", "sA", "sAɯB"}, {"z", "z", "z ii", "tɕA", "tɕAɯB"},
  {"S", "sh", "sh iii", "sAjB", "sAiB"}, {"Z", "r", "r iii", "tɕA", "tɕAiB"},
  {"h", "h", "", "hA", ""}, {"x", "h", "h e", "kʰA", "kʰAɯB"},
  {"m", "m", "m u", "mA", "mC"}, {"n", "n", " en", "nA", "nC"}, {"N", "n", " eng", "nA", "ŋC"},
  {"l", "l", " er", "lA", "lC"}, {"r", "r", "", "lA", ""},
  {"w", "w", "", "wB", ""}, {"j", "j", "", "jB", ""}, /* glides: say_vowel */
};

static const vowel_t VOWELS[] = { /* longer names first */
  {"aI@", 'I', "aBiBʌB"}, {"aU@", 'U', "aBuBʌB"}, {"A:r", 'a', "aB"}, {"O:r", 'o', "oB"},
  {"aI", 'I', "aBiB"}, {"aU", 'U', "aBuB"}, {"eI", 'e', "eBiB"}, {"oU", 'o', "oB"}, {"OI", 'o', "oBiB"},
  {"A@", 'a', "aB"}, {"e@", 'e', "eBʌB"}, {"i@", 'i', "iBʌB"}, {"o@", 'o', "oB"}, {"O@", 'o', "oB"}, {"U@", 'u', "uBʌB"},
  {"@L", 'o', "ɯBlC"}, {"A:", 'a', "aB"}, {"i:", 'i', "iB"}, {"u:", 'u', "uB"}, {"O:", 'o', "oB"}, {"3:", '@', "ʌB"},
  {"aa", 'a', "ɛB"}, {"a#", '@', "ʌB"}, {"a", 'a', "ɛB"}, {"E", 'e', "eB"}, {"I", 'i', "iB"}, {"i", 'i', "iB"},
  {"0", 'a', "oB"}, {"O", 'o', "oB"}, {"o", 'o', "oB"}, {"V", 'a', "ʌB"}, {"U", 'u', "uB"}, {"u", 'u', "uB"},
  {"@", '@', "ʌB"}, {"3", '@', "ʌB"}, {"e", 'e', "eB"}, {"A", 'a', "aB"},
};

/* Chinese finals: glide (none, j, w), vowel class, and with n or ng after it */
static const char *final_of(char vowel, char glide, int nasal) {
  static const char ORDER[] = "aeiou@IU";
  static const char *const FINALS[3][8][3] = {
    {{"a", "an", "ang"}, {"ei", "en", "eng"}, {"i", "in", "ing"}, {"ou", "ong", "ong"},
     {"u", "uen", "ong"}, {"e", "en", "eng"}, {"ai", NULL, NULL}, {"ao", NULL, NULL}},
    {{"ia", "ian", "iang"}, {"ie", "ian", "ing"}, {"i", "in", "ing"}, {"iou", "iong", "iong"},
     {"iou", "vn", "iong"}, {"ie", "in", "ing"}, {"ia", NULL, NULL}, {"iao", NULL, NULL}},
    {{"ua", "uan", "uang"}, {"uei", "uen", "ueng"}, {"uei", "uen", "ueng"}, {"uo", "uen", "ueng"},
     {"u", "uen", "ueng"}, {"uo", "uen", "ueng"}, {"uai", NULL, NULL}, {"ao", NULL, NULL}},
  };
  return FINALS[glide == 'j' ? 1 : glide == 'w' ? 2 : 0][strchr(ORDER, vowel) - ORDER][nasal];
}

/* Initials that Chinese has no "i" after, and their neighbours that it has */
static const char *before_i(const char *initial) {
  static const char *const PAIRS[][2] = {{"k", "q"}, {"g", "j"}, {"h", "x"}, {"s", "x"}, {"z", "j"},
    {"sh", "x"}, {"ch", "q"}, {"zh", "j"}, {"r", "l"}};
  for (size_t i = 0; i < sizeof(PAIRS) / sizeof(*PAIRS); i++) {
    if (strcmp(PAIRS[i][0], initial) == 0) return PAIRS[i][1];
  }
  return initial;
}

static const consonant_t *consonant_at(const char *s) {
  for (size_t i = 0; i < sizeof(CONSONANTS) / sizeof(*CONSONANTS); i++) {
    if (strncmp(s, CONSONANTS[i].name, strlen(CONSONANTS[i].name)) == 0) return &CONSONANTS[i];
  }
  return NULL;
}

static const vowel_t *vowel_at(const char *s) {
  for (size_t i = 0; i < sizeof(VOWELS) / sizeof(*VOWELS); i++) {
    if (strncmp(s, VOWELS[i].name, strlen(VOWELS[i].name)) == 0) return &VOWELS[i];
  }
  return NULL;
}

/* eSpeak's names of English sounds, said in Chinese or Korean ones. */
static void say_foreign(out_t *o, const char *names, size_t length, int korean) {
  char *s = malloc(length + 1);
  if (s == NULL) {
    o->failed = 1;
    return;
  }
  /* Without separators; a tone mark (Chinese adds them) follows a vowel, a "0" or "3" elsewhere is one */
  size_t n = 0;
  for (size_t i = 0; i < length; i++) {
    const char c = names[i];
    if (strchr("_|=%;", c) != NULL) continue;
    if (c >= '0' && c <= '9' && n > 0 && s[n - 1] != ' ' && s[n - 1] != '\'' && s[n - 1] != ',') {
      if ((c != '0' && c != '3') || strchr("aeiouAEIOUV@:L#0123456789", s[n - 1]) != NULL) {
        while (i + 1 < length && names[i + 1] >= '0' && names[i + 1] <= '9') i++;
        continue;
      }
    }
    s[n++] = c;
  }
  s[n] = '\0';
  int stressed = 0;
  const vowel_t *before = NULL; /* the vowel just said, for a stop after it */
  for (const char *p = s; *p;) {
    if (*p == ' ') {
      put_gap(o);
      before = NULL;
      p++;
      continue;
    }
    if (*p == '\'' || *p == ',') {
      stressed = 1;
      p++;
      continue;
    }
    /* consonant, glide, vowel: each may be missing */
    const consonant_t *c = consonant_at(p);
    const char *q = c != NULL ? p + strlen(c->name) : p;
    char glide = 0;
    if (c != NULL && (c->zh[0] == 'w' || (c->zh[0] == 'j' && c->name[0] == 'j'))) {
      glide = c->zh[0];
      if (!korean) c = NULL;
    } else if (*q == 'w' || *q == 'j') {
      glide = *q++;
    }
    while (*q == '\'' || *q == ',') {
      stressed = 1;
      q++;
    }
    const vowel_t *v = vowel_at(q);
    if (v == NULL) { /* a consonant by itself */
      c = consonant_at(p);
      if (c == NULL) {
        p++;
        continue;
      }
      const char *next = p + strlen(c->name);
      const int stop = before != NULL && strchr("ptk", *p) != NULL && c->name[1] == '\0'
          && strchr("IU", before->zh) == NULL && (*next == '\0' || *next == ' ');
      if (!korean && *c->zh_alone) { /* "k e", " en" */
        const char *final = strchr(c->zh_alone, ' ') + 1;
        char initial[3] = "";
        memcpy(initial, c->zh_alone, (size_t)(final - 1 - c->zh_alone));
        put_syllable(o, initial, final, 5, 0);
      }
      if (korean && stop) puts_(o, *p == 'p' ? "p̚C" : *p == 't' ? "t̚C" : "k̚C");
      else if (korean) puts_(o, c->ko_alone);
      before = NULL;
      p = next;
      continue;
    }
    q += strlen(v->name);
    if (korean) {
      /* sh and a glide are one before i */
      if (c != NULL) puts_(o, c->name[0] == 'S' && v->zh == 'i' ? "sA" : c->ko);
      if (glide && c != NULL && c->name[0] != 'w' && c->name[0] != 'j' && c->name[0] != 'v' && !(glide == 'j' && v->zh == 'i')) {
        puts_(o, glide == 'w' ? "wB" : "jB");
      }
      puts_(o, v->ko);
    } else {
      int nasal = 0;
      const char *final = NULL;
      if ((*q == 'n' || *q == 'N' || *q == 'm') && vowel_at(q + 1) == NULL && q[1] != '\'' && q[1] != ',') {
        final = final_of(v->zh, glide, *q == 'N' ? 2 : 1);
        nasal = final != NULL;
      }
      if (final == NULL) final = final_of(v->zh, glide, 0);
      if (c != NULL && c->zh[0] == 'f' && final[0] == 'i') final = "ei";
      put_syllable(o, c == NULL ? "" : final[0] == 'i' ? before_i(c->zh) : c->zh, final, stressed ? 1 : 5, 0);
      if (nasal) {
        if (*q == 'm') put_syllable(o, "m", "u", 5, 0);
        q++;
      }
    }
    stressed = 0;
    before = v;
    p = q;
  }
  free(s);
}

/* The next record of piper_phonemize: its head up to the phonemes, those, and the record after. */
static char *next_record(char *r, char **phonemes, char **end) {
  *end = r != NULL ? strchr(r, PIPER_RECORD_SEP) : NULL;
  if (*end == NULL) return NULL;
  char *p = r;
  for (int f = 0; f < 3 && p != NULL; f++) {
    p = strchr(p, PIPER_FIELD_SEP);
    if (p != NULL) p++;
  }
  if (p == NULL || p > *end) return NULL;
  *phonemes = p;
  return *end + 1;
}

/* ---- Chinese ---- */

static const pair_t INITIALS[] = {
  {"tS;h", "q"}, {"tS;", "j"}, {"S;", "x"}, {"ts.h", "ch"}, {"ts.", "zh"}, {"s.", "sh"}, {"z.", "r"},
  {"tsh", "c"}, {"ts", "z"}, {"ph", "p"}, {"p", "b"}, {"th", "t"}, {"t", "d"}, {"kh", "k"}, {"k", "g"},
  {"X", "h"}, {"m", "m"}, {"f", "f"}, {"n", "n"}, {"l", "l"}, {"s", "s"},
};
static const pair_t OPEN[] = {
  {"A", "a"}, {"ai", "ai"}, {"ei", "ei"}, {"Au", "ao"}, {"ou", "ou"}, {"o-", "e"}, {"@", "e"}, {"@r", "er"},
  {"i", "i"}, {"i.", "i"}, {"i[", "i"}, {"@:", "i"}, {"iA", "ia"}, {"iE", "ie"}, {"E", "ei"}, {"Au", "ao"},
  {"jAu", "iao"}, {"iou", "iou"}, {"u", "u"}, {"wA", "ua"}, {"uA", "ua"}, {"uai", "uai"}, {"wai", "uai"},
  {"uei", "uei"}, {"wei", "uei"}, {"uo", "uo"}, {"wo", "uo"}, {"o", "o"}, {"y", "v"}, {"yE", "ve"},
  {"ong", "ong"}, {"jong", "iong"}, {"iong", "iong"},
  {"N-", "en"}, {"n-", "en"}, {"m-", "en"},
};
static const pair_t WITH_N[] = {
  {"a", "an"}, {"@", "en"}, {"iE", "ian"}, {"i", "in"}, {"ua", "uan"}, {"wa", "uan"}, {"wA", "uan"},
  {"u@", "uen"}, {"wo-", "uen"}, {"y&", "van"}, {"y@", "vn"}, {"yi", "vn"},
};
static const pair_t WITH_NG[] = {
  {"A", "ang"}, {"@", "eng"}, {"iA", "iang"}, {"i", "ing"}, {"o", "ong"}, {"jo", "iong"}, {"io", "iong"}, {"y", "iong"}, {"u", "iong"},
  {"wA", "uang"}, {"uA", "uang"}, {"u@", "ueng"},
};
/* A tone's contour as eSpeak names it, by number; a light one is 5 */
static int tone_of(const char *digits, size_t n) {
  static const char *const CONTOURS[][2] = {{"55", "1"}, {"35", "2"}, {"214", "3"}, {"21", "3"}, {"51", "4"}};
  for (size_t i = 0; i < sizeof(CONTOURS) / sizeof(*CONTOURS); i++) {
    if (strlen(CONTOURS[i][0]) == n && memcmp(CONTOURS[i][0], digits, n) == 0) return CONTOURS[i][1][0] - '0';
  }
  return 5;
}

static int is_stress(char c) { return c == '\'' || c == ','; }

typedef struct {
  const char *initial, *final; /* NULL: none waits */
  int tone;
} waiting_t;

static void say_waiting(out_t *o, waiting_t *w, int r_ended) {
  if (w->final != NULL) put_syllable(o, w->initial, w->final, w->tone, r_ended);
  w->final = NULL;
}

/* One syllable at s (no separators before it), said when it is known whether the r of erhua follows:
 * the length used, 0 if it is none. */
static size_t read_syllable(out_t *o, waiting_t *w, const char *s, const char *end) {
  const char *p = s, *initial = "";
  for (size_t i = 0; i < sizeof(INITIALS) / sizeof(*INITIALS); i++) {
    const size_t n = strlen(INITIALS[i].name);
    if ((size_t)(end - p) > n && memcmp(p, INITIALS[i].name, n) == 0) {
      initial = INITIALS[i].symbol;
      p += n;
      break;
    }
  }
  char vowel[8];
  size_t n = 0;
  while (p < end && !(*p >= '0' && *p <= '9') && *p != ' ' && *p != '(') {
    if (!is_stress(*p) && *p != '|') {
      if (n + 1 >= sizeof(vowel)) return 0;
      vowel[n++] = *p;
    }
    p++;
  }
  vowel[n] = '\0';
  const char *digits = p;
  while (p < end && *p >= '0' && *p <= '9') p++;
  if (p == digits || n == 0) return 0;
  const int tone = tone_of(digits, (size_t)(p - digits));
  if (*initial && vowel[0] == '-') { /* a hummed n or m */
    initial = "";
    memmove(vowel + 1, vowel, n + 1);
    vowel[0] = 'n';
    n++;
  }
  /* y- and w-: written as a vowel after an initial */
  const char *v = vowel;
  if ((v[0] == 'j' && (v[1] == 'i' || v[1] == 'y')) || (v[0] == 'w' && v[1] == 'u')) {
    v++;
    n--;
  }
  const char *open = FIND(OPEN, v, n), *final = NULL;
  if (p < end && *p == 'N') {
    final = FIND(WITH_NG, v, n);
  } else if (p < end && *p == 'n') {
    /* the end of this syllable or the start of the next */
    const char *next = p + 1;
    while (next < end && is_stress(*next)) next++;
    const char c = next < end ? *next : ' ';
    const int onset = c == 'i' || c == 'u' || c == 'y' || (open != NULL && strchr("aAoeE@", c) != NULL);
    if (!onset) final = FIND(WITH_N, v, n);
  }
  if (final != NULL) p++;
  else final = open;
  if (final == NULL) return 0;
  if (strcmp(final, "er") == 0 && !*initial && tone == 5 && w->final != NULL) {
    say_waiting(o, w, 1);
  } else {
    say_waiting(o, w, 0);
    *w = (waiting_t){initial, final, tone};
  }
  return (size_t)(p - s);
}

/* Whether the letter at p is a glide's: j, w or ɥ (C9 A5) */
static int after_glide(const char *p) { return p[-1] == 'j' || p[-1] == 'w' || (unsigned char)p[-1] == 0xA5; }

/* Of the third tones that follow each other in s, up to end, all but the last of a group become
 * second ones (ni3 hao3 is said ni2 hao3): groups of two, the last of a longer run of three.
 * eSpeak's own voice does this only as it makes sound. */
static void third_tones(char *s, const char *end) {
  enum { THIRD = 'A' + 3 * 4 + VOWEL, SECOND = 'A' + 2 * 4 + VOWEL };
  while (s < end) {
    size_t run = 0;
    for (const char *p = s; p < end; p++) {
      if (*p < 'A' || *p > 'Z' || (*p - 'A') % 4 != VOWEL) continue;
      if (*p != THIRD) {
        if (run > 0) break;
        s = (char *)p + 1;
        continue;
      }
      if (!after_glide(p)) run++; /* a syllable is one vowel, and a glide with the same letter before it */
    }
    if (run == 0) return;
    size_t change = run == 1 ? 0 : run == 3 ? 2 : 1, at = 0;
    if (run > 3) run = 2;
    for (; s < end && at < run; s++) {
      if (*s != THIRD) continue;
      if (at < change) *s = SECOND;
      if (!after_glide(s)) at++;
    }
  }
}

char *chinese_phonemize(const char *text_utf8) {
  char *records = piper_phonemize("cmn", text_utf8, 1, PIPER_NAMES);
  if (records == NULL) return NULL;
  out_t o = {0};
  char *p, *end;
  for (char *r = records, *next; (next = next_record(r, &p, &end)) != NULL; r = next) {
    const size_t head = o.len;
    put(&o, r, (size_t)(p - r));
    const size_t start = o.len;
    waiting_t w = {0};
    char *stop = end;
    while (stop > p && strchr(" .,;:?!", stop[-1]) != NULL) stop--;
    while (p < stop) {
      if (*p == '(') { /* (en)...(cmn) */
        char *close = strchr(p, ')');
        if (close == NULL || close >= stop) break;
        const int foreign = strncmp(p, "(cmn", 4) != 0;
        p = close + 1;
        say_waiting(&o, &w, 0);
        if (foreign) {
          char *to = strchr(p, '(');
          if (to == NULL || to > stop) to = stop;
          say_foreign(&o, p, (size_t)(to - p), 0);
          p = to;
        }
        continue;
      }
      if (strchr(" _|',=%", *p) != NULL) {
        if (*p == ' ') {
          say_waiting(&o, &w, 0);
          if (o.len > start) put_gap(&o);
        }
        p++;
        continue;
      }
      const size_t used = read_syllable(&o, &w, p, stop);
      p += used > 0 ? used : 1;
    }
    say_waiting(&o, &w, 0);
    if (o.len > start && !o.failed) {
      for (char *word = o.data + start, *all = o.data + o.len; word < all; word++) { /* in each word, then between them */
        char *to = memchr(word, ' ', (size_t)(all - word));
        if (to == NULL) to = all;
        third_tones(word, to);
        word = to;
      }
      third_tones(o.data + start, o.data + o.len);
      if (o.data[o.len - 1] == ' ') o.len--;
      put(&o, stop, (size_t)(end + 1 - stop));
    } else if (!o.failed) {
      o.len = head;
      o.data[head] = '\0';
    }
  }
  free(records);
  return finish(&o);
}

/* ---- Korean ---- */

/* Hangul syllables: 19 onsets, 21 vowels, 28 codas (0 none), by their place in Unicode */
enum { G, GG, N, D, DD, L, M, B, BB, S, SS, NG, J, JJ, CH, K, T, P, H }; /* onsets */
enum { c_G = 1, c_GG, c_GS, c_N, c_NJ, c_NH, c_D, c_L, c_LG, c_LM, c_LB, c_LS, c_LT, c_LP, c_LH, c_M, c_B, c_BS,
       c_S, c_SS, c_NG, c_J, c_CH, c_K, c_T, c_P, c_H };
enum { v_A, v_AE, v_YA, v_YAE, v_EO, v_E, v_YEO, v_YE, v_O, v_WA, v_WAE, v_OE, v_YO, v_U, v_WO, v_WE, v_WI, v_YU,
       v_EU, v_UI, v_I };

static const char *const ONSETS[] = {"k", "k͈", "n", "t", "t͈", "l", "m", "p", "p͈", "s", "s͈", "", "tɕ", "tɕ͈",
  "tɕʰ", "kʰ", "tʰ", "pʰ", "h"};
static const char *const NUCLEI[] = {"aB", "ɛB", "jBaB", "jBɛB", "ʌB", "eB", "jBʌB", "jBeB", "oB", "wBaB", "wBɛB",
  "wBeB", "jBoB", "uB", "wBʌB", "wBeB", "wBiB", "jBuB", "ɯB", "ɰBiB", "iB"};
static const char *const CODAS[] = {[c_G] = "k̚C", [c_N] = "nC", [c_D] = "t̚C", [c_L] = "lC", [c_M] = "mC",
  [c_B] = "p̚C", [c_NG] = "ŋC"};

/* Words that do not follow the rules, each with its pronunciation written after it */
static const wchar_t STEMS[] =
  L"효과효꽈 성과성꽈 사건사껀 성격성껵 조건조껀 안건안껀 요건요껀 관건관껀 김밥김빱 비빔밥비빔빱 볶음밥볶음빱 문법문뻡 헌법헌뻡 민법민뻡 "
  L"형법형뻡 상법상뻡 불법불뻡 어법어뻡 화법화뻡 수법수뻡 기법기뻡 용법용뻡 세법세뻡 교수법교수뻡 한자한짜 문자문짜 성적성쩍 평가평까 물가물까 "
  L"원가원까 단가단까 정가정까 저가저까 초점초쩜 관점관쩜 장점장쩜 단점단쩜 쟁점쟁쩜 시점시쩜 기점기쩜 중점중쩜 맹점맹쩜 오점오쩜 요점요쩜 "
  L"인권인꿘 주권주꿘 여권여꿘 정권정꿘 증권증꿘 채권채꿘 상권상꿘 물권물꿘 판권판꿘 전권전꿘 성질성찔 본질본찔 음질음찔 물질물찔 물자물짜 "
  L"산길산낄 밤길밤낄 눈길눈낄 물길물낄 길가길까 강가강까 손등손뜽 발등발뜽 손바닥손빠닥 발바닥발빠닥 땅바닥땅빠닥 방바닥방빠닥 손가락손까락 "
  L"발가락발까락 등불등뿔 봄바람봄빠람 신바람신빠람 물결물껼 숨결숨껼 바람결바람껼 눈동자눈똥자 눈병눈뼝 눈빛눈삗 달빛달삗 별빛별삗 불빛불삗 "
  L"봄비봄삐 밤비밤삐 문고리문꼬리 줄넘기줄넘끼 숨바꼭질숨바꼭찔 갈등갈뜽 갈증갈쯩 갈대갈때 결정결쩡 결단결딴 결산결싼 결석결썩 결승결씅 "
  L"결심결씸 결제결쩨 결재결째 결전결쩐 결속결쏙 결집결찝 골수골쑤 골절골쩔 골자골짜 골동품골똥품 달성달썽 말단말딴 말살말쌀 말세말쎄 말소말쏘 "
  L"몰두몰뚜 몰수몰쑤 몰살몰쌀 발달발딸 발전발쩐 발생발쌩 발사발싸 발상발쌍 발송발쏭 별도별또 별세별쎄 별장별짱 별종별쫑 불신불씬 불사불싸 "
  L"살상살쌍 살생살쌩 설득설뜩 설정설쩡 설사설싸 실수실쑤 실제실쩨 실질실찔 실시실씨 실적실쩍 실전실쩐 실습실씁 실증실쯩 실속실쏙 실종실쫑 "
  L"열정열쩡 열쇠열쒜 열대열때 열등열뜽 열도열또 열성열썽 월세월쎄 월등월뜽 일정일쩡 일시일씨 일생일쌩 일대일때 일등일뜽 일당일땅 일종일쫑 "
  L"일주일쭈 일지일찌 일자일짜 일절일쩔 일식일씩 일심일씸 일신일씬 일수일쑤 절대절때 절단절딴 절도절또 절정절쩡 절제절쩨 절실절씰 질서질써 "
  L"질주질쭈 철도철또 철저철쩌 철수철쑤 철사철싸 철제철쩨 출장출짱 출석출썩 출산출싼 출생출쌩 출동출똥 출전출쩐 칠십칠씹 팔십팔씹 팔도팔또 "
  L"팔자팔짜 탈선탈썬 탈주탈쭈 탈세탈쎄 탈수탈쑤 필수필쑤 할당할땅 할증할쯩 혈당혈땅 활동활똥 색연필색년필 물약물략 알약알략 서울역서울력 "
  L"부산역부산녁 대전역대전녁 강남역강남녁 용산역용산녁 수원역수원녁 시청역시청녁 인천역인천녁 신촌역신촌녁 한여름한녀름 늦여름늦녀름 식용유식용뉴 "
  L"휘발유휘발류 윤활유윤활류 솜이불솜니불 홑이불홑니불 맨입맨닙 앞일앞닐 뒷일뒷닐 옛이야기옛니야기 막일막닐 헛일헛닐 큰일큰닐 별일별릴 할일할릴 "
  L"볼일볼릴 집안일집안닐 들일들릴 밭일밭닐 논일논닐 부엌일부엌닐 밭이랑밭니랑 내복약내복냑 눈요기눈뇨기 불여우불려우 콩엿콩녇 물엿물렫 담요담뇨 "
  L"핵융합핵늉합 영업용영업뇽 교육용교육뇽 가정용가정뇽 학생용학생뇽 성인용성인뇽 개인용개인뇽 국민연금국민년금 한국영화한국녕화 신여성신녀성 "
  L"송별연송별련 발연기발련기 백육백뉵 천육천뉵 만육만뉵 팔육팔륙 맛있마싰 멋있머싰 맛없마덦 멋없머덦 끝없끄덦 값없가벖 넋없너겂 겉옷거돋 "
  L"헛웃음허두슴 값어치가버치 꽃위꼬뒤 밭아래바다래 부엌안부어간 옷안오단 무릎아래무르바래 넓죽넙죽 넓적넙적 넓둥글넙둥글 생산량생산냥 "
  L"결단력결딴녁 공권력공꿘녁 판단력판단녁 추진력추진녁 표현력표현녁 정신력정신녁 생존력생존녁 동원령동원녕 상견례상견녜 입원료입원뇨 운반료운반뇨 "
  L"통신료통신뇨 이원론이원논 의견란의견난 임진란임진난 횡단로횡단노 구근류구근뉴 발전량발쩐냥 신문로신문노 ";
static const wchar_t NOUN_STEMS[] =
  L"대가대까 전과전꽈 창가창까 잠자리잠짜리 ";
static const wchar_t LEXICAL_UI[] =
  L"주의 회의 정의 동의 예의 거의 강의 협의 문의 논의 심의 건의 항의 이의 의의 성의 편의 취의 진의 고의 호의 선의 악의 도의 결의 "
  L"제의 토의 모의 상의 하의 명의 대의 자의 타의 본의 실의 발의 전의 유의 무의 ";
static const wchar_t NASAL_VERBS[] =
  L"신 안 감 남 담 삼 심 넘 숨 검 참 품 뿜 더듬 다듬 머금 보듬 껴안 끌어안 되감 휘감 갈아신 뛰어넘 ";
static const wchar_t PURE_NASAL_VERBS[] = L"남 담 숨 넘 심 품 뿜 더듬 다듬 머금 보듬 껴안 끌어안 되감 휘감 갈아신 뛰어넘 ";
static const wchar_t VERB_ENDINGS[] =
  L"다 고서 고도 고는 고야 지만 지요 죠 자고 자마자 도록 던 던데 더니 더라 더라도 거든 거나 거니 겠 습 잖아 ";
static const wchar_t BARE_ENDINGS[] = L"고 지 게 자 ";
static const wchar_t PARTICLES[] =
  L"에서 으로 까지 부터 처럼 보다 마저 조차 밖에 이다 이야 이에요 예요 이었 였 이라 이나 이며 이고 이지 인 일 "
  L"들 이 가 은 는 을 를 도 만 에 로 과 와 의 야 다 라 ";
static const wchar_t SALM_PARTICLES[] = L"도 과 만 까지 조차 밖에 처럼 보다 부터 마저 ";
static const wchar_t L_TENSE_ENDINGS[] = L"수록 지라도 지언정 진대 밖에 걸 걸요 게 게요 ";
static const wchar_t BOUND_NOUNS[] = L"것 거 걸 게 수 줄 데 바 듯 적 지 대로 ";
static const wchar_t TENS_WORDS[] = L"열 스물 서른 마흔 쉰 예순 일흔 여든 아흔 ";

/* In a list of words, each followed by a space: is s one of them; does it start with one (its length) */
static int listed(const wchar_t *list, const wchar_t *s, int n) {
  for (const wchar_t *w = list, *e; (e = wcschr(w, L' ')) != NULL; w = e + 1) {
    if (e - w == n && wcsncmp(w, s, (size_t)n) == 0) return 1;
  }
  return 0;
}

static int starts_with_one(const wchar_t *list, const wchar_t *s, int n) {
  int best = 0;
  for (const wchar_t *w = list, *e; (e = wcschr(w, L' ')) != NULL; w = e + 1) {
    const int k = (int)(e - w);
    if (k > best && k <= n && wcsncmp(w, s, (size_t)k) == 0) best = k;
  }
  return best;
}

/* What follows an entry of a list whose words are written twice, spelled and said; NULL if s is none */
static const wchar_t *said_as(const wchar_t *list, const wchar_t *s, int n) {
  for (const wchar_t *w = list, *e; (e = wcschr(w, L' ')) != NULL; w = e + 1) {
    if (e - w == 2 * n && wcsncmp(w, s, (size_t)n) == 0) return w + n;
  }
  return NULL;
}

static int is_hangul(uint32_t c) { return c >= 0xAC00 && c <= 0xD7A3; }

typedef struct {
  int on, nu, co;
} syl_t;

static syl_t parts(wchar_t c) {
  const int s = c - 0xAC00;
  return (syl_t){s / 588, s % 588 / 28, s % 28};
}

static wchar_t whole(syl_t s) { return (wchar_t)(0xAC00 + s.on * 588 + s.nu * 28 + s.co); }

/* Tense, aspirated onsets of plain ones; -1 if there is none */
static int tense(int on) { return on == G ? GG : on == D ? DD : on == B ? BB : on == S ? SS : on == J ? JJ : -1; }
static int aspirated(int on) { return on == G ? K : on == D ? T : on == J ? CH : -1; }

static int onset_of(int coda) { /* a single coda as the next syllable's onset */
  static const int8_t MOVED[] = {-1, G, GG, -1, N, -1, -1, D, L, -1, -1, -1, -1, -1, -1, -1, M, B, -1, S, SS, NG, J,
    CH, K, T, P, H};
  return MOVED[coda];
}

/* Two consonants under a syllable: what stays, what moves on before a vowel */
static int split_coda(int coda, int *stays, int *moves) {
  switch (coda) {
  case c_GS: *stays = c_G; *moves = SS; return 1;
  case c_NJ: *stays = c_N; *moves = J; return 1;
  case c_NH: *stays = 0; *moves = N; return 1;
  case c_LG: *stays = c_L; *moves = G; return 1;
  case c_LM: *stays = c_L; *moves = M; return 1;
  case c_LB: *stays = c_L; *moves = B; return 1;
  case c_LS: *stays = c_L; *moves = SS; return 1;
  case c_LT: *stays = c_L; *moves = T; return 1;
  case c_LP: *stays = c_L; *moves = P; return 1;
  case c_LH: *stays = 0; *moves = L; return 1;
  case c_BS: *stays = c_B; *moves = SS; return 1;
  }
  return 0;
}

static int neutral(int coda) { /* the seven codas that are said */
  switch (coda) {
  case c_GG: case c_K: return c_G;
  case c_S: case c_SS: case c_J: case c_CH: case c_T: case c_H: return c_D;
  case c_P: return c_B;
  }
  return coda;
}

static int plain_gdsj(int on) { return on == G || on == D || on == S || on == J; }

#define MAX_WORD 64

/* A word of Hangul by the rules of Standard Pronunciation; the article numbers are theirs. */
static void say_word(out_t *o, const wchar_t *written, int n, int tense_first) {
  wchar_t w[MAX_WORD + 1];
  syl_t s[MAX_WORD + 1];
  wmemcpy(w, written, (size_t)n);
  w[n] = 0;
  const int keeps_ui = listed(LEXICAL_UI, w, n); /* 주의, not a particle 의 (the list has what else ends in it) */
  const int ends_jui = n >= 2 && w[n - 2] == L'주' && w[n - 1] == L'의';
  for (int k = n < 4 ? n : 4; k >= 2; k--) {
    const wchar_t *said = said_as(STEMS, w, k);
    if (said != NULL) {
      wmemcpy(w, said, (size_t)k);
      goto spelled;
    }
  }
  for (int k = n < 3 ? n : 3; k >= 2; k--) {
    const wchar_t *said = said_as(NOUN_STEMS, w, k);
    if (said != NULL && (k == n || starts_with_one(PARTICLES, w + k, n - k))) {
      wmemcpy(w, said, (size_t)k);
      break;
    }
  }
spelled:
  for (int i = 0; i < n; i++) s[i] = parts(w[i]);
  if (tense_first && tense(s[0].on) >= 0) s[0].on = tense(s[0].on);

  /* 24: a verb's stem in n or m makes its ending tense */
  for (int k = n - 1 < 3 ? n - 1 : 3; k >= 1; k--) {
    if (!listed(NASAL_VERBS, w, k)) continue;
    if (tense(s[k].on) >= 0 && (starts_with_one(VERB_ENDINGS, w + k, n - k)
        || (listed(PURE_NASAL_VERBS, w, k) && listed(BARE_ENDINGS, w + k, n - k)))) s[k].on = tense(s[k].on);
    break;
  }
  /* 27: so does the future -l */
  for (int i = 0; i + 1 < n; i++) {
    if (s[i].co == c_L && tense(s[i + 1].on) >= 0 && (listed(L_TENSE_ENDINGS, w + i + 1, n - i - 1)
        || (w[i] == L'을' && listed(L"지 지도 지는 ", w + i + 1, n - i - 1)))) s[i + 1].on = tense(s[i + 1].on);
  }
  /* 5: the particle ui is said e */
  if (n >= 2 && w[n - 1] == L'의' && !keeps_ui && !ends_jui) s[n - 1].nu = v_E;

  for (int i = 0; i + 1 < n; i++) { /* 12: h joins the sound beside it, or goes */
    syl_t *a = &s[i], *b = &s[i + 1];
    if (a->co == c_H || a->co == c_NH || a->co == c_LH) {
      const int rest = a->co == c_H ? 0 : a->co == c_NH ? c_N : c_L;
      if (b->on == NG) {
        if (a->co != c_H) b->on = a->co == c_NH ? N : L;
        a->co = 0;
      } else if (aspirated(b->on) >= 0) {
        b->on = aspirated(b->on);
        a->co = rest;
      } else if (b->on == S) {
        b->on = SS;
        a->co = rest;
      } else if (b->on == N) {
        a->co = a->co == c_LH ? c_L : c_N;
      }
    } else if (b->on == H && a->co != 0) {
      const int i_like = b->nu == v_I || (b->nu == v_YEO && (b->co == 0 || b->co == c_SS));
      int stays = 0, on = -1;
      switch (a->co) {
      case c_D: case c_T: on = i_like ? CH : T; break;
      case c_LT: on = i_like ? CH : T; stays = c_L; break;
      case c_G: case c_GG: case c_K: case c_GS: on = K; break;
      case c_S: case c_SS: case c_CH: on = T; break;
      case c_B: case c_P: case c_BS: on = P; break;
      case c_J: on = CH; break;
      case c_NJ: on = CH; stays = c_N; break;
      case c_LG: on = K; stays = c_L; break;
      case c_LB: case c_LP: on = P; stays = c_L; break;
      }
      if (on >= 0) {
        b->on = on;
        a->co = stays;
      }
    }
  }
  for (int i = 0; i + 1 < n; i++) { /* 17: t before i is ch */
    syl_t *a = &s[i], *b = &s[i + 1];
    if (b->on != NG || !(b->nu == v_I || (b->nu == v_YEO && (b->co == 0 || b->co == c_SS)))) continue;
    if (a->co == c_D) b->on = J, a->co = 0;
    else if (a->co == c_T) b->on = CH, a->co = 0;
    else if (a->co == c_LT) b->on = CH, a->co = c_L;
  }
  for (int i = 0; i + 1 < n; i++) { /* 29: an n comes in */
    syl_t *a = &s[i], *b = &s[i + 1];
    if (a->co == 0 || b->on != NG) continue;
    if (b->nu == v_I && b->co == c_P) b->on = N;
    else if (whole(*a) == L'십' && whole(*b) == L'육') b->on = N;
    else if (i + 2 < n) {
      const wchar_t two[] = {whole(*b), whole(s[i + 2])}, prev[] = {i > 0 ? whole(s[i - 1]) : L' ', whole(*a)};
      if ((two[0] == L'열' && two[1] == L'차') || (listed(L"여섯 일곱 여덟 ", two, 2)
          && (listed(TENS_WORDS, prev + 1, 1) || listed(TENS_WORDS, prev, 2)))) b->on = N;
    }
  }
  for (int i = 0; i + 1 < n; i++) { /* 13, 14: a coda moves to the vowel after it */
    syl_t *a = &s[i], *b = &s[i + 1];
    if (a->co == 0 || b->on != NG || split_coda(a->co, &a->co, &b->on)) continue;
    if (a->co != c_NG && a->co != c_H) b->on = onset_of(a->co), a->co = 0;
  }
  for (int i = 0; i < n; i++) { /* 10, 11, 25: one of two consonants stays */
    syl_t *a = &s[i], *b = i + 1 < n ? &s[i + 1] : NULL;
    const int plain = b != NULL && plain_gdsj(b->on);
    switch (a->co) {
    case c_LG:
      if (b != NULL && b->on == G && !wcschr(L"닭흙칡삵", whole(*a))) b->on = GG, a->co = c_L;
      else a->co = c_G;
      break;
    case c_LB:
      if (whole(*a) == L'밟') {
        a->co = c_B;
        break;
      }
      if (plain && !(i > 0 && whole(s[i - 1]) == L'여' && whole(*a) == L'덟')) b->on = tense(b->on);
      a->co = c_L;
      break;
    case c_LT:
      if (plain) b->on = tense(b->on);
      a->co = c_L;
      break;
    case c_NJ:
      if (plain) b->on = tense(b->on);
      a->co = c_N;
      break;
    case c_LM: {
      wchar_t rest[MAX_WORD + 1];
      for (int k = i + 1; k < n; k++) rest[k - i - 1] = whole(s[k]);
      const int noun = whole(*a) == L'삶' && starts_with_one(SALM_PARTICLES, rest, n - i - 1);
      const int passive = b != NULL && whole(*b) == L'기' && i + 2 < n;
      if (plain && !noun && !passive) b->on = tense(b->on);
      a->co = c_M;
      break;
    }
    case c_GS: a->co = c_G; break;
    case c_NH: a->co = c_N; break;
    case c_LS: case c_LH: a->co = c_L; break;
    case c_LP: case c_BS: a->co = c_B; break;
    }
  }
  for (int i = 0; i < n; i++) s[i].co = neutral(s[i].co); /* 8, 9 */
  for (int i = 0; i + 1 < n; i++) {
    syl_t *a = &s[i], *b = &s[i + 1];
    if ((a->co == c_G || a->co == c_D || a->co == c_B) && tense(b->on) >= 0) b->on = tense(b->on); /* 23 */
  }
  for (int i = 0; i + 1 < n; i++) { /* 18, 19: nasals */
    syl_t *a = &s[i], *b = &s[i + 1];
    const int nasal = a->co == c_G ? c_NG : a->co == c_D ? c_N : a->co == c_B ? c_M : 0;
    if (nasal && (b->on == L || b->on == N || b->on == M)) {
      a->co = nasal;
      if (b->on == L) b->on = N;
    } else if ((a->co == c_M || a->co == c_NG) && b->on == L) b->on = N;
  }
  for (int i = 0; i + 1 < n; i++) { /* 20: n beside l */
    if (s[i].co == c_L && s[i + 1].on == N) s[i + 1].on = L;
    else if (s[i].co == c_N && s[i + 1].on == L) s[i].co = c_L;
  }
  for (int i = 0; i < n; i++) { /* 5 */
    syl_t *a = &s[i];
    if ((a->on == J || a->on == JJ || a->on == CH) && a->nu == v_YEO) a->nu = v_EO;
    else if (a->on != NG && a->on != L && a->nu == v_YE) a->nu = v_E;
    else if (a->nu == v_UI && (a->on != NG || i > 0)) a->nu = v_I;
    if (a->on != NG) put_sound(o, ONSETS[a->on], 0, ONSET);
    puts_(o, NUCLEI[a->nu]);
    if (a->co && CODAS[a->co] != NULL) puts_(o, CODAS[a->co]);
  }
}

typedef struct {
  out_t o;
  wchar_t word[MAX_WORD];
  int n;
  int after_l; /* the word before ends in l */
} korean_t;

/* 27: what follows a word in -l, as in "hal su": is it a noun that turns tense? */
static int is_bound(const wchar_t *w, int n) {
  if (listed(BOUND_NOUNS, w, n)) return 1;
  for (int k = n < 2 ? n : 2; k >= 1; k--) {
    if (!listed(BOUND_NOUNS, w, k)) continue;
    if (w[0] == L'듯' && k == 1 && n > 1 && wcschr(L"하해싶", w[1])) return 1;
    if (starts_with_one(PARTICLES, w + k, n - k)) return 1;
  }
  return 0;
}

static void end_word(korean_t *k) {
  if (k->n == 0) return;
  put_gap(&k->o);
  say_word(&k->o, k->word, k->n, k->after_l && is_bound(k->word, k->n));
  k->after_l = parts(k->word[k->n - 1]).co == c_L;
  k->n = 0;
}

/* Hangul, and spaces that end words */
static void hangul(korean_t *k, const wchar_t *s) {
  for (; *s; s++) {
    if (*s == L' ' || k->n == MAX_WORD) end_word(k);
    if (*s != L' ') k->word[k->n++] = *s;
  }
}

static void hangul_char(korean_t *k, wchar_t c) {
  const wchar_t s[] = {c, 0};
  hangul(k, s);
}

/* A word eSpeak reads in English; with a sign in "ko", only its English part */
static void foreign(korean_t *k, const char *voice, const char *text) {
  end_word(k);
  char *records = piper_phonemize(voice, text, 0, PIPER_NAMES), *p, *end;
  const int all = strcmp(voice, "ko") != 0;
  for (char *r = records, *next; r != NULL && (next = next_record(r, &p, &end)) != NULL; r = next) {
    while (end > p && strchr(" .,;:?!", end[-1]) != NULL) end--;
    char *open = all ? p : strstr(p, "(en)");
    if (open == NULL || open >= end) continue;
    if (!all) p = open + 4;
    char *close = all ? NULL : strchr(p, '(');
    put_gap(&k->o);
    say_foreign(&k->o, p, (size_t)((close != NULL && close < end ? close : end) - p), 1);
  }
  free(records);
  k->after_l = 0;
}

static const wchar_t DIGITS[] = L"영일이삼사오육칠팔구";

/* Sino-Korean: 12345 is man icheon sambaek sasibo */
static void sino(korean_t *k, const char *d, int n) {
  while (n > 1 && *d == '0') d++, n--;
  if (n > 20) {
    for (int i = 0; i < n; i++) hangul_char(k, DIGITS[d[i] - '0']);
    return;
  }
  if (n == 1 && *d == '0') {
    hangul(k, L"영");
    return;
  }
  int said = 0;
  for (int i = 0; i < n;) { /* a group of four at a time */
    const int left = (n - i - 1) / 4, group = i;
    int value = 0;
    do value = value * 10 + d[i++] - '0'; while ((n - i) % 4 != 0);
    if (value == 0) continue;
    if (said) hangul(k, L" ");
    said = 1;
    if (!(left == 1 && value == 1 && group == 0)) { /* 10000 is man, not ilman */
      for (int unit = 1000, u = 0; unit > 0; unit /= 10, u++) {
        const int x = value / unit % 10;
        if (x == 0) continue;
        if (x > 1 || unit == 1) hangul_char(k, DIGITS[x]);
        if (unit > 1) hangul_char(k, L"천백십"[u]);
      }
    }
    if (left > 0) hangul_char(k, L"만억조경"[left - 1]);
  }
}

/* Digit by digit, as in a telephone number */
static void digits_apart(korean_t *k, const char *d, int n, int phone) {
  for (int i = 0; i < n; i++) hangul_char(k, phone && d[i] == '0' ? L'공' : DIGITS[d[i] - '0']);
}

/* The native numbers before what is counted, 1 to 99 */
static void native(korean_t *k, int value) {
  static const wchar_t *const TENS[] = {L"", L"열", L"스물", L"서른", L"마흔", L"쉰", L"예순", L"일흔", L"여든", L"아흔"};
  static const wchar_t *const ONES[] = {L"", L"한", L"두", L"세", L"네", L"다섯", L"여섯", L"일곱", L"여덟", L"아홉"};
  if (value == 20) {
    hangul(k, L"스무");
    return;
  }
  hangul(k, TENS[value / 10]);
  hangul(k, ONES[value % 10]);
}

/* Counted with native numbers; the ones that only begin like them; what may follow a counter */
static const wchar_t COUNTERS[] =
  L"번째 시간 마리 그릇 켤레 자루 송이 그루 포기 조각 덩어리 덩이 가닥 마디 방울 봉지 상자 다발 묶음 모금 숟가락 바퀴 걸음 발짝 군데 가지 "
  L"차례 세트 스푼 명 살 시 달 해 개 권 병 잔 대 채 벌 알 통 척 편 곡 줄 칸 겹 곳 밤 팀 쌍 짝 판 팩 캔 컵 배 놈 돌 장 번 ";
static const wchar_t NOT_COUNTERS[] = L"개월 개국 개년 개소 개교 달러 번지 해리 통화 ";
static const wchar_t AFTER_COUNTER[] =
  L"짜리 어치 동안 정도 이상 이하 미만 초과 이내 이전 이후 가량 남짓 씩 쯤 간 째 전 후 뒤 안 밖 내 외 중 당 별 경 여 에서 에게 한테 께 으로 로 까지 부터 마다 보다 처럼 같이 조차 마저 밖에 나마 이 야 라 였 입 예 은 는 가 을 를 의 에 와 과 도 만 나 고 며 면 지 다 네 요 군 ";

/* Written after a number in Latin letters or signs */
static const struct { const char *sign; const wchar_t *said; } UNITS[] = {
  {"km/h", L"킬로미터"}, {"kbps", L"킬로비피에스"}, {"Mbps", L"메가비피에스"}, {"Gbps", L"기가비피에스"}, {"kcal", L"킬로칼로리"},
  {"GHz", L"기가헤르츠"}, {"MHz", L"메가헤르츠"}, {"kHz", L"킬로헤르츠"}, {"kWh", L"킬로와트시"}, {"mAh", L"밀리암페어시"},
  {"Hz", L"헤르츠"}, {"km", L"킬로미터"}, {"cm", L"센티미터"}, {"mm", L"밀리미터"}, {"kg", L"킬로그램"}, {"mg", L"밀리그램"},
  {"ml", L"밀리리터"}, {"mL", L"밀리리터"}, {"TB", L"테라바이트"}, {"GB", L"기가바이트"}, {"MB", L"메가바이트"}, {"KB", L"킬로바이트"},
  {"kB", L"킬로바이트"}, {"dB", L"데시벨"}, {"kW", L"킬로와트"}, {"ms", L"밀리초"}, {"px", L"픽셀"}, {"m", L"미터"}, {"g", L"그램"},
  {"L", L"리터"}, {"l", L"리터"}, {"W", L"와트"}, {"V", L"볼트"},
};

static int is_digit(uint32_t c) { return c >= '0' && c <= '9'; }
static int is_latin(uint32_t c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= 0xC0 && c < 0x250 && c != 0xD7 && c != 0xF7); }
static int is_space(uint32_t c) { return c == ' ' || (c >= 9 && c <= 13) || c == 0xA0 || (c >= 0x2000 && c <= 0x200B) || c == 0x202F || c == 0x3000; }

/* Digits from c[i], at most room; how many */
static int digits_at(const uint32_t *c, int n, int i, char *to, int room) {
  int k = 0;
  while (i + k < n && k < room && is_digit(c[i + k])) {
    if (to != NULL) to[k] = (char)c[i + k];
    k++;
  }
  return k;
}

static int number_of(const char *d, int n) {
  int v = 0;
  for (int i = 0; i < n && v < 100000; i++) v = v * 10 + d[i] - '0';
  return v;
}

static const wchar_t *currency(uint32_t c) {
  return c == '$' ? L"달러" : c == 0x20A9 ? L"원" : c == 0x20AC ? L"유로" : c == 0xA3 ? L"파운드" : c == 0xA5 ? L"엔" : NULL;
}

#define MAX_DIGITS 64

/* The number at c[i] with what belongs to it; the index after them.
 * What follows in Hangul belongs to the last word (10:30-e). */
static int read_number(korean_t *k, const uint32_t *c, int n, int i, const wchar_t *money) {
  char d[MAX_DIGITS + 1], e[8];
  int count = digits_at(c, n, i, d, MAX_DIGITS), at = i + count;
  if (count <= 3) { /* 1,234,567 */
    while (at < n && c[at] == ',' && digits_at(c, n, at + 1, NULL, 4) == 3 && count + 3 <= MAX_DIGITS) {
      count += digits_at(c, n, at + 1, d + count, 3);
      at += 4;
    }
  }
  const uint32_t sign = at < n ? c[at] : 0;
  const int second = at + 1 < n ? digits_at(c, n, at + 1, e, 7) : 0;
  if (sign == ':' && count <= 2 && second == 2 && number_of(d, count) <= 24 && number_of(e, 2) < 60) { /* 10:30 */
    const int hour = number_of(d, count), minute = number_of(e, 2);
    if (hour > 0) native(k, hour);
    else hangul(k, L"영");
    hangul(k, L" 시");
    if (minute > 0) hangul(k, L" "), sino(k, e, 2), hangul(k, L" 분");
    at += 3;
    if (at + 2 < n && c[at] == ':' && digits_at(c, n, at + 1, e, 3) == 2) {
      hangul(k, minute == 0 ? L" 영 분 " : L" ");
      sino(k, e, 2);
      hangul(k, L" 초");
      at += 3;
    }
    return at;
  }
  if (sign == '-' && second > 0) {
    int third = at + 1 + second;
    char f[8];
    const int last = third + 1 < n && c[third] == '-' ? digits_at(c, n, third + 1, f, 7) : 0;
    if (count == 4 && second <= 2 && last > 0 && last <= 2) { /* 2026-12-26 */
      sino(k, d, count), hangul(k, L" 년 ");
      const int month = number_of(e, second);
      if (month == 6) hangul(k, L"유");
      else if (month == 10) hangul(k, L"시");
      else sino(k, e, second);
      hangul(k, L"월 "), sino(k, f, last), hangul(k, L" 일");
      return third + 1 + last;
    }
    if (last > 0 || d[0] == '0') { /* 010-1234-5678 */
      digits_apart(k, d, count, 1);
      while (at + 1 < n && c[at] == '-' && is_digit(c[at + 1])) {
        const int m = digits_at(c, n, at + 1, d, MAX_DIGITS);
        hangul(k, L" ");
        digits_apart(k, d, m, 1);
        at += 1 + m;
      }
      return at;
    }
  }
  if (sign == '/' && second > 0 && second <= 2 && count <= 2 && number_of(d, count) < number_of(e, second)) { /* 1/2 */
    sino(k, e, second), hangul(k, L" 분의 "), sino(k, d, count);
    return at + 1 + second;
  }
  if (count > 1 && d[0] == '0') {
    digits_apart(k, d, count, 1);
    return at;
  }
  if (sign == '.' && second > 0) { /* 3.14, 1.2.3 */
    sino(k, d, count);
    while (at + 1 < n && c[at] == '.' && is_digit(c[at + 1])) {
      const int m = digits_at(c, n, at + 1, d, MAX_DIGITS);
      hangul(k, L" 점 ");
      digits_apart(k, d, m, 0);
      at += 1 + m;
    }
    count = 0;
  }
  if (money != NULL) {
    if (count > 0) sino(k, d, count);
    if (at < n && is_hangul(c[at]) && wcschr(L"만억조", (wchar_t)c[at])) hangul_char(k, (wchar_t)c[at++]);
    hangul(k, L" "), hangul(k, money);
    return at;
  }
  /* what is counted, perhaps after a space */
  int from = at + (at + 1 < n && is_space(c[at]) && c[at] != '\n' && is_hangul(c[at + 1])), m = 0;
  wchar_t next[16];
  while (from + m < n && m < 15 && is_hangul(c[from + m])) next[m] = (wchar_t)c[from + m], m++;
  next[m] = 0;
  if (count > 0) {
    const int value = number_of(d, count);
    int unit = starts_with_one(NOT_COUNTERS, next, m) ? 0 : starts_with_one(COUNTERS, next, m);
    if (unit > 0 && unit < m && !starts_with_one(AFTER_COUNTER, next + unit, m - unit)) unit = 0;
    const int month = m > 0 && next[0] == L'월' ? value : 0;
    if (unit == 2 && value == 1 && next[0] == L'번') hangul(k, L"첫"); /* first */
    else if (unit > 0 && value >= 1 && value <= 99) native(k, value);
    else if (month == 6) hangul(k, L"유");
    else if (month == 10) hangul(k, L"시");
    else if (value == 1 && next[0] == L'만' && m > 0) { /* 10000 */
    } else sino(k, d, count);
    if (month > 0 && month <= 12) return from;
  }
  if (m > 0) {
    if (!wcschr(L"만억조", next[0])) hangul(k, L" ");
    return from;
  }
  /* units */
  from = at + (at + 1 < n && c[at] == ' ' && is_latin(c[at + 1]));
  for (size_t u = 0; u < sizeof(UNITS) / sizeof(*UNITS); u++) {
    const int length = (int)strlen(UNITS[u].sign);
    int j = 0;
    while (j < length && from + j < n && c[from + j] == (uint32_t)(uint8_t)UNITS[u].sign[j]) j++;
    if (j == length && (from + j == n || !is_latin(c[from + j]))) {
      hangul(k, L" "), hangul(k, UNITS[u].said);
      return from + j; /* a particle may follow */
    }
  }
  if (at < n && (c[at] == '~' || c[at] == 0x301C || c[at] == 0xFF5E) && at + 1 < n && is_digit(c[at + 1])) {
    hangul(k, L"에서 ");
    return at + 1;
  }
  return at;
}

static const struct { uint16_t sign; const wchar_t *said; } SIGNS[] = {
  {'%', L" 퍼센트"}, {0x2103, L" 도"}, {0x2109, L" 화씨 도"}, {0xB0, L" 도"}, {'+', L" 플러스 "}, {'=', L" 는 "}, {'@', L" 골뱅이 "},
  {'#', L" 샵 "}, {'&', L" 앤드 "}, {'*', L" 별표 "}, {'/', L" 슬래시 "}, {'\\', L" 역슬래시 "}, {'_', L" 밑줄 "}, {0xD7, L" 곱하기 "},
  {0xF7, L" 나누기 "}, {'<', L" 보다 작은 "}, {'>', L" 보다 큰 "},
};

/* Letters by themselves (moving by character): their names; kkk as it is laughed */
static int read_jamo(korean_t *k, const uint32_t *c, int n, int i) {
  static const wchar_t *const NAMES[] = {L"기역", L"쌍기역", L"기역시옷", L"니은", L"니은지읒", L"니은히읗", L"디귿", L"쌍디귿",
    L"리을", L"리을기역", L"리을미음", L"리을비읍", L"리을시옷", L"리을티읕", L"리을피읖", L"리을히읗", L"미음", L"비읍", L"쌍비읍",
    L"비읍시옷", L"시옷", L"쌍시옷", L"이응", L"지읒", L"쌍지읒", L"치읓", L"키읔", L"티읕", L"피읖", L"히읗"};
  const uint32_t j = c[i];
  int run = 1;
  while (i + run < n && c[i + run] == j) run++;
  if (j >= 0x314F) { /* a vowel says itself */
    for (int r = 0; r < run; r++) hangul_char(k, whole((syl_t){NG, (int)(j - 0x314F), 0}));
  } else if (run > 1 && (j == 0x314B || j == 0x314E)) {
    for (int r = 0; r < run && r < 5; r++) hangul_char(k, j == 0x314B ? L'크' : L'흐');
  } else {
    for (int r = 0; r < run; r++) hangul(k, L" "), hangul(k, NAMES[j - 0x3131]);
    hangul(k, L" ");
  }
  return i + run;
}

static int to_utf8(uint32_t c, char *to) {
  if (c < 0x80) return to[0] = (char)c, 1;
  if (c < 0x800) return to[0] = (char)(0xC0 | c >> 6), to[1] = (char)(0x80 | (c & 63)), 2;
  if (c < 0x10000) {
    return to[0] = (char)(0xE0 | c >> 12), to[1] = (char)(0x80 | (c >> 6 & 63)), to[2] = (char)(0x80 | (c & 63)), 3;
  }
  to[0] = (char)(0xF0 | c >> 18), to[1] = (char)(0x80 | (c >> 12 & 63)), to[2] = (char)(0x80 | (c >> 6 & 63));
  return to[3] = (char)(0x80 | (c & 63)), 4;
}

/* Text without marks */
static void read_korean(korean_t *k, const uint32_t *c, int n) {
  for (int i = 0; i < n;) {
    const uint32_t x = c[i], next = i + 1 < n ? c[i + 1] : 0;
    if (is_hangul(x)) {
      hangul_char(k, (wchar_t)x);
      i++;
    } else if (is_digit(x)) {
      i = read_number(k, c, n, i, NULL);
      if (i < n && !is_hangul(c[i])) hangul(k, L" ");
    } else if (x >= 0x3131 && x <= 0x3163) {
      i = read_jamo(k, c, n, i);
    } else if (is_latin(x)) {
      char text[256];
      int length = 0;
      for (; i < n && length < 240 && (is_latin(c[i]) || ((c[i] == '\'' || c[i] == 0x2019 || c[i] == ' ') && i + 1 < n
          && is_latin(c[i + 1]))); i++) length += to_utf8(c[i] == 0x2019 ? '\'' : c[i], text + length);
      text[length] = '\0';
      foreign(k, "en-us", text);
    } else if (currency(x) != NULL && is_digit(next)) {
      hangul(k, L" ");
      i = read_number(k, c, n, i + 1, currency(x));
      if (i < n && !is_hangul(c[i])) hangul(k, L" ");
    } else if ((x == '\'' || x == '"' || x == ')' || x == 0x2019 || x == 0x201D) && is_hangul(next)) {
      i++; /* a particle after a quoted word */
    } else if (x == '-' && is_digit(next) && (i == 0 || is_space(c[i - 1]))) {
      hangul(k, L" 마이너스 ");
      i++;
    } else {
      const wchar_t *said = x == '=' && n == 1 ? L"등호" : currency(x);
      for (size_t s = 0; said == NULL && s < sizeof(SIGNS) / sizeof(*SIGNS); s++) {
        if (SIGNS[s].sign == x) said = SIGNS[s].said;
      }
      i++;
      if ((x == 0xB0) && (next == 'C' || next == 'F')) i++;
      if (said != NULL) {
        hangul(k, said);
      } else {
        end_word(k);
        if (x > 0x24F && !(x >= 0x2010 && x <= 0x203F) && !(x >= 0x3000 && x <= 0x301F) && !(x >= 0xFE00 && x <= 0xFE0F)) {
          char text[5];
          text[to_utf8(x, text)] = '\0';
          foreign(k, "ko", text);
        }
      }
    }
  }
  end_word(k);
}

/* ---- Kazakh ---- */

/* The letters of a word that sound, in small letters; 0 for the rest. */
static wchar_t kazakh_letter(uint32_t x) {
  if (x >= 0x410 && x <= 0x42F) x += 0x20;
  else if (x == 0x401 || x == 0x406) x += 0x50;
  else if (x >= 0x492 && x <= 0x4E9 && x % 2 == 0) x++;
  return x < 0x4EA && x > 0x400 && wcschr(L"аәбвгғдеёжзийкқлмнңоөпрстуұүфхһцчшщъыіьэюя", (wchar_t)x) != NULL ? (wchar_t)x : 0;
}

/* The voices write Kazakh with the sounds of Russian: before a front vowel a consonant is soft, and what only
 * Kazakh has takes a sound it does not need (ә ɐ, ө ə, ң ɕ, ғ ɡ, қ k). */
static const struct {
  wchar_t letter;
  const char *hard, *soft;
} KAZAKH_CONSONANTS[] = {
  {L'б', "b", "bʲ"}, {L'п', "p", "pʲ"}, {L'т', "t", "tʲ"}, {L'д', "d", "dʲ"}, {L'ф', "f", "fʲ"}, {L'в', "v", "vʲ"},
  {L'с', "s", "sʲ"}, {L'з', "z", "zʲ"}, {L'х', "x", "xʲ"}, {L'һ', "x", "xʲ"}, {L'м', "m", "mʲ"}, {L'н', "n", "nʲ"},
  {L'л', "l", "lʲ"}, {L'р', "r", "rʲ"}, {L'к', "k", "kʲ"}, {L'г', "ɡ", "ɡʲ"}, {L'қ', "k", "k"}, {L'ғ', "ɡ", "ɡ"},
  {L'ң', "ɕ", "ɕ"}, {L'ж', "ʐ", "ʐ"}, {L'ш', "ʂ", "ʂ"}, {L'щ', "ʂ", "ʂ"}, {L'ц', "ts", "ts"}, {L'ч', "tɕ", "tɕ"},
  {L'й', "j", "j"},
};
static const struct {
  wchar_t letter;
  const char *sound;
} KAZAKH_VOWELS[] = {
  {L'а', "a"}, {L'ә', "ɐ"}, {L'е', "e"}, {L'э', "e"}, {L'і', "i"}, {L'ы', "ɨ"}, {L'о', "o"}, {L'ө', "ə"}, {L'ұ', "u"},
  {L'ү', "u"}, {L'у', "u"}, {L'ю', "u"}, {L'я', "a"}, {L'ё', "o"},
};
#define KAZAKH_BACK L"аоұыяё"
#define KAZAKH_FRONT L"әеөүіэ"

typedef struct {
  const char *hard, *soft;
  int front; /* of a vowel; -1 for a consonant */
} sound_t;

/* One word in small letters, by the voices' own rules */
static void kazakh_word(out_t *o, const wchar_t *w, int n) {
  sound_t s[MAX_WORD * 2];
  int count = 0, back = 0, front = 0, i_only = 0, last = -1;
  for (int i = 0; i < n; i++) {
    back |= wcschr(KAZAKH_BACK, w[i]) != NULL;
    front |= wcschr(KAZAKH_FRONT, w[i]) != NULL;
    if (w[i] == L'и') i_only |= 1;
    if (wcschr(L"қғу", w[i]) != NULL) i_only |= 2;
  }
  front = back ? 0 : front || i_only == 1;
  for (int i = 0; i < n; i++) {
    static const sound_t J = {"j", "j", -1};
    const wchar_t c = w[i], next = i + 1 < n ? w[i + 1] : 0;
    const int after_vowel = i > 0 && wcschr(KAZAKH_BACK KAZAKH_FRONT L"иую", w[i - 1]) != NULL;
    if (c == L'и') {
      if (after_vowel) {
        s[count++] = J;
      } else if (next && wcschr(KAZAKH_BACK KAZAKH_FRONT L"иуюьъ", next) == NULL) {
        s[count++] = (sound_t){"i", "i", 1};
      } else {
        s[count++] = front ? (sound_t){"i", "i", 1} : (sound_t){"ɨ", "ɨ", 0};
        s[count++] = J;
      }
      continue;
    }
    for (size_t v = 0; v < sizeof(KAZAKH_VOWELS) / sizeof(*KAZAKH_VOWELS); v++) {
      if (KAZAKH_VOWELS[v].letter != c) continue;
      if (wcschr(L"юяё", c) != NULL || (c == L'е' && (i == 0 || after_vowel || w[i - 1] == L'ь' || w[i - 1] == L'ъ'))) s[count++] = J;
      s[count++] = (sound_t){KAZAKH_VOWELS[v].sound, NULL, c == L'у' || c == L'ю' ? front : wcschr(KAZAKH_FRONT, c) != NULL};
    }
    for (size_t v = 0; v < sizeof(KAZAKH_CONSONANTS) / sizeof(*KAZAKH_CONSONANTS); v++) {
      if (KAZAKH_CONSONANTS[v].letter == c) s[count++] = (sound_t){KAZAKH_CONSONANTS[v].hard, KAZAKH_CONSONANTS[v].soft, -1};
    }
  }
  for (int i = 0; i < count; i++) if (s[i].front >= 0) last = i;
  for (int i = 0; i < count; i++) {
    if (s[i].front >= 0) {
      put_sound(o, s[i].hard, 0, i == last); /* the last vowel has the stress */
      continue;
    }
    if (*s[i].hard == 'j' && i > 0 && *s[i - 1].hard == 'j') continue;
    int soft = -1;
    for (int k = i + 1; k < count && soft < 0; k++) soft = s[k].front;
    for (int k = i - 1; k >= 0 && soft < 0; k--) soft = s[k].front;
    put_sound(o, (soft < 0 ? front : soft) ? s[i].soft : s[i].hard, 0, 0);
  }
}

/* Words in small Kazakh letters */
static void kazakh(korean_t *k, const wchar_t *text) {
  while (*text) {
    int n = 0;
    while (text[n] && text[n] != L' ' && n < MAX_WORD) n++;
    if (n > 0) {
      put_gap(&k->o);
      kazakh_word(&k->o, text, n);
    }
    text += n;
    while (*text == L' ') text++;
  }
}

/* What eSpeak says of English words, or in Kazakh of signs, spelled as Kazakh would */
static void kazakh_foreign(korean_t *k, const char *voice, const char *text) {
  static const struct {
    const char *ipa;
    const wchar_t *english, *kazakh;
  } SPELLED[] = {
    {"tʃ", L"ч", L"ч"}, {"dʒ", L"дж", L"дж"}, {"aɪ", L"ай", L"ай"}, {"eɪ", L"эй", L"эй"}, {"ɔɪ", L"ой", L"ой"},
    {"ɑ", L"а", L"а"}, {"ʌ", L"а", L"а"}, {"a", L"а", L"а"}, {"ɐ", L"а", L"а"}, {"æ", L"ә", L"ә"}, {"ɛ", L"э", L"э"},
    {"e", L"э", L"э"}, {"ɔ", L"о", L"о"}, {"ɒ", L"о", L"о"}, {"o", L"о", L"о"}, {"ɵ", L"ө", L"ө"}, {"ɜ", L"ө", L"ө"},
    {"i", L"і", L"і"}, {"ɪ", L"і", L"і"}, {"ᵻ", L"і", L"і"}, {"u", L"ұ", L"ұ"}, {"ʊ", L"ұ", L"ұ"}, {"ə", L"ы", L"ы"},
    {"ɚ", L"ыр", L"ыр"}, {"θ", L"с", L"с"}, {"ð", L"з", L"з"}, {"ʃ", L"ш", L"ш"}, {"ʒ", L"ж", L"ж"}, {"ŋ", L"ң", L"ң"},
    {"ɡ", L"г", L"г"}, {"h", L"һ", L"һ"}, {"j", L"й", L"й"}, {"w", L"в", L"у"}, {"ɹ", L"р", L"р"}, {"ɾ", L"т", L"р"},
    {"r", L"р", L"р"}, {"l", L"л", L"л"}, {"ɫ", L"л", L"л"}, {"b", L"б", L"б"}, {"p", L"п", L"п"}, {"t", L"т", L"т"},
    {"d", L"д", L"д"}, {"k", L"к", L"к"}, {"f", L"ф", L"ф"}, {"v", L"в", L"в"}, {"s", L"с", L"с"}, {"z", L"з", L"з"},
    {"m", L"м", L"м"}, {"n", L"н", L"н"}, {"x", L"х", L"х"}, {"q", L"қ", L"қ"}, {"ʀ", L"ғ", L"ғ"}, {" ", L" ", L" "},
  };
  const int english = strcmp(voice, "kk") != 0;
  char *records = piper_phonemize(voice, text, 0, 0), *p, *end;
  for (char *r = records, *next; r != NULL && (next = next_record(r, &p, &end)) != NULL; r = next) {
    wchar_t word[MAX_WORD + 4];
    int n = 0;
    while (p < end) {
      const wchar_t *said = NULL;
      size_t taken = 1; /* stress and length marks go by */
      for (size_t i = 0; said == NULL && i < sizeof(SPELLED) / sizeof(*SPELLED); i++) {
        const size_t length = strlen(SPELLED[i].ipa);
        if (length > (size_t)(end - p) || memcmp(p, SPELLED[i].ipa, length) != 0) continue;
        said = english ? SPELLED[i].english : SPELLED[i].kazakh;
        taken = length;
      }
      p += taken;
      if (n >= MAX_WORD || (said != NULL && *said == L' ')) {
        word[n] = 0;
        kazakh(k, word);
        n = 0;
      }
      for (; said != NULL && *said && *said != L' '; said++) word[n++] = *said;
    }
    word[n] = 0;
    kazakh(k, word);
  }
  free(records);
}

static const wchar_t *const KAZAKH_ONES[] = {L"нөл", L"бір", L"екі", L"үш", L"төрт", L"бес", L"алты", L"жеті", L"сегіз", L"тоғыз"};

/* A run of digits: a number, or one by one what is none (007, a telephone number) */
static void kazakh_number(korean_t *k, const char *d, int n, int phone) {
  static const wchar_t *const TENS_[] = {L"", L"он", L"жиырма", L"отыз", L"қырық", L"елу", L"алпыс", L"жетпіс", L"сексен", L"тоқсан"};
  static const wchar_t *const GROUPS[] = {L"", L"мың", L"миллион", L"миллиард", L"триллион"};
  if (n > (phone ? 9 : 15) || n == 1 || *d == '0') {
    for (int i = 0; i < n; i++) kazakh(k, KAZAKH_ONES[d[i] - '0']);
    return;
  }
  for (int i = 0; i < n;) { /* a group of three at a time */
    const int group = (n - i - 1) / 3;
    int value = 0;
    do value = value * 10 + d[i++] - '0'; while ((n - i) % 3 != 0);
    if (value == 0) continue;
    if (value >= 100) kazakh(k, KAZAKH_ONES[value / 100]), kazakh(k, L"жүз");
    kazakh(k, TENS_[value / 10 % 10]);
    if (value % 10) kazakh(k, KAZAKH_ONES[value % 10]);
    kazakh(k, GROUPS[group]);
  }
}

static const wchar_t *kazakh_sign(uint32_t x) {
  static const struct {
    uint32_t sign;
    const wchar_t *said;
  } SAID[] = {
    {'%', L"пайыз"}, {'+', L"плюс"}, {'=', L"тең"}, {'&', L"және"}, {0xB0, L"градус"}, {0x2116, L"нөмір"}, {'$', L"доллар"},
    {0x20AC, L"еуро"}, {0x20B8, L"теңге"}, {0x20BD, L"рубль"}, {0xA3, L"фунт"},
  };
  for (size_t i = 0; i < sizeof(SAID) / sizeof(*SAID); i++) if (SAID[i].sign == x) return SAID[i].said;
  return NULL;
}

/* A letter by itself (moving by character) by its name; NULL where that is its sound */
static const wchar_t *kazakh_name(wchar_t letter) {
  static const struct {
    wchar_t letter;
    const wchar_t *name;
  } NAMES[] = {
    {L'б', L"бэ"}, {L'в', L"вэ"}, {L'г', L"гэ"}, {L'ғ', L"ғы"}, {L'д', L"дэ"}, {L'ж', L"жэ"}, {L'з', L"зэ"}, {L'й', L"қысқа и"},
    {L'к', L"кә"}, {L'қ', L"қы"}, {L'л', L"эл"}, {L'м', L"эм"}, {L'н', L"эн"}, {L'ң', L"ың"}, {L'п', L"пэ"}, {L'р', L"эр"},
    {L'с', L"эс"}, {L'т', L"тэ"}, {L'ф', L"эф"}, {L'х', L"ха"}, {L'һ', L"һа"}, {L'ц', L"цэ"}, {L'ч', L"че"}, {L'ш', L"ша"},
    {L'щ', L"ща"}, {L'ъ', L"айыру белгісі"}, {L'ь', L"жіңішкелік белгісі"},
  };
  for (size_t i = 0; i < sizeof(NAMES) / sizeof(*NAMES); i++) if (NAMES[i].letter == letter) return NAMES[i].name;
  return NULL;
}

/* Text without marks */
static void read_kazakh(korean_t *k, const uint32_t *c, int n) {
  while (n > 0 && is_space(*c)) c++, n--;
  while (n > 0 && is_space(c[n - 1])) n--;
  if (n == 1 && kazakh_letter(*c) && kazakh_name(kazakh_letter(*c)) != NULL) {
    kazakh(k, kazakh_name(kazakh_letter(*c)));
    return;
  }
  const wchar_t *money = NULL; /* a sign before its number is said after it */
  for (int i = 0; i < n;) {
    const uint32_t x = c[i], next = i + 1 < n ? c[i + 1] : 0;
    char text[256];
    int length = 0;
    if (kazakh_letter(x)) {
      wchar_t word[MAX_WORD + 1];
      while (i < n && length < MAX_WORD && kazakh_letter(c[i])) word[length++] = kazakh_letter(c[i++]);
      word[length] = 0;
      kazakh(k, word);
    } else if (is_digit(x)) {
      const int phone = i > 0 && c[i - 1] == '+';
      while (i < n && is_digit(c[i]) && length < 250) text[length++] = (char)c[i++];
      const int groups = length <= 3; /* 1 234 567 */
      while (groups && length <= 252 && i + 3 < n && (c[i] == ' ' || c[i] == 0xA0 || c[i] == 0x202F) && is_digit(c[i + 1])
          && is_digit(c[i + 2]) && is_digit(c[i + 3]) && !(i + 4 < n && is_digit(c[i + 4]))) {
        for (int g = 1; g <= 3; g++) text[length++] = (char)c[i + g];
        i += 4;
      }
      kazakh_number(k, text, length, phone);
      if (money != NULL) kazakh(k, money);
      money = NULL;
    } else if (is_latin(x)) {
      for (; i < n && length < 240 && (is_latin(c[i]) || ((c[i] == '\'' || c[i] == 0x2019 || c[i] == ' ') && i + 1 < n
          && is_latin(c[i + 1]))); i++) length += to_utf8(c[i] == 0x2019 ? '\'' : c[i], text + length);
      text[length] = '\0';
      kazakh_foreign(k, "en-us", text);
    } else if (kazakh_sign(x) != NULL) {
      if (is_digit(next) && wcschr(L"$\x20AC\x20B8\x20BD\xA3", (wchar_t)x) != NULL && !(i > 0 && is_digit(c[i - 1]))) money = kazakh_sign(x);
      else kazakh(k, kazakh_sign(x));
      i++;
    } else if (x == '-' && is_digit(next) && (i == 0 || is_space(c[i - 1]))) {
      kazakh(k, L"минус");
      i++;
    } else if (is_space(x)) {
      i++;
    } else { /* the rest as eSpeak names it, which leaves out quotes and brackets */
      for (; i < n && length < 240 && !is_space(c[i]) && !kazakh_letter(c[i]) && !is_digit(c[i]) && !is_latin(c[i])
          && kazakh_sign(c[i]) == NULL; i++) length += to_utf8(c[i], text + length);
      text[length] = '\0';
      kazakh_foreign(k, "kk", text);
    }
  }
}

/* The mark a character ends its clause with: 0 none */
static char mark_of(const uint32_t *c, int n, int i) {
  const uint32_t next = i + 1 < n ? c[i + 1] : ' ';
  const int digits = i > 0 && is_digit(c[i - 1]) && is_digit(next);
  switch (c[i]) {
  case '.': case 0xFF0E: return is_space(next) || strchr("\"')].?!", next < 0x80 ? (int)next : 'a') != NULL || next == 0x201D ? '.' : 0;
  case 0x3002: case '\n': return '.';
  case '?': case 0xFF1F: return '?';
  case '!': case 0xFF01: return '!';
  case ',': case 0xFF0C: case 0x3001: return digits ? 0 : ',';
  case ';': case 0xFF1B: return ';';
  case ':': case 0xFF1A: return digits || !is_space(next) ? 0 : ':';
  case 0x2026: case 0x2014: return ',';
  }
  return 0;
}

static char *read_clauses(const char *text, void (*read)(korean_t *, const uint32_t *, int)) {
  const size_t bytes = strlen(text);
  if (bytes > 1 << 24) return NULL;
  uint32_t *c = malloc((bytes + 1) * sizeof(*c));
  int *place = malloc((bytes + 1) * sizeof(*place));
  korean_t k = {{0}};
  out_t out = {0};
  int n = 0, cps = 0;
  if (c == NULL || place == NULL) out.failed = 1;
  for (size_t i = 0; i < bytes && !out.failed; cps++) {
    const uint8_t b = (uint8_t)text[i++];
    const int more = b < 0x80 ? 0 : b < 0xE0 ? 1 : b < 0xF0 ? 2 : 3;
    uint32_t x = more == 0 ? b : b & (0x3F >> more);
    for (int m = 0; m < more && i < bytes && ((uint8_t)text[i] & 0xC0) == 0x80; m++) x = x << 6 | ((uint8_t)text[i++] & 0x3F);
    if (x >= 0xFF01 && x <= 0xFF5E) x -= 0xFEE0; /* full width */
    /* Syllables written as separate letters (file names from a Mac) */
    if (x >= 0x1161 && x <= 0x1175 && n > 0 && c[n - 1] >= 0x1100 && c[n - 1] <= 0x1112) {
      c[n - 1] = 0xAC00 + ((c[n - 1] - 0x1100) * 21 + x - 0x1161) * 28;
      continue;
    }
    if (x >= 0x11A8 && x <= 0x11C2 && n > 0 && is_hangul(c[n - 1]) && (c[n - 1] - 0xAC00) % 28 == 0) {
      c[n - 1] += x - 0x11A7;
      continue;
    }
    place[n] = cps;
    c[n++] = x;
  }
  for (int from = 0; from < n && !out.failed && !k.o.failed;) {
    int i = from;
    char mark = 0;
    while (i < n && (mark = mark_of(c, n, i)) == 0) i++;
    int end = i;
    for (char m; end < n && ((m = mark_of(c, n, end)) != 0 || (c[end] == ' ' && end > i)); end++) {
      if (m == '?' || m == '!' || (m == '.' && mark != '?' && mark != '!')) mark = m; /* the one that ends most */
    }
    k.o.len = 0;
    k.after_l = 0;
    read(&k, c + from, i - from);
    if (k.o.len > 0 && !k.o.failed) {
      char head[48];
      const int stops = end == n || mark == '.' || mark == '?' || mark == '!';
      snprintf(head, sizeof(head), "%c%c%d%c%d%c", stops ? 'S' : 'C', PIPER_FIELD_SEP, place[from], PIPER_FIELD_SEP,
               end < n ? place[end] : cps, PIPER_FIELD_SEP);
      puts_(&out, head);
      if (k.o.data[k.o.len - 1] == ' ') k.o.len--;
      put(&out, k.o.data, k.o.len);
      const char tail[] = {mark, PIPER_RECORD_SEP};
      put(&out, tail, mark != 0);
      if (!stops) puts_(&out, " ");
      put(&out, tail + 1, 1);
    }
    from = end;
  }
  if (k.o.failed) out.failed = 1;
  free(k.o.data);
  free(c);
  free(place);
  return finish(&out);
}

char *korean_phonemize(const char *text) { return read_clauses(text, read_korean); }
char *kazakh_phonemize(const char *text) { return read_clauses(text, read_kazakh); }
