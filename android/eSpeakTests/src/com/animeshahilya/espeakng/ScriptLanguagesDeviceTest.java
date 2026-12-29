package com.animeshahilya.espeakng;

import com.animeshahilya.espeakng.tts.CheckVoiceData;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Settings -> Mixed-language text reaches the native engine: a language
 * chosen for a script changes how its words are read, and clearing it gives
 * eSpeak's own reading back. Phonemes (IPA) through phonemizeForPiper, the
 * same engine state eSpeak speech uses.
 */
@RunWith(AndroidJUnit4.class)
public class ScriptLanguagesDeviceTest {
    private SpeechSynthesis mEngine;

    @Before
    public void setUp() {
        final Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CheckVoiceData.ensureVoiceData(ctx);
        mEngine = new SpeechSynthesis(ctx, com.animeshahilya.espeakng.test.RecordingCallback.NOOP);
    }

    @After
    public void tearDown() {
        mEngine.setScriptLanguages(Collections.emptyMap());
    }

    private String ipa(String voice, String text, Map<String, String> chosen) {
        mEngine.setScriptLanguages(chosen);
        return mEngine.phonemizeForPiper(voice, text);
    }

    /** Cyrillic in English: spelled letter by letter by default, Russian words when chosen. */
    @Test
    public void cyrillicReadAsRussianWhenChosen() {
        assertFalse(ipa("en", "Привет", Collections.emptyMap()).contains("prʲ"));
        assertTrue(ipa("en", "Привет", Collections.singletonMap("cyr", "ru")).contains("prʲ"));
        assertFalse(ipa("en", "Привет", Collections.emptyMap()).contains("prʲ"));
    }

    /** English words in Hindi: Indian English (o: where British English has əʊ) when chosen. */
    @Test
    public void latinInHindiReadAsIndianEnglishWhenChosen() {
        assertTrue(ipa("hi", "मेरा phone", Collections.emptyMap()).contains("əʊ"));
        final Map<String, String> chosen = new HashMap<>();
        chosen.put("latin", "en-in");
        final String indian = ipa("hi", "मेरा phone", chosen);
        assertTrue(indian, indian.contains("oː"));
        assertFalse(indian, indian.contains("əʊ"));
    }

    @Test
    public void arabicNativeVoiceProducesPhonemes() {
        final String arabic = ipa("ar", "مرحبا بك في العالم العربي", Collections.emptyMap());
        assertTrue(arabic, !arabic.isEmpty());
        assertTrue(arabic, arabic.contains("m"));
    }

    @Test
    public void arabicScriptReadAsUrduWhenChosen() {
        final Map<String, String> chosen = Collections.singletonMap("ar", "ur");
        final String urdu = ipa("en", "شکریہ", chosen);
        assertTrue(urdu, !urdu.isEmpty());
    }

    /** A long spelled text stopped half-way: what a natural voice reads next is read as words again. */
    @Test
    public void readsAfreshAfterSpeechWasStopped() {
        final String text = "Write to <someone@example.com> and wait.";
        final String fresh = mEngine.phonemizeForPiper("en", text);
        final int[] left = {0};
        final SpeechSynthesis[] engine = new SpeechSynthesis[1];
        engine[0] = new SpeechSynthesis(InstrumentationRegistry.getInstrumentation().getTargetContext(),
                new com.animeshahilya.espeakng.test.RecordingCallback() {
                    @Override
                    public void onSynthDataReady(byte[] audioData) {
                        if (--left[0] == 0) engine[0].stop();
                    }
                });
        final String line = "This option allows you to choose whether the display follows the focus or both. ";
        final String spelled = "<speak><say-as interpret-as=\"characters\">"
                + String.join("", Collections.nCopies(9, line)) + "</say-as></speak>";
        for (int stopAfter = 1; stopAfter <= 12; stopAfter++) {
            left[0] = stopAfter;
            engine[0].synthesize(spelled, true);
            for (int i = 0; i < 2; i++) {
                assertEquals("stopped after " + stopAfter, fresh, mEngine.phonemizeForPiper("en", text));
            }
        }
    }
}
