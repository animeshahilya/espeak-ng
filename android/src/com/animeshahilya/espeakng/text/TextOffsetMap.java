/*
 * Copyright (C) 2026 eSpeak NG contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.animeshahilya.espeakng.text;

import com.animeshahilya.espeakng.TtsService;

/**
 * Maps UTF-16 boundary offsets in a transformed string back to offsets in an
 * earlier version of the text, so that word-boundary events reported for the
 * text actually handed to the synthesizer can be translated back to offsets
 * in the text the caller originally supplied.
 *
 * <p>{@link TtsService#onSynthesizeText} runs a chain of preprocessing steps
 * (user-dictionary replacement, NATO spelling expansion, programming-symbol
 * expansion, Indian-number formatting, digit separation, Unicode
 * normalization, emoji handling, ...), several of which can change the
 * length of the text. Without compensation, {@code rangeStart()} offsets
 * computed against the final, transformed text point at the wrong place in
 * the original text as soon as any earlier step changed length - e.g. a
 * dictionary rule expanding "AIIMS" into a much longer phrase shifts every
 * word-boundary position reported afterward. Each call to {@link #diff} maps
 * one step's output back to its input; {@link #composeWith} chains that map
 * behind the accumulated map from all earlier steps, so the final map
 * translates all the way back to the original text regardless of how many
 * steps ran.
 */
public final class TextOffsetMap {
    /**
     * Boundary map of size {@code newLength + 1}: entry {@code i} is the
     * offset in the previous text corresponding to UTF-16 offset {@code i}
     * in the newer text. Interior positions of a changed run map to the end
     * of the corresponding run in the previous text (matching
     * {@link UnicodeNormalization.Result}'s convention), so mapped ranges
     * are always monotonic and never invert.
     */
    private final int[] mToPrevious;

    private TextOffsetMap(int[] toPrevious) {
        mToPrevious = toPrevious;
    }

    /** Wraps an already-computed boundary map (e.g. from {@link UnicodeNormalization}). */
    public static TextOffsetMap fromBoundaryMap(int[] toPrevious) {
        return new TextOffsetMap(toPrevious);
    }

    /**
     * This map with {@code count} inserted characters at the front (the
     * say-"capital" prefix): inserted positions map to 0, the rest shift by
     * {@code count} and keep their mapping. Identity when there is no map.
     */
    public TextOffsetMap prependBoundary(int count) {
        if (mToPrevious == null || count <= 0) {
            return this;
        }
        final int[] shifted = new int[mToPrevious.length + count];
        for (int i = count; i < shifted.length; i++) {
            shifted[i] = mToPrevious[i - count];
        }
        return new TextOffsetMap(shifted);
    }

    /** Maps a UTF-16 offset in the newer text to one in the previous text. */
    public int toPrevious(int offset) {
        return clamp(mToPrevious, offset);
    }

    /**
     * Shared boundary-map lookup (also used by
     * {@link UnicodeNormalization}): interior clamps keep mapped ranges
     * monotonic so the two maps can never diverge.
     */
    public static int clamp(int[] toPrevious, int offset) {
        if (offset <= 0) {
            return 0;
        }
        if (toPrevious == null || toPrevious.length == 0) {
            return 0;
        }
        if (offset >= toPrevious.length) {
            return toPrevious[toPrevious.length - 1];
        }
        return toPrevious[offset];
    }

    /**
     * Returns a map from this (newer) map's domain straight back through
     * {@code older}'s domain - i.e. {@code result.toPrevious(x) ==
     * older.toPrevious(this.toPrevious(x))}. Pass the accumulated map from
     * every earlier step as {@code older} to fold a new step into the chain.
     */
    public TextOffsetMap composeWith(TextOffsetMap older) {
        if (older == null) {
            return this;
        }
        if (mToPrevious == null) {
            return older;
        }
        final int[] composed = new int[mToPrevious.length];
        for (int i = 0; i < mToPrevious.length; i++) {
            composed[i] = older.toPrevious(mToPrevious[i]);
        }
        return new TextOffsetMap(composed);
    }

