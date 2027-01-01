package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a word is stressed, for a voice of a language whose stress eSpeak's rules do not know
 * ("word_stress" in its "tiny_voca" block; Belarusian: right for half of the words, with this for
 * 19 in 20): a list of words, else a small model (StressML, LGPL-3.0), a companion file of the
 * voice. The add-on's WordStress (natural.py) is the same.
 */
final class WordStress {
    private static final String TAG = "WordStress";
    static final String MODEL = "be_stress.onnx";
    /** Letters the model takes, the last ones of a longer word. */
    private static final int LONGEST = 48;
    private static final int KEEP = 2000;
    private static final char MARK = '\u0301';
    private static final String SOUNDS = "aeiouyɐəɛɔɪɨʊ";
    private static final Pattern APOSTROPHES = Pattern.compile("['’‘]");
    private static final Pattern STRESSES = Pattern.compile("[ˈˌ]");

    /** The model's score for each of the letters. */
    interface Scorer {
        float[] score(long[] ids) throws OrtException;
    }

    private final String letters;
    private final String vowels;
    /** Letters that stand only where the stress is. */
    private final String stressed;
    private final Pattern word;
    private final Map<String, Integer> listed = new HashMap<>();
    /** What the model said, by word; guarded by itself. */
    private final Map<String, Integer> places = new HashMap<>();

    WordStress(JSONObject block) {
        letters = block.optString("letters");
        vowels = block.optString("vowels");
        stressed = block.optString("stressed");
        word = Pattern.compile("([" + letters + vowels + MARK + "]+)|[0-9]+|\\p{L}+|[%№+=&@#$€]");
        for (String w : block.optString("words").split(" ")) {
            if (w.indexOf(MARK) > 0) {
                listed.put(w.replace(String.valueOf(MARK), ""), marked(w));
            }
        }
    }

    private int vowelsIn(String w) {
        int n = 0;
        for (int i = 0; i < w.length(); i++) {
            n += vowels.indexOf(w.charAt(i)) >= 0 ? 1 : 0;
        }
        return n;
    }

    /** Which vowel of the word has the mark, from 0. */
    private int marked(String w) {
        return vowelsIn(w.substring(0, w.indexOf(MARK))) - 1;
    }

