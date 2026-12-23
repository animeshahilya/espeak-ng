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
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.tts.CheckVoiceData;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;

/**
 * The Japanese reader (japanese.c) on the device: an installed voice's dictionary, or
 * adb push japanese.dic /data/local/tmp/ (skipped without either).
 */
@RunWith(AndroidJUnit4.class)
public class JapaneseDeviceTest {
    @Test
    public void readsKanjiNumbersAndEnglish() {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dictionary = new File("/data/local/tmp/japanese.dic");
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(EspeakApp.requireStorageContext(context))) {
            if (new File(v.dir, PiperVoiceConfig.JAPANESE).isFile()) {
                dictionary = new File(v.dir, PiperVoiceConfig.JAPANESE);
            }
        }
        Assume.assumeTrue("no Japanese dictionary", dictionary.canRead());
        CheckVoiceData.ensureVoiceData(context);
        final SpeechSynthesis engine =
                new SpeechSynthesis(context, com.animeshahilya.espeakng.test.RecordingCallback.NOOP);
        final String[][] cases = {
            {"3本のペンと1杯のお茶", "sˈæɴboʊɴnoʊ pˈeɪɴtoʊ ˈippæinoʊ ˈoʊtɕæ"},
            {"4月1日", "ɕˈiɡætsɯᵝ tsˈɯᵝitætɕi"},
            {"設定を開く", "sˈeɪtteɪeɪoʊ hˈiɽækɯᵝ"},
        };
        for (String[] c : cases) {
            assertEquals("S\037" + "0\037" + c[0].length() + "\037" + c[1] + "\036",
                    engine.phonemizeForPiper(dictionary.getPath(), c[0]));
        }
        // English words are eSpeak's
        final String mixed = engine.phonemizeForPiper(dictionary.getPath(), "Settingsを開く");
        assertTrue(mixed, mixed.contains("sˈɛ") && mixed.endsWith("hˈiɽækɯᵝ\036"));
        assertNull(engine.phonemizeForPiper("/no/such.dic", "一"));
        assertNotNull(engine.phonemizeForPiper("en-us", "eSpeak still reads"));

        final String text = "今日は東京の天気がとても良いので、友達と一緒に公園へ散歩に行きました。";
        final long t = System.nanoTime();
        for (int i = 0; i < 200; i++) {
            engine.phonemizeForPiper(dictionary.getPath(), text);
        }
        Log.i("JapaneseTest", "a sentence takes " + (System.nanoTime() - t) / 200000 + " us");
    }
}
