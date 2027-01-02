/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * See japanese.h. The steps, for each stretch of text between marks:
 *
 *  1. the cheapest path through the words of the dictionary (MeCab's method
 *     and costs) splits the text and picks each word's kana;
 *  2. numbers get their units (12 -> 10 2), and number and counter change
 *     each other (3 + hon -> sanbon);
 *  3. words join into phrases, by a table asked of Open JTalk;
 *  4. kana become the voice's phonemes: a space between phrases, the stress
 *     mark on each phrase's first vowel, as the voices were trained.
 *
 * japanese_kana stops after step 3 and gives the kana, for eSpeak to read.
 */

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

#include "hangulPinyin.h"
#include "japanese.h"
#include "piperPhonemizer.h"

/* Class flags of build_japanese_dict.py */
#define NUM 1
#define SYMBOL 2
#define AUX 4

#define KANA(cp) ((uint8_t)((cp) - 0x30A0)) /* katakana as the dictionary's bytes */
#define SMALL_TSU KANA(0x30C3)
#define LONG_MARK KANA(0x30FC)
#define PHRASE_BREAK 0x7F
#define PATTERN 0x80 /* + n, before a counter's kana: how numbers change it */

#define MAX_RUN 400      /* characters split at a time */
#define MAX_UNKNOWN 24   /* MeCab's max-grouping-size */

typedef struct {
  const uint32_t *words, *rank, *select;
  uint32_t ones;
} bits_t;

typedef struct {
  const uint8_t *data;
  size_t size;
  uint32_t nodes, contexts, rights;
  const uint16_t *chars;
  bits_t child, last, term, token_last;
  const uint16_t *cls;
  const int16_t *cost;
  const uint8_t *ref, *kana, *joins, *cells;
  uint32_t tokens, kana_size, classes, runs, kinds, unknowns, cell_count, strings, variants;
  const uint16_t *class_rows; /* left id, right id, left group, right group, flags */
  const int16_t *matrix;
  const uint16_t *run_rows;   /* first character, kind */
  const int32_t *kind_rows;   /* mask, length, group, invoke, first unknown, unknowns */
  const int32_t *unk;         /* class, cost */
  const uint32_t *string_refs;
  const uint16_t *variant_rows;
} dict_t;

/* ---- the file ---- */

static int bits_ok(bits_t *b, const uint32_t *head, const uint8_t *d, uint32_t count) {
  if (head[1] < (count + 31) / 32 || head[1] % 8 != 0 || head[3] != head[1] / 8 + 1) return 0;
  b->words = (const uint32_t *)(d + head[0]);
  b->rank = (const uint32_t *)(d + head[2]);
  b->select = (const uint32_t *)(d + head[4]);
  b->ones = b->rank[head[3] - 1];
  return head[5] == (b->ones + 255) / 256;
}

static int parse(dict_t *d) {
  enum { SECTIONS = 26 };
  /* bytes per item, in the order build() writes them */
  static const uint8_t item[SECTIONS] = {2, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 2, 2, 3, 1, 10, 0, 2, 4, 24, 8, 1, 4, 4};
  const uint8_t *p = d->data;
  if (d->size < 8 + 8 * SECTIONS || memcmp(p, "JAD1", 4) != 0) return 0;
  d->contexts = ((const uint16_t *)p)[2];
  d->rights = ((const uint16_t *)p)[3];
  const uint32_t *h = (const uint32_t *)(p + 8);
  for (int i = 0; i < SECTIONS; i++) {
    const uint64_t bytes = (uint64_t)h[2 * i + 1] * (i == 18 ? d->rights : item[i]);
    if (h[2 * i] % 8 != 0 || h[2 * i] + bytes > d->size) return 0;
  }
#define AT(i) (const void *)(p + h[2 * (i)])
#define COUNT(i) h[2 * (i) + 1]
  d->nodes = COUNT(0);
  d->tokens = COUNT(13);
  if (!bits_ok(&d->child, h + 2, p, d->nodes) || !bits_ok(&d->last, h + 8, p, d->nodes)
      || !bits_ok(&d->term, h + 14, p, d->nodes) || !bits_ok(&d->token_last, h + 20, p, d->tokens)) return 0;
  d->chars = AT(0);
  d->cls = AT(13);
  d->cost = AT(14);
  d->ref = AT(15);
  d->kana = AT(16);
  d->kana_size = COUNT(16);
  d->class_rows = AT(17);
  d->classes = COUNT(17);
  d->joins = AT(18);
  d->matrix = AT(19);
  d->run_rows = AT(20);
  d->runs = COUNT(20);
  d->kind_rows = AT(21);
  d->kinds = COUNT(21);
  d->unk = AT(22);
  d->unknowns = COUNT(22);
  d->cells = AT(23);
  d->cell_count = COUNT(23);
  d->string_refs = AT(24);
  d->strings = COUNT(24);
  d->variant_rows = AT(25);
  d->variants = COUNT(25);
  if (d->nodes == 0 || d->runs == 0 || COUNT(14) != d->tokens || COUNT(15) != d->tokens
      || d->last.ones != d->child.ones + 1 || d->term.ones != d->token_last.ones
      || COUNT(19) != d->contexts * d->contexts) return 0;
  for (uint32_t i = 0; i < d->classes; i++) {
    const uint16_t *c = d->class_rows + 5 * i;
    if (c[0] >= d->contexts || c[1] >= d->contexts || c[2] >= COUNT(18) || c[3] >= d->rights) return 0;
  }
  for (uint32_t i = 0; i < d->runs; i++) {
    if (d->run_rows[2 * i + 1] >= d->kinds) return 0;
  }
  for (uint32_t i = 0; i < d->kinds; i++) {
    const int32_t *k = d->kind_rows + 6 * i;
    if (k[4] < 0 || k[5] < 0 || (uint32_t)(k[4] + k[5]) > d->unknowns) return 0;
  }
  for (uint32_t i = 0; i < d->unknowns; i++) {
    if ((uint32_t)d->unk[2 * i] >= d->classes) return 0;
  }
  return 1;
#undef AT
#undef COUNT
}

static const uint8_t *map_file(const char *path, size_t *size) {
#ifdef _WIN32
  wchar_t wide[1024];
  if (!MultiByteToWideChar(CP_UTF8, 0, path, -1, wide, 1024)) return NULL;
  /* Shared for deletion: a voice being replaced must not find its file locked. */
  HANDLE f = CreateFileW(wide, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, NULL, OPEN_EXISTING, 0, NULL);
  if (f == INVALID_HANDLE_VALUE) return NULL;
  LARGE_INTEGER length;
  const uint8_t *p = NULL;
  if (GetFileSizeEx(f, &length) && length.QuadPart > 0 && length.QuadPart < 1 << 28) {
    HANDLE m = CreateFileMappingW(f, NULL, PAGE_READONLY, 0, 0, NULL);
    if (m != NULL) {
      p = MapViewOfFile(m, FILE_MAP_READ, 0, 0, 0);
      CloseHandle(m);
    }
    *size = (size_t)length.QuadPart;
  }
  CloseHandle(f);
  return p;
#else
  const int f = open(path, O_RDONLY | O_CLOEXEC);
  if (f < 0) return NULL;
  struct stat st;
  void *p = MAP_FAILED;
  if (fstat(f, &st) == 0 && st.st_size > 0 && st.st_size < 1 << 28) {
    *size = (size_t)st.st_size;
    p = mmap(NULL, *size, PROT_READ, MAP_PRIVATE, f, 0);
  }
  close(f);
  return p == MAP_FAILED ? NULL : p;
#endif
}

