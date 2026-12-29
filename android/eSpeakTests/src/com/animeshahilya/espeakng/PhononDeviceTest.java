package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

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
import com.animeshahilya.espeakng.piper.VoiceKind;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Phonon's native engine through the TTS API, silently (to files). Skipped unless two Phonon
 * voices are installed (NaturalVoiceSetupDeviceTest installs them), or run on the installed
 * voices of "-e voices KEY,KEY" (a Pocket voice's engine is the same). Times go to logcat ("Phonon").
 * With "-e items FILE" (lines of kind, tab, text) every text is kept as external files
 * phonon/NAME/NN.wav, for the clarity judge.
 */
@RunWith(AndroidJUnit4.class)
public class PhononDeviceTest {
    @ClassRule
    public static final com.animeshahilya.espeakng.test.KeepUserSettings KEEP =
            new com.animeshahilya.espeakng.test.KeepUserSettings();

    private static final String TAG = "Phonon";
    private TextToSpeech mTts;
    private File mDir;
    private SharedPreferences mPrefs;
    private final List<PiperVoiceStore.Installed> mVoices = new ArrayList<>();
    private final Map<String, CountDownLatch> mEnded = new ConcurrentHashMap<>();
    private final Map<String, Long> mFirst = new ConcurrentHashMap<>();
    private final Map<String, String> mOutcome = new ConcurrentHashMap<>();
    private int mNext;

    @Before
    public void setUp() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(context);
        mPrefs = EspeakApp.prefs(storage);
        mDir = context.getExternalFilesDir("phonon");
        final String asked = InstrumentationRegistry.getArguments().getString("voices");
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storage)) {
            if (asked != null ? Arrays.asList(asked.split(",")).contains(v.key) : v.config.kind == VoiceKind.PHONON) {
                mVoices.add(v);
            }
        }
        assumeTrue("needs two installed Phonon voices", mVoices.size() >= (asked != null ? 1 : 2));
        mPrefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true).commit();
        final CountDownLatch ready = new CountDownLatch(1);
        mTts = new TextToSpeech(context, s -> ready.countDown(), context.getPackageName());
        assertTrue(ready.await(20, TimeUnit.SECONDS));
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { end(id, "done"); }
            @Override public void onError(String id) { end(id, "error"); }
            @Override public void onStop(String id, boolean interrupted) { end(id, "stopped"); }
            @Override public void onAudioAvailable(String id, byte[] audio) {
                mFirst.putIfAbsent(id, System.nanoTime());
            }
        });
        mTts.setLanguage(Locale.US);
        use(mVoices.get(0));
    }

    @After
    public void tearDown() {
        if (mTts != null) {
            mTts.shutdown();
        }
    }

    private void end(String id, String how) {
        mOutcome.put(id, how);
        mEnded.get(id).countDown();
    }

    private void use(PiperVoiceStore.Installed v) throws Exception {
        PiperEngine.get().loadNow(v.key, v.model(), v.config);
        PiperVoiceStore.assign(mPrefs, "eng", v.key);
        mPrefs.edit().commit();
    }

    private String begin(String text, File out) {
        final String id = "p" + mNext++;
        mEnded.put(id, new CountDownLatch(1));
        assertEquals(TextToSpeech.SUCCESS, mTts.synthesizeToFile(text, new Bundle(), out, id));
        return id;
    }

    /** Says {@code text} to a file; {milliseconds to the first audio, to the end}. */
    private long[] say(String text, File out) throws Exception {
        final long chunks = PiperEngine.renderedChunks();
        final long t0 = System.nanoTime();
        final String id = begin(text, out);
        assertTrue(text + ": timed out", mEnded.get(id).await(60, TimeUnit.SECONDS));
        final long end = System.nanoTime();
        assertEquals(text, "done", mOutcome.get(id));
        assertTrue(text + ": eSpeak spoke", PiperEngine.renderedChunks() > chunks);
        return new long[] {(mFirst.get(id) - t0) / 1_000_000, (end - t0) / 1_000_000};
    }

    private File temp() {
        return new File(mDir, "temp.wav");
    }

    @Test
    public void eachVoiceSpeaksWithItsOwn() throws Exception {
        final List<Integer> heard = new ArrayList<>();
        for (int round = 0; round < 2; round++) {
            for (PiperVoiceStore.Installed v : mVoices) {
                use(v);
                say("Hello world, this is a switching test number " + round + ".", temp());
                heard.add(Arrays.hashCode(Files.readAllBytes(temp().toPath())));
            }
        }
        for (int i = 1; i < heard.size(); i++) {
            assertNotEquals(heard.get(i - 1), heard.get(i));
        }
    }

    @Test
    public void times() throws Exception {
        final String[][] texts = {
                {"word", "Settings", "Messages", "Camera", "Battery", "Navigate"},
                {"sentence", "The next train leaves in ten minutes.", "Your parcel has arrived at the front desk.",
                        "Double tap to open the first message.", "She closed the old wooden gate behind her.",
                        "Rain is expected later this evening."},
                {"paragraph", "The station has four entrances, and each of them leads to a different street in the "
                        + "old town. Most visitors take the northern one, because it is closest to the market. "
                        + "In the evening the doors close early, so plan your way back before nine."}};
        for (float rate : new float[] {1f, 3f}) {
            mTts.setSpeechRate(rate);
            for (String[] group : texts) {
                final List<Long> first = new ArrayList<>();
                final List<Long> speed = new ArrayList<>();
                for (int i = 1; i < group.length; i++) {
                    // Said once each: the phrase cache would answer a second time.
                    final long[] t = say(rate == 1f ? group[i] : "Then " + group[i], temp());
                    first.add(t[0]);
                    speed.add((temp().length() / 48) * 10 / Math.max(1, t[1]));
                }
                Log.i(TAG, "rate " + rate + " " + group[0] + " first ms " + first + ", ten times real time " + speed);
            }
        }
    }

    @Test
    public void stopsAndGoesOn() throws Exception {
        final String text = "The station has four entrances, and each of them leads to a different street in the old "
                + "town, where the market is held on every second Saturday of the month until late, number ";
        final List<Long> next = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            final String id = begin(text + i + ".", temp());
            Thread.sleep(20 + 15L * i);
            mTts.stop();
            next.add(say("Item " + i + " chosen", new File(mDir, "next.wav"))[0]);
            assertTrue(mEnded.get(id).await(10, TimeUnit.SECONDS));
        }
        Log.i(TAG, "first audio after a stop, ms " + next);
    }

    @Test
    public void saysWhateverComes() throws Exception {
        final StringBuilder book = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            book.append("Chapter ").append(i).append(" began quietly, and nobody noticed; the clock had stopped. ");
        }
        for (String text : new String[] {"Hi", "Great \uD83D\uDE00\uD83D\uDC4D\uD83C\uDFFD job!", "naïve café, Łódź – 50% off…",
                "\u0928\u092E\u0938\u094D\u0924\u0947 means hello", "\u4F60\u597D ok", "a\u200Db\uFE0F c\u0301", "$5.50 at 10:45 on 12/29/2026",
                "https://example.com/a_b?c=1&d=2", "x".repeat(400), "\uD83D ok", book.toString()}) {
            say(text, temp());
        }
    }

    @Test
    public void recordItems() throws Exception {
        final String items = InstrumentationRegistry.getArguments().getString("items");
        assumeTrue("no items argument", items != null);
        final List<String> lines = Files.readAllLines(new File(items).toPath());
        for (PiperVoiceStore.Installed v : mVoices) {
            use(v);
            final File dir = new File(mDir, v.key);
            assertTrue(dir.isDirectory() || dir.mkdirs());
            for (int i = 0; i < lines.size(); i++) {
                say(lines.get(i).split("\t", 2)[1], new File(dir, String.format(Locale.ROOT, "%02d.wav", i)));
            }
        }
    }
}
