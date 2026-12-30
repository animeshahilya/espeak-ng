package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Bundle;
import android.os.Debug;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.test.KeepUserSettings;
import com.animeshahilya.espeakng.test.Wav;

import org.junit.Assume;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The chosen natural voices of {@code -e locales ko-KR,zh-CN,...} as a screen reader uses them: odd texts, a page,
 * quick interruptions, a language change on every request. Skipped without the argument. Silent (files), but for
 * the interruptions. Numbers in logcat, "VoiceStress".
 */
@RunWith(AndroidJUnit4.class)
public class VoiceStressDeviceTest {
    @ClassRule
    public static final KeepUserSettings KEEP =
            new KeepUserSettings(com.animeshahilya.espeakng.ui.LanguageSettings.PREF_SUPPORTED_LANGUAGES);

    private static final String TAG = "VoiceStress";
    /** Said by any voice; a language's own lines are in OWN. */
    private static final String[] ODD = {"", " ", "...", "?!", "😀", "👍🏽 OK", "1234567890123456789", "3.14", "50%", "10:45",
            "2026-12-26", "https://example.com/a?b=1&c=2", "a_b@c.org", "\u200b\u200d", "<b>&amp;</b>", "Wi-Fi 6E", "A", "ß",
            "नमस्ते", "مرحبا", "漢字かな", "\n\n\t", "−5 °C", "€20,50", "①②③", "\uD83D", "x²+y²=z²", "((((", "-----------------"};
    private static final Map<String, String[]> OWN = new java.util.HashMap<>(Map.of(
            "ko", new String[] {"버튼", "오후 3시 45분", "2026년 12월 26일", "전화 010-1234-5678", "사과 3개", "ㅋㅋㅋ", "ㄱ", "Wi-Fi 연결됨", "大韓民國"},
            "zh", new String[] {"按钮", "下午3点45分", "2026年12月26日", "电话13812345678", "一点儿", "重新启动", "3个苹果", "Wi-Fi已连接", "鬱龘", "銀行"},
            "id", new String[] {"tombol", "pukul 15.45", "26 Desember 2026", "Rp1.500.000", "dll.", "Wi-Fi tersambung"},
            "uz", new String[] {"tugma", "soat 15:45", "26-dekabr 2026-yil", "oʻzbekcha", "o'zbekcha", "gʻalaba", "Wi-Fi ulandi", "Ўзбекча"},
            "bg", new String[] {"бутон", "15:45 часа", "26 декември 2026 г.", "20 лв.", "ъ", "Wi-Fi е свързан"},
            "de", new String[] {"Schaltfläche", "15:45 Uhr", "26. Dezember 2026", "1.500,50 €", "z. B.", "Wi-Fi verbunden", "Ü"},
            "kk", new String[] {"түйме", "сағат 15:45", "2026 жылғы 26 желтоқсан", "1500 теңге", "ң", "Wi-Fi қосылды"},
            "pt", new String[] {"botão", "15:45", "26 de dezembro de 2026", "1.500,50 €", "Wi-Fi ligado", "ã"},
            "en", new String[] {"button", "3:45 PM", "December 26, 2026", "OK"},
            "hi", new String[] {"बटन", "3:45 बजे", "26 दिसंबर 2026", "₹500", "ठीक है"}));

    static {
        OWN.putAll(Map.of(
                "or", new String[] {"ବଟନ", "ଦ୍ୱାରା", "26 ଡିସେମ୍ବର 2026", "₹500", "ଠିକ୍ ଅଛି", "୩୪୫"},
                "sa", new String[] {"पिञ्जः", "संस्कृतम्", "26 दिसम्बर 2026", "नमो नमः।", "ज्ञानम्"},
                "sd", new String[] {"بٽڻ", "سنڌي ٻولي", "26 ڊسمبر 2026", "ٺيڪ آهي", "ڳولا"},
                "mni", new String[] {"ꯃꯤꯇꯩꯂꯣꯟ", "ꯃꯅꯤꯄꯨꯔ꯫", "মৈতৈলোন", "26 2026", "ꯑ"},
                "pa", new String[] {"ਬਟਨ", "ਘਰ", "26 ਦਸੰਬਰ 2026", "₹500", "ਠੀਕ ਹੈ"},
                "gu", new String[] {"બટન", "ઘર", "26 ડિસેમ્બર 2026", "₹500", "બરાબર છે"}));
    }

    private final ConcurrentHashMap<String, CountDownLatch> mDone = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> mEnd = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> mFirst = new ConcurrentHashMap<>();
    private TextToSpeech mTts;
    private File mOut;
    private int mId;

    private void end(String id, String how) {
        mEnd.putIfAbsent(id, how);
        final CountDownLatch latch = mDone.get(id);
        if (latch != null) {
            latch.countDown();
        }
    }

    private String expect() {
        final String id = "s" + mId++;
        mDone.put(id, new CountDownLatch(1));
        return id;
    }