    /**
     * Above this many oldLength*newLength character-pairs, the exact O(n*m)
     * diff is skipped in favour of an anchor-split diff (halves), to bound
     * worst-case cost on pathologically long input. Ordinary clause-sized
     * TTS text stays far under this.
     */
    private static final long MAX_DP_CELLS = 400_000L;

    /**
     * Above this many, the slice is first cut at a stretch of text that is
     * unchanged and occurs once on both sides. Money, maths or web addresses
     * read out at both ends of a paragraph otherwise compared every character
     * of it with every other (15 ms for 1100 characters, now under 1).
     */
    private static final long SPLIT_DP_CELLS = 4096L;

    /**
     * Builds a map from {@code after} back to {@code before}, given both
     * strings. Diffs at the character level using a longest-common-
     * subsequence alignment, so multiple disjoint edits in the same call
     * (e.g. two separate dictionary rules firing in one sentence) are each
     * tracked precisely rather than collapsed into one region. Falls back
     * to a coarse common-prefix/suffix trim - a single changed region -
     * for inputs too large to diff exactly.
     */
    public static TextOffsetMap diff(String before, String after) {
        if (before == null) before = "";
        if (after == null) after = "";
        final int n = before.length();
        final int m = after.length();

        int prefix = 0;
        final int maxPrefix = Math.min(n, m);
        while (prefix < maxPrefix && before.charAt(prefix) == after.charAt(prefix)) {
            prefix++;
        }
        // Do not split a surrogate pair across the prefix boundary
        if (prefix > 0 && Character.isHighSurrogate(before.charAt(prefix - 1))
                && prefix < n && Character.isLowSurrogate(before.charAt(prefix))) {
            prefix--;
        }

        int suffix = 0;
        final int maxSuffix = Math.min(n, m) - prefix;
        while (suffix < maxSuffix
                && before.charAt(n - 1 - suffix) == after.charAt(m - 1 - suffix)) {
            suffix++;
        }
        // Do not split a surrogate pair across the suffix boundary
        if (suffix > 0 && Character.isLowSurrogate(before.charAt(n - suffix))
                && (n - suffix - 1 >= 0) && Character.isHighSurrogate(before.charAt(n - suffix - 1))) {
            suffix--;
        }

        final int[] offsets = new int[m + 1];
        for (int k = 0; k <= prefix; k++) {
            offsets[k] = k;
        }

        final int nSlice = n - suffix - prefix;
        final int mSlice = m - suffix - prefix;

        // Bound both the DP table area and the individual dimensions.
        // A slice like 1 x 400000 would pass the product check but allocate
        // 400000 arrays. Cap each dimension at 2000 (2000^2 = 4M > MAX_DP_CELLS,
        // but the product check will catch the extreme cases).
        final int MAX_DIM = 2000;
        if ((long) nSlice * (long) mSlice > SPLIT_DP_CELLS
                && fillByUniqueAnchor(offsets, before, after, prefix, n - suffix, prefix, m - suffix)) {
            // The halves are in place.
        } else if ((long) nSlice * (long) mSlice > MAX_DP_CELLS
                || nSlice > MAX_DIM
                || mSlice > MAX_DIM) {
            // Too big for the exact diff, but the usual shape (two small
            // edits near opposite ends of a long request, the middle
            // unchanged) must not collapse every interior offset to the
            // slice end: split at an unchanged anchor and diff the halves.
            if (!fillByAnchorSplit(offsets, before, after,
                    prefix, n - suffix, prefix, m - suffix)) {
                fillUnmatchedRun(offsets, prefix, m - suffix, prefix, n - suffix);
            }
        } else if (nSlice > 0 && mSlice > 0) {
            // Suffix-based LCS length table for the changed middle slice only.
            // Suffix-first so alignment takes the earliest valid match on ties.
            final int stride = mSlice + 1;
            final int[] dp = new int[(nSlice + 1) * stride];
            for (int i = nSlice - 1; i >= 0; i--) {
                final int rowOffset = i * stride;
                final int nextRowOffset = (i + 1) * stride;
                for (int j = mSlice - 1; j >= 0; j--) {
                    if (matches(before, after, prefix, i, j, nSlice, mSlice)) {
                        dp[rowOffset + j] = dp[nextRowOffset + j + 1] + 1;
                    } else {
                        final int down = dp[nextRowOffset + j];
                        final int right = dp[rowOffset + j + 1];
                        dp[rowOffset + j] = down >= right ? down : right;
                    }
                }
            }

            int i = 0, j = 0;
            int prevOldEnd = prefix;
            int prevNewEnd = prefix;
            while (i < nSlice && j < mSlice) {
                if (matches(before, after, prefix, i, j, nSlice, mSlice)) {
                    fillUnmatchedRun(offsets, prevNewEnd, prefix + j, prevOldEnd, prefix + i);
                    offsets[prefix + j] = prefix + i;
                    prevOldEnd = prefix + i + 1;
                    prevNewEnd = prefix + j + 1;
                    i++;
                    j++;
                } else if (dp[(i + 1) * stride + j] >= dp[i * stride + j + 1]) {
                    i++;
                } else {
                    j++;
                }
            }
            fillUnmatchedRun(offsets, prevNewEnd, m - suffix, prevOldEnd, n - suffix);
        } else {
            fillUnmatchedRun(offsets, prefix, m - suffix, prefix, n - suffix);
        }

        for (int k = m - suffix; k <= m; k++) {
            offsets[k] = n - (m - k);
        }

        return new TextOffsetMap(offsets);
    }

