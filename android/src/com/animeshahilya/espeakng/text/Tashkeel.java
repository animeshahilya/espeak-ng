package com.animeshahilya.espeakng.text;

import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.piper.PiperDownloads;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Arabic vowel marks (tashkeel) for natural voices trained on vowelled
 * text, added by Barq (src/barq, native). Unvowelled Arabic leaves eSpeak to
 * guess the short vowels; Whisper large-v3 on the corpus: Kareem 19.6%
 * character errors without marks, 12.3% with libtashkeel (before
 * 2026-12-22), 8.4% with Barq, which is also ~1000 times faster.
 *
 * The model file is fetched beside the voice that uses it
 * ({@link PiperDownloads#fetchVoiceExtras}); without it, text goes through
 * unchanged.
 */
public final class Tashkeel {
    public static final String MODEL_FILE = "barq.tash";
    /** libtashkeel's model, before Barq: deleted once Barq's is there. */
    public static final String OLD_MODEL_FILE = "tashkeel.ort";
    /** Barq's own repository (GPL v3) at the commit src/barq is from. */
    public static final String MODEL_URL = "https://raw.githubusercontent.com/PlanetBlindTech/barq/"
            + "fa314b09024289d3c1283ae2dc044014d0be6753/models/barq.tash";
    public static final String MODEL_MD5 = "033b87bc4a549108779506a424ca5e24";

    /** Open models: native handles. */
    private static final Map<String, Long> sSessions = new HashMap<>();
    /**
     * Loaded models of each voice using its session: a second copy of a
     * voice (a preload racing a load) closed the session the live copy was
     * running when it was dropped. Guarded by {@link #sSessions}.
     */
    private static final Map<String, Integer> sUsers = new HashMap<>();
    /**
     * Runs currently inside {@link #apply} per model, so close() never frees
     * a session mid-run without holding the lock across the inference
     * (which stalled an unload on the main thread for the run's duration).
     * Guarded by {@link #sSessions}.
     */
    private static final Map<String, Integer> sActive = new HashMap<>();

    private Tashkeel() {
    }

    /** Arabic vowel signs, the small alef, and the letter stretcher (tatweel). */
    private static boolean isMark(int c) {
        return (c >= 0x064B && c <= 0x065F) || c == 0x0670 || c == 0x0640;
    }

    /**
     * True if the writer vowelled the text (at least every second letter,
     * as in the Quran or poems): read as written. One mark in a plain text,
     * the common "غالبًا", does not count; Barq keeps it.
     */
    static boolean isVowelled(String text) {
        int marks = 0;
        int letters = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c >= 0x064B && c <= 0x0652) {
                marks++;
            } else if (c >= 0x0621 && c <= 0x064A && c != 0x0640) {
                letters++;
            }
        }
        return marks > 0 && marks * 2 >= letters;
    }

    /**
     * {@code text} with vowel marks added, and for each code point of the
     * result the code point of {@code text} it belongs to (a mark belongs to
     * its letter), so word ranges stay on the caller's text.
     *
     * @return null when there is no model beside {@code voiceDir}, the text
     *         is already vowelled, or the model fails
     */
    public static Result apply(File voiceDir, String text) {
        if (isVowelled(text)) {
            return null;
        }
        final File model = new File(voiceDir, MODEL_FILE);
        if (!model.isFile()) {
            return null;
        }
        // Snapshot the session under the lock and count this run active,
        // then run unlocked: close() drops its reference instead of freeing
        // mid-run, and the last active run frees a session nobody retains.
        final String key = model.getAbsolutePath();
        final long barq;
        synchronized (sSessions) {
            Long open = sSessions.get(key);
            if (open == null) {
                open = SpeechSynthesis.openBarq(key);
                if (open == 0) {
                    android.util.Log.w("PiperVoices", "Barq's model does not open; reading unvowelled");
                    return null;
                }
                sSessions.put(key, open);
            }
            barq = open;
            sActive.merge(key, 1, Integer::sum);
        }
        try {
            final byte[] marked = SpeechSynthesis.markWithBarq(barq, text.getBytes(StandardCharsets.UTF_8));
            return marked != null ? align(text, new String(marked, StandardCharsets.UTF_8)) : null;
        } finally {
            synchronized (sSessions) {
                final int active = sActive.getOrDefault(key, 1) - 1;
                if (active > 0) {
                    sActive.put(key, active);
                } else {
                    sActive.remove(key);
                    if (!sUsers.containsKey(key)) {
                        closeLocked(key);
                    }
                }
            }
        }
    }

    /**
     * Matches the vowelled text to the original, code point by code point:
     * added marks belong to the letter before them, and marks or stretchers
     * Barq left out are passed over.
     *
     * @return null if anything but marks differs (read the original then)
     */
    static Result align(String text, String marked) {
        final int[] from = text.codePoints().toArray();
        final int[] to = marked.codePoints().toArray();
        final int[] map = new int[to.length + 1];
        int i = 0;
        for (int k = 0; k < to.length; k++) {
            if (i >= from.length || from[i] != to[k]) {
                if (isMark(to[k])) {
                    map[k] = Math.max(0, i - 1);
                    continue;
                }
                while (i < from.length && from[i] != to[k] && isMark(from[i])) {
                    i++;
                }
                if (i >= from.length || from[i] != to[k]) {
                    return null;
                }
            }
            map[k] = i++;
        }
        while (i < from.length && isMark(from[i])) {
            i++;
        }
        if (i < from.length) {
            return null;
        }
        map[to.length] = from.length;
        return new Result(marked, map);
    }

    /** For tests: how many loaded models of the voice use its session. */
    static int users(File voiceDir) {
        synchronized (sSessions) {
            final Integer n = sUsers.get(new File(voiceDir, MODEL_FILE).getAbsolutePath());
            return n != null ? n : 0;
        }
    }

    /** A loaded model of the voice in {@code voiceDir} that may use its model; see {@link #close}. */
    public static void retain(File voiceDir) {
        synchronized (sSessions) {
            sUsers.merge(new File(voiceDir, MODEL_FILE).getAbsolutePath(), 1, Integer::sum);
        }
    }

    /** Removes and closes a session with no retained users left. Caller holds the lock. */
    private static void closeLocked(String key) {
        final Long barq = sSessions.remove(key);
        if (barq != null) {
            SpeechSynthesis.closeBarq(barq);
        }
    }

    /** Releases the model once the last loaded copy of its voice is unloaded or deleted. */
    public static void close(File voiceDir) {
        synchronized (sSessions) {
            final String key = new File(voiceDir, MODEL_FILE).getAbsolutePath();
            final Integer users = sUsers.get(key);
            if (users != null && users > 1) {
                sUsers.put(key, users - 1);
                return;
            }
            sUsers.remove(key);
            if (sActive.containsKey(key)) {
                return; // the last active run closes it (see apply)
            }
            closeLocked(key);
        }
    }

    public static final class Result {
        /** The vowelled text. */
        public final String text;
        /** Code point of the vowelled text -> code point of the original; one extra entry for the end. */
        public final int[] toOriginal;

        public Result(String text, int[] toOriginal) {
            this.text = text;
            this.toOriginal = toOriginal;
        }
    }
}


