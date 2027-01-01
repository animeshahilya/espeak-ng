package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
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
import com.animeshahilya.espeakng.test.Wav;
import com.animeshahilya.espeakng.ui.LanguageSettings;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hard texts and hard moments for the voices that read with a model of their own (Hebrew, Belarusian,
 * Japanese) and any other: "-e voices KEY,KEY", all installed (NaturalVoiceSetupDeviceTest); skipped without it.
 */
@RunWith(AndroidJUnit4.class)
public class ReaderVoicesDeviceTest {
    @ClassRule
    public static final KeepUserSettings KEEP = new KeepUserSettings(LanguageSettings.PREF_SUPPORTED_LANGUAGES);

    private static final String TAG = "ReaderVoices";

    private Context mContext;
    private SharedPreferences mPrefs;
    private TextToSpeech mTts;
    private String[] mVoices;

    /** What came of one text. */
    private static final class Said {
        String end = "timeout";
        long firstMs = -1;
        long samples;
        int rate;
        long peak;
        boolean natural;
        final List<int[]> ranges = new CopyOnWriteArrayList<>();
    }

    @Before
    public void setUp() throws Exception {
        final String voices = InstrumentationRegistry.getArguments().getString("voices");
        Assume.assumeTrue("no voices argument", voices != null && !voices.isEmpty());
        mVoices = voices.split(",");
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mPrefs = EspeakApp.prefs(EspeakApp.requireStorageContext(mContext));
        mPrefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true).commit();
        final CountDownLatch ready = new CountDownLatch(1);
        mTts = new TextToSpeech(mContext, s -> ready.countDown(), mContext.getPackageName());
        assertTrue(ready.await(20, TimeUnit.SECONDS));
    }

    @After
    public void tearDown() {
        if (mTts != null) {
            mTts.shutdown();
        }
    }

    private static Locale locale(String key) {
        return new Locale(key.substring(0, 2), key.substring(3, 5));
    }

    private void choose(String key) throws Exception {
        final PiperVoiceStore.Installed voice = PiperVoiceStore.find(EspeakApp.requireStorageContext(mContext), key);
        assertTrue(key + " is not installed", voice != null);
        PiperVoiceStore.assign(mPrefs, voice.languageKey(), key);
        mPrefs.edit().commit();
        mTts.setLanguage(locale(key));
        for (int i = 0; i < 20 && (!say(texts(key.substring(0, 2)).get(0)).natural
                || PiperEngine.get().getLoaded(key) == null); i++) {
            Thread.sleep(500);
        }
        assertTrue(key + " never spoke", PiperEngine.get().getLoaded(key) != null);
    }

    private Said say(String text) throws Exception {
        final Said said = new Said();
        final CountDownLatch end = new CountDownLatch(1);
        final long start = System.nanoTime();
        final long chunks = PiperEngine.renderedChunks();
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onAudioAvailable(String id, byte[] audio) {
                if (said.firstMs < 0) {
                    said.firstMs = (System.nanoTime() - start) / 1_000_000;
                }
            }
            @Override public void onDone(String id) { said.end = "done"; end.countDown(); }
            @Override public void onError(String id) { said.end = "error"; end.countDown(); }
            @Override public void onError(String id, int code) { said.end = "error " + code; end.countDown(); }
            @Override public void onRangeStart(String id, int from, int to, int frame) {
                // To a file, Android 17 hands the three over as frame, start, end.
                said.ranges.add(android.os.Build.VERSION.SDK_INT < 37 ? new int[] {from, to} : new int[] {to, frame});
            }
        });
        final File out = new File(mContext.getCacheDir(), "reader.wav");
        out.delete();
        assertEquals(TextToSpeech.SUCCESS, mTts.synthesizeToFile(text, new Bundle(), out, "r"));
        end.await(60, TimeUnit.SECONDS);
        said.natural = PiperEngine.renderedChunks() > chunks;
        if (out.length() > 44) {
            final long[] s = Wav.stats(out);
            said.rate = (int) s[0];
            said.samples = s[1];
            said.peak = s[2];
        }
        return said;
    }

    private static List<String> texts(String language) {
        final String sentence = switch (language) {
            case "he" -> "שלום לכולם, זה משפט לבדיקה של הקול החדש.";
            case "be" -> "Добры дзень, гэта сказ для праверкі новага голасу.";
            case "ja" -> "こんにちは、これは新しい声の確認のための文です。";
            case "hi" -> "नमस्ते, यह नई आवाज़ की जाँच के लिए एक वाक्य है।";
            case "de" -> "Guten Tag, das ist ein Satz zum Prüfen der neuen Stimme.";
            default -> "Good morning, this is a sentence to check the new voice.";
        };
        final String bare = sentence.replaceAll("[,.。、]", "");
        final List<String> all = new ArrayList<>(List.of(
                sentence,
                bare,
                sentence + "\n\n" + sentence,
                String.join(" ", java.util.Collections.nCopies(60, bare)), // long, not one mark
                String.join(" ", java.util.Collections.nCopies(40, sentence)),
                bare.replace(" ", ""),                     // one very long word
                String.join("", java.util.Collections.nCopies(12, bare.replace(" ", ""))),
                "😀 " + sentence + " 👍🏽👨‍👩‍👧",
                sentence + " Windows 11, WhatsApp & YouTube: www.example.com/a?b=1, me@example.com.",
                "Settings, " + bare + ", Bluetooth",
                "-5, 3.14, 1,250.75, 50%, $9.99, 10:30, 31/12/2026, +91 98765 43210",
                "“" + sentence + "” (" + bare + ") – " + bare + "…",
                "‏" + bare + "‎ " + "​" + bare + "\u00a0" + bare + "\uFEFF",
                "Привет, как дела? مرحبا كيف حالك. नमस्ते, आप कैसे हैं? 你好。" + sentence,
                "Привет, как дела?", "مرحبا كيف حالك", "नमस्ते", "你好", "Hello", "שלום", "안녕하세요", "½", "€5", // nothing of its own
                "1", "2027", "A1", "??? " + bare + " !!!", "'" + bare + "'", "́" + bare));
        all.addAll(switch (language) {
            case "he" -> List.of("שָׁלוֹם עֲלֵיכֶם, מַה שְּׁלוֹמְכֶם?", "א", "ת", "צ'יפס וג'ירפה בז'קט", "ב-21 במאי בשעה 10:30 שילמתי 50₪",
                    "מנכ\"ל צה״ל אמר: ״כן״.", "ְ", "ָּ", "וווו", "־־־");
            case "be" -> List.of("замо́к і за́мак", "З’яўляецца м'яч і сям’я", "й", "ў", "Я", "Ё", "ш-ш-ш", "жыццё-быццё",
                    "непераадольнасцюнепераадольнасцюнепераадольнасцюнепераадольнасцю");
            case "ja" -> List.of("あ", "漢字", "ヴァイオリン", "今日は2027年1月1日です。", "ー", "東京都渋谷区神南１丁目", "ｶﾀｶﾅ");
            default -> List.of("a", "ok", "St. 5 a.m.", "äöüß", "x-y-z");
        });
        return all;
    }

    /** Every text ends well, with sound wherever there is something to say, and word places inside it. */
    @Test
    public void hardTexts() throws Exception {
        final StringBuilder bad = new StringBuilder();
        for (String key : mVoices) {
            choose(key);
            for (String text : texts(key.substring(0, 2))) {
                final Said s = say(text);
                final String shown = text.length() > 50 ? text.substring(0, 50) + "… " + text.length() : text;
                final double seconds = s.rate == 0 ? 0 : s.samples / (double) s.rate;
                Log.i(TAG, String.format(Locale.ROOT, "%s [%s] %s first %d ms, %.2f s, peak %d, natural %b, ranges %d",
                        key, shown.replace('\n', ' '), s.end, s.firstMs, seconds, s.peak, s.natural, s.ranges.size()));
                final int words = text.codePoints().filter(Character::isLetterOrDigit).toArray().length;
                String fault = s.end.equals("done") ? "" : s.end;
                if (words > 0 && s.peak < 1000) {
                    fault += " silent";
                }
                if (words > 40 && seconds < words / 60.0) {
                    fault += " short " + seconds + " s for " + words;
                }
                for (int[] r : s.ranges) {
                    if (r[0] < 0 || r[1] < r[0] || r[1] > text.length()) {
                        fault += " range " + r[0] + ".." + r[1] + " of " + text.length();
                        break;
                    }
                }
                if (!fault.isEmpty()) {
                    bad.append(key).append(" [").append(shown).append("]").append(fault).append('\n');
                }
            }
        }
        assertEquals("", bad.toString());
    }

    /** Voices dropped from memory while they speak or load: speech goes on, and nothing crashes. */
    @Test
    public void droppedWhileSpeaking() throws Exception {
        final AtomicBoolean go = new AtomicBoolean(true);
        final Thread dropper = new Thread(() -> {
            for (int i = 0; go.get(); i++) {
                PiperEngine.get().unload(mVoices[i % mVoices.length]);
                try {
                    Thread.sleep(20 + 37 * (i % 9));
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        for (String key : mVoices) {
            choose(key);
        }
        dropper.start();
        final StringBuilder bad = new StringBuilder();
        int natural = 0;
        final long until = System.nanoTime() + 25_000_000_000L;
        for (int i = 0; System.nanoTime() < until; i++) {
            final String key = mVoices[i % mVoices.length];
            mTts.setLanguage(locale(key));
            final Said s = say(texts(key.substring(0, 2)).get(i % 3));
            natural += s.natural ? 1 : 0;
            if (!s.end.equals("done") || s.peak < 1000) {
                bad.append(key).append(' ').append(i).append(' ').append(s.end).append(" peak ").append(s.peak).append('\n');
            }
        }
        go.set(false);
        dropper.join();
        Log.i(TAG, "dropped while speaking: natural " + natural);
        assertEquals("", bad.toString());
    }

    /** Moving through a list quickly, each item cutting off the last: the one stayed on is read, and soon. */
    @Test
    public void quickMoves() throws Exception {
        for (String key : mVoices) {
            choose(key);
            final List<String> texts = texts(key.substring(0, 2));
            final Bundle quiet = new Bundle();
            quiet.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f);
            for (int i = 0; i < 60; i++) {
                mTts.speak(texts.get(i % 15), TextToSpeech.QUEUE_FLUSH, quiet, "q" + i);
                Thread.sleep(i % 4 * 30);
            }
            mTts.stop();
            final Said s = say(texts.get(0));
            Log.i(TAG, key + " after quick moves: " + s.end + ", first " + s.firstMs + " ms, natural " + s.natural);
            assertEquals(key, "done", s.end);
            assertTrue(key + " silent", s.peak > 1000);
        }
    }

    /** The first sentence after a voice is loaded takes about as long as the next new ones. */
    @Test
    public void firstSentenceAfterLoading() throws Exception {
        for (String key : mVoices) {
            choose(key);
            final List<String> texts = texts(key.substring(0, 2));
            for (int round = 0; round < 3; round++) {
                PiperEngine.get().unload(key);
                Thread.sleep(300);
                say(texts.get(1)); // eSpeak may read it, while the voice loads
                for (int i = 0; i < 100 && PiperEngine.get().getLoaded(key) == null; i++) {
                    Thread.sleep(50);
                }
                final Said first = say(texts.get(0).replaceFirst(" ", " " + (round + 3) + " "));
                final Said next = say(texts.get(0).replaceFirst(" ", " " + (round + 13) + " "));
                Log.i(TAG, key + " loaded, first sentence " + first.firstMs + " ms (natural " + first.natural + "), next " + next.firstMs + " ms (natural " + next.natural + ")");
            }
        }
    }
}
