package com.animeshahilya.espeakng;

import com.animeshahilya.espeakng.tts.CheckVoiceData;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Compiled dictionaries are read from the APK (assets/espeak-dicts, through
 * espeak_SetDictionaryReader), never extracted: every voice still loads its
 * language, and the data directory holds no *_dict file.
 */
@RunWith(AndroidJUnit4.class)
public class DictionaryAssetsDeviceTest {
    private Context mContext;
    private SpeechSynthesis mEngine;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CheckVoiceData.ensureVoiceData(mContext);
        mEngine = new SpeechSynthesis(mContext, com.animeshahilya.espeakng.test.RecordingCallback.NOOP);
    }

    /**
     * A voice whose dictionary failed to load reads nothing: its voice file
     * (the identifier, as eSpeak names it) is selected and given a number
     * and a letter, which every language's rules cover.
     */
    @Test
    public void everyVoiceReadsFromItsDictionary() {
        final List<String> failed = new ArrayList<>();
        int checked = 0;
        for (Voice v : mEngine.getAvailableVoices()) {
            final String ipa = mEngine.phonemizeForPiper(v.identifier, "123 a");
            checked++;
            if (ipa == null || ipa.trim().isEmpty()) {
                failed.add(v.identifier);
            }
        }
        assertTrue("voices checked: " + checked, checked > 100);
        assertEquals("voices with no phonemes: " + failed, 0, failed.size());
    }

    /**
     * A switch into a language reloads its dictionary from the APK
     * (zstd-compressed since 2026-10-12). Median of 5 switches from English,
     * logged; the bound only catches a pathological regression.
     */
    @Test
    public void dictionaryLoadTimes() {
        final StringBuilder log = new StringBuilder();
        for (String lang : new String[] {"ru", "fo", "ps", "cmn", "hi"}) {
            final long[] ms = new long[5];
            for (int i = 0; i < ms.length; i++) {
                mEngine.phonemizeForPiper("en", "a");
                final long t = System.nanoTime();
                mEngine.phonemizeForPiper(lang, "a");
                ms[i] = (System.nanoTime() - t) / 1_000_000;
            }
            java.util.Arrays.sort(ms);
            log.append(lang).append(' ').append(ms[2]).append(" ms, ");
            assertTrue(lang + " took " + ms[2] + " ms", ms[2] < 400);
        }
        android.util.Log.i("DictionaryAssets", "dictionary load (median): " + log);
    }

    /** The languages a listener switches between keep their dictionaries: only the first switch loads one. */
    @Test
    public void goingBackToALanguageIsQuick() {
        final StringBuilder log = new StringBuilder();
        for (String lang : new String[] {"ru", "cmn", "hi"}) {
            final long[] us = new long[21];
            for (int i = 0; i < us.length; i++) {
                mEngine.phonemizeForPiper("en", "a");
                final long t = System.nanoTime();
                mEngine.phonemizeForPiper(lang, "a");
                us[i] = (System.nanoTime() - t) / 1000;
            }
            log.append(lang).append(" first ").append(us[0]);
            java.util.Arrays.sort(us);
            log.append(", then ").append(us[10]).append(" us; ");
        }
        android.util.Log.i("DictionaryAssets", "going back (median of 21): " + log);
    }

    /** ARM's char has no sign: words with a letter of another language were partly spelled there, unlike NVDA. */
    @Test
    public void aWordWithAForeignLetterIsReadAsAWord() {
        final String ipa = mEngine.phonemizeForPiper("en", "t\u0161ellom\u00e4ngija").trim();
        assertTrue(ipa, ipa.endsWith("ts\u02c8\u025bl\u0259m\u02cc\u025b\u014b\u0261\u026ad\u0292\u0259")); // after its span marks
    }

    /**
     * Every voice speaks words, letters and capitals of other scripts: Punjabi's tones crashed the
     * Cantonese and Hakka voices, and two Manipuri letters joined by a hyphen six others.
     */
    @Test
    public void everyVoiceSpeaksOtherScripts() {
        final com.animeshahilya.espeakng.test.RecordingCallback heard =
                new com.animeshahilya.espeakng.test.RecordingCallback();
        final SpeechSynthesis engine = new SpeechSynthesis(mContext, heard);
        final List<String> silent = new ArrayList<>();
        try {
            engine.Rate.setValue(450);
            engine.Capitals.setValue(30);
            for (Voice v : engine.getAvailableVoices()) {
                heard.reset();
                engine.setVoice(v, VoiceVariant.parseVoiceVariant("male"));
                engine.synthesize("ਢਮ ꯦ-ꯐ ক Жд Կ-աՠ Ꮦ. ʹϤ Ǆ", false);
                if (heard.audioBytes.get() == 0) {
                    silent.add(v.identifier);
                }
            }
        } finally {
            engine.Capitals.setValue(0);
        }
        assertEquals("silent: " + silent, 0, silent.size());
    }

    /** Better pronunciation's dictionaries are in the APK, and it is off until asked for. */
    @Test
    public void betterPronunciationHasItsDictionaries() {
        final String[][] words = {{"nl", "irritant"}, {"en", "scissors dissolve"}, {"es", "VIH"}, {"kk", "50%"},
                {"fr", "m\u00e9thane \u00e9ther"}, {"ar", "\u062c\u064e\u0622\u0621\u064e"}};
        for (String[] w : words) {
            final String off = mEngine.phonemizeForPiper(w[0], w[1]);
            try {
                mEngine.Options.setValue(2);
                org.junit.Assert.assertNotEquals(w[0], off, mEngine.phonemizeForPiper(w[0], w[1]));
            } finally {
                mEngine.Options.setValue(0);
            }
            assertEquals(w[0], off, mEngine.phonemizeForPiper(w[0], w[1]));
        }
    }

    /** Better pronunciation reads Russian typed with е for ё from ru-yo_dict, which is in the APK too. */
    @Test
    public void russianYoComesBackWithBetterPronunciation() {
        final String typed = mEngine.phonemizeForPiper("ru", "зеленый самолет");
        final String right = mEngine.phonemizeForPiper("ru", "зелёный самолёт");
        org.junit.Assert.assertNotEquals(right, typed);
        try {
            mEngine.Options.setValue(2);
            assertEquals(right, mEngine.phonemizeForPiper("ru", "зеленый самолет"));
        } finally {
            mEngine.Options.setValue(0);
        }
        assertEquals(typed, mEngine.phonemizeForPiper("ru", "зеленый самолет"));
    }

    @Test
    public void noDictionaryIsCopiedIntoAppStorage() {
        final File[] dicts = CheckVoiceData.getDataPath(mContext).listFiles((d, n) -> n.endsWith("_dict"));
        assertTrue(dicts == null || dicts.length == 0);
    }
}