static void unmap_file(const uint8_t *p, size_t size) {
#ifdef _WIN32
  (void)size;
  UnmapViewOfFile(p);
#else
  munmap((void *)p, size);
#endif
}

void *japanese_open(const char *path) {
  dict_t *d = calloc(1, sizeof(dict_t));
  if (d == NULL) return NULL;
  d->data = map_file(path, &d->size);
  if (d->data == NULL || !parse(d)) {
    japanese_close(d);
    return NULL;
  }
  return d;
}

void japanese_close(void *japanese) {
  dict_t *d = japanese;
  if (d == NULL) return;
  if (d->data != NULL) unmap_file(d->data, d->size);
  free(d);
}

/* ---- the word trie: nodes breadth first, siblings in character order ---- */

static uint32_t count_ones(uint32_t x) {
#if defined(__GNUC__) || defined(__clang__)
  return (uint32_t)__builtin_popcount(x);
#else
  x -= x >> 1 & 0x55555555u;
  x = (x & 0x33333333u) + (x >> 2 & 0x33333333u);
  return ((x + (x >> 4)) & 0x0F0F0F0Fu) * 0x01010101u >> 24;
#endif
}

static int bit(const bits_t *b, uint32_t i) {
  return b->words[i >> 5] >> (i & 31) & 1;
}

/* Ones before i. */
static uint32_t rank_of(const bits_t *b, uint32_t i) {
  uint32_t n = b->rank[i >> 8];
  for (uint32_t w = i >> 8 << 3; w < i >> 5; w++) n += count_ones(b->words[w]);
  return n + count_ones(b->words[i >> 5] & ((1u << (i & 31)) - 1));
}

/* Where the k-th one is, from 0. */
static uint32_t select_of(const bits_t *b, uint32_t k) {
  uint32_t i = b->select[k >> 8];
  uint32_t left = k & 255, w = i >> 5;
  uint32_t word = b->words[w] & ~((1u << (i & 31)) - 1);
  for (uint32_t n; left >= (n = count_ones(word)); word = b->words[++w]) left -= n;
  while (left--) word &= word - 1;
  return (w << 5) + count_ones((word & (0u - word)) - 1);
}

/* The node for `c` after `node`, or 0. */
static uint32_t step(const dict_t *d, uint32_t node, uint16_t c) {
  if (!bit(&d->child, node)) return 0;
  const uint32_t group = rank_of(&d->child, node);
  if (group + 1 >= d->last.ones) return 0;
  uint32_t lo = select_of(&d->last, group) + 1, hi = select_of(&d->last, group + 1) + 1;
  if (hi > d->nodes) return 0;
  while (lo < hi) {
    const uint32_t mid = lo + (hi - lo) / 2;
    if (d->chars[mid] < c) lo = mid + 1;
    else hi = mid;
  }
  return lo < d->nodes && d->chars[lo] == c ? lo : 0;
}

/* The node's readings are tokens [*from, *to). */
static int readings(const dict_t *d, uint32_t node, uint32_t *from, uint32_t *to) {
  if (!bit(&d->term, node)) return 0;
  const uint32_t t = rank_of(&d->term, node);
  *from = t == 0 ? 0 : select_of(&d->token_last, t - 1) + 1;
  *to = select_of(&d->token_last, t) + 1;
  return *to <= d->tokens;
}

static int find(const dict_t *d, const uint16_t *s, int n) {
  uint32_t node = 0, from, to;
  for (int i = 0; i < n; i++) {
    if ((node = step(d, node, s[i])) == 0) return 0;
  }
  return readings(d, node, &from, &to);
}

/* ---- characters ---- */

static const int32_t *kind_of(const dict_t *d, uint16_t c) {
  uint32_t lo = 0, hi = d->runs;
  while (hi - lo > 1) {
    const uint32_t mid = lo + (hi - lo) / 2;
    if (d->run_rows[2 * mid] <= c) lo = mid;
    else hi = mid;
  }
  return d->kind_rows + 6 * d->run_rows[2 * lo + 1];
}

/* Half-width katakana U+FF61-FF9F as full-width. */
static const uint16_t WIDE[] = {
  0x3002, 0x300C, 0x300D, 0x3001, 0x30FB, 0x30F2, 0x30A1, 0x30A3, 0x30A5, 0x30A7, 0x30A9, 0x30E3, 0x30E5, 0x30E7, 0x30C3,
  0x30FC, 0x30A2, 0x30A4, 0x30A6, 0x30A8, 0x30AA, 0x30AB, 0x30AD, 0x30AF, 0x30B1, 0x30B3, 0x30B5, 0x30B7, 0x30B9, 0x30BB,
  0x30BD, 0x30BF, 0x30C1, 0x30C4, 0x30C6, 0x30C8, 0x30CA, 0x30CB, 0x30CC, 0x30CD, 0x30CE, 0x30CF, 0x30D2, 0x30D5, 0x30D8,
  0x30DB, 0x30DE, 0x30DF, 0x30E0, 0x30E1, 0x30E2, 0x30E4, 0x30E6, 0x30E8, 0x30E9, 0x30EA, 0x30EB, 0x30EC, 0x30ED, 0x30EF,
  0x30F3, 0x3099, 0x309A};

/* The dictionary is written in full-width characters. */
static uint32_t widened(const dict_t *d, uint32_t c) {
  switch (c) {
  case ' ': case '\t': case '\r': case 0xA0: return 0x3000;
  case '"': return 0x201D;
  case '\'': return 0x2019;
  case '-': case 0x2010: case 0x2011: return 0x2212;
  case '\\': return 0xFFE5;
  case '`': return 0x2018;
  case '~': return 0x301C;
  }
  if (c > ' ' && c < 0x7F) return c + 0xFEE0;
  if (c >= 0xFF61 && c <= 0xFF9F) return WIDE[c - 0xFF61];
  for (uint32_t lo = 0, hi = d->variants; lo < hi;) {
    const uint32_t mid = lo + (hi - lo) / 2;
    if (d->variant_rows[2 * mid] == c) return d->variant_rows[2 * mid + 1];
    if (d->variant_rows[2 * mid] < c) lo = mid + 1;
    else hi = mid;
  }
  return c;
}

/* Kana with a voicing mark written after it: ka + mark -> ga. 0 if they do not combine. */
static uint16_t voiced(uint16_t c, uint32_t mark) {
  const uint16_t k = c >= 0x3041 && c <= 0x3096 ? c + 0x60 : c;
  if (mark == 0x3099) {
    if (k == 0x30A6) return 0x30F4;
    if ((k >= 0x30AB && k <= 0x30C2 && (k & 1)) || k == 0x30C4 || k == 0x30C6 || k == 0x30C8) return c + 1;
  }
  if (k >= 0x30CF && k <= 0x30DB && (k - 0x30CF) % 3 == 0) return c + (mark == 0x3099 ? 1 : 2);
  return 0;
}

static int is_latin(uint16_t c) {
  return (c >= 0xFF21 && c <= 0xFF3A) || (c >= 0xFF41 && c <= 0xFF5A);
}

static int is_lower(uint16_t c) {
  return c >= 0xFF41 && c <= 0xFF5A;
}

static int is_digit(uint16_t c) {
  return c >= 0xFF10 && c <= 0xFF19;
}

/* ---- output ---- */

