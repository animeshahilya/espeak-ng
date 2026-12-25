package com.animeshahilya.espeakng.piper;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * KittenTTS 2 (KittenML/kitten-tts-2-nano, Apache-2.0): a StyleTTS 2 student
 * read from this app's eSpeak NG IPA. As kittenml 0.9.8 (kittentts2_tiny)
 * feeds it: ids are 0, one per IPA character the vocabulary has ("(" and ")"
 * as ","), the end token 10, 0; the style is the voice pack's row for that
 * token count; speed is an input. Durations come out as frames of
 * {@link PiperVoiceConfig#hopLength} (600) samples.
 *
 * kittenml's eSpeak call writes tied pairs (t^ʃ, a^ɪ...) as single letters
 * (ʧ, I...). Voices whose config lists those folds ({@link
 * PiperVoiceConfig#ipaReplace}: English, German, Portuguese, Italian) get
 * tied IPA from the phonemizer ({@link PiperVoiceConfig#wantsTies}), so only
 * real pairs are joined: joining untied text merged separate sounds (German
 * "Deutschland" t-ʃ, "bereits" t-s; English "Carolina" ə-l). Hindi lists
 * none: eSpeak ties nothing there (scratch/voice-eval corpus: 0 tied pairs).
 *
 * Kokoro (kirillvh/Kokoro-Turbo, Apache-2.0) comes exported to the same inputs
 * and shares the vocabulary and folds; its style pack is stored two rows down,
 * as it counts rows without the two blanks.
 */
final class Kitten {
    /** The voice's style pack beside its config: rows x {@link #DIM} little-endian float32. */
    static final String STYLE = "style.bin";
    static final int DIM = 256;
    static final int END = 10;
    /**
     * The model's own speed limit; libsonic does the rest. As tiny-voca's
     * (durations scaled down past 1.25 garble short phonemes); not yet
     * measured for Kitten.
     */
    static final float MAX_SPEED = 1.25f;

    private Kitten() {
    }

    /**
     * A chunk's eSpeak IPA as Kitten, Kokoro or Paradee ids. Kitten closes with
     * {@link #END}, its "$", before the final blank; the others ("$" is 0) with the blank alone.
     *
     * @param wordStarts if not null, receives the id index where each word starts
     */
    static long[] ids(String ipa, PiperVoiceConfig config, List<Integer> wordStarts) {
        final Map<String, int[]> map = config.phonemeIdMap;
        final int[] space = map.get(" ");
        final int[] comma = map.get(",");
        final List<Long> out = new ArrayList<>();
        out.add(0L);
        boolean inWord = false;
        // misaki's folds, longest first, each over the whole chunk as
        // kittenml applies them; ties left over ("^") are dropped below.
        String s = ipa.trim();
        for (String[] r : config.ipaReplace) {
            s = s.replace(r[0], r[1]);
        }
        for (int i = 0; i < s.length(); ) {
            final int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (inWord && space != null) {
                    out.add((long) space[0]);
                }
                inWord = false;
                continue;
            }
            final String ch = new String(Character.toChars(cp));
            int[] id = map.get(ch);
            if (id == null && (cp == '(' || cp == ')')) {
                id = comma;
            }
            if ("_^$".indexOf(cp) >= 0) {
                continue;
            }
            final List<int[]> parts = new ArrayList<>(2);
            if (id != null) {
                parts.add(id);
            } else {
                // The vocabulary has the combining tilde, not "ẽ": a letter it
                // lacks goes in as its base and marks (NFD), each if known.
                // Anything else the voice never saw is dropped, as kittenml does.
                final String nfd = java.text.Normalizer.normalize(ch, java.text.Normalizer.Form.NFD);
                for (int j = 0; j < nfd.length(); j++) {
                    final int[] p = map.get(String.valueOf(nfd.charAt(j)));
                    if (p != null) {
                        parts.add(p);
                    }
                }
                if (parts.isEmpty()) {
                    continue;
                }
            }
            final boolean mark = ",.?!;:—…\"“”".indexOf(cp) >= 0;
            if (!mark && !inWord && wordStarts != null) {
                wordStarts.add(out.size());
            }
            inWord = inWord || !mark;
            for (int[] p : parts) {
                out.add((long) p[0]);
            }
        }
        if (out.size() > 1 && space != null && out.get(out.size() - 1) == space[0]) {
            out.remove(out.size() - 1);
        }
        final int[] end = map.get(PiperVoiceConfig.EOS);
        if (end == null || end.length == 0 || end[0] != 0) {
            out.add((long) END);
        }
        out.add(0L);
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    /** A voice's style pack, memory-mapped. */
    static final class Style {
        private final FloatBuffer rows;
        final int count;

        Style(File file) throws IOException {
            try (RandomAccessFile f = new RandomAccessFile(file, "r"); FileChannel ch = f.getChannel()) {
                final long size = ch.size();
                if (size == 0 || size % (DIM * 4L) != 0) {
                    throw new IOException("Kitten style pack has a bad size: " + size);
                }
                final ByteBuffer map = ch.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN);
                rows = map.asFloatBuffer();
                count = (int) (size / (DIM * 4L));
            }
        }

        Style(float[] table) {
            rows = FloatBuffer.wrap(table);
            count = table.length / DIM;
        }

        /** The row for {@code tokens} ids (kittenml: index min(tokens - 1, rows - 1)). */
        float[] row(int tokens) {
            return row(tokens, 0, 1);
        }

        /** The same in {@code speaker}'s table: an imported voice's pack holds its {@code speakers} one after another. */
        float[] row(int tokens, int speaker, int speakers) {
            final int each = count / Math.max(1, speakers);
            final int r = speaker * each + Math.max(0, Math.min(tokens - 1, each - 1));
            final float[] out = new float[DIM];
            final FloatBuffer view = rows.duplicate();
            view.position(r * DIM);
            view.get(out);
            return out;
        }
    }
}
