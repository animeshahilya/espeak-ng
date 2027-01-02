package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import android.util.Log;

import com.animeshahilya.espeakng.text.AsciiUtils;

import java.io.File;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hebrew letters to sounds with vowels and stress, for voices whose reader is "renikud": a small
 * model (renikud, CC BY 4.0), a companion file of the voice, says for each letter which consonant
 * it is, its vowel and how likely the stress is there. Writes what {@link TinyTonal#readIds} takes.
 * The add-on's HebrewReader (natural.py) is the same.
 */
final class HebrewReader {
    private static final String TAG = "HebrewReader";
    static final String MODEL = "renikud.onnx";
    static final List<String> FILES = Collections.singletonList(MODEL);
    /** Letters a model run. */
    private static final int MOST = 400;
    /** Letters of a clause read and placed as one: without a mark for longer, it is cut at a space. */
    private static final int PIECE = 200;

    private static final String[] CONSONANTS =
            " b v d h z χ t j k l m n s f p ts tʃ w ʔ ɡ ʁ ʃ ʒ dʒ".split(" ", -1);
    private static final String[] VOWELS = " a e i o u".split(" ", -1);
    /** What each letter from alef can be: indexes of {@link #CONSONANTS}, 0 silent. */
    private static final int[][] ALLOWED = {
            {19, 0}, {1, 2}, {20, 24}, {3}, {4, 0}, {2, 18, 0}, {5, 23}, {6}, {7}, {8, 0}, {9, 6}, {9, 6}, {10}, {11},
            {11}, {12}, {12}, {13}, {19, 0}, {15, 14}, {15, 14}, {16, 17}, {16, 17}, {9}, {21}, {22, 13}, {7}};
    private static final Map<Character, String> GERESH = new HashMap<>();
    private static final String[] LETTERS = ("אלף,בית,גימל,דלת,הא,וו,זין,חית,טית,יוד,כף סופית,כף,למד,מם סופית,מם,נון סופית,נון,סמך,עין,"
            + "פא סופית,פא,צדי סופית,צדי,קוף,ריש,שין,תו").split(",");
    /** Other words in Hebrew text: eSpeak's sounds in those of the voice, longest first. */
    private static final String[][] LATIN = pairs("tʃ=tʃ dʒ=dʒ eɪ=e,j aɪ=a,j ɔɪ=o,j aʊ=a,u oʊ=o əʊ=o ɜː=e,ʁ ɚ=e,ʁ ɝ=e,ʁ θ=t ð=d ŋ=n,ɡ "
            + "ɹ=ʁ r=ʁ ɾ=d ɫ=l g=ɡ x=χ æ=e ʌ=a ɐ=a ɑ=a ɒ=o ɔ=o ə=e ɛ=e ɪ=i ᵻ=i ʊ=u");
    private static final String SIGNS = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
    private static final String MARKS = ",.?!;:—…";

    private static final Pattern CLAUSE = Pattern.compile("[^\\n]*?(?:[,;:.?!…—]+[\"')\\]]*(?=\\s|$)|\\n|$)");
    private static final Pattern ENDS = Pattern.compile("[.?!…][,;:.?!…—]*[\"')\\]\\s]*$");
    private static final Pattern WORD = Pattern.compile("\\S+");
    /** A word that is not Hebrew. */
    private static final Pattern OTHER_WORD = Pattern.compile("[\\p{L}&&[^א-ת]]+(?:'[a-z]+)?");
    private static final String NUMBER = "[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)*";
    private static final Pattern NUMBERS = Pattern.compile(NUMBER);
    private static final Pattern PREFIX = Pattern.compile("(?<=[א-ת])[-־]?(?=[0-9])");
    private static final Pattern MINUS = Pattern.compile("(?<!\\S)[-−](?=[0-9])");
    private static final Pattern CLOCK = Pattern.compile("\\b([0-9]{1,2}):([0-9]{2})\\b");
    private static final Pattern MONEY = Pattern.compile("([₪$€])\\s?(" + NUMBER + ")");
    private static final Pattern PERCENT = Pattern.compile("([0-9])\\s?%");
    private static final Pattern MARKS_ABOVE = Pattern.compile("\\p{Mn}+");

    static {
        GERESH.put('ץ', "tʃ");
        GERESH.put('צ', "tʃ");
        GERESH.put('ז', "ʒ");
        GERESH.put('ג', "dʒ");
    }

    private static String[][] pairs(String all) {
        final String[] items = all.split(" ");
        final String[][] out = new String[items.length][];
        for (int i = 0; i < items.length; i++) {
            out[i] = items[i].split("=");
        }
        Arrays.sort(out, (a, b) -> b[0].length() - a[0].length());
        return out;
    }

    /** The model's answer: consonant scores (25 a letter), vowel scores (6), stress scores (2). */
    interface Scorer {
        float[][][] score(long[] ids) throws OrtException;
    }

    private HebrewReader() {
    }

    /** The text's clauses in the voice's sounds; null when it cannot be read. */
    static List<PiperPhonemes.Clause> clauses(File model, String text, PiperEngine.Phonemizer phonemizer) {
        if (text == null) {
            return null;
        }
        try {
            return clauses(text, ids -> score(model, ids), phonemizer);
        } catch (OrtException | RuntimeException e) {
            Log.w(TAG, "Hebrew text not read", e);
            return null;
        }
    }

    /** Opens the model with its voice, not at the first sentence. */
    static void warmUp(File model) throws OrtException {
        score(model, new long[] {1, letterId('א'), 2});
    }

    private static float[][][] score(File model, long[] ids) throws OrtException {
        final long[] mask = new long[ids.length];
        Arrays.fill(mask, 1);
        final OrtEnvironment env = PiperModel.env();
        final Map<String, OnnxTensor> feeds = new HashMap<>();
        try (OnnxTensor in = OnnxTensor.createTensor(env, new long[][] {ids});
             OnnxTensor on = OnnxTensor.createTensor(env, new long[][] {mask})) {
            feeds.put("input_ids", in);
            feeds.put("attention_mask", on);
            return ReaderModel.run(model, feeds, r -> new float[][][] {
                    scores(r, "consonant_logits"), scores(r, "vowel_logits"), scores(r, "stress_logits")});
        }
    }

    private static float[][] scores(OrtSession.Result r, String name) throws OrtException {
        return ((float[][][]) r.get(name).orElseThrow(() -> new IllegalStateException(name)).getValue())[0];
    }

    /** A piece of the sentence being gathered: where it was in the text, and where it is in the sentence. */
    private record Part(int start, int end, int from, int to, boolean ends) {
    }

    static List<PiperPhonemes.Clause> clauses(String text, Scorer scorer, PiperEngine.Phonemizer phonemizer)
            throws OrtException {
        final String alone = text.trim();
        final String all = alone.length() == 1 && isHebrew(alone.charAt(0)) ? LETTERS[alone.charAt(0) - 'א'] : text;
        final boolean letter = !all.equals(text);
        final List<PiperPhonemes.Clause> out = new ArrayList<>();
        final List<Part> parts = new ArrayList<>();
        final StringBuilder sentence = new StringBuilder();
        final String even = evenSigns(all);
        int lastIdx = 0;
        int cpPos = 0;
        final int letterEndCp = letter ? text.codePointCount(0, text.length()) : 0;
        for (int[] piece : pieces(even)) {
            final int at = piece[0];
            final String raw = even.substring(at, piece[1]);
            if (raw.trim().isEmpty()) {
                continue;
            }
            if (!letter) {
                cpPos += even.codePointCount(lastIdx, at);
                lastIdx = at;
            }
            final int start = letter ? 0 : cpPos;
            final int end = letter ? letterEndCp : start + raw.codePointCount(0, raw.length());
            String said = plain(raw);
            if (said.isEmpty()) {
                continue;
            }
            final boolean ends = raw.endsWith("\n") || ENDS.matcher(raw).find();
            while (said.length() > MOST) {
                int cut = said.lastIndexOf(' ', MOST - 1);
                cut = cut > 0 ? cut : MOST;
                read(out, parts, sentence, scorer, phonemizer);
                sentence.append(said, 0, cut);
                parts.add(new Part(start, end, 0, cut, false));
                said = said.substring(cut).trim();
            }
            if (sentence.length() + said.length() > MOST) {
                read(out, parts, sentence, scorer, phonemizer);
            }
            final int from = sentence.length();
            sentence.append(said).append(' ');
            parts.add(new Part(start, end, from, from + said.length(), ends));
            if (ends) {
                read(out, parts, sentence, scorer, phonemizer);
            }
        }
        read(out, parts, sentence, scorer, phonemizer);
        return out;
    }

    /** Where the clauses are, a long one in several. */
    private static List<int[]> pieces(String text) {
        final List<int[]> out = new ArrayList<>();
        for (Matcher m = CLAUSE.matcher(text); m.find(); ) {
            int at = m.start();
            while (m.end() - at > PIECE) {
                final int space = text.lastIndexOf(' ', at + PIECE);
                final int cut = space > at ? space + 1 : at + PIECE;
                out.add(new int[] {at, cut});
                at = cut;
            }
            if (at < m.end()) {
                out.add(new int[] {at, m.end()});
            }
        }
        return out;
    }

    private static void read(List<PiperPhonemes.Clause> out, List<Part> parts, StringBuilder gathered,
                             Scorer scorer, PiperEngine.Phonemizer phonemizer) throws OrtException {
        String sentence = gathered.toString().trim();
        if (!sentence.isEmpty()) {
            if (Character.isLetterOrDigit(sentence.charAt(sentence.length() - 1))) {
                sentence += "."; // a lone word is read better so
            }
            final long[] ids = new long[sentence.length() + 2];
            ids[0] = 1;
            for (int i = 0; i < sentence.length(); i++) {
                ids[i + 1] = letterId(sentence.charAt(i));
            }
            ids[ids.length - 1] = 2;
            final float[][][] scores = scorer.score(ids);
            for (Part p : scores == null ? Collections.<Part>emptyList() : parts) {
                final String sounds = encode(sentence, p.from, p.to, scores, phonemizer);
                if (!sounds.trim().isEmpty()) {
                    out.add(new PiperPhonemes.Clause(p.ends, p.start, p.end, sounds));
                }
            }
        }
        parts.clear();
        gathered.setLength(0);
    }

    private static boolean isHebrew(char c) {
        return c >= 'א' && c <= 'ת';
    }

    static long letterId(char c) {
        if (isHebrew(c)) {
            return c - 'א' + 74;
        }
        if (c >= 'a' && c <= 'z') {
            return c - 'a' + 5;
        }
        if (c >= '0' && c <= '9') {
            return c - '0' + 31;
        }
        if (Character.isWhitespace(c) || c == '\u00a0') {
            return 73;
        }
        final int at = SIGNS.indexOf(c);
        return at >= 0 ? 41 + at : c == '־' ? 101 : 3;
    }

    /** One kind of quote and dash, letter for letter. */
    private static String evenSigns(String text) {
        final StringBuilder b = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            b.append("׳’‘‚‛`´".indexOf(c) >= 0 ? '\'' : "״“”„‟«»".indexOf(c) >= 0 ? '"' : c == '–' || c == '―' ? '—' : c);
        }
        return b.toString();
    }

    /** No vowel points, small letters, numbers in words. */
    private static String plain(String text) {
        final String bare = MARKS_ABOVE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKD)).replaceAll("");
        return numbers(bare.toLowerCase(Locale.ROOT)).trim();
    }

    private static String money(String sign) {
        return "₪".equals(sign) ? " שקל " : "$".equals(sign) ? " דולר " : " אירו ";
    }

    /** Numbers, times, percentages and money in words. */
    private static String numbers(String text) {
        String t = SentenceChunks.asciiDigits(text);
        t = PREFIX.matcher(t).replaceAll(""); // a prefix letter stays with the number's first word
        t = MINUS.matcher(t).replaceAll("מינוס ");
        t = AsciiUtils.replaceMatches(CLOCK, t, m -> "00".equals(m.group(2)) ? m.group(1) : m.group(1) + " ו " + m.group(2));
        t = AsciiUtils.replaceMatches(MONEY, t, m -> m.group(2) + money(m.group(1)));
        t = PERCENT.matcher(t).replaceAll("$1 אחוז");
        t = t.replace("₪", money("₪")).replace("$", money("$")).replace("€", money("€"));
        final UnaryOperator<String> words = NumberWords.of("he");
        return words == null ? t : AsciiUtils.replaceMatches(NUMBERS, t, m -> words.apply(m.group()).trim());
    }

    /** The words of sentence[start, end) as {@link TinyTonal#readIds} takes them. */
    private static String encode(String text, int start, int end, float[][][] scores,
                                 PiperEngine.Phonemizer phonemizer) {
        final StringBuilder out = new StringBuilder();
        final Matcher word = WORD.matcher(text).region(start, Math.min(end, text.length()));
        while (word.find()) {
            final int last = word.end();
            int stressed = word.start();
            for (int i = word.start(); i < last; i++) {
                if (scores[2][i + 1][1] > scores[2][stressed + 1][1]) {
                    stressed = i;
                }
            }
            boolean pending = false;
            for (int i = word.start(); i < last; i++) {
                final char c = text.charAt(i);
                if (!isHebrew(c)) {
                    final Matcher run = OTHER_WORD.matcher(text).region(i, last);
                    if (run.lookingAt()) {
                        other(run.group(), phonemizer, out);
                        i = run.end() - 1;
                    }
                    continue;
                }
                final char after = i + 1 < text.length() ? text.charAt(i + 1) : ' ';
                String consonant = after == '\'' ? GERESH.get(c) : null;
                if (consonant == null) {
                    int best = -1;
                    for (int k : ALLOWED[c - 'א']) {
                        best = best < 0 || scores[0][i + 1][k] > scores[0][i + 1][best] ? k : best;
                    }
                    consonant = CONSONANTS[best];
                }
                int v = 0;
                for (int k = 1; k < VOWELS.length; k++) {
                    v = scores[1][i + 1][k] > scores[1][i + 1][v] ? k : v;
                }
                pending |= i == stressed;
                String vowel = "";
                if (v > 0) {
                    vowel = VOWELS[v] + (pending ? 'B' : 'A');
                    pending = false;
                }
                // "ruach": the a of a last chet comes before it
                final boolean before = c == 'ח' && "a".equals(VOWELS[v]) && !Character.isLetter(after);
                final String sound = consonant.isEmpty() ? "" : consonant + 'A';
                out.append(before ? vowel : sound).append(before ? sound : vowel);
            }
            if (!Character.isLetterOrDigit(text.charAt(last - 1))) {
                for (int i = last - 1; i >= word.start(); i--) {
                    if (MARKS.indexOf(text.charAt(i)) >= 0) {
                        out.append(text.charAt(i));
                        break;
                    }
                }
            }
            out.append(' ');
        }
        return out.toString();
    }

    /** An English word, or one in a third alphabet, which eSpeak reads in its language, in the voice's sounds. */
    private static void other(String word, PiperEngine.Phonemizer phonemizer, StringBuilder out) {
        final StringBuilder b = new StringBuilder();
        for (PiperPhonemes.Clause c : PiperPhonemes.parseRecords(phonemizer.phonemize("en-us", word, false))) {
            b.append(c.ipa);
        }
        final String ipa = b.toString();
        boolean stress = false;
        for (int i = 0; i < ipa.length(); ) {
            stress |= ipa.charAt(i) == 'ˈ';
            String[] found = {ipa.substring(i, i + 1), ipa.substring(i, i + 1)};
            for (String[] p : LATIN) {
                if (ipa.startsWith(p[0], i)) {
                    found = p;
                    break;
                }
            }
            for (String sound : found[1].split(",")) {
                if (Arrays.asList(VOWELS).contains(sound)) {
                    out.append(sound).append(stress ? 'B' : 'A');
                    stress = false;
                } else if (Arrays.asList(CONSONANTS).contains(sound)) {
                    out.append(sound).append('A');
                }
            }
            i += found[0].length();
        }
    }
}
