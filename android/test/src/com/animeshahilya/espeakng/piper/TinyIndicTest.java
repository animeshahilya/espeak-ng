package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class TinyIndicTest {
    private static PiperVoiceConfig hindi() throws Exception {
        return PiperVoiceConfig.parse("hi_IN-tiny_voca_indic-medium", new String(Files.readAllBytes(
                Paths.get("test/resources/tiny_voca_indic_hi.onnx.json")), StandardCharsets.UTF_8));
    }

    /**
     * 200 chunks of the app's eSpeak IPA in eight languages (scratch/voice-eval
     * tinyindic_cases.py) give the ids sherpa-onnx-respin-syspin build_tinyindic.tokenize
     * gives, the tokenizer the voice was graded with.
     */
    @Test
    public void idsMatchTheGradedTokenizer() throws Exception {
        final PiperVoiceConfig c = hindi();
        assertNotNull(c.tinyIndic);
        assertTrue(c.kind == VoiceKind.TINY_INDIC && c.kind.usesEspeak());
        int n = 0;
        for (String line : Files.readAllLines(Paths.get("test/resources/tiny_indic_cases.tsv"), StandardCharsets.UTF_8)) {
            if (line.startsWith("#")) {
                continue;
            }
            final String[] f = line.split("\t");
            final String[] want = f[2].split(" ");
            final long[] expected = new long[want.length];
            for (int i = 0; i < want.length; i++) {
                expected[i] = Long.parseLong(want[i]);
            }
            assertArrayEquals(f[0] + " " + f[1], expected, TinyIndic.ids(f[1], c, null));
            n++;
        }
        assertEquals(200, n);
    }

    @Test
    public void paceSlowsOnlyAboveNormalSpeed() {
        assertEquals(0.8f, TinyIndic.pace(0.8f), 1e-6f);
        assertEquals(1f, TinyIndic.pace(1f), 1e-6f);
        assertEquals(1.5f * 0.945f, TinyIndic.pace(1.5f), 1e-6f);
        assertEquals(3f * 0.89f, TinyIndic.pace(3f), 1e-6f);
    }

    @Test
    public void nasalVowelsGeminatesAndWordStarts() throws Exception {
        final PiperVoiceConfig c = hindi();
        final List<Integer> starts = new ArrayList<>();
        // मैं ठीक हूँ, अच्छा: nasal vowels flagged, eSpeak's "tʃtʃʰ" kept as two phones, a gap between words
        final long[] ids = TinyIndic.ids("mɛ̃ ʈʰˈiːk hũ, ˈʌtʃtʃʰaː.", c, starts);
        assertEquals(4, starts.size());
        int nasal = 0;
        for (long id : ids) {
            nasal += (int) (id >>> TinyVoca.STRESS_SHIFT);
        }
        assertEquals(2, nasal);
        assertEquals(c.phonemeIdMap.get("^")[0], ids[0]);
        assertEquals(c.phonemeIdMap.get("$")[0], ids[ids.length - 1]);
        assertEquals(c.phonemeIdMap.get(".")[0], ids[ids.length - 2]);
        // no gap after the comma, as the model's own front end
        final int comma = c.phonemeIdMap.get(",")[0];
        for (int i = 0; i < ids.length - 1; i++) {
            if (ids[i] == comma) {
                assertTrue(ids[i + 1] != c.phonemeIdMap.get("<sp>")[0]);
            }
        }
    }
}