    /**
     * Whether slice chars i (before) and j (after) align: equal, and a
     * surrogate only together with the same other half, so an emoji is never
     * matched half-way.
     */
    private static boolean matches(String before, String after, int prefix, int i, int j,
                                   int nSlice, int mSlice) {
        final char b = before.charAt(prefix + i);
        if (b != after.charAt(prefix + j)) {
            return false;
        }
        if (Character.isHighSurrogate(b)) {
            return i + 1 < nSlice && j + 1 < mSlice
                    && Character.isLowSurrogate(before.charAt(prefix + i + 1))
                    && before.charAt(prefix + i + 1) == after.charAt(prefix + j + 1);
        }
        if (Character.isLowSurrogate(b)) {
            return i > 0 && j > 0
                    && Character.isHighSurrogate(before.charAt(prefix + i - 1))
                    && before.charAt(prefix + i - 1) == after.charAt(prefix + j - 1);
        }
        return true;
    }

    private static final int UNIQUE_ANCHOR = 24;

    /**
     * As {@link #fillByAnchorSplit}, but only at a stretch found exactly once
     * in both slices, looked for outward from the middle: the only place it
     * can align to, so the result is the exact diff's.
     */
    private static boolean fillByUniqueAnchor(int[] offsets, String before, String after,
                                              int n0, int n1, int m0, int m1) {
        final String oldSlice = before.substring(n0, n1);
        final String newSlice = after.substring(m0, m1);
        final int middle = (oldSlice.length() - UNIQUE_ANCHOR) / 2;
        for (int step = 0; step < 12; step++) {
            final int at = middle + ((step & 1) == 0 ? step / 2 : -(step + 1) / 2) * UNIQUE_ANCHOR;
            if (at < 0 || at + UNIQUE_ANCHOR > oldSlice.length()
                    || Character.isLowSurrogate(oldSlice.charAt(at))
                    || Character.isHighSurrogate(oldSlice.charAt(at + UNIQUE_ANCHOR - 1))) {
                continue;
            }
            final String anchor = oldSlice.substring(at, at + UNIQUE_ANCHOR);
            final int hit = newSlice.indexOf(anchor);
            if (hit < 0 || newSlice.indexOf(anchor, hit + 1) >= 0
                    || oldSlice.indexOf(anchor) != at || oldSlice.indexOf(anchor, at + 1) >= 0) {
                continue;
            }
            for (int k = 0; k < UNIQUE_ANCHOR; k++) {
                offsets[m0 + hit + k] = n0 + at + k;
            }
            spliceRange(offsets, diff(oldSlice.substring(0, at), newSlice.substring(0, hit)), n0, m0, hit);
            spliceRange(offsets, diff(oldSlice.substring(at + UNIQUE_ANCHOR), newSlice.substring(hit + UNIQUE_ANCHOR)),
                    n0 + at + UNIQUE_ANCHOR, m0 + hit + UNIQUE_ANCHOR,
                    newSlice.length() - hit - UNIQUE_ANCHOR);
            return true;
        }
        return false;
    }