typedef struct {
  char *data;
  size_t len, cap;
  int failed;
  int kana; /* the kana of the phrases (japanese_kana), not phonemes */
} out_t;

static void put(out_t *o, const char *s, size_t n) {
  if (o->failed) return;
  if (o->len + n + 1 > o->cap) {
    const size_t cap = (o->len + n + 1) * 2 + 256;
    char *p = realloc(o->data, cap);
    if (p == NULL) {
      o->failed = 1;
      return;
    }
    o->data = p;
    o->cap = cap;
  }
  memcpy(o->data + o->len, s, n);
  o->len += n;
  o->data[o->len] = '\0';
}

static void puts_(out_t *o, const char *s) {
  put(o, s, strlen(s));
}

/* japanese_kana: starts a piece, which stands for the text from `cp` on. */
static void put_place(out_t *o, int cp) {
  char head[16];
  snprintf(head, sizeof(head), "%d%c", cp, PIPER_FIELD_SEP);
  puts_(o, head);
}

static void put_char(out_t *o, uint32_t cp) {
  char s[4];
  int n = 0;
  if (cp < 0x80) {
    s[n++] = (char)cp;
  } else if (cp < 0x800) {
    s[n++] = (char)(0xC0 | cp >> 6);
  } else if (cp < 0x10000) {
    s[n++] = (char)(0xE0 | cp >> 12);
    s[n++] = (char)(0x80 | (cp >> 6 & 0x3F));
  } else {
    s[n++] = (char)(0xF0 | cp >> 18);
    s[n++] = (char)(0x80 | (cp >> 12 & 0x3F));
    s[n++] = (char)(0x80 | (cp >> 6 & 0x3F));
  }
  if (cp >= 0x80) s[n++] = (char)(0x80 | (cp & 0x3F));
  put(o, s, (size_t)n);
}

/* Katakana U+30A1-30FA: consonant (what a small vowel after it keeps) and vowel. */
static const struct { const char *consonant; char vowel; } SOUNDS[] = {
  {"", 'a'}, {"", 'a'}, {"", 'i'}, {"", 'i'}, {"", 'u'}, {"", 'u'}, {"", 'e'}, {"", 'e'}, {"", 'o'}, {"", 'o'},
  {"k", 'a'}, {"\xC9\xA1", 'a'}, {"k", 'i'}, {"\xC9\xA1", 'i'}, {"k", 'u'}, {"\xC9\xA1", 'u'}, {"k", 'e'}, {"\xC9\xA1", 'e'},
  {"k", 'o'}, {"\xC9\xA1", 'o'},
  {"s", 'a'}, {"z", 'a'}, {"\xC9\x95", 'i'}, {"d\xCA\x91", 'i'}, {"s", 'u'}, {"z", 'u'}, {"s", 'e'}, {"z", 'e'}, {"s", 'o'},
  {"z", 'o'},
  {"t", 'a'}, {"d", 'a'}, {"t\xC9\x95", 'i'}, {"d\xCA\x91", 'i'}, {"", 0}, {"ts", 'u'}, {"z", 'u'}, {"t", 'e'}, {"d", 'e'},
  {"t", 'o'}, {"d", 'o'},
  {"n", 'a'}, {"n", 'i'}, {"n", 'u'}, {"n", 'e'}, {"n", 'o'},
  {"h", 'a'}, {"b", 'a'}, {"p", 'a'}, {"h", 'i'}, {"b", 'i'}, {"p", 'i'}, {"\xC9\xB8", 'u'}, {"b", 'u'}, {"p", 'u'},
  {"h", 'e'}, {"b", 'e'}, {"p", 'e'}, {"h", 'o'}, {"b", 'o'}, {"p", 'o'},
  {"m", 'a'}, {"m", 'i'}, {"m", 'u'}, {"m", 'e'}, {"m", 'o'},
  {"j", 'a'}, {"j", 'a'}, {"j", 'u'}, {"j", 'u'}, {"j", 'o'}, {"j", 'o'},
  {"\xC9\xBD", 'a'}, {"\xC9\xBD", 'i'}, {"\xC9\xBD", 'u'}, {"\xC9\xBD", 'e'}, {"\xC9\xBD", 'o'},
  {"w", 'a'}, {"w", 'a'}, {"", 'i'}, {"", 'e'}, {"", 'o'}, {"", 0}, {"v", 'u'}, {"k", 'a'}, {"k", 'e'}, {"w", 'a'}, {"", 'i'},
  {"", 'e'}, {"", 'o'}};

static void put_vowel(out_t *o, char v, int *stressed) {
  if (!*stressed) puts_(o, "\xCB\x88");
  *stressed = 1;
  puts_(o, v == 'a' ? "\xC3\xA6" : v == 'i' ? "i" : v == 'u' ? "\xC9\xAF\xE1\xB5\x9D" : v == 'e' ? "e\xC9\xAA" : "o\xCA\x8A");
}

/* One phrase's kana (bytes as KANA) as phonemes; `cp`: where it starts in the text. */
static void put_phrase(out_t *o, const uint8_t *k, int n, int cp) {
  if (o->kana) {
    if (n == 0) return;
    put_place(o, cp);
    for (int i = 0; i < n; i++) put_char(o, 0x30A0u + k[i]);
    const char tail[] = {' ', PIPER_RECORD_SEP};
    put(o, tail, 2);
    return;
  }
  if (o->len > 0 && o->data[o->len - 1] != ' ') puts_(o, " ");
  const uint8_t small_a = KANA(0x30A1), small_o = KANA(0x30A9), small_ya = KANA(0x30E3), small_yo = KANA(0x30E7);
  int stressed = 0, doubled = 0;
  char before = 0;
  for (int i = 0; i < n; i++) {
    const uint8_t c = k[i];
    if (c == LONG_MARK) {
      if (before) put_vowel(o, before, &stressed);
      continue;
    }
    if (c == KANA(0x30F3)) {
      puts_(o, "\xC9\xB4");
      before = 0;
      continue;
    }
    if (c == SMALL_TSU) {
      doubled = 1;
      continue;
    }
    if (c < 1 || c > sizeof(SOUNDS) / sizeof(SOUNDS[0])) continue;
    char consonant[12], vowel = SOUNDS[c - 1].vowel;
    strcpy(consonant, SOUNDS[c - 1].consonant);
    const uint8_t next = i + 1 < n ? k[i + 1] : 0;
    if (next == small_ya || next == small_yo || next == KANA(0x30E5) /* yu */) {
      if (vowel == 'i' || c == KANA(0x30C6) || c == KANA(0x30C7) || c == KANA(0x30D5) || c == KANA(0x30F4)) {
        /* kya, sha, tyu, fyu: k has its own soft sound, sh, ch and j are soft already */
        if (strcmp(consonant, "k") == 0) strcpy(consonant, "k\xCA\xB2");
        else if (consonant[0] != '\0' && strstr(consonant, "\xC9\x95") == NULL && strstr(consonant, "\xCA\x91") == NULL)
          strcat(consonant, "j");
        else if (consonant[0] == '\0') strcpy(consonant, "j");
        vowel = SOUNDS[next - 1].vowel;
        i++;
      }
    } else if (next >= small_a && next <= small_o && (next & 1) && vowel != 0) {
      const char v = SOUNDS[next - 1].vowel;
      if (v != vowel) {
        const uint8_t row = c;
        if (row == KANA(0x30A6)) strcpy(consonant, "w"), vowel = v, i++;                       /* wi we wo */
        else if (row == KANA(0x30A4) && v == 'e') strcpy(consonant, "j"), vowel = v, i++;      /* ye */
        else if (row == KANA(0x30AF) || row == KANA(0x30B0)) strcat(consonant, "w"), vowel = v, i++; /* kwa */
        else if ((vowel == 'u' && (consonant[0] == 't' || (uint8_t)consonant[0] == 0xC9 || consonant[0] == 'v'
                  || (v == 'i' && (consonant[0] == 's' || consonant[0] == 'z'))) && c != KANA(0x30EB)) /* tsa fa va si */
                 || (vowel == 'i' && v == 'e' && ((uint8_t)consonant[0] == 0xC9 || consonant[1] != '\0') && c != KANA(0x30EA)
                     && c != KANA(0x30AE))                                                       /* she che je */
                 || (vowel == 'e' && v == 'i' && (c == KANA(0x30C6) || c == KANA(0x30C7)))      /* ti di */
                 || (vowel == 'o' && v == 'u' && (c == KANA(0x30C8) || c == KANA(0x30C9))))     /* tu du */
          vowel = v, i++;
        else if (vowel == 'i' && v == 'e') strcat(consonant, consonant[0] == 'k' ? "\xCA\xB2" : "j"), vowel = v, i++;
      }
    }
    if (doubled && consonant[0] != '\0') {
      /* the next sound's first half: t before ch and ts, d before j */
      put(o, consonant, (uint8_t)consonant[0] >= 0xC0 ? 2 : strncmp(consonant, "k\xCA", 2) == 0 ? 3 : 1);
    }
    doubled = 0;
    puts_(o, consonant);
    if (vowel) put_vowel(o, vowel, &stressed);
    before = vowel;
  }
}

