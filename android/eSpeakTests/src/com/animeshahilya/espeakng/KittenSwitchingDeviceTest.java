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
import static org.junit.Assert.assertFalse;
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
import com.animeshahilya.espeakng.piper.VoiceKind;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Kitten voices of one language share one model file and differ only by
 * their style pack: switching the assigned voice must change the voice
 * heard, not keep speaking with the first voice's style. Skipped unless
 * two English Kitten voices are installed (see NaturalVoiceSetupDeviceTest
 * to install them); needs no network of its own.
 */
@RunWith(AndroidJUnit4.class)
public class KittenSwitchingDeviceTest {
    @org.junit.ClassRule
    public static final com.animeshahilya.espeakng.test.KeepUserSettings KEEP =
            new com.animeshahilya.espeakng.test.KeepUserSettings(
                    PiperVoiceStore.PREF_ENABLED,
                    PiperVoiceStore.PREF_VOICE_PREFIX + "eng");

    private static final String TAG = "KittenSwitching";
    private static final String TEXT = "Hello world, this is a switching test.";

    private TextToSpeech mTts;
    private File mDir;
    private SharedPreferences mPrefs;
    private List<PiperVoiceStore.Installed> mKittens;
    private final ConcurrentHashMap<String, CountDownLatch> mDone = new ConcurrentHashMap<>();

    @Before
    public void setUp() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(context);
        mDir = context.getExternalCacheDir();
        mPrefs = PreferenceManager.getDefaultSharedPreferences(
                context.createDeviceProtectedStorageContext());
        mKittens = new ArrayList<>();
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storage)) {
            if ("eng".equals(v.languageKey()) && v.config.kind == VoiceKind.KITTEN) {
                mKittens.add(v);
            }
        }
        assumeNotNull("need two installed English Kitten voices to test switching",
                mKittens.size() >= 2 ? mKittens : null);
        mPrefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true).commit();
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

    private String speakHash(String id) throws Exception {
        mTts.setLanguage(Locale.US);
        mTts.setSpeechRate(1f);
        final File out = new File(mDir, id + ".wav");
        out.delete();
        final CountDownLatch latch = new CountDownLatch(1);
        mDone.put(id, latch);
        final long chunks = PiperEngine.renderedChunks();
        assertEquals(TextToSpeech.SUCCESS, mTts.synthesizeToFile(TEXT, new Bundle(), out, id));
        assertTrue(id + " timed out", latch.await(60, TimeUnit.SECONDS));
        assertTrue(id + " did not render naturally", PiperEngine.renderedChunks() > chunks);
        final byte[] wav = Files.readAllBytes(out.toPath());
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        // Header aside (it carries no audio), the whole render must match
        // only if the same voice spoke it.
        return digest.digest(wav).length + ":" + java.util.Arrays.hashCode(wav);
    }

    @Test
    public void switchingBetweenSameModelKittenVoicesChangesTheVoice() throws Exception {
        final PiperVoiceStore.Installed first = mKittens.get(0);
        final PiperVoiceStore.Installed second = mKittens.get(1);

        // A voice's first load ever takes longer than a request waits.
        PiperEngine.get().loadNow(first.key, first.model(), first.config);
        PiperEngine.get().loadNow(second.key, second.model(), second.config);
        PiperVoiceStore.assign(mPrefs, "eng", first.key);
        final String firstHash = speakHash("kitten_first");

        PiperVoiceStore.assign(mPrefs, "eng", second.key);
        final String secondHash = speakHash("kitten_second");

        Log.i(TAG, first.key + " -> " + firstHash);
        Log.i(TAG, second.key + " -> " + secondHash);
        assertFalse("switching Kitten voices kept the first voice's audio (style pack of "
                + first.key + " reused for " + second.key + ")", firstHash.equals(secondHash));
    }
}
