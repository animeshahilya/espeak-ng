package com.animeshahilya.espeakng;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperCatalog;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;

import java.io.File;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

/**
 * Not a check: prepares a test phone for the natural-voice device tests.
 * Installs the voices named in the instrumentation argument "voices"
 * (comma-separated catalog keys) through the app's own download path and
 * chooses each for its language. Run it on its own, e.g.
 * {@code am instrument -w -e class ...NaturalVoiceSetupDeviceTest -e voices en_US-amy-medium ...};
 * skipped without the argument, so the full suite never changes a phone.
 * "remove" (comma-separated keys) deletes voices again, as Downloaded voices does.
 */
@RunWith(AndroidJUnit4.class)
public class NaturalVoiceSetupDeviceTest {
    @Test
    public void remove() {
        final String voices = InstrumentationRegistry.getArguments().getString("remove");
        Assume.assumeTrue("no remove argument", voices != null && !voices.isEmpty());
        final Context storage = EspeakApp.requireStorageContext(
                InstrumentationRegistry.getInstrumentation().getTargetContext());
        final SharedPreferences prefs = EspeakApp.prefs(storage);
        for (String key : voices.split(",")) {
            assertTrue(key + " not deleted", PiperVoiceStore.delete(storage, prefs, key));
        }
    }

    @Test
    public void installAndChoose() throws Exception {
        final Bundle args = InstrumentationRegistry.getArguments();
        final String voices = args.getString("voices");
        Assume.assumeTrue("no voices argument", voices != null && !voices.isEmpty());
        final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Context storage = EspeakApp.requireStorageContext(app);
        final SharedPreferences prefs = EspeakApp.prefs(storage);
        prefs.edit().putBoolean(PiperVoiceStore.PREF_ENABLED, true).commit();
        for (String key : voices.split(",")) {
            PiperCatalog.CatalogVoice voice = null;
            for (PiperCatalog.CatalogVoice v : PiperCatalog.loadCatalog(storage, false)) {
                if (v.key.equals(key)) {
                    voice = v;
                }
            }
            assertNotNull(key + " not in the catalog", voice);
            final String staged = args.getString("staged");
            if (staged != null && PiperVoiceStore.find(storage, key) == null) {
                // The files a release will hold, before it is published: adb push them to this folder.
                final File dir = new File(PiperVoiceStore.voicesDir(storage), key);
                assertTrue(dir.mkdirs());
                final File model = new File(staged, voice.modelPath.substring(voice.modelPath.lastIndexOf('/') + 1));
                java.nio.file.Files.copy(model.toPath(), new File(dir, PiperVoiceStore.MODEL_FILE).toPath());
                java.nio.file.Files.copy(new File(staged, key + ".onnx.json").toPath(),
                        new File(dir, PiperVoiceStore.CONFIG_FILE).toPath());
                for (java.util.Map.Entry<String, String[]> e : voice.extraFiles.entrySet()) {
                    final String name = e.getKey().substring(e.getKey().lastIndexOf('/') + 1);
                    final File shared = new File(PiperVoiceStore.sharedDir(storage),
                            e.getValue()[1] + name.substring(name.lastIndexOf('.')));
                    shared.getParentFile().mkdirs();
                    java.nio.file.Files.copy(new File(staged, name).toPath(), shared.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                PiperVoiceStore.invalidate();
            }
            if (PiperVoiceStore.find(storage, key) == null) {
                final long id = PiperDownloads.start(app, storage, voice);
                for (int i = 0; i < 600 && PiperVoiceStore.find(storage, key) == null; i++) {
                    Thread.sleep(1000);
                    if (id >= 0) {
                        PiperDownloads.complete(app, storage, id);
                    }
                    PiperVoiceStore.invalidate();
                }
            }
            assertNotNull(key + " did not install", PiperVoiceStore.find(storage, key));
            PiperVoiceStore.assign(prefs, voice.languageKey(), key);
        }
        // Companion files (Pocket's decoder and voice state, Kitten's style)
        // arrive after the install: without them the voice loads as eSpeak.
        PiperDownloads.fetchVoiceExtras(app, storage);
        // assign() applies asynchronously; the process ends with the test, so flush.
        prefs.edit().commit();
    }
}
