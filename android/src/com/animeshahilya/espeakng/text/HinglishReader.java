package com.animeshahilya.espeakng.text;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Opt-in (beta): reads Hindi typed in Latin letters ("aap kaise ho") with
 * Hindi pronunciation. Recognised words are rewritten in Devanagari, and
 * eSpeak's own script detection then speaks them with the Hindi voice.
 *
 * The word list (data/hinglish/hi.tsv, built by tools/build_hinglish.py
 * from Google's Dakshina romanization lexicon, CC BY-SA 4.0) maps each
 * Latin spelling to its most attested Devanagari word, flagged when the
 * spelling is also an English word ("main", "to", "ho").
 *
 * Decided per sentence, by its grammar words ("hai", "ka", "kaise", flagged
 * in the list): the list also has names and borrowed words ("priya", "call",
 * "office"), and those counted as proof before, so "Call Priya" was read as
 * Hindi and "Pooja Hegde" had a Hindi first name and an English surname. A
 * sentence without a grammar word needs three other Hindi words; a title or
 * a name (every word capitalised) needs two grammar words. Words outside the
 * list count against, except capitalised ones inside the sentence (names).
 * In a Hindi sentence every listed word is converted, but a name of several
 * words is read by one voice: converted whole or left whole.
 */
public final class HinglishReader {
    private static final String TAG = "HinglishReader";
    private static final String FILE = "hinglish/hi.tsv";

    private static volatile Map<String, String> sHindi;
    private static volatile Map<String, String> sShared;
    /** Grammar words: the proof that a sentence is Hindi. All are in {@link #sHindi} too. */
    private static volatile Set<String> sGrammar;

    private HinglishReader() {
    }

    /** Warm up the Hinglish dictionary in background */
    public static void warmup() {
        load();
    }

    /** Loads the word list on first use, so installs with the setting off never pay for it. */
    private static void load() {
        if (sHindi != null) {
            return;
        }
        synchronized (HinglishReader.class) {
            if (sHindi != null) {
                return;
            }
            final Map<String, String> hindi = new HashMap<String, String>(32768);
            final Map<String, String> shared = new HashMap<String, String>(8192);
            final Set<String> grammar = new HashSet<String>(512);
            if (BundledData.ready()) {
                try (BufferedReader in = BundledData.reader(FILE)) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        final int a = line.indexOf('\t');
                        final int b = line.indexOf('\t', a + 1);
                        if (a <= 0 || b <= a || b + 1 >= line.length()) {
                            continue;
                        }
                        final String roman = line.substring(0, a);
                        final String deva = line.substring(a + 1, b);
                        final char flag = line.charAt(b + 1);
                        (flag == '1' ? shared : hindi).put(roman, deva);
                        if (flag == '2') {
                            grammar.add(roman);
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    Log.e(TAG, "Hinglish word list unavailable", e);
                }
            }
            sShared = shared;
            sGrammar = grammar;
            sHindi = hindi;
        }
    }

    public static String process(String text) {
        if (text == null || text.isEmpty() || !AsciiUtils.hasAsciiLetter(text)) {
            return text;
        }
        load();
        final Map<String, String> hindi = sHindi;
        final Map<String, String> shared = sShared;
        final Set<String> grammar = sGrammar;
        if (hindi == null || hindi.isEmpty()) {
            return text;
        }
        final StringBuilder out = new StringBuilder(text.length() + 16);
        int start = 0;
        final int len = text.length();
        while (start < len) {
            int end = start;
            while (end < len && !isSentenceEnd(text.charAt(end))) {
                end++;
            }
            if (end < len) {
                end++; // keep the terminator with its sentence
            }
            convertSentence(text, start, end, hindi, shared, grammar, out);
            start = end;
        }
        return out.toString();
    }

    private static void convertSentence(String text, int from, int to, Map<String, String> hindi,
                                        Map<String, String> shared, Set<String> grammar, StringBuilder out) {
        if (!isHindi(text, from, to, hindi, shared, grammar)) {
            out.append(text, from, to);
            return;
        }
        for (int i = from; i < to; ) {
            if (!AsciiUtils.isAsciiLetter(text.charAt(i))) {
                out.append(text.charAt(i++));
                continue;
            }
            final int j = wordEnd(text, i, to);
            final int name = nameEnd(text, i, to, grammar);
            if (name > j) {
                final StringBuilder whole = new StringBuilder();
                for (int k = i; k < name; ) {
                    final int e = wordEnd(text, k, name);
                    final String deva = e > k ? hindiFor(text, k, e, hindi, shared) : null;
                    if (e > k && deva == null) {
                        whole.setLength(0);
                        whole.append(text, i, name);
                        break;
                    }
                    whole.append(e > k ? deva : text.substring(k, k + 1));
                    k = Math.max(e, k + 1);
                }
                out.append(whole);
                i = name;
                continue;
            }
            final String deva = hindiFor(text, i, j, hindi, shared);
            if (deva != null) {
                out.append(deva);
            } else {
                out.append(text, i, j);
            }
            i = j;
        }
    }

    private static boolean isHindi(String text, int from, int to, Map<String, String> hindi,
                                   Map<String, String> shared, Set<String> grammar) {
        int proof = 0;
        int hindiWords = 0;
        int otherWords = 0;
        int words = 0;
        boolean allCapitalised = true;
        for (int i = from; i < to; ) {
            if (!AsciiUtils.isAsciiLetter(text.charAt(i))) {
                i++;
                continue;
            }
            final int j = wordEnd(text, i, to);
            if (!isAcronym(text, i, j)) {
                final boolean capitalised = isCapitalised(text, i);
                final boolean name = capitalised && words > 0;
                words++;
                allCapitalised &= capitalised;
                final String key = AsciiUtils.toAsciiLowerCase(text, i, j);
                if (grammar.contains(key)) {
                    proof++;
                } else if (!name && hindi.containsKey(key)) {
                    hindiWords++;
                } else if (!name && !shared.containsKey(key)) {
                    otherWords++;
                }
            }
            i = j;
        }
        if (words < 2) {
            return false;
        }
        if (allCapitalised) {
            return proof >= 2;
        }
        return proof > 0 ? proof + hindiWords >= otherWords : hindiWords >= 3 && hindiWords > otherWords;
    }

    private static int wordEnd(String text, int i, int to) {
        while (i < to && AsciiUtils.isAsciiLetter(text.charAt(i))) i++;
        return i;
    }

    private static boolean isCapitalised(String text, int i) {
        return text.charAt(i) >= 'A' && text.charAt(i) <= 'Z';
    }

    /** The end of the name starting at {@code i}: capitalised words one space apart, no grammar words or acronyms. */
    private static int nameEnd(String text, int i, int to, Set<String> grammar) {
        int end = i;
        for (int k = i; k < to && isCapitalised(text, k); ) {
            final int e = wordEnd(text, k, to);
            if (isAcronym(text, k, e) || grammar.contains(AsciiUtils.toAsciiLowerCase(text, k, e))) {
                break;
            }
            end = e;
            k = e + 1;
            if (e >= to || text.charAt(e) != ' ') {
                break;
            }
        }
        return end;
    }

    private static String hindiFor(String text, int i, int j, Map<String, String> hindi, Map<String, String> shared) {
        if (isAcronym(text, i, j) || touchesDigitOrSymbol(text, i, j)) {
            return null;
        }
        final String key = AsciiUtils.toAsciiLowerCase(text, i, j);
        final String deva = hindi.get(key);
        return deva != null ? deva : shared.get(key);
    }

    /**
     * "OTP", "UPI": spelled-out acronyms stay English.
     */
    static boolean isAcronym(String text, int start, int end) {
        final int len = end - start;
        if (len < 2) {
            return false;
        }
        for (int k = start; k < end; k++) {
            char c = text.charAt(k);
            if (c < 'A' || c > 'Z') {
                return false;
            }
        }
        return true;
    }

    /**
     * Part of "abc123", "user_name" or "a@b.com": not a word to translate.
     */
    static boolean touchesDigitOrSymbol(String text, int start, int end) {
        final char before = start > 0 ? text.charAt(start - 1) : ' ';
        final char after = end < text.length() ? text.charAt(end) : ' ';
        return isGlue(before) || isGlue(after);
    }

    static boolean isGlue(char c) {
        return (c >= '0' && c <= '9') || c == '_' || c == '@' || c == '/' || c == '\\'
                || c == '#' || c == '=' || c == '&';
    }

    private static boolean isSentenceEnd(char c) {
        return c == '.' || c == '!' || c == '?' || c == '\n' || c == '\r' || c == '।'
                || c == '॥' || c == '؟' || c == '۔' || c == '。' || c == '？' || c == '！' || c == '‽';
    }
}