/* ---- words ---- */

typedef struct {
  int from, to;         /* characters of the run */
  uint32_t cls;
  const uint8_t *kana;  /* NULL: the characters themselves */
  int length;           /* of kana */
  int pattern;          /* of a counter, or -1 */
  int64_t value;        /* of a number word, or -1 */
  int joins;            /* the phrase before it */
  int apart;            /* a space before it: 1 2 3 is not 123 */
} word_t;

typedef struct {
  int from, to, prev;   /* prev: index of the best node before it */
  uint32_t cls, ref;
  int cost;             /* its own */
  int total;
  int next_ending;      /* list of nodes that end at the same place */
} node_t;

typedef struct {
  node_t *nodes;
  int count, cap;
} lattice_t;

static int add(lattice_t *l, int from, int to, uint32_t cls, int cost, uint32_t ref) {
  if (l->count == l->cap) {
    const int cap = l->cap ? l->cap * 2 : 1024;
    node_t *p = realloc(l->nodes, (size_t)cap * sizeof(node_t));
    if (p == NULL) return 0;
    l->nodes = p;
    l->cap = cap;
  }
  node_t *n = &l->nodes[l->count++];
  n->from = from;
  n->to = to;
  n->prev = -1;
  n->cls = cls;
  n->ref = ref;
  n->cost = cost;
  n->total = 0;
  n->next_ending = -1;
  return 1;
}

#define NO_KANA 0xFFFFFFFFu /* an unknown word */

static int add_unknown(const dict_t *d, lattice_t *l, const int32_t *kind, int from, int to) {
  for (int i = 0; i < kind[5]; i++) {
    const int32_t *u = d->unk + 2 * (kind[4] + i);
    if (!add(l, from, to, (uint32_t)u[0], u[1], NO_KANA)) return 0;
  }
  return 1;
}

/* The words starting at `at`, as MeCab finds them. */
static int words_at(const dict_t *d, lattice_t *l, const uint16_t *s, int n, int at) {
  const int first = l->count;
  uint32_t node = 0, from, to;
  for (int i = at; i < n && (node = step(d, node, s[i])) != 0; i++) {
    if (!readings(d, node, &from, &to)) continue;
    for (; from < to; from++) {
      const uint8_t *r = d->ref + 3 * from;
      if (d->cls[from] < d->classes
          && !add(l, at, i + 1, d->cls[from], d->cost[from], r[0] | (uint32_t)r[1] << 8 | (uint32_t)r[2] << 16)) return 0;
    }
  }
  const int32_t *kind = kind_of(d, s[at]);
  if (l->count > first && !kind[3]) return 1;
  int grouped = 0;
  if (kind[2]) {
    const int32_t *k = kind;
    int i = at + 1;
    while (i < n) {
      const int32_t *next = kind_of(d, s[i]);
      if (!(k[0] & next[0])) break;
      k = next;
      i++;
    }
    if (i - at - 1 <= MAX_UNKNOWN && !add_unknown(d, l, kind, at, i)) return 0;
    grouped = i;
  }
  for (int i = 1; i <= kind[1] && at + i <= n; i++) {
    if (at + i == grouped) continue;
    if (!add_unknown(d, l, kind, at, at + i)) return 0;
    if (at + i >= n || !(kind[0] & kind_of(d, s[at + i])[0])) break;
  }
  if (l->count == first && !add_unknown(d, l, kind, at, at + 1)) return 0;
  return l->count > first || add(l, at, at + 1, 0, 20000, NO_KANA);
}

/* The kana behind a reference, checked. */
static const uint8_t *kana_at(const dict_t *d, uint32_t ref, int *length) {
  *length = 0;
  if (ref == 0 || ref >= d->kana_size || ref + 1 + d->kana[ref] > d->kana_size) return NULL;
  *length = d->kana[ref];
  return d->kana + ref + 1;
}

/* Splits s[0..n) into words by the cheapest path. Returns their number, or -1. */
static int split(const dict_t *d, const uint16_t *s, int n, word_t *words) {
  lattice_t l = {0};
  int *ending = malloc((size_t)(n + 1) * sizeof(int));
  int count = -1;
  if (ending == NULL) return -1;
  for (int i = 0; i <= n; i++) ending[i] = -1;
  for (int at = 0; at < n; at++) {
    if (at > 0 && ending[at] < 0) continue;
    const int first = l.count;
    if (!words_at(d, &l, s, n, at)) goto done;
    for (int i = first; i < l.count; i++) {
      node_t *w = &l.nodes[i];
      const uint32_t left = d->class_rows[5 * w->cls];
      if (at == 0) {
        w->total = w->cost + d->matrix[d->contexts * left];
      } else {
        for (int p = ending[at]; p >= 0; p = l.nodes[p].next_ending) {
          const int total = l.nodes[p].total + w->cost
              + d->matrix[d->class_rows[5 * l.nodes[p].cls + 1] + d->contexts * left];
          if (w->prev < 0 || total < w->total) {
            w->prev = p;
            w->total = total;
          }
        }
      }
      w->next_ending = ending[w->to];
      ending[w->to] = i;
    }
  }
  int best = -1, best_total = 0;
  for (int p = ending[n]; p >= 0; p = l.nodes[p].next_ending) {
    const int total = l.nodes[p].total + d->matrix[d->class_rows[5 * l.nodes[p].cls + 1]];
    if (best < 0 || total < best_total) {
      best = p;
      best_total = total;
    }
  }
  count = 0;
  for (int p = best; p >= 0; p = l.nodes[p].prev) count++;
  int at = count;
  for (int p = best; p >= 0; p = l.nodes[p].prev) {
    const node_t *w = &l.nodes[p];
    word_t *out = &words[--at];
    memset(out, 0, sizeof(*out));
    out->from = w->from;
    out->to = w->to;
    out->cls = w->cls;
    out->pattern = -1;
    out->value = -1;
    if (w->ref != 0 && w->ref != NO_KANA) {
      out->kana = kana_at(d, w->ref, &out->length);
      if (out->length > 0 && out->kana[0] >= PATTERN) {
        out->pattern = out->kana[0] - PATTERN;
        out->kana++;
        out->length--;
      }
    }
  }
done:
  free(l.nodes);
  free(ending);
  return count;
}

