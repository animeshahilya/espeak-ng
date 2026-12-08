package com.animeshahilya.espeakng.piper;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * RL10x tiny-voca-indic-30m (CC BY 4.0, trained on AI4Bharat Rasa): one model
 * for 14 Indian languages read from this app's eSpeak IPA through the model's
 * own eSpeak front end (its text_m22.canon_espeak), whose tables come in the
 * config's "tiny_voca" "indic" block (sherpa-onnx-respin-syspin
 * build_tinyindic.py, whose tokenize() this mirrors). Per phone a nasal flag
 * instead of stress, packed above {@link TinyVoca#STRESS_SHIFT} the same way;
 * {@link PiperModel} adds the language and style inputs.
 */
final class TinyIndic {
    /**
     * The model's own speed limit; libsonic does the rest. Pixel 11 Pro, Tamil at 450 wpm:
     * 1.8 read worse than 1.25 (34.7 vs 30.8% CER).
     */
    static final float MAX_SPEED = 1.25f;

    /**
     * The asked speed, slowed above normal to the Rasa voices' pace: it keeps the asked rate
     * while their VITS durations bottom out at a frame per phoneme, so at 450 wpm it read a
     * Tamil paragraph in 8.6 s to Rasa male's 9.6 s (CER 30.8 vs 23.9%). Up to 11% slower
     * from 2x up (9.7 s): 16.8%. Normal speed is unchanged (1.1 vs Rasa 1.9% at ~175 wpm).
     * Kitten paces the same way: Hindi Ananya at 450 wpm 19.5 -> 11.5% (paragraph 6.0 -> 6.8 s,
     * Rohan 6.5 s at 23.2%).
     */
    static float pace(float speed) {
        final float t = Math.max(0f, Math.min(1f, speed - 1f));
        return speed * (1f - 0.11f * t);
    }
    private static final String SPACE = "<sp>";
    private static final String UNKNOWN = "<unk>";
    private static final String MARKS = ",.?!;:";
    private static final String STRIP = ",.?!;:\"'()—…";
    private static final String TRAILING_MARKS = "ʰʱːˑʲʼ";
    private static final String VOWELS = "aeiouəɛɔɪʊæɐɨʉɯ";
    private static final char TILDE = '̃';

    /** The front-end tables of one config. */
    static final class Frontend {
        final int language;
        final int firstPhone;
        final List<String> join;
        final Map<String, String> canon;
        final Map<String, String[]> split;
        final Map<String, String> map;
        final Map<String, String> fix;

        private Frontend(JSONObject o) {
            language = o.optInt("language");
            firstPhone = o.optInt("first_phone");
            final List<String> j = new ArrayList<>();
            final JSONArray a = o.optJSONArray("join");
            for (int i = 0; a != null && i < a.length(); i++) {
                j.add(a.optString(i));
            }
            Collections.sort(j, (x, y) -> y.length() - x.length());
            join = Collections.unmodifiableList(j);
            canon = strings(o.optJSONObject("canon"));
            map = strings(o.optJSONObject("map"));
            fix = strings(o.optJSONObject("fix"));
            final Map<String, String[]> s = new HashMap<>();
            final JSONObject so = o.optJSONObject("split");
            if (so != null) {
                for (java.util.Iterator<String> it = so.keys(); it.hasNext(); ) {
                    final String k = it.next();
                    final JSONArray parts = so.optJSONArray(k);
                    final String[] p = new String[parts == null ? 0 : parts.length()];
                    for (int i = 0; i < p.length; i++) {
                        p[i] = parts.optString(i);
                    }
                    s.put(k, p);
                }
            }
            split = Collections.unmodifiableMap(s);
        }

        /** JSON null values stay as null: "drop this sound". */
        private static Map<String, String> strings(JSONObject o) {
            final Map<String, String> m = new HashMap<>();
            if (o != null) {
                for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                    final String k = it.next();
                    m.put(k, o.isNull(k) ? null : o.optString(k));
                }
            }
            return Collections.unmodifiableMap(m);
        }
    }

    private TinyIndic() {
    }

    static Frontend parse(JSONObject indic) {
        return indic == null ? null : new Frontend(indic);
    }

    /** One eSpeak word -> its phones: joined pairs, each with the marks after it. */
    static List<String> splitPhones(String word, Frontend f) {
        final List<String> out = new ArrayList<>();
        int i = 0;
        while (i < word.length()) {
            String tok = null;
            for (String k : f.join) {
                if (word.startsWith(k, i)) {
                    tok = k;
                    break;
                }
            }
            if (tok == null) {
                tok = word.substring(i, i + 1);
            }
            i += tok.length();
            final StringBuilder b = new StringBuilder(tok);
            while (i < word.length() && isMark(word.charAt(i))) {
                b.append(word.charAt(i++));
            }
            out.add(b.toString());
        }
        return out;
    }

    private static boolean isMark(char c) {
        return TRAILING_MARKS.indexOf(c) >= 0 || (c >= 0x300 && c < 0x370);
    }

    /** text_m22.canon_espeak: eSpeak tokens of a word -> (phone, nasal), stress dropped. */
    static void canon(List<String> tokens, Frontend f, List<String> phones, List<Integer> nasal) {
        final List<String> p = new ArrayList<>();
        final List<Integer> n = new ArrayList<>();
        canonInto(tokens, f, p, n);
        for (int i = 0; i < p.size(); i++) {
            final String m = mapped(f, p.get(i));
            if (m != null) {
                phones.add(m);
                nasal.add(n.get(i));
            }
        }
    }

    private static String mapped(Frontend f, String phone) {
        return f.map.containsKey(phone) ? f.map.get(phone) : phone;
    }

    private static void canonInto(List<String> tokens, Frontend f, List<String> out, List<Integer> nasals) {
        for (String raw : tokens) {
            String t = Normalizer.normalize(raw, Normalizer.Form.NFC);
            for (String mark : new String[] {"ˈ", "ˌ", "ʲ", "+", "ʼ"}) {
                t = t.replace(mark, "");
            }
            if (t.isEmpty() || hasDigit(t)) {
                continue;
            }
            final int half = t.length() / 2;
            if (t.length() > 1 && t.length() % 2 == 0 && t.substring(0, half).equals(t.substring(half))) {
                final List<String> twice = new ArrayList<>();
                twice.add(t.substring(0, half));
                twice.add(t.substring(0, half));
                canonInto(twice, f, out, nasals); // "ʈʈ": a geminate in one token
                continue;
            }
            int nasal = 0;
            final String nfd = Normalizer.normalize(t, Normalizer.Form.NFD);
            if (nfd.indexOf(TILDE) >= 0) {
                nasal = 1;
                t = Normalizer.normalize(nfd.replace(String.valueOf(TILDE), ""), Normalizer.Form.NFC);
            }
            boolean visarga = false;
            if (t.endsWith("ʰχ") && !f.split.containsKey(t)) { // visarga after a vowel: vowel + h
                t = t.substring(0, t.length() - 2);
                visarga = true;
            }
            final String[] parts = f.split.get(t);
            if (parts != null) {
                for (int k = 0; k < parts.length; k++) {
                    out.add(mapped(f, parts[k]));
                    nasals.add(k == 0 ? nasal : 0);
                }
            } else {
                t = f.canon.containsKey(t) ? f.canon.get(t) : t;
                final String base = t.length() > 1 && t.endsWith("ː") ? t.substring(0, t.length() - 1) : null;
                if (base != null && !VOWELS.contains(stripAspiration(base))) {
                    final String c = f.canon.containsKey(base) ? f.canon.get(base) : base;
                    out.add(c);
                    nasals.add(0);
                    out.add(c);
                    nasals.add(0);
                    continue; // a long consonant: twice, as the Hindi rules write a geminate
                }
                out.add(t);
                nasals.add(nasal);
            }
            if (visarga) {
                out.add("ɦ");
                nasals.add(0);
            }
        }
    }

    private static String stripAspiration(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == 'ʰ' || s.charAt(end - 1) == 'ʱ')) {
            end--;
        }
        return s.substring(0, end);
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String strip(String word) {
        int a = 0;
        int b = word.length();
        while (a < b && STRIP.indexOf(word.charAt(a)) >= 0) {
            a++;
        }
        while (b > a && STRIP.indexOf(word.charAt(b - 1)) >= 0) {
            b--;
        }
        return word.substring(a, b);
    }

    /**
     * A chunk's eSpeak IPA as packed ids (id | nasal above STRESS_SHIFT):
     * start, the words' phones with a gap between words (none after a mark,
     * as the model's front end), eSpeak's marks after words, a closing mark,
     * end.
     */
    static long[] ids(String ipa, PiperVoiceConfig config, List<Integer> wordStarts) {
        final Frontend f = config.tinyIndic;
        final Map<String, int[]> idMap = config.phonemeIdMap;
        final List<Long> out = new ArrayList<>();
        out.add((long) idMap.get(PiperVoiceConfig.BOS)[0]);
        final int unknown = idMap.get(UNKNOWN)[0];
        final int space = idMap.get(SPACE)[0];
        boolean afterPhone = false;
        long lastMark = -1;
        final List<String> phones = new ArrayList<>();
        final List<Integer> nasal = new ArrayList<>();
        for (String word : ipa.trim().split("\\s+")) {
            if (word.isEmpty()) {
                continue;
            }
            final String core = strip(word);
            phones.clear();
            nasal.clear();
            if (!core.isEmpty()) {
                canon(splitPhones(core, f), f, phones, nasal);
            }
            if (!phones.isEmpty()) {
                if (afterPhone) {
                    out.add((long) space);
                }
                if (wordStarts != null) {
                    wordStarts.add(out.size());
                }
                for (int i = 0; i < phones.size(); i++) {
                    final String p = f.fix.containsKey(phones.get(i)) ? f.fix.get(phones.get(i)) : phones.get(i);
                    final int[] id = idMap.get(p);
                    final int token = id != null && id[0] >= f.firstPhone ? id[0] : unknown;
                    out.add(token | ((long) nasal.get(i) << TinyVoca.STRESS_SHIFT));
                }
                afterPhone = true;
                lastMark = -1;
            }
            int end = word.length();
            while (end > 0 && MARKS.indexOf(word.charAt(end - 1)) >= 0) {
                end--;
            }
            if (end < word.length() && out.size() > 1) {
                final long mark = idMap.get(String.valueOf(word.charAt(end)))[0];
                if (mark != lastMark) {
                    out.add(mark);
                    lastMark = mark;
                    afterPhone = false;
                }
            }
        }
        if (lastMark < 0 || out.size() == 1) {
            out.add((long) idMap.get(".")[0]);
        }
        out.add((long) idMap.get(PiperVoiceConfig.EOS)[0]);
        final long[] ids = new long[out.size()];
        for (int j = 0; j < ids.length; j++) {
            ids[j] = out.get(j);
        }
        return ids;
    }
}
