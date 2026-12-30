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

package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A new voice is announced before its companion files are there: asked for then, it is left alone
 * until they are, where it used to fail and send a problem report (fork issue 6). Works on a copy of
 * an installed Kitten voice; skipped without one.
 */
@RunWith(AndroidJUnit4.class)
public class CompanionFilesDeviceTest {
    @Test
    public void aVoiceLoadsOnceItsFilesAreThere() throws Exception {
        final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PiperVoiceStore.Installed voice = null;
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(com.animeshahilya.espeakng.EspeakApp.requireStorageContext(app))) {
            if (v.config.kind == VoiceKind.KITTEN) {
                voice = v;
            }
        }
        Assume.assumeTrue("no Kitten voice installed", voice != null);
        final File dir = new File(app.getCacheDir(), "companions");
        assertTrue(dir.mkdirs());
        final PiperEngine engine = new PiperEngine();
        final AtomicInteger failed = new AtomicInteger();
        engine.setListener(new PiperEngine.Listener() {
            @Override
            public void onLoaded(String key, long millis) {
            }

            @Override
            public void onLoadFailed(String key, Throwable error) {
                failed.incrementAndGet();
            }

            @Override
            public void onMissingPhonemes(String key, List<String> phonemes) {
            }
        });
        try {
            for (File f : voice.dir.listFiles()) {
                if (!f.getName().equals(Kitten.STYLE)) {
                    Files.copy(f.getCanonicalFile().toPath(), new File(dir, f.getName()).toPath());
                }
            }
            final File model = new File(dir, PiperVoiceStore.MODEL_FILE);
            engine.preload(voice.key, model, voice.config);
            assertNull(engine.awaitLoaded(voice.key, 5000, null));
            assertEquals(0, failed.get());
            Files.copy(new File(voice.dir, Kitten.STYLE).getCanonicalFile().toPath(), new File(dir, Kitten.STYLE).toPath());
            engine.preload(voice.key, model, voice.config);
            assertNotNull(engine.awaitLoaded(voice.key, 20000, null));
            assertEquals(0, failed.get());
        } finally {
            engine.unload(voice.key);
            for (File f : dir.listFiles()) {
                f.delete();
            }
            dir.delete();
        }
    }
}