    /**
     * Fills {@code offsets} for {@code before[n0,n1)} -> {@code after[m0,m1)}
     * by splitting at an unchanged 32-char anchor from the middle of the
     * before-slice and diffing both halves (each at most about half the
     * size, so the recursion ends). False when no anchor matches (the
     * caller falls back to the coarse run).
     */
    private static boolean fillByAnchorSplit(int[] offsets, String before, String after,
                                             int n0, int n1, int m0, int m1) {
        final int anchorLen = 32;
        final int nLen = n1 - n0;
        final int mLen = m1 - m0;
        if (nLen < anchorLen || mLen < anchorLen) {
            return false;
        }
        int a0 = n0 + (nLen - anchorLen) / 2;
        if (Character.isLowSurrogate(before.charAt(a0))) {
            a0--; // keep a surrogate pair whole at the window start
        }
        if (a0 < n0 || a0 + anchorLen > n1) {
            return false;
        }
        // The anchor's true occurrence sits near where the same relative
        // position falls in the after-slice (drift = the net length change
        // before it). The first indexOf hit is wrong for repetitive text
        // (every period offers one), so take the occurrence nearest that
        // expected spot, and only within a plausible drift of it.
        final String anchor = before.substring(a0, a0 + anchorLen);
        final int expected = m0 + (a0 - n0);
        final int maxDrift = Math.max(anchorLen, Math.abs(mLen - nLen)) + 64;
        int hit = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int p = after.indexOf(anchor, m0), tried = 0;
             p >= 0 && p + anchorLen <= m1 && tried < 4096;
             p = after.indexOf(anchor, p + 1), tried++) {
            final int dist = Math.abs(p - expected);
            if (dist < bestDist) {
                bestDist = dist;
                hit = p;
            }
            if (p > expected + bestDist) {
                break; // occurrences only get farther from here
            }
        }
        if (hit < 0 || bestDist > maxDrift) {
            return false;
        }
        for (int k = 0; k < anchorLen; k++) {
            offsets[hit + k] = a0 + k;
        }
        spliceRange(offsets, diff(before.substring(n0, a0), after.substring(m0, hit)), n0, m0, hit - m0);
        spliceRange(offsets, diff(before.substring(a0 + anchorLen, n1),
                after.substring(hit + anchorLen, m1)), a0 + anchorLen, hit + anchorLen, m1 - hit - anchorLen);
        return true;
    }

    /** Copies a sub-diff's offsets for {@code after[m0, m0+len]} into the full map. */
    private static void spliceRange(int[] offsets, TextOffsetMap sub, int n0, int m0, int len) {
        for (int k = 0; k <= len; k++) {
            offsets[m0 + k] = n0 + sub.toPrevious(k);
        }
    }

    private static void fillUnmatchedRun(int[] offsets, int newStart, int newEndExclusive,
                                          int oldStart, int oldEnd) {
        if (newStart >= newEndExclusive) {
            return;
        }
        offsets[newStart] = oldStart;
        for (int k = newStart + 1; k < newEndExclusive; k++) {
            offsets[k] = oldEnd;
        }
    }

}


