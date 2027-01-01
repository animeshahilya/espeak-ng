package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import android.util.Log;

import com.animeshahilya.espeakng.text.AsciiUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * On-demand Japanese reading and pitch-accent frontend (simulacra-inc/chibi-yomi, Apache-2.0):
 * reading.onnx + accent.onnx + yomi.json, downloaded as companion files beside chibi-tts voices.
 * Outputs symbols encoded in {@link TinyTonal#readIds} format (pitch 0..3 as A..D; moraic N
 * aliased to lowercase "ɴ" so readIds never confuses it with a pitch marker).
 */
final class JaYomi {
    private static final String TAG = "JaYomi";
    static final String READING = "reading.onnx";
    static final String ACCENT = "accent.onnx";
    static final String META = "yomi.json";
    static final List<String> FILES = Arrays.asList(READING, ACCENT, META);

    private static final Set<Character> SMALL = new HashSet<>(Arrays.asList(
            'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ャ', 'ュ', 'ョ', 'ヮ'));
    private static final Set<String> VOWELS = new HashSet<>(Arrays.asList("a", "i", "u", "e", "o"));
    private static final Map<String, String[]> ONE = new HashMap<>();
    private static final Map<String, String[]> TWO = new HashMap<>();

    static {
        final String[] oneData = {
            "ア:a", "イ:i", "ウ:u", "エ:e", "オ:o",
            "カ:k a", "キ:k i", "ク:k u", "ケ:k e", "コ:k o",
            "ガ:g a", "ギ:g i", "グ:g u", "ゲ:g e", "ゴ:g o",
            "サ:s a", "シ:sh i", "ス:s u", "セ:s e", "ソ:s o",
            "ザ:z a", "ジ:j i", "ズ:z u", "ゼ:z e", "ゾ:z o",
            "タ:t a", "チ:ch i", "ツ:ts u", "テ:t e", "ト:t o",
            "ダ:d a", "ヂ:j i", "ヅ:z u", "デ:d e", "ド:d o",
            "ナ:n a", "ニ:n i", "ヌ:n u", "ネ:n e", "ノ:n o",
            "ハ:h a", "ヒ:h i", "フ:f u", "ヘ:h e", "ホ:h o",
            "バ:b a", "ビ:b i", "ブ:b u", "ベ:b e", "ボ:b o",
            "パ:p a", "ピ:p i", "プ:p u", "ペ:p e", "ポ:p o",
            "マ:m a", "ミ:m i", "ム:m u", "メ:m e", "モ:m o",
            "ヤ:y a", "ユ:y u", "ヨ:y o",
            "ラ:r a", "リ:r i", "ル:r u", "レ:r e", "ロ:r o",
            "ワ:w a", "ヰ:i", "ヱ:e", "ヲ:o", "ン:ɴ", "ッ:cl", "ヴ:v u",
            "ヷ:v a", "ヸ:v i", "ヹ:v e", "ヺ:v o",
            "ァ:a", "ィ:i", "ゥ:u", "ェ:e", "ォ:o", "ャ:y a", "ュ:y u", "ョ:y o", "ヮ:w a",
        };
        for (String pair : oneData) {
            final int sep = pair.indexOf(':');
            ONE.put(pair.substring(0, sep), pair.substring(sep + 1).split(" "));
        }
        final String[][] palatal = {
            {"キ", "ky"}, {"ギ", "gy"}, {"シ", "sh"}, {"ジ", "j"}, {"チ", "ch"}, {"ニ", "ny"},
            {"ヒ", "hy"}, {"ビ", "by"}, {"ピ", "py"}, {"ミ", "my"}, {"リ", "ry"}, {"ヂ", "j"},
        };
        final String[][] pvowels = {{"ャ", "a"}, {"ュ", "u"}, {"ョ", "o"}, {"ェ", "e"}};
        for (String[] h : palatal) {
            for (String[] v : pvowels) {
                TWO.put(h[0] + v[0], new String[] {h[1], v[1]});
            }
        }
        final String[] twoData = {
            "ファ:f a", "フィ:f i", "フェ:f e", "フォ:f o", "フュ:fy u", "フャ:fy a", "フョ:fy o",
            "ティ:t i", "ディ:d i", "トゥ:t u", "ドゥ:d u", "テュ:ty u", "デュ:dy u",
            "テャ:ty a", "テョ:ty o", "デャ:dy a", "デョ:dy o",
            "ウィ:w i", "ウェ:w e", "ウォ:w o",
            "ヴァ:v a", "ヴィ:v i", "ヴェ:v e", "ヴォ:v o",
            "ツァ:ts a", "ツィ:ts i", "ツェ:ts e", "ツォ:ts o",
            "スィ:s i", "ズィ:z i", "イェ:y e",
            "クァ:kw a", "クィ:kw i", "クェ:kw e", "クォ:kw o", "クヮ:kw a",
            "グァ:gw a", "グィ:gw i", "グェ:gw e", "グォ:gw o", "グヮ:gw a",
        };
        for (String pair : twoData) {
            final int sep = pair.indexOf(':');
            TWO.put(pair.substring(0, sep), pair.substring(sep + 1).split(" "));
        }
    }

