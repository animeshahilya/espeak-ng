package com.animeshahilya.espeakng.text;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * "Read Japanese kanji": eSpeak's Japanese voice knows kana only and says
 * "Chinese letter" for every kanji. With the setting on, Japanese text goes
 * through the dictionary the natural Japanese voices read with (japanese.c),
 * and eSpeak gets its kana.
 *
 * <p>The dictionary (14 MB) is kept once in the natural voices' shared store,
 * under its MD5: a Japanese voice that is installed already brought it, and
 * the store's clean-up keeps it while the setting is on.
 */
public final class KanjiReader {
    private static final String TAG = "KanjiReader";

    /** The dictionary the catalog's Japanese voices name (extra_voices.json; a test compares them). */
    static final String PATH = "community-v1/japanese.dic";
    static final long SIZE = 13782160;
    public static final String MD5 = "1e50526628fdbfe2c429e13deff1a8d9";
    private static final String FILE = MD5 + ".dic";

    private static final char FIELD = 0x1F;
    private static final char PIECE = 0x1E;

    private KanjiReader() {
    }

    /** What eSpeak says for a text, and where in the text each of its characters stands. */
    public static final class Spoken {
        public final String text;
        /** For each code point of {@link #text}, and its end, the code point of the original. */
        public final int[] places;

        Spoken(String text, int[] places) {
            this.text = text;
            this.places = places;
        }
    }

    public static boolean isOn(SharedPreferences prefs) {
        return prefs.getBoolean(VoiceSettings.PREF_READ_KANJI, false);
    }

    private static File file(Context storageContext) {
        return new File(PiperVoiceStore.sharedDir(storageContext), FILE);
    }

    /** The dictionary to read with, or null when the setting is off or it is not downloaded yet. */
    public static File dictionary(Context storageContext, SharedPreferences prefs) {
        if (!isOn(prefs)) {
            return null;
        }
        final File file = file(storageContext);
        return file.length() == SIZE ? file : null;
    }

    /** Downloads the dictionary if the setting is on and it is not here. Blocking; never on the speech path. */
    public static boolean fetchIfWanted(Context storageContext, SharedPreferences prefs) {
        if (!isOn(prefs)) {
            return false;
        }
        if (dictionary(storageContext, prefs) != null) {
            return true;
        }
        try {
            PiperDownloads.fetchShared(storageContext, PATH, MD5, SIZE, ".dic");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Japanese dictionary not fetched; tried again later", e);
            return false;
        }
    }

    /** Whether the text has kana, which only Japanese uses. */
    public static boolean hasKana(String text) {
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if ((c >= 0x3041 && c <= 0x30FF) || (c >= 0xFF66 && c <= 0xFF9D)) {
                return true;
            }
        }
        return false;
    }

    /** The text as kana, or null when there is nothing Japanese in it or it cannot be read. */
    public static Spoken read(File dictionary, String text) {
        if (dictionary == null || !hasJapanese(text)) {
            return null;
        }
        return parse(SpeechSynthesis.japaneseKana(dictionary.getPath(), text), text.codePointCount(0, text.length()));
    }

    private static boolean hasJapanese(String text) {
        for (int i = 0; i < text.length(); i++) {
            // Kana, kanji (surrogates: the rare ones), half-width kana
            final char c = text.charAt(i);
            if ((c >= 0x3005 && c <= 0x30FF) || (c >= 0x3400 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFF66 && c <= 0xFF9D) || Character.isSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    /** japanese_kana's pieces, each "place, text" (japanese.h). */
    static Spoken parse(String pieces, int length) {
        if (pieces == null || pieces.isEmpty()) {
            return null;
        }
        final StringBuilder said = new StringBuilder();
        int[] places = new int[pieces.length() + 1];
        int count = 0;
        for (int at = 0; at < pieces.length(); ) {
            final int field = pieces.indexOf(FIELD, at);
            final int end = pieces.indexOf(PIECE, at);
            if (field < 0 || end < field) {
                return null;
            }
            final int place = Integer.parseInt(pieces.substring(at, field));
            final int points = pieces.codePointCount(field + 1, end);
            Arrays.fill(places, count, count + points, place);
            count += points;
            said.append(pieces, field + 1, end);
            at = end + 1;
        }
        places = Arrays.copyOf(places, count + 1);
        places[count] = length;
        return new Spoken(said.toString(), places);
    }
}
