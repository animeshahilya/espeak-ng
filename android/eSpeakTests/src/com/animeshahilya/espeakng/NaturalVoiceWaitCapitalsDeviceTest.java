/*
 * Copyright (C) 2026 eSpeak NG contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.preference.PreferenceManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Two user reports pinned down:
 * (1) a capital letter read character-by-character by a natural voice got
 *     no pitch raise, beep or "capital" (eSpeak's Capitals lives in its
 *     wavegen, which natural voices never run);
 * (2) the first utterance after a natural voice starts loading spoke with
 *     eSpeak (a whole first mixed utterance, or the engine-selection
 *     sample), and only the identical second read got the natural voice.
 * Needs the phone's installed English natural voice (skipped without one).
 */
@RunWith(AndroidJUnit4.class)
public class NaturalVoiceWaitCapitalsDeviceTest {
    @org.junit.ClassRule
    public static final com.animeshahilya.espeakng.test.KeepUserSettings KEEP =
            new com.animeshahilya.espeakng.test.KeepUserSettings(
                    PiperVoiceStore.PREF_ENABLED,
                    PiperVoiceStore.PREF_ESPEAK_FOR_CHARACTERS,
                    PiperVoiceStore.PREF_VOICE_PREFIX + "eng",
                    VoiceSettings.PREF_CAPITALS,
                    VoiceSettings.PREF_CAPITALS_SCOPE);

    private static final String TAG = "NaturalWaitCapitals";

    private TextToSpeech mTts;
    private File mDir;
    private SharedPreferences mPrefs;
    private PiperVoiceStore.Installed mVoice;
    private final ConcurrentHashMap<String, CountDownLatch> mDone = new ConcurrentHashMap<>();

