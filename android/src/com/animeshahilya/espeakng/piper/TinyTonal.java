package com.animeshahilya.espeakng.piper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * tiny-voca voices for a tone language ("tones" in the config's "tiny_voca" block; Vietnamese,
 * datmt24/pocket-voices): a tone and a place in the syllable per sound instead of stress. eSpeak
 * writes the tone after the vowel ("vˈiɛ6t̪"), so each mark belongs to the vowel before it. Packed
 * above {@link TinyVoca#STRESS_SHIFT} as tone * 4 + place, which the graph takes apart again
 * (sherpa-onnx-respin-syspin build_community.py; scratch/voice-eval viet_front.py is the PC copy).
 */
final class TinyTonal {
    private static final int ONSET = 0;
    private static final int VOWEL = 1;
    private static final int CODA = 2;
    private static final int NONE = 3;
    private static final String MARKS = ",.?!;:";
    private static final String VOWELS = "ieɛɯɤəauoɔ";

    private static final java.util.regex.Pattern UU = java.util.regex.Pattern.compile("([ưứừửữựƯỨỪỬỮỰ])[uU]");

    private TinyTonal() {
    }

    /**
     * eSpeak says ưu as iu ("lưu", save, like "liu"); these voices know both. Written ưo, which no
     * Vietnamese word has, it comes out as "yɔ" and the config's replace list makes that ɯw. The
     * length stays the same, so word ranges do too.
     */
    static String respell(String text) {
        return UU.matcher(text).replaceAll("$1o");
    }

    /** A word's sounds; {@code from} is where each starts in the text without tone marks. */
    private static final class Word {
        final List<String> phones = new ArrayList<>();
        final List<Integer> from = new ArrayList<>();
        final List<Integer> toneAt = new ArrayList<>();
        final List<Integer> tones = new ArrayList<>();
        int length;
    }

    private static Word read(String word, PiperVoiceConfig config, Map<Character, String[]> keysByFirst) {
        final Word w = new Word();
        final StringBuilder plain = new StringBuilder();
        // ɜː is the English vowel of "bird", ɜ alone a tone
        final String s = word.replace("ˈ", "").replace("ˌ", "").replace("ɜː", "ɤ");
        for (int i = 0; i < s.length(); i++) {
            final Integer tone = config.tinyVocaTones.get(s.charAt(i));
            if (tone != null) {
                w.toneAt.add(plain.length());
                w.tones.add(tone);
            } else {
                plain.append(s.charAt(i));
            }
        }
        final String p = plain.toString();
        w.length = p.length();
        for (int i = 0; i < p.length(); ) {
            String sounds = "";
            int used = 1;
            boolean replaced = false;
            final String[][] bucket = config.ipaReplaceByFirst.get(p.charAt(i));
            if (bucket != null) {
                for (String[] r : bucket) {
                    if (p.startsWith(r[0], i)) {
                        sounds = r[1];
                        used = r[0].length();
                        replaced = true;
                        break;
                    }
                }
            }
            if (!replaced) {
                final String k = TinyVoca.matchFirst(p, i, keysByFirst);
                if (k != null) {
                    sounds = k;
                    used = k.length();
                }
            }
            for (int j = 0; j < sounds.length(); ) {
                final String k = TinyVoca.matchFirst(sounds, j, keysByFirst);
                if (k != null) {
                    w.phones.add(k);
                    w.from.add(i);
                }
                j += k != null ? k.length() : 1;
            }
            i += used;
        }
        return w;
    }

    /** As {@link TinyVoca#ids}; every syllable gets a gap before it, as the voice was trained. */
    static long[] ids(String ipa, PiperVoiceConfig config, List<Integer> wordStarts) {
        final Map<String, int[]> map = config.phonemeIdMap;
        final Map<Character, String[]> keysByFirst = config.tinyVocaKeysByFirst;
        final long none = (long) NONE << TinyVoca.STRESS_SHIFT;
        final long gap = map.get(TinyVoca.WORD_GAP)[0] | none;
        final String trimmed = ipa.trim();
        long[] out = new long[Math.max(16, trimmed.length() + 4)];
        int n = 0;
        out[n++] = map.get(PiperVoiceConfig.BOS)[0] | none;
        boolean afterSound = false;
        String lastMark = "";
        for (String word : trimmed.split("\\s+")) {
            int end = word.length();
            while (end > 0 && MARKS.indexOf(word.charAt(end - 1)) >= 0) {
                end--;
            }
            final Word w = read(word.substring(0, end), config, keysByFirst);
            final int count = w.phones.size();
            boolean first = true;
            for (int start = 0; start < count; ) {
                final int v = nextVowel(w, start);
                final int next = v < 0 ? -1 : nextVowel(w, v + 1);
                // The last consonant before the next vowel (and its w) starts that syllable
                int stop = next < 0 ? count : next;
                if (next >= 0 && stop - 1 > v && "w".equals(w.phones.get(stop - 1))) {
                    stop--;
                }
                if (next >= 0 && stop - 1 > v) {
                    stop--;
                }
                final int tone = v < 0 ? 1 : tone(w, w.from.get(v), next < 0 ? w.length : w.from.get(next));
                if (afterSound) {
                    if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                    out[n++] = gap;
                }
                if (first && wordStarts != null) {
                    wordStarts.add(n);
                }
                first = false;
                for (int i = start; i < stop; i++) {
                    final String p = w.phones.get(i);
                    final int place = i == v || i < v && "w".equals(p) ? VOWEL : v < 0 || i < v ? ONSET : CODA;
                    if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                    out[n++] = map.get(p)[0] | (long) (tone * 4 + place) << TinyVoca.STRESS_SHIFT;
                }
                afterSound = true;
                lastMark = "";
                start = stop;
            }
            if (end < word.length() && n > 1) {
                final String mark = word.substring(end, end + 1);
                if (!mark.equals(lastMark) && map.containsKey(mark)) {
                    if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                    out[n++] = map.get(mark)[0] | none;
                    lastMark = mark;
                    afterSound = false;
                }
            }
        }
        return finish(out, n, map, afterSound, none);
    }

    /**
     * As {@link #ids}, from what hangulPinyin.c read: each sound a symbol and a capital letter,
     * which counts tone * 4 + place from A ("nAiJxAaʊN." is ni3hao3, said ni2hao3), or in Kazakh and Hebrew the stress.
     */
    static long[] readIds(String sounds, PiperVoiceConfig config, List<Integer> wordStarts) {
        final Map<String, int[]> map = config.phonemeIdMap;
        final boolean tones = "hangul".equals(config.tinyVocaReader) || "pinyin".equals(config.tinyVocaReader);
        final long none = (long) (tones ? NONE : 0) << TinyVoca.STRESS_SHIFT;
        final String trimmed = sounds.trim();
        long[] out = new long[Math.max(16, trimmed.length() / 2 + 4)];
        int n = 0;
        out[n++] = map.get(PiperVoiceConfig.BOS)[0] | none;
        boolean afterSound = false;
        for (String word : trimmed.split("\\s+")) {
            int from = 0;
            for (int i = 0; i < word.length(); i++) {
                final char c = word.charAt(i);
                if (c < 'A' || c > 'Z') {
                    continue;
                }
                final int[] id = map.get(word.substring(from, i));
                if (id != null) {
                    if (from == 0) {
                        if (afterSound) {
                            if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                            out[n++] = map.get(TinyVoca.WORD_GAP)[0] | none;
                        }
                        if (wordStarts != null) {
                            wordStarts.add(n);
                        }
                    }
                    if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                    out[n++] = id[0] | (long) (c - 'A') << TinyVoca.STRESS_SHIFT;
                    afterSound = true;
                }
                from = i + 1;
            }
            final int[] mark = from < word.length() ? map.get(word.substring(from, from + 1)) : null;
            if (mark != null && afterSound) {
                if (n == out.length) out = Arrays.copyOf(out, out.length * 2);
                out[n++] = mark[0] | none;
                afterSound = false;
            }
        }
        return finish(out, n, map, afterSound, none);
    }

    /** Ends with a full stop, unless a mark is there already, and the end sign. */
    private static long[] finish(long[] out, int n, Map<String, int[]> map, boolean afterSound, long none) {
        if (afterSound || n == 1) {
            if (n == out.length) out = Arrays.copyOf(out, out.length + 2);
            out[n++] = map.get(".")[0] | none;
        }
        if (n == out.length) out = Arrays.copyOf(out, out.length + 1);
        out[n++] = map.get(PiperVoiceConfig.EOS)[0] | none;
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    private static int nextVowel(Word w, int from) {
        for (int i = from; i < w.phones.size(); i++) {
            if (VOWELS.indexOf(w.phones.get(i).charAt(0)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    /** The first tone written after {@code from} and up to {@code to}; 1 is the level tone. */
    private static int tone(Word w, int from, int to) {
        for (int i = 0; i < w.tones.size(); i++) {
            if (w.toneAt.get(i) > from && w.toneAt.get(i) <= to) {
                return w.tones.get(i);
            }
        }
        return 1;
    }
}