/* ---- numbers ---- */

#define K(a) ((uint8_t)((a) - 0xA0)) /* the last byte of U+30xx */
static const uint8_t
  ZERO[] = {K(0xBC), K(0xED)}, REI[] = {K(0xEC), K(0xFC)}, ICHI[] = {K(0xA4), K(0xC1)}, NI[] = {K(0xCB)},
  SAN[] = {K(0xB5), K(0xF3)}, YON[] = {K(0xE8), K(0xF3)}, GO[] = {K(0xB4)}, ROKU[] = {K(0xED), K(0xAF)},
  NANA[] = {K(0xCA), K(0xCA)}, HACHI[] = {K(0xCF), K(0xC1)}, KYU[] = {K(0xAD), K(0xE5), K(0xFC)},
  NII[] = {K(0xCB), K(0xFC)}, GOO[] = {K(0xB4), K(0xFC)}, ITT[] = {K(0xA4), K(0xC3)}, ROTT[] = {K(0xED), K(0xC3)},
  HATT[] = {K(0xCF), K(0xC3)}, JUU[] = {K(0xB8), K(0xE5), K(0xFC)}, JUTT[] = {K(0xB8), K(0xE5), K(0xC3)},
  HYAKU[] = {K(0xD2), K(0xE3), K(0xAF)}, BYAKU[] = {K(0xD3), K(0xE3), K(0xAF)}, PYAKU[] = {K(0xD4), K(0xE3), K(0xAF)},
  SEN[] = {K(0xBB), K(0xF3)}, ZEN[] = {K(0xBC), K(0xF3)},
  MAN[] = {K(0xDE), K(0xF3)}, OKU[] = {K(0xAA), K(0xAF)}, CHOU[] = {K(0xC1), K(0xE7), K(0xFC)}, KEI[] = {K(0xB1), K(0xA4)},
  TEN[] = {K(0xC6), K(0xF3)}, NANN[] = {K(0xCA), K(0xF3)};
#undef K

static void say(word_t *w, const uint8_t *kana, int length) {
  w->kana = kana;
  w->length = length;
}
#define SAY(w, kana) say(w, kana, (int)sizeof(kana))

static void say_digit(word_t *w, int digit, int alone) {
  static const struct { const uint8_t *plain; int n; const uint8_t *single; int m; } D[] = {
    {ZERO, 2, ZERO, 2}, {ICHI, 2, ICHI, 2}, {NI, 1, NII, 2}, {SAN, 2, SAN, 2}, {YON, 2, YON, 2},
    {GO, 1, GOO, 2}, {ROKU, 2, ROKU, 2}, {NANA, 2, NANA, 2}, {HACHI, 2, HACHI, 2}, {KYU, 3, KYU, 3}};
  if (alone) say(w, D[digit].single, D[digit].m);
  else say(w, D[digit].plain, D[digit].n);
}

/* The digit a one-character word is, or -1. */
static int digit_of(const uint16_t *s, const word_t *w) {
  static const uint16_t KANJI[] = {0x3007, 0x4E00, 0x4E8C, 0x4E09, 0x56DB, 0x4E94, 0x516D, 0x4E03, 0x516B, 0x4E5D};
  if (w->to - w->from != 1) return -1;
  const uint16_t c = s[w->from];
  if (is_digit(c)) return c - 0xFF10;
  for (int i = 0; i < 10; i++) {
    if (c == KANJI[i]) return i;
  }
  return -1;
}

static int64_t unit_of(const uint16_t *s, const word_t *w) {
  if (w->to - w->from != 1) return 0;
  switch (s[w->from]) {
  case 0x5341: return 10;
  case 0x767E: return 100;
  case 0x5343: return 1000;
  case 0x4E07: return 10000;
  case 0x5104: return 100000000;
  case 0x5146: return 1000000000000;
  case 0x4EAC: return 10000000000000000;
  }
  return 0;
}

static void say_unit(word_t *w, int64_t unit) {
  w->value = unit;
  if (unit == 10) SAY(w, JUU);
  else if (unit == 100) SAY(w, HYAKU);
  else if (unit == 1000) SAY(w, SEN);
  else if (unit == 10000) SAY(w, MAN);
  else if (unit == 100000000) SAY(w, OKU);
  else if (unit == 1000000000000) SAY(w, CHOU);
  else SAY(w, KEI);
}

/* A digit before a unit: 300 sanbyaku, 600 roppyaku, 8000 hassen, 1 cho iccho. */
static void join_unit(word_t *digit, word_t *unit) {
  const int64_t v = digit->value, u = unit->value;
  const int big = u >= 1000000000000;
  if (u == 100 && v == 3) SAY(unit, BYAKU);
  if (u == 100 && (v == 6 || v == 8)) SAY(unit, PYAKU);
  if (u == 1000 && v == 3) SAY(unit, ZEN);
  if (v == 6 && (u == 100 || u > 1000000000000)) SAY(digit, ROTT);
  if (v == 8 && (u == 100 || u == 1000 || big)) SAY(digit, HATT);
  if (v == 1 && (u == 1000 || big)) SAY(digit, ITT);
  if (v == 10 && big) SAY(digit, JUTT);
}

/* The word is a number in its own right, not part of a name. */
static int is_number(const dict_t *d, const word_t *w) {
  return d->class_rows[5 * w->cls + 4] & NUM;
}

