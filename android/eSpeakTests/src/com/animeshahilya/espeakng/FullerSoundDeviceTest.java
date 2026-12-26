package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.test.KeepUserSettings;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import org.junit.Assume;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * "Fuller voice sound" through the service: {@code -e locale en-US}, which reads with a natural voice. Files stay in
 * the app's external cache (fuller_on.wav, fuller_off.wav). Skipped without the argument.
 */
@RunWith(AndroidJUnit4.class)
public class FullerSoundDeviceTest {
    @ClassRule
    public static final KeepUserSettings KEEP = new KeepUserSettings(PiperVoiceStore.PREF_FULLER_SOUND,
            VoiceSettings.PREF_AUDIO_OPTIMIZER_LEVEL, PiperVoiceStore.PREF_STYLE);

    private static final String TEXT = "The settings page has three new choices, and each of them can be changed at any time.";
    private final Semaphore mDone = new Semaphore(0);
    private TextToSpeech mTts;
    private File mDir;

    private byte[] say(String name, String text) throws Exception {
        final File out = new File(mDir, name + ".wav");
        final long asked = System.nanoTime();
        assertEquals(TextToSpeech.SUCCESS, mTts.synthesizeToFile(text, new Bundle(), out, name));
        assertTrue(name, mDone.tryAcquire(60, TimeUnit.SECONDS));
        Log.i("FullerSound", name + " " + (System.nanoTime() - asked) / 1_000_000 + " ms");
        return Files.readAllBytes(out.toPath());
    }

    @Test
    public void switchChangesTheSoundAlone() throws Exception {
        final String locale = InstrumentationRegistry.getArguments().getString("locale");
        Assume.assumeTrue("no locale argument", locale != null);
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final SharedPreferences prefs = EspeakApp.prefs(EspeakApp.requireStorageContext(context));
        mDir = context.getExternalCacheDir();
        final Semaphore ready = new Semaphore(0);
        mTts = new TextToSpeech(context, s -> ready.release(), context.getPackageName());
        assertTrue(ready.tryAcquire(20, TimeUnit.SECONDS));
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { mDone.release(); }
            @Override public void onError(String id) { mDone.release(); }
        });
        try {
            assertTrue(mTts.setLanguage(Locale.forLanguageTag(locale)) >= TextToSpeech.LANG_AVAILABLE);
            final long before = PiperEngine.renderedChunks();
            for (int i = 0; i < 40 && PiperEngine.renderedChunks() == before; i++) {
                say("fuller_wake", "wake " + i);
                Thread.sleep(250);
            }
            assertTrue("no natural voice", PiperEngine.renderedChunks() > before);
            say("fuller_wake", TEXT); // from here on the phrase is remembered: the same model output each time
            prefs.edit().putBoolean(PiperVoiceStore.PREF_FULLER_SOUND, false).commit();
            final byte[] off = say("fuller_off", TEXT);
            prefs.edit().putBoolean(PiperVoiceStore.PREF_FULLER_SOUND, true).commit();
            final byte[] on = say("fuller_on", TEXT);
            assertEquals("the switch moved a trim", off.length, on.length);
            assertNotEquals(Arrays.hashCode(off), Arrays.hashCode(on));
            prefs.edit().putString(VoiceSettings.PREF_AUDIO_OPTIMIZER_LEVEL, "full").commit();
            assertTrue("eSpeak's enhancer reached a natural voice", Arrays.equals(on, say("fuller_enhancer", TEXT)));
        } finally {
            mTts.shutdown();
        }
    }
}
