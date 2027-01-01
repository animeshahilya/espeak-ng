package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import com.animeshahilya.espeakng.text.BundledData;

import org.junit.BeforeClass;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link HebrewReader} against the add-on's: hebrew_reader.txt holds texts (T), what the model said of
 * each (R: letters, consonants, vowels, stress), eSpeak's English words (E) and the sounds that come out (O).
 */
public class HebrewReaderTest {
    @BeforeClass
    public static void data() {
        BundledData.useDirectory(new File("data"));
    }

    @Test
    public void readsAsTheAddOnDoes() throws Exception {
        final Map<String, String[]> said = new HashMap<>();
        final Map<String, String> english = new HashMap<>();
        final Map<String, List<String>> texts = new java.util.LinkedHashMap<>();
        List<String> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                HebrewReaderTest.class.getResourceAsStream("/hebrew_reader.txt"), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                final String[] f = line.split("\t", -1);
                switch (f[0]) {
                    case "T" -> texts.put(f[1], out = new ArrayList<>());
                    case "R" -> said.put(f[1], f);
                    case "E" -> english.put(f[1], f[2]);
                    default -> out.add(line.substring(2));
                }
            }
        }
        final HebrewReader.Scorer scorer = ids -> {
            final String[] f = said.get(Arrays.toString(ids).replaceAll("[\\[\\],]", ""));
            assertNotNull("the model was asked something else than in the add-on: " + Arrays.toString(ids), f);
            final float[][][] scores = {new float[ids.length][25], new float[ids.length][6], new float[ids.length][2]};
            for (int i = 0; i < ids.length; i++) {
                scores[0][i][Integer.parseInt(f[2].split(" ")[i])] = 1;
                scores[1][i][Integer.parseInt(f[3].split(" ")[i])] = 1;
                scores[2][i][1] = Float.parseFloat(f[4].split(" ")[i]);
            }
            return scores;
        };
        for (Map.Entry<String, List<String>> e : texts.entrySet()) {
            final List<String> got = new ArrayList<>();
            for (PiperPhonemes.Clause c : HebrewReader.clauses(e.getKey(), scorer, (voice, word, ties) ->
                    "S" + PiperPhonemes.FIELD_SEP + "0" + PiperPhonemes.FIELD_SEP + word.length() + PiperPhonemes.FIELD_SEP
                            + english.get(word))) {
                got.add(c.start + "\t" + c.end + "\t" + (c.endsSentence ? 1 : 0) + "\t" + c.ipa);
            }
            assertEquals(e.getKey(), String.join("\n", e.getValue()), String.join("\n", got));
        }
    }
}
