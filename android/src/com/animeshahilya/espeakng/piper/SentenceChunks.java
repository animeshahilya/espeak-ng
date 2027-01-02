/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Where a text-in voice's text ({@link Phonon}) is cut into model runs: whole
 * sentences, several to a run up to a budget, as such models read best. Before
 * (2026-10-14), every '.' ended a sentence ("3.5", "Dr.", "1.9.7" and "U.S."
 * each became two or three runs, each read as a sentence of its own) and a long
 * sentence was cut at whatever word reached the budget, with a full stop added.
 *
 * <p>A sentence past the budget is cut at its commas, semicolons and colons, at
 * a word (with a comma, so the voice keeps a continuing tone) only where a
 * clause is itself too long, into pieces of even length. The first run is cut
 * short for quick first audio, at a clause if one ends in time. Budgets grow
 * with the model speed: a faster voice says more letters in the same time.
 */
final class SentenceChunks {
    /** Run sizes in letters: the first short for quick first audio. */
    static final int FIRST_CHUNK = 60;
    static final int CHUNK = 160;
    /** Longest runs in letters, whatever the speed. */
    static final int MAX_FIRST_CHUNK = 130;
    static final int MAX_CHUNK = 270;

    /** Words a '.' follows without ending the sentence. */
    private static final java.util.Set<String> ABBREVIATIONS = new java.util.HashSet<>(Arrays.asList(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "inc", "ltd", "co", "corp",
            "ave", "blvd", "no", "rs", "fig", "vol", "approx", "dept", "govt", "mt"));
    /** Closing marks that stay with the sentence they close. */
    private static final String CLOSERS = "\"')]}»”’」』";

    private SentenceChunks() {
    }

    /** @param modelSpeed the speed asked of the model (1 = its own) */
    static List<PiperPhonemes.Chunk> chunks(String text, float modelSpeed) {
        final float grow = Math.max(0.5f, modelSpeed);
        final int first = Math.min(MAX_FIRST_CHUNK, Math.round(FIRST_CHUNK * grow));
        final int later = Math.min(MAX_CHUNK, Math.round(CHUNK * grow));
        final List<PiperPhonemes.Chunk> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        final int[] cps = text.codePoints().toArray();
        int curStart = -1;
        int curEnd = -1;
        for (int[] s : sentences(cps)) {
            if (out.isEmpty() && curStart >= 0 && s[1] - curStart <= first) {
                curEnd = s[1]; // short sentences share the first run too
                continue;
            }
            if (out.isEmpty() && curStart < 0 && s[1] - s[0] <= first) {
                curStart = s[0];
                curEnd = s[1];
                continue;
            }
            if (out.isEmpty() && curStart < 0) {
                final int head = firstPiece(cps, s[0], s[1], first);
                add(out, cps, s[0], head, head == s[1]);
                if (head < s[1]) {
                    curStart = addAllButLast(out, cps, skipSpaces(cps, head), s[1], later);
                    curEnd = s[1];
                }
                continue;
            }
            if (!out.isEmpty() && curStart >= 0 && s[1] - curStart <= later) {
                curEnd = s[1];
                continue;
            }
            if (curStart >= 0) {
                add(out, cps, curStart, curEnd, true);
            }
            curStart = addAllButLast(out, cps, s[0], s[1], later);
            curEnd = s[1];
        }
        if (curStart >= 0) {
            add(out, cps, curStart, curEnd, true);
        }
        return out;
    }

    /** The sentence [from, to) in pieces; returns where the last one starts: the next sentence may share it. */
    private static int addAllButLast(List<PiperPhonemes.Chunk> out, int[] cps, int from, int to, int max) {
        final List<int[]> pieces = splitSentence(cps, from, to, max);
        for (int[] piece : pieces.subList(0, pieces.size() - 1)) {
            add(out, cps, piece[0], piece[1], false);
        }
        return pieces.get(pieces.size() - 1)[0];
    }

    /** A chunk of [from, to); a piece that ends mid-sentence gets a comma. */
    private static void add(List<PiperPhonemes.Chunk> out, int[] cps, int from, int to, boolean endsSentence) {
        while (to > from && isSpace(cps[to - 1])) {
            to--;
        }
        from = skipSpaces(cps, from);
        if (to <= from) {
            return;
        }
        String said = new String(cps, from, to - from);
        if (!endsSentence && !isClauseMark(cps[to - 1]) && !isSentenceMark(cps[to - 1])) {
            said += ",";
        }
        out.add(new PiperPhonemes.Chunk(from, to, said, endsSentence));
    }

    /** Sentence spans [start, end) in code points, each ending after its mark and closers. */
    static List<int[]> sentences(int[] cps) {
        final List<int[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < cps.length; i++) {
            final int c = cps[i];
            boolean end = c == '\n' || c == '।' || c == '॥' || c == '꯫' || c == '。' || c == '！' || c == '？' || c == '؟';
            if (!end && (c == '.' || c == '!' || c == '?' || c == '…')) {
                final int next = i + 1 < cps.length ? cps[i + 1] : ' ';
                end = (isSpace(next) || CLOSERS.indexOf(next) >= 0) && !(c == '.' && abbreviationBefore(cps, start, i));
            }
            if (end) {
                int j = i + 1;
                while (j < cps.length && CLOSERS.indexOf(cps[j]) >= 0) {
                    j++;
                }
                addSpan(out, cps, start, j);
                start = j;
                i = j - 1;
            }
        }
        addSpan(out, cps, start, cps.length);
        return out;
    }