    /** Which vowel of the word is stressed, from 0; -1 if that cannot be said. */
    private int place(String w, Scorer scorer) throws OrtException {
        if (w.indexOf(MARK) >= 0) {
            return marked(w);
        }
        final Integer known = listed.get(w);
        if (known != null) {
            return known;
        }
        int sure = 0;
        int place = -1;
        int n = 0;
        for (int i = 0; i < w.length(); i++) {
            if (vowels.indexOf(w.charAt(i)) >= 0) {
                if (stressed.indexOf(w.charAt(i)) >= 0) {
                    sure++;
                    place = n;
                }
                n++;
            }
        }
        if (sure == 1) {
            return place;
        }
        synchronized (places) {
            final Integer before = places.get(w);
            if (before != null) {
                return before;
            }
        }
        final int cut = Math.max(0, w.length() - LONGEST);
        final long[] ids = new long[w.length() - cut];
        for (int i = 0; i < ids.length; i++) {
            final int at = letters.indexOf(w.charAt(cut + i));
            ids[i] = at < 0 ? 1 : at + 2;
        }
        final float[] scores = scorer.score(ids);
        if (scores == null) {
            return -1;
        }
        place = -1;
        n = 0;
        float best = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < w.length(); i++) {
            if (vowels.indexOf(w.charAt(i)) >= 0) {
                if (i >= cut && scores[i - cut] > best) {
                    best = scores[i - cut];
                    place = n;
                }
                n++;
            }
        }
        synchronized (places) {
            if (places.size() >= KEEP) {
                places.clear();
            }
            places.put(w, place);
        }
        return place;
    }

    private static float[] score(File model, long[] ids) throws OrtException {
        try (OnnxTensor in = OnnxTensor.createTensor(PiperModel.env(), new long[][] {ids})) {
            return ReaderModel.run(model, Collections.singletonMap("ids", in), r -> ((float[][]) r.get(0).getValue())[0]);
        }
    }

    /** Opens the model with its voice, not at the first sentence. */
    static void warmUp(File model) throws OrtException {
        score(model, new long[] {3, 4, 3});
    }

    /** eSpeak's clauses of the text with each word's stress where it belongs; as they are when that fails. */
    List<PiperPhonemes.Clause> clauses(File model, List<PiperPhonemes.Clause> espeak, String text) {
        try {
            return clauses(espeak, text, ids -> score(model, ids));
        } catch (OrtException | RuntimeException e) {
            Log.w(TAG, "Word stress left as it was", e);
            return espeak;
        }
    }

    List<PiperPhonemes.Clause> clauses(List<PiperPhonemes.Clause> espeak, String text, Scorer scorer) throws OrtException {
        final List<PiperPhonemes.Clause> out = new ArrayList<>(espeak.size());
        final int length = text.codePointCount(0, text.length());
        for (PiperPhonemes.Clause c : espeak) {
            final int from = text.offsetByCodePoints(0, Math.min(c.start, length));
            final int to = text.offsetByCodePoints(0, Math.min(Math.max(c.end, c.start), length));
            out.add(new PiperPhonemes.Clause(c.endsSentence, c.start, c.end, apply(c.ipa, text.substring(from, to), scorer)));
        }
        return out;
    }

    private String apply(String ipa, String text, Scorer scorer) throws OrtException {
        final String plain = APOSTROPHES.matcher(Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFC)).replaceAll("ʼ");
        final List<String> words = new ArrayList<>();
        for (Matcher m = word.matcher(plain); m.find(); ) {
            if (m.group(1) == null || vowelsIn(m.group(1)) > 0) {
                words.add(m.group(1));
            }
        }
        final String[] said = ipa.split(" ", -1);
        final int[] vowelsOf = new int[said.length];
        int spoken = 0;
        for (int k = 0; k < said.length; k++) {
            for (int i = 0; i < said[k].length(); i++) {
                vowelsOf[k] += SOUNDS.indexOf(said[k].charAt(i)) >= 0 ? 1 : 0;
            }
            spoken += vowelsOf[k] > 0 ? 1 : 0;
        }
        final String[] wordOf = match(Arrays.stream(vowelsOf).filter(n -> n > 0).toArray(), words);
        for (int k = said.length - 1; k >= 0; k--) {
            if (vowelsOf[k] > 0) {
                final String w = wordOf[--spoken];
                final int place = w != null && vowelsOf[k] > 1 ? place(w, scorer) : -1;
                said[k] = place >= 0 ? stressed(said[k], place) : said[k];
            }
        }
        return String.join(" ", said);
    }

    private static String stressed(String sounds, int place) {
        final StringBuilder out = new StringBuilder(STRESSES.matcher(sounds).replaceAll(""));
        for (int i = 0; i < out.length(); i++) {
            if (SOUNDS.indexOf(out.charAt(i)) >= 0 && place-- == 0) {
                return out.insert(i, 'ˈ').toString();
            }
        }
        return sounds;
    }

    /**
     * For each spoken word, by its number of vowels, which word of the text it is, or null. Null among
     * the words stands for a number or a foreign word, which may be any number of spoken ones.
     */
    private String[] match(int[] counts, List<String> words) {
        final int n = counts.length;
        final int m = words.size();
        final int[] have = new int[m];
        for (int j = 0; j < m; j++) {
            have[j] = words.get(j) == null ? 0 : vowelsIn(words.get(j));
        }
        final int[][] cost = new int[n + 1][m + 1]; // words left over from (i, j) to the ends
        for (int i = n; i >= 0; i--) {
            for (int j = m; j >= 0; j--) {
                if (i == n && j == m) {
                    continue;
                }
                final int skip = j < m && words.get(j) == null ? 0 : 1;
                int least = Integer.MAX_VALUE;
                if (i < n && j < m && counts[i] == have[j]) {
                    least = cost[i + 1][j + 1];
                }
                if (i < n) {
                    least = Math.min(least, cost[i + 1][j] + skip);
                }
                if (j < m) {
                    least = Math.min(least, cost[i][j + 1] + skip);
                }
                cost[i][j] = least;
            }
        }
        final String[] out = new String[n];
        for (int i = 0, j = 0; i < n && j < m; ) {
            final int skip = words.get(j) == null ? 0 : 1;
            if (counts[i] == have[j] && cost[i][j] == cost[i + 1][j + 1]) {
                out[i++] = words.get(j++);
            } else if (cost[i][j] == cost[i + 1][j] + skip) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }
}
