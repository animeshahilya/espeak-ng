package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.Test;

/**
 * KittenTTS 2 Nano ids from eSpeak IPA. Expected ids come from the PC adapter
 * the voices were graded with (scratch/voice-eval grade_kitten2.py: CER
 * 3.5-5.7% on Hindi); the config is the hosted one (sherpa-onnx-respin-syspin
 * build_kitten.py, kitten-v1).
 */
public class KittenTest {
    private static PiperVoiceConfig config() throws Exception {
        return PiperVoiceConfig.parse("hi_IN-kitten_arjun-medium", new String(Files.readAllBytes(
                Paths.get("test", "resources", "kitten_arjun.onnx.json")), StandardCharsets.UTF_8));
    }

    @Test
    public void configReadsAsAnEspeakVoiceWithAStylePack() throws Exception {
        final PiperVoiceConfig c = config();
        assertTrue(c.kind == VoiceKind.KITTEN);
        assertTrue(c.kind.usesEspeak());
        assertTrue(c.hasCompanions());
        assertFalse(c.kind.readsText());
        assertTrue(c.isSupported());
        assertEquals("hi", c.espeakVoice);
        assertEquals(24000, c.sampleRate);
        assertEquals(600, c.hopLength);
        assertEquals(new HashSet<>(Arrays.asList(Kitten.STYLE)), c.companionFiles.keySet());
        assertTrue(c.companionFiles.get(Kitten.STYLE)[0].startsWith(PiperCatalog.KITTEN_RELEASE_PREFIX));
        assertEquals(1.25f, c.kind.maxSpeed, 0f);
        assertTrue(ModelInputs.KITTEN.matches(new HashSet<>(Arrays.asList("input_ids", "style", "speed"))));
        assertFalse(ModelInputs.KITTEN.matches(new HashSet<>(Arrays.asList("input", "input_lengths", "scales"))));
    }

    /** A new voice is announced before its style pack is downloaded: it must not load until then. */
    @Test
    public void aVoiceWaitsForItsStylePack() throws Exception {
        final java.nio.file.Path dir = Files.createTempDirectory("kitten");
        try {
            assertFalse(config().companionsIn(dir.toFile()));
            Files.createFile(dir.resolve(Kitten.STYLE));
            assertTrue(config().companionsIn(dir.toFile()));
        } finally {
            Files.deleteIfExists(dir.resolve(Kitten.STYLE));
            Files.delete(dir);
        }
    }

    private static PiperVoiceConfig config(String key, String file) throws Exception {
        return PiperVoiceConfig.parse(key, new String(Files.readAllBytes(
                Paths.get("test", "resources", file)), StandardCharsets.UTF_8));
    }

    /**
     * kitten-v2 (en/de/pt/it): tied eSpeak IPA through misaki's folds gives the
     * ids they were graded with (scratch/voice-eval grade_kitten2_multi.py; cases
     * are that adapter's own espeak-ng --tie=^ output and ids). German's table
     * is the one Portuguese and Italian carry too.
     */
    @Test
    public void tiedIpaMatchesTheGradedAdapter() throws Exception {
        final PiperVoiceConfig en = config("en_US-kitten_vincent-medium", "kitten_vincent.onnx.json");
        final PiperVoiceConfig de = config("de_DE-kitten_lukas-medium", "kitten_lukas.onnx.json");
        assertTrue(en.wantsTies());
        assertTrue(de.wantsTies());
        assertFalse("Hindi stays untied", config().wantsTies());
        assertEquals("en-us", en.espeakVoice);
        final org.json.JSONObject all = new org.json.JSONObject(new String(Files.readAllBytes(
                Paths.get("test", "resources", "kitten_tied_cases.json")), StandardCharsets.UTF_8));
        int n = 0;
        for (String lang : new String[] {"en", "de", "pt", "it"}) {
            final org.json.JSONArray cases = all.getJSONArray(lang);
            for (int i = 0; i < cases.length(); i++) {
                final org.json.JSONArray c = cases.getJSONArray(i);
                final org.json.JSONArray want = c.getJSONArray(2);
                final long[] ids = new long[want.length()];
                for (int j = 0; j < ids.length; j++) {
                    ids[j] = want.getLong(j);
                }
                assertArrayEquals(lang + ": " + c.getString(0), ids,
                        Kitten.ids(c.getString(1), "en".equals(lang) ? en : de, null));
                n++;
            }
        }
        assertEquals(48, n);
    }