/* Rewrites runs of digits; `out` has room for two words per character. Returns the words. */
static int read_numbers(const dict_t *d, const uint16_t *s, const word_t *in, int n, word_t *out) {
  int count = 0, spelled = 0; /* spelled: inside a phone number */
  for (int i = 0; i < n; i++) {
    const int first = is_number(d, &in[i]) ? digit_of(s, &in[i]) : -1;
    const int64_t unit = is_number(d, &in[i]) ? unit_of(s, &in[i]) : 0;
    if (first < 0) {
      if (unit) {
        out[count] = in[i];
        say_unit(&out[count++], unit);
      } else {
        spelled = spelled && s[in[i].from] == 0x2212; /* a hyphen goes on with it */
        out[count++] = in[i];
      }
      continue;
    }
    /* The run's digits; a comma counts only where it parts thousands */
    int at[24], digits = 0, since = 0, commas = 0, j = i;
    const int arabic = is_digit(s[in[i].from]);
    while (j < n && digits < 24 && !(j > i && in[j].apart)) {
      const int v = digit_of(s, &in[j]);
      if (v >= 0) {
        at[digits++] = j++;
        since++;
      } else if (arabic && s[in[j].from] == 0xFF0C && in[j].to - in[j].from == 1 && !in[j + 1 < n ? j + 1 : j].apart
                 && (commas ? since == 3 : since <= 3)
                 && j + 3 < n && digit_of(s, &in[j + 1]) >= 0 && digit_of(s, &in[j + 2]) >= 0
                 && digit_of(s, &in[j + 3]) >= 0 && !(j + 4 < n && digit_of(s, &in[j + 4]) >= 0)) {
        commas++;
        since = 0;
        j++;
      } else {
        break;
      }
    }
    const int point = i > 1 && s[in[i - 1].from] == 0xFF0E && digit_of(s, &in[i - 2]) >= 0;
    if (first == 0 && digits > 1 && !point) spelled = 1;
    if (point || spelled || digits > 16) {
      for (int k = 0; k < digits; k++) {
        word_t *w = &out[count++];
        *w = in[at[k]];
        w->value = digit_of(s, &in[at[k]]);
        say_digit(w, (int)w->value, 1);
        w->joins = k % 2 == 1; /* in pairs */
      }
    } else if (digits == 1) {
      out[count] = in[i];
      out[count].value = first;
      say_digit(&out[count++], first, 0);
    } else {
      int group = 0; /* something said since the last 10000 */
      for (int k = 0; k < digits; k++) {
        static const int64_t UNIT[] = {0, 10, 100, 1000}, BIG[] = {0, 10000, 100000000, 1000000000000};
        const int left = digits - 1 - k, v = digit_of(s, &in[at[k]]);
        if (v > 0) {
          group = 1;
          if (v > 1 || left % 4 == 0) {
            out[count] = in[at[k]];
            out[count].value = v;
            say_digit(&out[count++], v, 0);
          }
          if (left % 4 != 0) {
            out[count] = in[at[k]];
            if (v > 1) out[count].apart = 0;
            say_unit(&out[count++], UNIT[left % 4]);
          }
        }
        if (left > 0 && left % 4 == 0 && group) {
          out[count] = in[at[k]];
          out[count].apart = 0;
          say_unit(&out[count++], BIG[left / 4]);
          group = 0;
        }
      }
    }
    /* 3.14: the point is said, and changes the number before it */
    if (j + 1 < n && s[in[j].from] == 0xFF0E && in[j].to - in[j].from == 1 && digit_of(s, &in[j + 1]) >= 0) {
      word_t *w = &out[count - 1];
      if (!point && !spelled) {
        if (w->value == 0) SAY(w, REI);
        if (w->value == 1) SAY(w, ITT);
        if (w->value == 2) SAY(w, NII);
        if (w->value == 5) SAY(w, GOO);
        if (w->value == 8) SAY(w, HATT);
        if (w->value == 10) SAY(w, JUTT);
      }
      out[count] = in[j];
      out[count].value = -2;
      out[count].joins = 1;
      SAY(&out[count++], TEN);
      j++;
    }
    i = j - 1;
  }
  return count;
}

/* What the counter's row says for the number before it: its column in the builder's COLUMNS. */
static int column(const word_t *w, int i, int start) {
  const int64_t v = w[i].value;
  if (v > 0 && v < 10) return i == start ? (int)v - 1 : (int)v + 9;
  if (v == 10) return i == start ? 9 : i == start + 1 && w[start].value == 2 ? 19 : 20;
  return v == 100 ? 21 : v == 1000 ? 22 : v >= 10000 ? 23 : -1;
}

/* Units and counters after digits, and the phrases of the number. `buffer` holds kana that had to change. */
static void join_numbers(const dict_t *d, const uint16_t *s, word_t *w, int n, uint8_t *buffer, int room) {
  static const uint8_t HALF_VOICED = 2;
  for (int i = 0; i < n; i++) {
    const int asks = w[i].value < 0 && w[i].to - w[i].from == 1 && (s[w[i].from] == 0x4F55 || s[w[i].from] == 0x6570);
    if (w[i].value < 0 && !asks) continue;
    const int start = i;
    while (!asks && i + 1 < n && !w[i + 1].apart && w[i + 1].value >= 0 && (w[i + 1].value >= 10 || w[i].value >= 10)) i++;
    const int counted = i + 1 < n && w[i + 1].pattern >= 0;
    const int after = i + 1 < n && (w[i + 1].value == -2 || !(d->class_rows[5 * w[i + 1].cls + 4] & SYMBOL));
    for (int k = start + 1; k <= i; k++) {
      if (w[k].value >= 10 && w[k - 1].value <= 10) join_unit(&w[k - 1], &w[k]);
      /* The reference's phrases: 11 and 1010 are one; 1100 before a counter; the rest of a
       * hundred when nothing follows and the hundred was not the first thing said. */
      const int64_t before = w[k - 1].value, v = w[k].value;
      const int bare = k == start + 1; /* 10, 100, 1000 without a digit before them */
      const int hundreds = k - 1 - (k >= 2 + start && w[k - 2].value < 10);
      if (v >= 10) w[k].joins = before != 1000 || v != 100 || after;
      else if (before == 10) w[k].joins = bare;
      else if (before == 1000) w[k].joins = bare && !after && k < i && w[k + 1].value == 10;
      else w[k].joins = before == 100 && hundreds > start && !after;
    }
    if (!counted) continue;
    word_t *c = &w[i + 1];
    c->joins = 1;
    const int col = asks ? (s[w[i].from] == 0x4F55 ? 24 : 25) : column(w, i, start);
    const uint32_t cell = 2 * (26 * (uint32_t)c->pattern + (uint32_t)col);
    if (col < 0 || cell + 1 >= d->cell_count) continue;
    if (d->cells[cell] != 0 && d->cells[cell] < d->strings) {
      w[i].kana = kana_at(d, d->string_refs[d->cells[cell]], &w[i].length);
      if (w[i].kana == NULL) w[i].kana = ZERO, w[i].length = 0;
      if (col == 19) w[start].length = 0; /* 20's kana are for both words */
    } else if (asks) {
      if (col == 24) SAY(&w[i], NANN);
    }
    if (w[i].value == 1 && i == start && i > 0 && s[c->from] == 0x65E5 && c->to - c->from == 1
        && s[w[i - 1].to - 1] == 0x6708) {
      /* "one day", but the first of a month */
      static const uint8_t TSUITACHI[] = {0x24, 0x04, 0x1F, 0x21};
      w[i].length = 0;
      SAY(c, TSUITACHI);
      c->joins = 0;
      continue;
    }
    const uint8_t change = d->cells[cell + 1];
    if (change > HALF_VOICED) {
      if ((uint32_t)(change - 2) < d->strings) c->kana = kana_at(d, d->string_refs[change - 2], &c->length);
      if (w[i].length == 0) c->joins = w[i].joins; /* futsuka: one word, where the number stood */
    } else if (change != 0 && c->length > 0 && c->length <= room) {
      memcpy(buffer, c->kana, (size_t)c->length);
      buffer[0] = (uint8_t)(voiced(0x30A0 + buffer[0], change == 1 ? 0x3099 : 0x309A) - 0x30A0);
      c->kana = buffer;
      buffer += c->length;
      room -= c->length;
    }
  }
}

/* ---- phrases ---- */

/* The kana of an unknown word or of one written in kana; 0 when it has none. */
static int spelled_kana(const uint16_t *s, const word_t *w, uint8_t *out) {
  int n = 0;
  for (int i = w->from; i < w->to; i++) {
    uint16_t c = s[i];
    if (c >= 0x3041 && c <= 0x3096) c += 0x60;
    if ((c >= 0x30A1 && c <= 0x30FA) || c == 0x30FC) out[n++] = KANA(c);
  }
  return n;
}

/* "Nani" is "nan" before these: desu, da, no, to, te, na... (it keeps nani before wo, ga, ni, mo) */
static int nan_before(uint16_t c) {
  return c == 0x3067 || c == 0x3060 || c == 0x306E || c == 0x3068 || c == 0x3066 || c == 0x306A || c == 0x3063;
}