    private static void addSpan(List<int[]> out, int[] cps, int from, int to) {
        from = skipSpaces(cps, from);
        if (from < to) {
            out.add(new int[] {from, to});
        }
    }

    /** "Dr." "Mr." "U.S." "J." - a '.' at {@code dot} that does not end the sentence. */
    private static boolean abbreviationBefore(int[] cps, int sentenceStart, int dot) {
        int w = dot;
        while (w > sentenceStart && (Character.isLetterOrDigit(cps[w - 1]) || cps[w - 1] == '.')) {
            w--;
        }
        final String word = new String(cps, w, dot - w);
        if (word.isEmpty()) {
            return false;
        }
        if (ABBREVIATIONS.contains(word.toLowerCase(java.util.Locale.ROOT))) {
            return true;
        }
        // One letter ("J.") or dotted initials ("U.S", "e.g"): letters only, each one long.
        for (String part : word.split("\\.", -1)) {
            if (part.codePointCount(0, part.length()) != 1 || !Character.isLetter(part.codePointAt(0))) {
                return false;
            }
        }
        return true;
    }

    /** Where the first run stops: whole clauses up to the budget, else the word nearest it. */
    private static int firstPiece(int[] cps, int from, int to, int budget) {
        if (to - from <= budget) {
            return to;
        }
        int end = from;
        for (int[] c : clauses(cps, from, to)) {
            if (c[1] - from > budget) {
                break;
            }
            end = c[1];
        }
        if (end > from) {
            return end;
        }
        return wordCut(cps, from, from + budget, to);
    }

    /** A sentence as runs of at most {@code budget} letters: whole clauses, long clauses cut evenly at words. */
    private static List<int[]> splitSentence(int[] cps, int from, int to, int budget) {
        final List<int[]> out = new ArrayList<>();
        if (to - from <= budget) {
            out.add(new int[] {from, to});
            return out;
        }
        int curStart = -1;
        int curEnd = -1;
        for (int[] c : clauses(cps, from, to)) {
            if (c[1] - c[0] > budget) {
                if (curStart >= 0) {
                    out.add(new int[] {curStart, curEnd});
                    curStart = -1;
                }
                final int parts = (c[1] - c[0] + budget - 1) / budget;
                int at = c[0];
                for (int p = 1; p < parts; p++) {
                    final int cut = wordCut(cps, at, c[0] + (c[1] - c[0]) * p / parts, c[1]);
                    out.add(new int[] {at, cut});
                    at = skipSpaces(cps, cut);
                }
                out.add(new int[] {at, c[1]});
            } else if (curStart >= 0 && c[1] - curStart > budget) {
                out.add(new int[] {curStart, curEnd});
                curStart = c[0];
                curEnd = c[1];
            } else {
                if (curStart < 0) {
                    curStart = c[0];
                }
                curEnd = c[1];
            }
        }
        if (curStart >= 0) {
            out.add(new int[] {curStart, curEnd});
        }
        return out;
    }

    /** Clause spans: cut after , ; : – — that a space follows. */
    private static List<int[]> clauses(int[] cps, int from, int to) {
        final List<int[]> out = new ArrayList<>();
        int start = from;
        for (int i = from; i < to; i++) {
            if (isClauseMark(cps[i]) && i + 1 < to && isSpace(cps[i + 1])) {
                out.add(new int[] {start, i + 1});
                start = skipSpaces(cps, i + 1);
            }
        }
        if (start < to) {
            out.add(new int[] {start, to});
        }
        return out;
    }

    /** The word boundary (a space) nearest {@code target}, strictly inside (from, to); else {@code to}. */
    private static int wordCut(int[] cps, int from, int target, int to) {
        for (int d = 0; d < to - from; d++) {
            final int before = target - d;
            if (before > from && before < to && isSpace(cps[before])) {
                return before;
            }
            final int after = target + d;
            if (after > from && after < to && isSpace(cps[after])) {
                return after;
            }
        }
        return to;
    }

    private static int skipSpaces(int[] cps, int i) {
        while (i < cps.length && isSpace(cps[i])) {
            i++;
        }
        return i;
    }

    private static boolean isSpace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static boolean isClauseMark(int c) {
        return c == ',' || c == ';' || c == ':' || c == '–' || c == '—' || c == '،' || c == '、' || c == '，';
    }

    private static boolean isSentenceMark(int c) {
        return c == '.' || c == '!' || c == '?' || c == '…' || c == '।' || c == '॥' || c == '꯫' || c == '。' || c == '؟'
                || c == '！' || c == '？' || CLOSERS.indexOf(c) >= 0;
    }

    /** Digits of other scripts as 0-9, one for one. */
    static String asciiDigits(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c > 0x7f && Character.isDigit(c)) {
                if (out == null) {
                    out = new StringBuilder(text);
                }
                out.setCharAt(i, (char) ('0' + Character.digit(c, 10)));
            }
        }
        return out == null ? text : out.toString();
    }
}