    /** Milliseconds to the first sound, -1 for none. */
    private long file(String text) throws Exception {
        final String id = expect();
        final long asked = android.os.SystemClock.elapsedRealtime();
        assertEquals(text, TextToSpeech.SUCCESS, mTts.synthesizeToFile(text, new Bundle(), mOut, id));
        assertTrue("never finished: " + text, mDone.get(id).await(180, TimeUnit.SECONDS));
        assertEquals(text, "done", mEnd.get(id));
        final Long first = mFirst.get(id);
        return first == null ? -1 : first - asked;
    }

    private void wake(Locale locale) throws Exception {
        assertTrue(locale + "", mTts.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE);
        final String word = own(locale)[0];
        for (int i = 0; i < 20; i++) { // eSpeak speaks until the voice is loaded
            final long before = PiperEngine.renderedChunks();
            file(word + " " + i);
            if (PiperEngine.renderedChunks() > before) {
                return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("no natural voice for " + locale);
    }

    private static String[] own(Locale locale) {
        return OWN.getOrDefault(locale.getLanguage(), new String[] {"OK"});
    }

    private static long pssMb() {
        final Debug.MemoryInfo m = new Debug.MemoryInfo();
        Debug.getMemoryInfo(m);
        return m.getTotalPss() / 1024;
    }

    @Test
    public void asAScreenReaderUsesThem() throws Exception {
        final Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("no locales argument", args.containsKey("locales"));
        final List<Locale> locales = new ArrayList<>();
        for (String tag : args.getString("locales").split(",")) {
            locales.add(Locale.forLanguageTag(tag));
        }
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mOut = new File(context.getExternalCacheDir(), "stress.wav");
        final CountDownLatch ready = new CountDownLatch(1);
        mTts = new TextToSpeech(context, s -> ready.countDown(), context.getPackageName());
        assertTrue(ready.await(20, TimeUnit.SECONDS));
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onAudioAvailable(String id, byte[] audio) {
                mFirst.putIfAbsent(id, android.os.SystemClock.elapsedRealtime());
            }
            @Override public void onDone(String id) { end(id, "done"); }
            @Override public void onError(String id) { end(id, "error"); }
            @Override public void onStop(String id, boolean interrupted) { end(id, "stopped"); }
        });
        try {
            for (Locale locale : locales) {
                final long asked = android.os.SystemClock.elapsedRealtime();
                wake(locale);
                final long woke = android.os.SystemClock.elapsedRealtime() - asked;
                for (float rate : new float[] {0.5f, 1f, 3f}) {
                    mTts.setSpeechRate(rate);
                    for (String text : ODD) {
                        file(text);
                    }
                }
                final StringBuilder silent = new StringBuilder();
                mTts.setSpeechRate(1f);
                final StringBuilder page = new StringBuilder();
                for (String text : own(locale)) {
                    file(text);
                    if (Wav.stats(mOut)[2] < 1000) {
                        silent.append(text).append(' ');
                    }
                    page.append(text).append(", ");
                }
                assertEquals("silent: " + silent, 0, silent.length());
                while (page.length() < 3000) { // no sentence end anywhere
                    page.append(page, 0, Math.min(page.length(), 500));
                }
                final long began = android.os.SystemClock.elapsedRealtime();
                final long first = file(page.toString());
                final long took = android.os.SystemClock.elapsedRealtime() - began;
                final long[] wav = Wav.stats(mOut);
                Log.i(TAG, locale + " natural after " + woke + " ms; " + page.length() + " characters without a full stop: first sound "
                        + first + " ms, " + wav[1] / wav[0] + " s of speech in " + took / 1000 + " s, " + pssMb() + " MB");
            }
            final long before = pssMb();
            long worst = 0;
            long sum = 0;
            for (int i = 0; i < 100; i++) { // another language on every request
                final Locale locale = locales.get(i % locales.size());
                mTts.setLanguage(locale);
                final String[] own = own(locale);
                final long ms = file(own[i / locales.size() % own.length] + " " + i);
                worst = Math.max(worst, ms);
                sum += ms;
            }
            Log.i(TAG, "changing language 100 times: first sound " + sum / 100 + " ms on average, " + worst + " at most; memory "
                    + before + " -> " + pssMb() + " MB");
            for (int i = 0; i < 100; i++) { // quick swipes: each cuts the last one off
                final Locale locale = locales.get(i / 10 % locales.size());
                mTts.setLanguage(locale);
                final String[] own = own(locale);
                mTts.speak(own[i % own.length] + ", " + own[0], TextToSpeech.QUEUE_FLUSH, null, "swipe" + i);
                Thread.sleep(i % 7 * 15L);
            }
            final String last = expect();
            mTts.speak(own(locales.get(0))[0], TextToSpeech.QUEUE_FLUSH, null, last);
            assertTrue("silent after quick swipes", mDone.get(last).await(10, TimeUnit.SECONDS));
            assertEquals("done", mEnd.get(last));
            Log.i(TAG, "after 100 quick swipes " + pssMb() + " MB");
        } finally {
            mTts.shutdown();
            mOut.delete();
        }
    }
}
