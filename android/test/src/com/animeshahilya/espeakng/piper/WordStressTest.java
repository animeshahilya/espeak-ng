package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link WordStress} against the add-on's: word_stress.txt holds its settings (W), texts (T), the model's
 * scores (R) and each clause's sounds as eSpeak gives them and as they come out (O).
 */
public class WordStressTest {
    @Test
    public void stressesAsTheAddOnDoes() throws Exception {
        WordStress stress = null;
        final Map<String, float[]> said = new HashMap<>();
        final Map<String, List<String[]>> texts = new java.util.LinkedHashMap<>();
        List<String[]> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                WordStressTest.class.getResourceAsStream("/word_stress.txt"), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                final String[] f = line.split("\t", -1);
                switch (f[0]) {
                    case "W" -> stress = new WordStress(new JSONObject().put("letters", f[1]).put("vowels", f[2])
                            .put("stressed", f[3]).put("words", f[4]));
                    case "T" -> texts.put(f[1], out = new ArrayList<>());
                    case "R" -> {
                        final String[] n = f[2].split(" ");
                        final float[] scores = new float[n.length];
                        for (int i = 0; i < n.length; i++) {
                            scores[i] = Float.parseFloat(n[i]);
                        }
                        said.put(f[1], scores);
                    }
                    default -> out.add(f);
                }
            }
        }
        for (Map.Entry<String, List<String[]>> e : texts.entrySet()) {
            final List<PiperPhonemes.Clause> espeak = new ArrayList<>();
            final List<String> want = new ArrayList<>();
            for (String[] f : e.getValue()) {
                espeak.add(new PiperPhonemes.Clause(false, Integer.parseInt(f[1]), Integer.parseInt(f[2]), f[3]));
                want.add(f[4]);
            }
            final List<String> got = new ArrayList<>();
            for (PiperPhonemes.Clause c : stress.clauses(espeak, e.getKey(), ids -> {
                final float[] scores = said.get(Arrays.toString(ids).replaceAll("[\\[\\],]", ""));
                assertNotNull("the model was asked something else than in the add-on: " + Arrays.toString(ids), scores);
                return scores;
            })) {
                got.add(c.ipa);
            }
            assertEquals(e.getKey(), want, got);
        }
    }
}
