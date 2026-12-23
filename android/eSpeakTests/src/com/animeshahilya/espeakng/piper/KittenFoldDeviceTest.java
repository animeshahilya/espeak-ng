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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;

/**
 * Kitten's weights must really be folded on the device: ONNX Runtime ignores the request, without
 * an error, for a model in its own format, and speech then starts at half the speed (2.17, 2.18).
 * Works on a copy of an installed Kitten voice; skipped without one.
 */
@RunWith(AndroidJUnit4.class)
public class KittenFoldDeviceTest {
    @Test
    public void theCopyOnDiskCanBeFolded() throws Exception {
        final File files = com.animeshahilya.espeakng.EspeakApp.requireStorageContext(
                InstrumentationRegistry.getInstrumentation().getTargetContext()).getFilesDir();
        final File voice = kitten(files);
        Assume.assumeTrue("no Kitten voice installed", voice != null);
        final File dir = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir(), "kitten-fold");
        dir.mkdirs();
        try {
            final File copy = new File(dir, ModelFiles.isOrtFormat(voice) ? "copy.ort" : "copy.onnx"); // ORT reads by name
            final File slow = new File(dir, "slow.ort");
            Files.copy(voice.getCanonicalFile().toPath(), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // What 2.17 and 2.18 left on phones, whichever kind this phone has now.
            assertTrue(ModelFiles.saveOptimized(copy, slow, 4, false));
            assertTrue(ModelFiles.isOrtFormat(slow));
            final long before = slow.length();
            final long t = System.nanoTime();
            ModelFiles.makeFoldable(slow, 4);
            assertFalse("still in ORT format: nothing would be folded", ModelFiles.isOrtFormat(slow));
            Log.i("KittenFold", "converted in " + (System.nanoTime() - t) / 1000000 + " ms, " + before + " -> " + slow.length());
            assertTrue("weights were saved unpacked", slow.length() < before * 3 / 2);
            try (ai.onnxruntime.OrtSession s = PiperModel.open(slow, null, 4, true)) {
                assertFalse(s.getInputNames().isEmpty());
            }
        } finally {
            final File[] made = dir.listFiles();
            if (made != null) {
                for (File f : made) {
                    f.delete();
                }
            }
            dir.delete();
        }
    }

    /** The optimized copy of any installed Kitten voice, or null. */
    private static File kitten(File dir) {
        final File[] all = dir.listFiles();
        if (all == null) {
            return null;
        }
        for (File f : all) {
            final File found = f.isDirectory() ? kitten(f)
                    : f.getName().endsWith(PiperModel.OPTIMIZED_SUFFIX) && dir.getName().contains("kitten") ? f : null;
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