static char vowel_of(const uint8_t *kana, int n) {
  for (; n > 0; n--) {
    const uint8_t c = kana[n - 1];
    if (c >= 1 && c <= sizeof(SOUNDS) / sizeof(SOUNDS[0])) return SOUNDS[c - 1].vowel;
    if (c != LONG_MARK) return 0;
  }
  return 0;
}

typedef struct {
  uint16_t c;
  int cp;       /* its place in the caller's text */
  uint32_t raw; /* as written */
} char_t;

/* japanese_kana: text as written, one piece. */
static void put_written(out_t *o, const char_t *c, int n) {
  if (n <= 0) return;
  put_place(o, c[0].cp);
  for (int i = 0; i < n; i++) {
    /* a character beyond U+FFFF is two of these */
    if (i == 0 || c[i].cp != c[i - 1].cp) put_char(o, c[i].raw);
  }
  const char end = PIPER_RECORD_SEP;
  put(o, &end, 1);
}

/* Japanese without marks, s[0..n), as phonemes; written: the same characters in the caller's text. */
static void read_run(const dict_t *d, const uint16_t *s, const char_t *written, int n, out_t *o) {
  word_t *in = malloc((size_t)n * sizeof(word_t));
  word_t *w = malloc((size_t)n * 2 * sizeof(word_t) + sizeof(word_t));
  /* phrase: at most 255 kana a word; changed: counters */
  uint8_t *phrase = malloc((size_t)n * 2 * 256 + 1), *changed = malloc((size_t)n * 8 + 256);
  const int split_n = in && w && phrase && changed ? split(d, s, n, in) : -1;
  if (split_n < 0) {
    o->failed = 1;
    goto done;
  }
  int kept = 0, space = 0;
  for (int i = 0; i < split_n; i++) {
    if (s[in[i].from] == 0x3000) {
      space = 1;
      continue;
    }
    in[kept] = in[i];
    in[kept].apart = space;
    /* A space parts phrases ("Wi-Fi on"), as does a number's start */
    if (kept > 0 && !space && !is_number(d, &in[kept])) {
      in[kept].joins = d->joins[d->class_rows[5 * in[kept - 1].cls + 2] * d->rights + d->class_rows[5 * in[kept].cls + 3]];
    }
    space = 0;
    kept++;
  }
  const int count = read_numbers(d, s, in, kept, w);
  join_numbers(d, s, w, count, changed, n * 8 + 256);
  int length = 0, place = 0; /* of the phrase */
  for (int i = 0; i <= count; i++) {
    uint8_t own[MAX_RUN];
    const uint8_t *kana = i < count ? w[i].kana : NULL;
    int size = i < count ? w[i].length : 0;
    int breaks = i == count || !w[i].joins;
    if (i < count && kana == NULL) {
      kana = own;
      size = spelled_kana(s, &w[i], own);
      /* An unknown word of capitals: its letters */
      if (size == 0 && is_latin(s[w[i].from])) {
        for (int k = w[i].from; k < w[i].to; k++) {
          uint32_t from, to;
          const uint32_t node = step(d, 0, s[k]);
          if (node == 0 || !readings(d, node, &from, &to)) continue;
          for (; from < to; from++) {
            const uint8_t *r = d->ref + 3 * from;
            int m;
            const uint8_t *letter = kana_at(d, r[0] | (uint32_t)r[1] << 8 | (uint32_t)r[2] << 16, &m);
            if (letter == NULL || m == 0 || letter[0] >= PATTERN || !(d->class_rows[5 * d->cls[from] + 4] & SYMBOL)
                || size + m > MAX_RUN) continue;
            memcpy(own + size, letter, (size_t)m);
            size += m;
            break;
          }
        }
      }
    }
    if (i + 1 < count && w[i].to - w[i].from == 1 && s[w[i].from] == 0x4F55 && nan_before(s[w[i + 1].from])) {
      kana = NANN;
      size = sizeof(NANN);
    }
    if (i > 0 && size == 1 && kana[0] == KANA(0x30A6) && (d->class_rows[5 * w[i].cls + 4] & AUX) && length > 0) {
      /* iko + u: a long o */
      const char v = vowel_of(phrase, length);
      if (v == 'o' || v == 'u') {
        phrase[length++] = LONG_MARK;
        continue;
      }
    }
    /* No reading (a rare kanji): eSpeak has a name for it */
    const int unread = o->kana && i < count && size == 0 && w[i].kana == NULL;
    if ((breaks || unread) && length > 0) {
      put_phrase(o, phrase, length, place);
      length = 0;
    }
    if (unread) put_written(o, written + w[i].from, w[i].to - w[i].from);
    if (length == 0 && i < count) place = written[w[i].from].cp;
    for (int k = 0; k < size; k++) {
      if (kana[k] == PHRASE_BREAK) {
        put_phrase(o, phrase, length, place);
        length = 0;
      } else {
        phrase[length++] = kana[k];
      }
    }
  }
done:
  free(in);
  free(w);
  free(phrase);
  free(changed);
}

/* ---- text ---- */

/* A Latin word the dictionary has in another case (usb, google) is respelled in it. */
static int respell(const dict_t *d, uint16_t *s, int n) {
  uint16_t t[32];
  if (n > 32) return 0;
  if (find(d, s, n)) return 1;
  for (int way = 0; way < 3; way++) { /* Google, USB, google */
    for (int i = 0; i < n; i++) {
      const uint16_t low = is_lower(s[i]) ? s[i] : s[i] + 32;
      t[i] = way == 2 || (way == 0 && i > 0) ? low : low - 32;
    }
    if (find(d, t, n)) {
      memcpy(s, t, (size_t)n * sizeof(uint16_t));
      return 1;
    }
  }
  return 0;
}

/* English by eSpeak, its records' phonemes without their marks. */
static void read_english(const char_t *c, int n, out_t *o) {
  if (o->kana) { /* eSpeak changes to English itself */
    put_written(o, c, n);
    return;
  }
  char *text = malloc((size_t)n * 3 + 1);
  if (text == NULL) {
    o->failed = 1;
    return;
  }
  int len = 0;
  for (int i = 0; i < n; i++) {
    const uint16_t w = c[i].c;
    text[len++] = is_latin(w) ? (char)(w - 0xFEE0) : w == 0x2019 ? '\'' : ' ';
  }
  text[len] = '\0';
  char *records = piper_phonemize("en-us", text, 0, 0);
  free(text);
  for (char *r = records; r != NULL && *r;) {
    char *end = strchr(r, PIPER_RECORD_SEP);
    char *ipa = r;
    for (int f = 0; f < 3 && ipa != NULL; f++) {
      ipa = strchr(ipa, PIPER_FIELD_SEP);
      if (ipa != NULL) ipa++;
    }
    if (end == NULL || ipa == NULL || ipa > end) break;
    char *stop = end;
    while (stop > ipa && strchr(" .,;:?!", stop[-1]) != NULL) stop--;
    if (stop > ipa) {
      if (o->len > 0 && o->data[o->len - 1] != ' ') puts_(o, " ");
      put(o, ipa, (size_t)(stop - ipa));
    }
    r = end + 1;
  }
  free(records);
}

