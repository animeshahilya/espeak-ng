package com.animeshahilya.espeakng;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperCatalog;
import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.piper.VoiceImport;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Imports voice archives pushed to the phone (instrumentation argument
 * "archives": comma-separated file names in the app's external files folder
 * ("a.onnx+config.json" for one voice's loose files),
 * e.g. vits-piper-en_US-amy-low.tar.bz2 from sherpa-onnx's tts-models
 * release) through {@link VoiceImport}, as Import a voice file does, then
 * speaks a sentence with each through the TTS framework. The render stays in
 * the external cache folder ("import-&lt;key&gt;.wav") for a listen. Imported
 * voices are deleted again unless "keep" is "true"; settings are restored.
 * Skipped without the argument.
 */
@RunWith(AndroidJUnit4.class)
public class VoiceImportDeviceTest {
    @org.junit.ClassRule
    public static final com.animeshahilya.espeakng.test.KeepUserSettings KEEP =
            new com.animeshahilya.espeakng.test.KeepUserSettings(
                    com.animeshahilya.espeakng.ui.LanguageSettings.PREF_SUPPORTED_LANGUAGES);

    private static final String TAG = "VoiceImportTest";

    @Test
    public void importAndSpeak() throws Exception {
        final Bundle args = InstrumentationRegistry.getArguments();
        final String archives = args.getString("archives");
        Assume.assumeTrue("no archives argument", archives != null && !archives.isEmpty());
        final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(app);
        final SharedPreferences prefs = EspeakApp.prefs(storage);
        prefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true)
                .putString("espeak_rate", "175").putString(PiperVoiceStore.PREF_SPEED, "100").commit();
        for (String entry : archives.split(",")) {
            // "a.onnx+config.json": one voice's loose files, picked together;
            // "...=fr": the language the user would choose when asked.
            final String name = entry.split("=")[0];
            final String language = entry.contains("=") ? entry.split("=")[1] : null;
            final java.util.List<Uri> uris = new java.util.ArrayList<>();
            final java.util.List<String> names = java.util.Arrays.asList(name.split("\\+"));
            for (String part : names) {
                final File file = new File(app.getExternalFilesDir(null), part);
                assertTrue(file + " missing", file.isFile());
                uris.add(Uri.fromFile(file));
            }
            final long t0 = System.nanoTime();
            final PiperVoiceStore.Installed v = VoiceImport.install(app, storage, uris, names, language).voices.get(0);
            Log.i(TAG, name + " -> " + v.key + " (" + v.config.kind + ", " + v.config.sampleRate
                    + " Hz) in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            assertTrue(new File(v.dir, PiperVoiceStore.IMPORTED_FILE).isFile());
            final String previous = PiperVoiceStore.assignedKey(prefs, v.languageKey());
            PiperVoiceStore.assign(prefs, v.languageKey(), v.key);
            try {
                long first = 0;
                for (int s = 0; s < Math.min(2, v.config.numSpeakers); s++) { // an imported file's voices are speakers
                    prefs.edit().putString(PiperVoiceStore.PREF_SPEAKER_PREFIX + v.key, Integer.toString(s)).commit();
                    final long[] r = speak(app, v);
                    assertEquals(v.key + " was read by eSpeak", 1, r[2]);
                    assertTrue(v.key + " too short: " + r[1], r[1] > r[0] * 2L);
                    assertTrue(v.key + " speaker " + s + " sounds like the first", s == 0 || r[3] != first);
                    first = r[3];
                }
            } finally {
                PiperVoiceStore.assign(prefs, v.languageKey(), previous);
                if (!"true".equals(args.getString("keep"))) {
                    assertTrue(PiperVoiceStore.delete(storage, prefs, v.key));
                }
            }
        }
    }

    /**
     * "voices" (comma-separated catalog keys): one of every engine, installed
     * where missing, spoken, and deleted again if this test installed it. Run
     * it after changing the ONNX Runtime build: a missing operator shows only here.
     */
    @Test
    public void everyKindSpeaks() throws Exception {
        final String voices = InstrumentationRegistry.getArguments().getString("voices");
        Assume.assumeTrue("no voices argument", voices != null && !voices.isEmpty());
        final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(app);
        final SharedPreferences prefs = EspeakApp.prefs(storage);
        prefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true)
                .putString("espeak_rate", "175").putString(PiperVoiceStore.PREF_SPEED, "100").commit();
        final StringBuilder failed = new StringBuilder();
        for (String key : voices.split(",")) {
            final boolean mine = PiperVoiceStore.find(storage, key) == null;
            try {
                for (PiperCatalog.CatalogVoice c : PiperCatalog.loadCatalog(storage, false)) {
                    if (mine && c.key.equals(key)) {
                        final long id = PiperDownloads.start(app, storage, c);
                        for (int i = 0; i < 180 && PiperVoiceStore.find(storage, key) == null; i++) {
                            Thread.sleep(1000);
                            if (id >= 0) {
                                PiperDownloads.complete(app, storage, id);
                            }
                            PiperVoiceStore.invalidate();
                        }
                    }
                }
                final PiperVoiceStore.Installed v = PiperVoiceStore.find(storage, key);
                assertNotNull(key + " did not install", v);
                PiperDownloads.fetchVoiceExtras(app, storage); // its companion files
                final String previous = PiperVoiceStore.assignedKey(prefs, v.languageKey());
                PiperVoiceStore.assign(prefs, v.languageKey(), key);
                try {
                    assertEquals(key + " was read by eSpeak", 1, speak(app, v)[2]);
                } finally {
                    PiperVoiceStore.assign(prefs, v.languageKey(), previous);
                }
            } catch (Throwable e) {
                Log.e(TAG, key, e);
                failed.append(key).append(": ").append(e.getMessage()).append('\n');
            } finally {
                if (mine && PiperVoiceStore.find(storage, key) != null) {
                    PiperVoiceStore.delete(storage, prefs, key);
                }
            }
        }
        assertEquals("", failed.toString());
    }

    /** With its region: plain "en" would be read by the US voice. */
    private static long[] speak(Context app, PiperVoiceStore.Installed v) throws Exception {
        final String code = v.config.languageCode;
        final String family = "no".equals(v.config.languageFamily) ? "nb" : v.config.languageFamily; // as eSpeak has it
        final Locale locale = code != null && code.contains("_")
                ? new Locale(family, code.substring(code.indexOf('_') + 1)) : new Locale(family);
        // passage.txt beside the voice files: a page to read, for the processor time a voice takes
        final File passage = new File(app.getExternalFilesDir(null), "passage.txt");
        final String text = "en".equals(v.config.languageFamily) && passage.isFile()
                ? com.animeshahilya.espeakng.util.FileUtils.readText(passage) : TEXTS.get(v.config.languageFamily);
        return speak(app, v.key, text != null ? text : TEXTS.get("en"), locale);
    }

    private static final java.util.Map<String, String> TEXTS = new java.util.HashMap<>();
    static {
        TEXTS.put("en", "The quick brown fox jumps over the lazy dog, and then it runs back home.");
        TEXTS.put("bn", "আমি বাংলায় কথা বলি। আজ আবহাওয়া খুব ভালো, তাই আমরা বাজারে যাব।");
        TEXTS.put("hi", "आज मौसम बहुत अच्छा है, इसलिए हम बाज़ार जाएँगे। रेलगाड़ी 10 बजे पहुँचेगी।");
        TEXTS.put("te", "ఈ రోజు వాతావరణం చాలా బాగుంది, అందుకే మనం మార్కెట్‌కు వెళ్దాం.");
        TEXTS.put("kn", "ಇಂದು ಹವಾಮಾನ ತುಂಬಾ ಚೆನ್ನಾಗಿದೆ, ಆದ್ದರಿಂದ ನಾವು ಮಾರುಕಟ್ಟೆಗೆ ಹೋಗುತ್ತೇವೆ.");
        TEXTS.put("ta", "இன்று வானிலை மிகவும் நன்றாக உள்ளது, அதனால் நாங்கள் சந்தைக்குப் போகிறோம்.");
        TEXTS.put("ur", "آج موسم بہت اچھا ہے، اس لیے ہم بازار جائیں گے۔");
        TEXTS.put("ar", "الطقس جميل اليوم، لذلك سنذهب إلى السوق معا.");
        TEXTS.put("ja", "今日は天気がとても良いので、3人で公園へ行きました。設定を開きます。");
        TEXTS.put("vi", "Hôm nay trời đẹp, vì vậy chúng tôi đi chợ. Lưu tệp này.");
        TEXTS.put("it", "Oggi il tempo è bello, quindi andiamo al mercato a piedi.");
        TEXTS.put("fa", "امروز هوا خوب است، پس با هم به بازار می‌رویم.");
        TEXTS.put("gu", "આજે હવામાન ખૂબ સારું છે, તેથી આપણે બજારમાં જઈશું.");
        TEXTS.put("si", "අද කාලගුණය ඉතා හොඳයි, ඒ නිසා අපි වෙළඳපොළට යමු.");
        TEXTS.put("ku", "Îro hewa pir xweş e, loma em ê biçin bazarê.");
        TEXTS.put("ckb", "ئەمڕۆ کەشوهەوا زۆر خۆشە، بۆیە دەچین بۆ بازاڕ.");
        TEXTS.put("ru", "Сегодня хорошая погода, поэтому мы пойдём на рынок пешком.");
        TEXTS.put("lt", "Šiandien geras oras, todėl mes eisime į turgų pėsčiomis.");
        TEXTS.put("fr", "Il fait beau aujourd'hui, alors nous allons au marché à pied.");
        TEXTS.put("es", "Hoy hace buen tiempo, así que iremos al mercado caminando.");
        TEXTS.put("de", "Heute ist das Wetter schön, deshalb gehen wir zu Fuß zum Markt.");
        TEXTS.put("pt", "Hoje o tempo está bom, então vamos a pé até o mercado.");
        TEXTS.put("sv", "Idag är vädret fint, så vi går till torget tillsammans.");
        TEXTS.put("no", "I dag er været fint, så vi går til torget sammen.");
        TEXTS.put("ko", "오늘은 날씨가 좋아서 우리는 시장에 갑니다.");
        TEXTS.put("da", "I dag er vejret godt, så vi går til torvet sammen.");
    }

    /** {sample rate, samples, 1 if a natural voice spoke, a hash of the audio}; the first tries wait for the voice to load. */
    private static long[] speak(Context app, String key, String text, Locale locale) throws Exception {
        final CountDownLatch ready = new CountDownLatch(1);
        final TextToSpeech t = new TextToSpeech(app, s -> ready.countDown(), app.getPackageName());
        try {
            assertTrue(ready.await(20, TimeUnit.SECONDS));
            assertTrue(t.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE);
            for (int attempt = 0; attempt < 30; attempt++) {
                final File out = new File(app.getExternalCacheDir(), "import-" + key + "-" + PiperVoiceStore.speakerId(
                        EspeakApp.prefs(EspeakApp.requireStorageContext(app)), key) + ".wav");
                final CountDownLatch done = new CountDownLatch(1);
                t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String u) { }
                    @Override public void onDone(String u) { done.countDown(); }
                    @Override public void onError(String u) { done.countDown(); }
                });
                final long chunks = PiperEngine.renderedChunks();
                final long t0 = System.nanoTime();
                final long cpu = android.os.Process.getElapsedCpuTime();
                final Bundle params = new Bundle();
                params.putBoolean(TtsService.PARAM_SHOW_PLAN, true); // records who read it
                assertEquals(TextToSpeech.SUCCESS, t.synthesizeToFile(text, params, out, "u" + attempt));
                assertTrue(done.await(120, TimeUnit.SECONDS));
                final long ms = (System.nanoTime() - t0) / 1_000_000;
                final java.util.List<TtsService.PlanPart> plan = TtsService.takeShownPlan();
                if (PiperEngine.renderedChunks() > chunks) {
                    assertNotNull(plan);
                    for (TtsService.PlanPart part : plan) {
                        assertEquals("read by another voice: " + part.text, key, part.naturalKey);
                    }
                    final int rate = com.animeshahilya.espeakng.test.Wav.sampleRate(out);
                    final long samples = com.animeshahilya.espeakng.test.Wav.sampleCount(out);
                    Log.i(TAG, String.format(Locale.ROOT, "%s: %.2f s audio in %d ms, %d ms of processor time", key,
                            samples / (double) rate, ms, android.os.Process.getElapsedCpuTime() - cpu));
                    return new long[] {rate, samples, 1, java.util.Arrays.hashCode(
                            java.nio.file.Files.readAllBytes(out.toPath()))};
                }
                Thread.sleep(2000); // eSpeak read it while the voice loads
            }
            return new long[] {0, 0, 0, 0};
        } finally {
            t.shutdown();
        }
    }
}
