package com.animeshahilya.espeakng;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assume.assumeTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.animeshahilya.espeakng.text.Tashkeel;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;

/**
 * Arabic vowel marks in the native library. Needs Barq's model:
 * adb push barq.tash /data/local/tmp/barq/ (skipped without it).
 */
@RunWith(AndroidJUnit4.class)
public class BarqDeviceTest {
    private static final File DIR = new File("/data/local/tmp/barq");

    @Test
    public void marksArabicAndMapsEveryLetterBack() {
        assumeTrue(new File(DIR, Tashkeel.MODEL_FILE).canRead());
        Tashkeel.retain(DIR);
        try {
            final String text = "\u062A\u0645 \u0641\u062A\u062D \u0627\u0644\u0625\u0639\u062F\u0627\u062F\u0627\u062A 😀 85%";
            final Tashkeel.Result r = Tashkeel.apply(DIR, text);
            assertNotNull(r);
            assertEquals("\u062A\u064E\u0645\u0651\u064E \u0641\u064E\u062A\u0652\u062D\u064F "
                    + "\u0627\u0644\u0652\u0625\u0650\u0639\u0652\u062F\u064E\u0627\u062F\u064E\u0627\u062A\u0650 😀 85%", r.text);
            final int[] from = text.codePoints().toArray();
            final int[] to = r.text.codePoints().toArray();
            for (int i = 0; i < to.length; i++) {
                if (to[i] < 0x064B || to[i] > 0x0652) {
                    assertEquals(to[i], from[r.toOriginal[i]]);
                }
            }
        } finally {
            Tashkeel.close(DIR);
        }
    }

    @Test
    public void aDamagedModelReadsUnvowelled() {
        assumeTrue("32-bit build", android.os.Process.is64Bit());
        assertEquals(0, SpeechSynthesis.openBarq("/system/etc/hosts"));
        assertEquals(0, SpeechSynthesis.openBarq("/no/such/file"));
    }
}
