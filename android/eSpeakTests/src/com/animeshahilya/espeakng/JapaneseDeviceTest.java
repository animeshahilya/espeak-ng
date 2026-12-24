package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.test.KeepUserSettings;
import com.animeshahilya.espeakng.test.Wav;
import com.animeshahilya.espeakng.text.KanjiReader;
import com.animeshahilya.espeakng.ui.LanguageSettings;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import org.junit.Assume;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** "Read Japanese kanji" with eSpeak's own voice (KanjiReader). Needs the network once, for the dictionary. */
@RunWith(AndroidJUnit4.class)
public class JapaneseDeviceTest {
    @ClassRule
    public static final KeepUserSettings KEEP = new KeepUserSettings(LanguageSettings.PREF_SUPPORTED_LANGUAGES);

    private Context mContext;
    private File mDictionary;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(mContext);
        final SharedPreferences prefs = EspeakApp.prefs(storage);
        prefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, false)
                .putBoolean(VoiceSettings.PREF_READ_KANJI, true).commit();
        Assume.assumeTrue("the dictionary could not be fetched", KanjiReader.fetchIfWanted(storage, prefs));
        mDictionary = KanjiReader.dictionary(storage, prefs);
    }

    @Test
    public void kanjiBecomesKana() {
        assertNotNull(mDictionary);
        final String said = KanjiReader.read(mDictionary, "設定を開きます。").text;
        for (int i = 0; i < said.length(); i++) {
            assertFalse(said, said.charAt(i) >= 0x4E00 && said.charAt(i) <= 0x9FFF);
        }
        assertEquals(null, KanjiReader.read(mDictionary, "Settings 1 2 3"));
    }

    /** Word ranges point into the caller's text, not into the longer kana, and the setting changes what is said. */
    @Test
    public void rangesStayOnTheOriginalText() throws Exception {
        final String text = "今日は天気がとても良いので、公園へ行きました。設定を開きます。";
        final List<int[]> ranges = new CopyOnWriteArrayList<>();
        final long with = render(text, new CopyOnWriteArrayList<>());
        render(text, ranges, false); // to a file, Android 17 hands the three values over in another order
        assertTrue("too few ranges: " + ranges.size(), ranges.size() >= 3);
        int last = 0;
        for (int[] r : ranges) {
            assertTrue(r[0] + ".." + r[1], r[0] >= last && r[1] > r[0] && r[1] <= text.length());
            last = r[0];
        }
        assertTrue("the last range stops early: " + last, last >= text.indexOf("設定"));
        EspeakApp.prefs(EspeakApp.requireStorageContext(mContext)).edit()
                .putBoolean(VoiceSettings.PREF_READ_KANJI, false).commit();
        assertTrue("the same with the setting off", with != render(text, new CopyOnWriteArrayList<>()));
    }

    /** Digits are read with the setting on and off. */
    @Test
    public void digitsAreRead() throws Exception {
        // Against the same words in kana: how long they take depends on the speed.
        final long words = render("いち に さん", new CopyOnWriteArrayList<>());
        final long digits = render("1 2 3", new CopyOnWriteArrayList<>());
        assertTrue(digits + " for " + words, digits > words * 0.7 && digits < words * 1.5);
        EspeakApp.prefs(EspeakApp.requireStorageContext(mContext)).edit()
                .putBoolean(VoiceSettings.PREF_READ_KANJI, false).commit();
        final long off = render("1 2 3", new CopyOnWriteArrayList<>());
        assertTrue(off + " for " + words, off > words * 0.7 && off < words * 1.5);
    }

    /** Samples of the render. */
    private long render(String text, List<int[]> ranges) throws Exception {
        return render(text, ranges, true);
    }

    private long render(String text, List<int[]> ranges, boolean toFile) throws Exception {
        final CountDownLatch init = new CountDownLatch(1);
        final TextToSpeech tts = new TextToSpeech(mContext, s -> init.countDown(), mContext.getPackageName());
        try {
            assertTrue(init.await(30, TimeUnit.SECONDS));
            assertTrue(tts.setLanguage(Locale.JAPAN) >= TextToSpeech.LANG_AVAILABLE);
            final CountDownLatch done = new CountDownLatch(1);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { done.countDown(); }
                @Override @SuppressWarnings("deprecation") public void onError(String id) { done.countDown(); }
                @Override public void onRangeStart(String id, int start, int end, int frame) {
                    ranges.add(new int[] {start, end, frame});
                }
            });
            final File out = new File(mContext.getCacheDir(), "japanese.wav");
            if (toFile) {
                tts.synthesizeToFile(text, null, out, "ja");
            } else {
                final Bundle quiet = new Bundle();
                quiet.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f);
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, quiet, "ja");
            }
            assertTrue("synthesis did not finish", done.await(60, TimeUnit.SECONDS));
            return !toFile ? 0 : Wav.sampleCount(out);
        } finally {
            tts.shutdown();
        }
    }
}