/* Text without marks: Japanese, with English words cut out. */
static void read_clause(const dict_t *d, char_t *c, int n, out_t *o) {
  uint16_t *s = malloc((size_t)(n + 1) * sizeof(uint16_t));
  if (s == NULL) {
    o->failed = 1;
    return;
  }
  for (int i = 0; i < n; i++) s[i] = c[i].c;
  int from = 0;
  for (int i = 0; i <= n;) {
    int end = i, words = 0, lower = 0, unknown = 0;
    if (i < n && is_latin(s[i])) {
      /* A stretch of Latin words: English if long, or if the dictionary lacks one of them */
      for (int k = i; k < n; ) {
        int m = k;
        while (m < n && (is_latin(s[m]) || (s[m] == 0x2019 && m > k && m + 1 < n && is_latin(s[m + 1])))) {
          lower |= is_lower(s[m]);
          m++;
        }
        lower |= m - k > 5; /* SETTINGS is a word, HDR is not */
        if (m - k > 1 && !respell(d, s + k, m - k)) unknown = 1;
        end = m;
        while (m < n && s[m] == 0x3000) m++;
        if (++words > 3) unknown = 1; /* a sentence */
        if (m == end || m >= n || !is_latin(s[m])) break;
        k = m;
      }
      /* v2, B-1: letters with digits stay */
      if (!lower || !unknown) {
        i = end;
        continue;
      }
    } else if (i < n) {
      i++;
      if (i - from < MAX_RUN) continue;
      end = i;
    }
    if (i > from && !o->failed) read_run(d, s + from, c + from, i - from, o);
    if (i >= n) break;
    if (end > i) read_english(c + i, end - i, o);
    from = i = end;
  }
  free(s);
}

/* How a mark ends the clause before it: 0 not at all, else the voice's mark. */
static char mark_of(const char_t *c, int n, int i) {
  const int digits = i > 0 && i + 1 < n && is_digit(c[i - 1].c) && is_digit(c[i + 1].c);
  switch (c[i].c) {
  case 0x3002: return '.';
  case 0xFF0E: /* 3.14, U.S., Node.js */
    return i + 1 == n || c[i + 1].c == 0x3000 || c[i + 1].raw == '\n' ? '.' : 0;
  case 0xFF1F: return '?';
  case 0xFF01: return '!';
  case 0x3001: return ',';
  case 0xFF0C: case 0xFF1A: case 0xFF1B: return digits ? 0 : ',';
  case 0x2026: case 0x2015: case 0x2014: return ',';
  }
  return c[i].raw == '\n' ? '.' : 0;
}

static char *read_text(const void *japanese, const char *text, int kana) {
  const dict_t *d = japanese;
  if (d == NULL || text == NULL) return NULL;
  const size_t bytes = strlen(text);
  if (bytes > 1 << 24) return NULL;
  char_t *c = malloc((bytes + 1) * sizeof(char_t));
  if (c == NULL) return NULL;
  int n = 0, cps = 0;
  for (size_t i = 0; i < bytes; cps++) {
    const uint8_t b = (uint8_t)text[i];
    const int more = b < 0x80 ? 0 : b < 0xE0 ? 1 : b < 0xF0 ? 2 : 3;
    uint32_t cp = more == 0 ? b : b & (0x3F >> more);
    i++;
    for (int k = 0; k < more && i < bytes && ((uint8_t)text[i] & 0xC0) == 0x80; k++, i++) {
      cp = cp << 6 | ((uint8_t)text[i] & 0x3F);
    }
    const uint32_t raw = cp;
    if (cp == 0x200B || cp == 0xFEFF || (cp >= 0xFE00 && cp <= 0xFE0F)) continue;
    cp = widened(d, cp);
    if ((cp == 0x3099 || cp == 0x309A || cp == 0x309B || cp == 0x309C) && n > 0) {
      const uint16_t one = voiced(c[n - 1].c, cp == 0x309B ? 0x3099 : cp == 0x309C ? 0x309A : cp);
      if (one) {
        c[n - 1].c = one;
        continue;
      }
    }
    if (cp > 0xFFFF) {
      c[n].cp = cps;
      c[n].raw = raw;
      c[n++].c = (uint16_t)(0xD7C0 + (cp >> 10));
      cp = 0xDC00 | (cp & 0x3FF);
    }
    c[n].cp = cps;
    c[n].raw = raw;
    c[n++].c = (uint16_t)cp;
  }
  /* Small tsu or the long mark by itself (moving by character) has no sound: said by name */
  if (n == 1 && (c[0].c == 0x3063 || c[0].c == 0x30C3)) c[0].c = 0x30C4;
  if (n == 1 && c[0].c == 0x30FC) {
    c[1] = c[0];
    c[0].c = 0x9577;
    c[1].c = 0x97F3;
    n = 2;
  }

  out_t out = {0}, clause = {0};
  out.kana = kana;
  puts_(&out, "");
  for (int from = 0; from < n && !out.failed;) {
    int i = from;
    char mark = 0;
    while (i < n && (mark = mark_of(c, n, i)) == 0) i++;
    int end = i;
    while (end < n && mark_of(c, n, end) != 0) {
      const char m = mark_of(c, n, end++);
      if (mark == ',' || (mark == '.' && m == '?')) mark = m == ',' ? mark : m;
    }
    if (kana) {
      read_clause(d, c + from, i - from, &out);
      put_written(&out, c + i, end - i);
      from = end;
      continue;
    }
    clause.len = 0;
    read_clause(d, c + from, i - from, &clause);
    if (clause.failed) out.failed = 1;
    if (clause.len > 0 && !out.failed) {
      char head[48];
      const int stops = mark != ',' || end == n;
      snprintf(head, sizeof(head), "%c%c%d%c%d%c", stops ? 'S' : 'C', PIPER_FIELD_SEP, c[from].cp, PIPER_FIELD_SEP,
               end < n ? c[end].cp : cps, PIPER_FIELD_SEP);
      puts_(&out, head);
      put(&out, clause.data, clause.len);
      const char tail[] = {mark, mark == ',' ? ' ' : PIPER_RECORD_SEP, PIPER_RECORD_SEP};
      put(&out, tail + (mark == 0), mark == ',' ? 3 : mark ? 2 : 1);
    }
    from = end;
  }
  free(clause.data);
  free(c);
  if (out.failed) {
    free(out.data);
    return NULL;
  }
  return out.data;
}

char *japanese_phonemize(const void *japanese, const char *text_utf8) {
  return read_text(japanese, text_utf8, 0);
}

char *japanese_kana(const char *dictionary, const char *text_utf8) {
  void *japanese = japanese_open(dictionary);
  char *pieces = japanese != NULL ? read_text(japanese, text_utf8, 1) : NULL;
  japanese_close(japanese);
  return pieces;
}

char *natural_phonemize(const char *reader, const char *text_utf8, int tie)
{
  /* eSpeak's voices may be "gmw/en", never an absolute path */
  const int is_path = reader[0] == '/' || reader[0] == '\\' || (reader[0] != 0 && reader[1] == ':');
  if (strcmp(reader, READER_KOREAN) == 0) return korean_phonemize(text_utf8);
  if (strcmp(reader, READER_CHINESE) == 0) return chinese_phonemize(text_utf8);
  if (strcmp(reader, READER_KAZAKH) == 0) return kazakh_phonemize(text_utf8);
  if (!is_path) return piper_phonemize(reader, text_utf8, 1, tie);
  void *japanese = japanese_open(reader);
  char *records = japanese != NULL ? japanese_phonemize(japanese, text_utf8) : NULL;
  japanese_close(japanese);
  return records;
}
