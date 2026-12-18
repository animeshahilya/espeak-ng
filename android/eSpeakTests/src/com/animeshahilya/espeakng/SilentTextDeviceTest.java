package com.animeshahilya.espeakng;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperVoiceStore;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Text with nothing to say (a row of dots, a dash, a danda) ends as done, not
 * as an error: TalkBack counts errors and switches to another engine after a
 * few. With natural voices on (whichever is installed) and off.
 */
@RunWith(AndroidJUnit4.class)
public class SilentTextDeviceTest {
    @org.junit.ClassRule
    public static final com.animeshahilya.espeakng.test.KeepUserSettings KEEP =
            new com.animeshahilya.espeakng.test.KeepUserSettings(
                    com.animeshahilya.espeakng.ui.LanguageSettings.PREF_SUPPORTED_LANGUAGES);

    @Test
    public void punctuationAloneIsNotAnError() throws Exception {
        final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final SharedPreferences prefs = EspeakApp.prefs(EspeakApp.requireStorageContext(app));
        final StringBuilder failed = new StringBuilder();
        for (boolean natural : new boolean[] {false, true}) {
            prefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, natural).commit();
            final CountDownLatch ready = new CountDownLatch(1);
            final TextToSpeech t = new TextToSpeech(app, s -> ready.countDown(), app.getPackageName());
            try {
                assertTrue(ready.await(20, TimeUnit.SECONDS));
                for (String language : new String[] {"en", "hi"}) {
                    t.setLanguage(new Locale(language));
                    say(app, t, "hello there", 0);
                    Thread.sleep(natural ? 4000 : 0); // the voice loads
                    for (String text : new String[] {"hello there", "...", ",,", "\u2014 \u2014", "()", "? !",
                            "\u0964\u0964", "\"\"", "\u2026", "hello ... \u0928\u092e\u0938\u094d\u0924\u0947 ,"}) {
                        final String r = say(app, t, text, 1);
                        Log.i("SilentText", natural + " " + language + " [" + text + "] " + r);
                        if (!r.startsWith("done")) {
                            failed.append(natural).append(' ').append(language).append(" [").append(text)
                                    .append("] ").append(r).append('\n');
                        }
                    }
                }
            } finally {
                t.shutdown();
            }
        }
        assertEquals("", failed.toString());
    }

    private static String say(Context app, TextToSpeech t, String text, int n) throws Exception {
        final CountDownLatch end = new CountDownLatch(1);
        final String[] result = {"timeout"};
        t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String u) { }
            @Override public void onDone(String u) { result[0] = "done"; end.countDown(); }
            @Override public void onError(String u) { result[0] = "error"; end.countDown(); }
            @Override public void onError(String u, int code) { result[0] = "error " + code; end.countDown(); }
        });
        final File out = new File(app.getExternalCacheDir(), "silent.wav");
        t.synthesizeToFile(text, new Bundle(), out, "s" + n);
        end.await(20, TimeUnit.SECONDS);
        return result[0] + " " + out.length();
    }
}