    /** Letters alone and short words of capitals, which the reading model leaves out or misreads. */
    private static final Pattern LETTERS = Pattern.compile(
            "(?<![0-9A-Za-z'’])(?<![0-9] (?=[A-Z]{2}))(?<![A-Za-z]{2}[ -])([A-Z]{1,3}|[a-z])(?![A-Za-z]|['’][A-Za-z]|[ -][A-Za-z]{2})");
    private static final String[] LETTER_NAMES = ("エー ビー シー ディー イー エフ ジー エイチ アイ ジェー ケー エル エム "
            + "エヌ オー ピー キュー アール エス ティー ユー ブイ ダブリュー エックス ワイ ゼット").split(" ");
    /** Greek letters as signs, and Latin ones with accents: it leaves those out too. */
    private static final Pattern SIGNS = Pattern.compile("[α-ωΔΣΩ](?![Α-ώ])(?<![Α-ώ].)|[À-ɏ]");
    private static final Map<String, String> NAMES = new HashMap<>();

    static {
        for (String pair : ("ON=オン OFF=オフ NO=ノー NEW=ニュー TOP=トップ UP=アップ GO=ゴー "
                + "α=アルファ β=ベータ γ=ガンマ δ=デルタ θ=シータ λ=ラムダ μ=ミュー π=パイ σ=シグマ φ=ファイ ω=オメガ Δ=デルタ Σ=シグマ Ω=オメガ").split(" ")) {
            NAMES.put(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1));
        }
    }

    /** The loaded voices that read with each reading model, and its opened reader: one for all of them. */
    private static final Map<File, Integer> USERS = new HashMap<>();
    private static final Map<File, JaYomi> OPEN = new HashMap<>();

    private final ReaderModel reading;
    private final ReaderModel accent;
    private final OrtSession.RunOptions runOptions;
    private boolean closed;
    private final Map<Character, Long> chars;
    private final Map<String, Long> moras;
    private final String[] tokens;
    private final String[] boundaries;
    private final int maxChars;
    private final long unkChar;
    private final long unkMora;

    private JaYomi(File folder) throws Exception {
        final String json = new String(Files.readAllBytes(new File(folder, META).toPath()), StandardCharsets.UTF_8);
        final JSONObject meta = new JSONObject(json);
        maxChars = meta.optInt("max_chars", 512);
        chars = new HashMap<>();
        final JSONArray chArr = meta.getJSONArray("chars");
        for (int i = 0; i < chArr.length(); i++) {
            final String s = chArr.getString(i);
            if (s.length() == 1) {
                chars.put(s.charAt(0), (long) i);
            } else if ("<unk>".equals(s)) {
                chars.put('\uFFFD', (long) i);
            }
        }
        unkChar = chars.containsKey('\uFFFD') ? chars.get('\uFFFD') : 0L;
        moras = new HashMap<>();
        final JSONArray moArr = meta.getJSONArray("moras");
        for (int i = 0; i < moArr.length(); i++) {
            moras.put(moArr.getString(i), (long) i);
        }
        unkMora = moras.containsKey("<unk>") ? moras.get("<unk>") : 0L;
        final JSONArray tkArr = meta.getJSONArray("tokens");
        tokens = new String[tkArr.length()];
        for (int i = 0; i < tkArr.length(); i++) {
            tokens[i] = tkArr.getString(i);
        }
        final JSONArray bdArr = meta.getJSONArray("boundaries");
        boundaries = new String[bdArr.length()];
        for (int i = 0; i < bdArr.length(); i++) {
            boundaries[i] = bdArr.getString(i);
        }
        final int threads = ReaderModel.threads();
        ReaderModel r = null;
        ReaderModel a = null;
        OrtSession.RunOptions ro = null;
        try {
            r = ReaderModel.open(new File(folder, READING), threads);
            a = ReaderModel.open(new File(folder, ACCENT), threads);
            ro = new OrtSession.RunOptions();
            ro.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0");
        } catch (Throwable t) {
            if (ro != null) {
                ro.close();
            }
            if (a != null) {
                a.close();
            }
            if (r != null) {
                r.close();
            }
            throw t;
        }
        reading = r;
        accent = a;
        runOptions = ro;
    }

    /** A voice that reads with this model was loaded: {@link #close} belongs to it. */
    static synchronized void use(File reading) {
        USERS.merge(reading, 1, Integer::sum);
    }

    /** Opened at the first reading; null once the last voice was closed, or when it cannot be. */
    private static synchronized JaYomi open(File reading, File folder) {
        final JaYomi opened = OPEN.get(reading);
        if (opened != null || !USERS.containsKey(reading)) {
            return opened;
        }
        try {
            final JaYomi created = new JaYomi(folder);
            OPEN.put(reading, created);
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "ja_yomi unavailable", t);
            return null;
        }
    }

    /** Opens the models with their voice, not at the first sentence. */
    static void warmUp(File reading, File folder) {
        clauses(reading, folder, "あ");
    }

    /** With the last voice that uses it, and not while it reads. */
    static synchronized void close(File reading) {
        if (USERS.merge(reading, -1, Integer::sum) > 0) {
            return;
        }
        USERS.remove(reading);
        final JaYomi y = OPEN.remove(reading);
        if (y == null) {
            return;
        }
        synchronized (y) {
            y.closed = true;
            y.runOptions.close();
            y.accent.close();
            y.reading.close();
        }
    }

    /** Split a sentence piece longer than {@code maxChars} at a comma/space, falling back to a hard cut. */
    private static List<String> splitLong(String text, int maxChars) {
        final List<String> parts = new ArrayList<>();
        int pos = 0;
        final int len = text.length();
        while (pos < len) {
            if (len - pos <= maxChars) {
                final String tail = text.substring(pos).trim();
                if (!tail.isEmpty()) {
                    parts.add(tail);
                }
                break;
            }
            int cut = -1;
            for (int i = pos + maxChars - 1; i > pos + maxChars / 2; i--) {
                final char c = text.charAt(i);
                if (c == '、' || c == '，' || c == ',' || c == '；' || c == ';' || Character.isWhitespace(c)) {
                    cut = i + 1;
                    break;
                }
            }
            if (cut < 0) {
                cut = pos + maxChars;
            }
            if (cut > pos && cut < len && Character.isLowSurrogate(text.charAt(cut))) {
                cut--;
            }
            final String piece = text.substring(pos, cut).trim();
            if (!piece.isEmpty()) {
                parts.add(piece);
            }
            pos = cut;
        }
        return parts;
    }

    /** The text as the reading model takes it: plain forms of letters and signs, lone letters by name. */
    static String plain(String text) {
        final String signs = AsciiUtils.replaceMatches(SIGNS, Normalizer.normalize(text, Normalizer.Form.NFKC),
                m -> NAMES.getOrDefault(m.group(), Normalizer.normalize(m.group(), Normalizer.Form.NFD).substring(0, 1)));
        return AsciiUtils.replaceMatches(LETTERS, signs, m -> {
            final String word = NAMES.get(m.group());
            if (word != null) {
                return word;
            }
            final StringBuilder b = new StringBuilder();
            for (char c : m.group().toUpperCase(Locale.ROOT).toCharArray()) {
                b.append(LETTER_NAMES[c - 'A']);
            }
            return b.toString();
        });
    }

    static List<PiperPhonemes.Clause> clauses(File reading, File folder, String text) {
        final JaYomi y = open(reading, folder);
        if (y == null || text == null || text.isEmpty()) {
            return null;
        }
        final List<PiperPhonemes.Clause> out = new ArrayList<>();
        int start = 0;
        final int n = text.length();
        while (start < n) {
            int end = start;
            boolean endsSent = false;
            while (end < n) {
                final char c = text.charAt(end);
                end++;
                if (c == '。' || c == '？' || c == '！' || c == '?' || c == '!' || c == '\n') {
                    endsSent = true;
                    break;
                }
            }
            final String piece = plain(text.substring(start, end)).trim();
            if (!piece.isEmpty()) {
                final List<String> subs = piece.length() <= y.maxChars
                        ? Collections.singletonList(piece) : splitLong(piece, y.maxChars);
                final int cpStart = text.codePointCount(0, start);
                final int cpEnd = text.codePointCount(0, end);
                for (int i = 0; i < subs.size(); i++) {
                    try {
                        final String encoded = y.readSentence(subs.get(i));
                        if (encoded != null && !encoded.isEmpty()) {
                            out.add(new PiperPhonemes.Clause(endsSent && i + 1 == subs.size(),
                                    cpStart, cpEnd, encoded));
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "ja_yomi sentence failed", t);
                    }
                }
            }
            start = end;
        }
        return out.isEmpty() ? null : out;
    }

    private synchronized String readSentence(String norm) throws OrtException {
        if (closed) {
            return null;
        }
        final int len = Math.min(norm.length(), maxChars);
        if (len == 0) {
            return null;
        }
        final long[][] cIds = new long[1][len];
        for (int i = 0; i < len; i++) {
            final Long id = chars.get(norm.charAt(i));
            cIds[0][i] = id != null ? id : unkChar;
        }
        final OrtEnvironment env = PiperModel.env();
        final List<String> moraList;
        final int[] falls;
        final int[] bounds;
        final boolean[] longs;
        try (OnnxTensor ct = OnnxTensor.createTensor(env, cIds);
             OrtSession.Result r = reading.session.run(Collections.singletonMap("chars", ct), runOptions)) {
            final float[][][] kanaLogits = (float[][][]) r.get(1).getValue();
            final StringBuilder sb = new StringBuilder();
            int prev = -1;
            for (float[] row : kanaLogits[0]) {
                final int idx = argmax(row);
                if (idx != prev && idx != 0 && idx < tokens.length) {
                    sb.append(tokens[idx]);
                }
                prev = idx;
            }
            if (sb.length() == 0) {
                return null;
            }
            moraList = splitMoras(sb.toString());
            if (moraList.isEmpty()) {
                return null;
            }
            final long[][] mIds = new long[1][moraList.size()];
            for (int i = 0; i < moraList.size(); i++) {
                final Long id = moras.get(moraList.get(i));
                mIds[0][i] = id != null ? id : unkMora;
            }
            // Zero-copy: pass reading's memory OnnxTensor straight into accent while r is open.
            final Map<String, OnnxTensor> accentFeeds = new HashMap<>(2);
            try (OnnxTensor mt = OnnxTensor.createTensor(env, mIds)) {
                accentFeeds.put("moras", mt);
                accentFeeds.put("memory", (OnnxTensor) r.get(0));
                try (OrtSession.Result ar = accent.session.run(accentFeeds, runOptions)) {
                    falls = argmaxRows(((float[][][]) ar.get(0).getValue())[0]);
                    bounds = argmaxRows(((float[][][]) ar.get(1).getValue())[0]);
                    final int[] lIdx = argmaxRows(((float[][][]) ar.get(2).getValue())[0]);
                    longs = new boolean[lIdx.length];
                    for (int i = 0; i < lIdx.length; i++) {
                        longs[i] = lIdx[i] != 0;
                    }
                }
            }
        }
        return encodeLayer1(norm, moraList, falls, bounds, longs, boundaries);
    }

    private static int argmax(float[] row) {
        int best = 0;
        float val = row[0];
        for (int i = 1; i < row.length; i++) {
            if (row[i] > val) {
                val = row[i];
                best = i;
            }
        }
        return best;
    }

    private static int[] argmaxRows(float[][] rows) {
        final int[] out = new int[rows.length];
        for (int i = 0; i < rows.length; i++) {
            out[i] = argmax(rows[i]);
        }
        return out;
    }

    static List<String> splitMoras(String kana) {
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < kana.length(); ) {
            if (i + 1 < kana.length() && SMALL.contains(kana.charAt(i + 1))
                    && TWO.containsKey(kana.substring(i, i + 2))) {
                out.add(kana.substring(i, i + 2));
                i += 2;
            } else {
                out.add(kana.substring(i, i + 1));
                i++;
            }
        }
        return out;
    }

    private static List<String[]> morasOf(String plain) {
        final List<String[]> out = new ArrayList<>();
        for (int i = 0; i < plain.length(); ) {
            if (i + 1 < plain.length() && SMALL.contains(plain.charAt(i + 1))) {
                final String[] two = TWO.get(plain.substring(i, i + 2));
                if (two != null) {
                    out.add(two);
                    i += 2;
                    continue;
                }
            }
            final String ch = plain.substring(i, i + 1);
            if ("ー".equals(ch)) {
                if (!out.isEmpty() && out.get(out.size() - 1).length == 1
                        && "ɴ".equals(out.get(out.size() - 1)[0])) {
                    out.add(new String[] {"ɴ"});
                } else {
                    final String last = lastVowel(out);
                    if (last != null) {
                        out.add(new String[] {last});
                    }
                }
            } else {
                final String[] one = ONE.get(ch);
                if (one != null) {
                    out.add(one);
                }
            }
            i++;
        }
        return out;
    }

    private static String lastVowel(List<String[]> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            final String[] m = list.get(i);
            for (int j = m.length - 1; j >= 0; j--) {
                if (VOWELS.contains(m[j])) {
                    return m[j];
                }
            }
        }
        return null;
    }

    private static String encodeLayer1(String text, List<String> moraList, int[] falls, int[] bounds,
                                       boolean[] longs, String[] boundaries) {
        final StringBuilder tok = new StringBuilder();
        for (int j = 0; j < moraList.size(); j++) {
            tok.append(moraList.get(j));
            if (j < falls.length && falls[j] != 0) {
                tok.append('\'');
            }
            if (j + 1 < moraList.size() && j < bounds.length && bounds[j] > 0 && bounds[j] < boundaries.length) {
                tok.append(boundaries[bounds[j]]);
            }
        }
        final List<String> phrases = new ArrayList<>();
        final List<Character> seps = new ArrayList<>();
        final StringBuilder cur = new StringBuilder();
        for (int i = 0; i < tok.length(); i++) {
            final char c = tok.charAt(i);
            if (c == '/' || c == '_') {
                phrases.add(cur.toString());
                seps.add(c);
                cur.setLength(0);
            } else if (c != '？') {
                cur.append(c);
            }
        }
        phrases.add(cur.toString());
        seps.add('\0');

        final List<String[]> allMoras = new ArrayList<>();
        final List<Boolean> high = new ArrayList<>();
        final List<Character> breaks = new ArrayList<>();
        final List<Boolean> fallsEnd = new ArrayList<>();
        for (int p = 0; p < phrases.size(); p++) {
            final String phrase = phrases.get(p);
            final String plain = phrase.replace("'", "");
            if (plain.isEmpty()) {
                continue;
            }
            final List<String[]> these = morasOf(plain);
            final int n = these.size();
            if (n == 0) {
                continue;
            }
            final int at = phrase.indexOf('\'');
            int nucleus = at > 0 ? morasOf(phrase.substring(0, at)).size() : n;
            if (nucleus >= n) {
                nucleus = 0;
            }
            for (int j = 0; j < n; j++) {
                high.add(nucleus == 1 ? j == 0 : j > 0 && (nucleus == 0 || j < nucleus));
                breaks.add('\0');
                fallsEnd.add(false);
            }
            allMoras.addAll(these);
            if (phrase.endsWith("'")) {
                fallsEnd.set(fallsEnd.size() - 1, true);
            }
            if (seps.get(p) != '\0') {
                breaks.set(breaks.size() - 1, seps.get(p));
            }
        }
        if (allMoras.isEmpty()) {
            return null;
        }
        breaks.set(breaks.size() - 1, '\0');

        final List<String[]> spoken = new ArrayList<>(allMoras.size());
        for (int j = 0; j < allMoras.size(); j++) {
            String[] m = allMoras.get(j);
            if (!spoken.isEmpty() && j < longs.length && longs[j] && m.length == 1) {
                final String before = lastVowel(spoken);
                if (("o".equals(before) && "u".equals(m[0])) || ("e".equals(before) && "i".equals(m[0]))) {
                    m = new String[] {before};
                }
            }
            spoken.add(m);
        }

        // Encode as readIds tokens: each phoneme + ('A' + pitch), phrases separated by space or ','.
        final StringBuilder out = new StringBuilder();
        for (int j = 0; j < spoken.size(); j++) {
            final boolean lastOfPhrase = breaks.get(j) != '\0' || j + 1 == spoken.size();
            int val = !high.get(j) ? 1 : (!lastOfPhrase && !high.get(j + 1) ? 3 : 2);
            if (fallsEnd.get(j)) {
                val = 3;
            }
            final char code = (char) ('A' + val);
            for (String ph : spoken.get(j)) {
                out.append(ph).append(code);
            }
            final char br = breaks.get(j);
            if (br == '/') {
                out.append(' ');
            } else if (br == '_') {
                out.append(", ");
            }
        }
        final String trimmed = text.trim();
        final StringBuilder trailing = new StringBuilder();
        for (int i = trimmed.length() - 1; i >= 0; i--) {
            final char c = trimmed.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_') {
                break;
            }
            trailing.insert(0, c);
        }
        final String tr = trailing.toString();
        final String fin = tr.contains("?") ? "?" : tr.contains("!") ? "!" : !tr.trim().isEmpty() ? "." : "";
        if (!fin.isEmpty()) {
            out.append(fin);
        }
        return out.toString();
    }
}