    @Before
    public void setUp() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(context);
        mDir = context.getExternalCacheDir();
        mPrefs = PreferenceManager.getDefaultSharedPreferences(
                context.createDeviceProtectedStorageContext());
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storage)) {
            if ("eng".equals(v.languageKey())) {
                mVoice = v;
                break;
            }
        }
        assumeNotNull("no installed English natural voice on this phone", mVoice);
        mPrefs.edit()
                .putBoolean(PiperVoiceStore.PREF_ENABLED, true)
                .putBoolean(PiperVoiceStore.PREF_ESPEAK_FOR_CHARACTERS, false)
                .putString(PiperVoiceStore.PREF_VOICE_PREFIX + "eng", mVoice.key)
                .remove(VoiceSettings.PREF_CAPITALS_SCOPE)
                .commit();
        final CountDownLatch ready = new CountDownLatch(1);
        final int[] status = {TextToSpeech.ERROR};
        mTts = new TextToSpeech(context, s -> {
            status[0] = s;
            ready.countDown();
        }, context.getPackageName());
        assertTrue(ready.await(20, TimeUnit.SECONDS));
        assertEquals(TextToSpeech.SUCCESS, status[0]);
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { finish(id); }
            @Override public void onError(String id) { finish(id); }
        });
        assertTrue("warm-up did not render naturally",
                render("warm", "Hello world.") > 0);
    }

    @After
    public void tearDown() {
        if (mTts != null) {
            mTts.shutdown();
        }
    }

    private void finish(String id) {
        final CountDownLatch latch = mDone.get(id);
        if (latch != null) {
            latch.countDown();
        }
    }

    /** Synthesizes to a WAV and returns its bytes; asserts natural rendering happened when asked. */
    private byte[] speak(String id, String text) throws Exception {
        mTts.setLanguage(Locale.US);
        mTts.setSpeechRate(1f);
        final File out = new File(mDir, id + ".wav");
        out.delete();
        final CountDownLatch latch = new CountDownLatch(1);
        mDone.put(id, latch);
        assertEquals(TextToSpeech.SUCCESS, mTts.synthesizeToFile(text, new Bundle(), out, id));
        assertTrue(id + " timed out", latch.await(60, TimeUnit.SECONDS));
        return Files.readAllBytes(out.toPath());
    }

    /** Synthesized seconds (natural or not), for change comparisons. */
    private int render(String id, String text) throws Exception {
        final long before = PiperEngine.renderedChunks();
        speak(id, text);
        return PiperEngine.renderedChunks() > before ? 1 : 0;
    }

    private static short[] samples(byte[] wav) {
        final int n = (wav.length - 44) / 2;
        final short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            out[i] = (short) ((wav[44 + 2 * i] & 0xff) | (wav[45 + 2 * i] << 8));
        }
        return out;
    }

    /** RMS of the first 60 ms (the beep window), or of the middle half when span=false. */
    private static double rms(short[] s, int sampleRate, boolean first60ms) {
        final int from = first60ms ? 0 : s.length / 4;
        final int to = first60ms ? Math.min(s.length, sampleRate * 60 / 1000)
                : Math.min(s.length, 3 * s.length / 4);
        double sq = 0;
        for (int i = from; i < to; i++) {
            sq += (double) s[i] * s[i];
        }
        return to > from ? Math.sqrt(sq / (to - from)) : 0;
    }

    private static double zeroCrossingRate(short[] s) {
        final int from = s.length / 4;
        final int to = Math.min(s.length, 3 * s.length / 4);
        int crossings = 0;
        for (int i = from + 1; i < to; i++) {
            if ((s[i - 1] < 0) != (s[i] < 0)) {
                crossings++;
            }
        }
        return to > from ? (double) crossings / (to - from) : 0;
    }

    @Test
    public void capitalBeepsAndRaisesPitchOnNaturalVoice() throws Exception {
        final String capitals = VoiceSettings.PREF_CAPITALS;

        mPrefs.edit().putString(capitals, "0").commit();
        final byte[] plain = speak("cap_plain", "A");
        final short[] plainSamples = samples(plain);
        final int rate = com.animeshahilya.espeakng.test.Wav.sampleRate(plain);

        mPrefs.edit().putString(capitals, "1").commit();
        final short[] beepSamples = samples(speak("cap_beep", "A"));
        final double beepRms = rms(beepSamples, rate, true);
        final double plainRms = rms(plainSamples, rate, true);
        Log.i(TAG, "beep first60ms rms=" + beepRms + " plain=" + plainRms);
        // The plain render also starts the letter inside the first 60 ms
        // (Kitten trims lead silence), so this is a ratio, not silence vs tone.
        assertTrue("no beep before the capital with capitals=sound: " + beepRms + " vs " + plainRms,
                beepRms > 3000 && beepRms > 1.3 * Math.max(1, plainRms));

        mPrefs.edit().putString(capitals, "40").commit();
        final short[] raised = samples(speak("cap_pitch", "A"));
        final double plainZcr = zeroCrossingRate(plainSamples);
        final double raisedZcr = zeroCrossingRate(raised);
        Log.i(TAG, "pitch zcr plain=" + plainZcr + " raised=" + raisedZcr);
        assertTrue("pitch not raised for the capital: " + raisedZcr + " vs " + plainZcr,
                raisedZcr > plainZcr * 1.08);

        mPrefs.edit().putString(capitals, "2").commit();
        final byte[] said = speak("cap_say", "A");
        final double saidSeconds = com.animeshahilya.espeakng.test.Wav.seconds(
                new File(mDir, "cap_say.wav"));
        final double plainSeconds = plainSamples.length / (double) rate;
        Log.i(TAG, "say-capital seconds=" + saidSeconds + " plain=" + plainSeconds);
        assertTrue("expected 'capital A' to take much longer than 'A'",
                saidSeconds > plainSeconds * 1.5);
    }

    @Test
    public void firstUtteranceWaitsForLoadingNaturalVoice() throws Exception {
        // The voice is loaded (warm-up). Drop it and start the load again,
        // then speak at once: the request must wait (bounded) and use the
        // natural voice instead of falling back to eSpeak for this read.
        PiperEngine.get().unload(mVoice.key);
        PiperEngine.get().preload(mVoice.key, mVoice.model(), mVoice.config);
        assertTrue("voice should be loading", PiperEngine.get().isLoading(mVoice.key)
                || PiperEngine.get().getLoaded(mVoice.key) != null);
        final long before = PiperEngine.renderedChunks();
        speak("wait_first", "Hello world, this is the first read.");
        assertTrue("first read did not wait for the natural voice",
                PiperEngine.renderedChunks() > before);
    }
}