    /**
     * A run-on clause (no punctuation for ~1000 phonemes) never reaches the
     * model as one run: Kitten fails past 512 ids. Pieces end at word
     * boundaries, share the clause's text span in order, and only the last
     * one ends the sentence.
     */
    @Test
    public void longClausesAreCutUnderTheModelLimit() throws Exception {
        final PiperVoiceConfig c = config("en_US-kitten_vincent-medium", "kitten_vincent.onnx.json");
        assertEquals(400, c.kind.maxChunkPhonemes);
        assertEquals(0, PiperVoiceConfig.parse("x", "{\"audio\":{\"sample_rate\":22050},"
                + "\"espeak\":{\"voice\":\"en-us\"},\"phoneme_id_map\":{\"_\":[0]}}").kind.maxChunkPhonemes);
        final StringBuilder ipa = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            ipa.append(i == 0 ? "" : " ").append("wˈʌn");
        }
        final List<PiperPhonemes.Clause> clauses = Arrays.asList(
                new PiperPhonemes.Clause(false, 0, 10, "hˈɛloʊ, "),
                new PiperPhonemes.Clause(true, 10, 1010, ipa + ". "));
        final List<PiperPhonemes.Chunk> chunks = PiperPhonemes.chunk(clauses,
                PiperPhonemes.FIRST_CHUNK_PHONEMES, PiperPhonemes.CHUNK_PHONEMES, false, c.kind.maxChunkPhonemes);
        assertTrue(chunks.size() >= 3);
        int at = 0;
        for (int i = 0; i < chunks.size(); i++) {
            final PiperPhonemes.Chunk k = chunks.get(i);
            assertTrue(k.ipa.codePointCount(0, k.ipa.length()) <= 400);
            assertTrue("whole words", k.ipa.startsWith("hˈɛloʊ") || k.ipa.startsWith("wˈʌn"));
            assertTrue(Kitten.ids(k.ipa, c, null).length <= 512);
            assertEquals("spans follow each other", at, k.start);
            at = k.end;
            assertEquals(i == chunks.size() - 1, k.endsSentence);
        }
        assertEquals(1010, at);
        // Without a limit (every other engine) nothing changes: the short first
        // clause and the long sentence stay one chunk, as before.
        assertEquals(1, PiperPhonemes.chunk(clauses, PiperPhonemes.FIRST_CHUNK_PHONEMES,
                PiperPhonemes.CHUNK_PHONEMES, false, 0).size());
        // One endless word is cut at the limit itself.
        final StringBuilder word = new StringBuilder();
        for (int i = 0; i < 900; i++) {
            word.append('a');
        }
        for (PiperPhonemes.Chunk k : PiperPhonemes.chunk(Collections.singletonList(
                new PiperPhonemes.Clause(true, 0, 900, word.toString())), 60, 220, false, 400)) {
            assertTrue(k.ipa.length() <= 400);
        }
    }

    @Test
    public void idsMatchTheGradedAdapter() throws Exception {
        final PiperVoiceConfig c = config();
        final Object[][] cases = {
            {"nəmˈəsteː, aːp kˈɛːseː hɛ̃.", new long[] {0, 56, 83, 55, 156, 83, 61, 62, 47, 158, 3, 16, 43, 158, 58, 16, 53, 156, 86, 158, 61, 47, 158, 16, 50, 86, 17, 4, 10, 0}},
            {"ˈɪsˌiː kˈaːɾəɳ deːʋˈaːsʊɾ səŋɡɾˈaːm mẽː ˈʌsʊɾ ʌnˈeːk bˈaːɾ ɟˈiːteː.", new long[] {0, 156, 102, 61, 157, 51, 158, 16, 53, 156, 43, 158, 125, 83, 113, 16, 46, 47, 158, 136, 156, 43, 158, 61, 135, 125, 16, 61, 83, 112, 92, 125, 156, 43, 158, 55, 16, 55, 47, 17, 158, 16, 156, 138, 61, 135, 125, 16, 138, 56, 156, 47, 158, 53, 16, 44, 156, 43, 158, 125, 16, 90, 156, 51, 158, 62, 47, 158, 4, 10, 0}},
            // t and s stay two sounds (no tie in the app's IPA, none in Hindi's)
            {"mˈʌtsjə pʊɾˈaːɳ pɾaːcˈiːn ɡɾˈəntʰ hɛː.", new long[] {0, 55, 156, 138, 62, 61, 52, 83, 16, 58, 135, 125, 156, 43, 158, 113, 16, 58, 125, 43, 158, 45, 156, 51, 158, 56, 16, 92, 125, 156, 83, 56, 62, 162, 16, 50, 86, 158, 4, 10, 0}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], Kitten.ids((String) t[0], c, null));
        }
    }

    @Test
    public void lettersTheVocabularyLacksGoInDecomposed() throws Exception {
        // NFC's precomposed e-tilde (U+1EBD): the vocabulary has e and the combining tilde
        assertArrayEquals(new long[] {0, 55, 47, 17, 158, 10, 0}, Kitten.ids("mẽː", config(), null));
        // The vocabulary has "(" (kittenml reads a bracket as "," only where it
        // lacks one); a symbol it never saw is dropped
        assertArrayEquals(new long[] {0, 43, 12, 16, 43, 10, 0}, Kitten.ids("a( a☃", config(), null));
    }

    @Test
    public void wordStartsPointAtEachWordsFirstId() throws Exception {
        final List<Integer> starts = new ArrayList<>();
        final long[] ids = Kitten.ids("aːp  kˈɛːseː, hɛ̃.", config(), starts);
        assertEquals(Arrays.asList(1, 5, 14), starts);
        assertEquals(43, ids[1]);
        assertEquals(53, ids[5]);
        assertEquals(50, ids[14]);
    }

    @Test
    public void styleRowFollowsTheTokenCount() {
        final float[] table = new float[3 * Kitten.DIM];
        for (int r = 0; r < 3; r++) {
            Arrays.fill(table, r * Kitten.DIM, (r + 1) * Kitten.DIM, r);
        }
        final Kitten.Style s = new Kitten.Style(table);
        assertEquals(3, s.count);
        assertEquals(0f, s.row(1, 0, 1)[0], 0f);
        assertEquals(1f, s.row(2, 0, 1)[Kitten.DIM - 1], 0f);
        // Past the table: its last row (kittenml: min(tokens - 1, rows - 1))
        assertEquals(2f, s.row(99, 0, 1)[0], 0f);
    }

    @Test
    public void paradeeUntiedIdsOmitEndTokenAndRecognizeInputs() throws Exception {
        final PiperVoiceConfig c = PiperVoiceConfig.parse("pt_BR-paradee_alex-medium",
                "{\"audio\":{\"sample_rate\":24000,\"quality\":\"medium\"},"
                        + "\"espeak\":{\"voice\":\"pt-br\"},"
                        + "\"phoneme_type\":\"paradee\","
                        + "\"hop_length\":600,"
                        + "\"language\":{\"code\":\"pt_BR\",\"family\":\"pt\"},"
                        + "\"phoneme_id_map\":{\"_\":[0],\"^\":[0],\"$\":[0],\" \":[16],\", \":[3],"
                        + "\"a\":[43],\"o\":[57],\"ˈ\":[156],\"̃\":[17]}}");
        assertTrue(c.kind == VoiceKind.PARADEE);
        assertTrue(c.kind != VoiceKind.KITTEN);
        assertTrue(c.kind.usesEspeak());
        assertTrue(c.isSupported());
        assertFalse(c.hasCompanions());
        assertFalse(c.wantsTies());
        assertFalse(c.kind.foldsWeights());
        assertEquals(400, c.kind.maxChunkPhonemes);
        assertEquals(1.25f, c.kind.maxSpeed, 0f);
        assertArrayEquals(new long[] {0, 156, 43, 17, 16, 57, 0}, Kitten.ids("ˈã o", c, null));

        assertTrue(ModelInputs.PARADEE.matches(new HashSet<>(Arrays.asList("input_ids", "speed"))));
        assertTrue(ModelInputs.PARADEE.matches(new HashSet<>(Arrays.asList("input_ids", "speed", "voice"))));
        assertFalse(ModelInputs.PARADEE.matches(new HashSet<>(Arrays.asList("input_ids", "style", "speed"))));
    }
}
