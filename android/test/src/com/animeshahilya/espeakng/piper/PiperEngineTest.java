package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.piper.PiperDevice;
import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceConfig;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PiperEngineTest {
    @Test
    public void threadsFollowFastCores() {
        // Pixel 8: 4 little, 4 mid, 1 big.
        assertEquals(4, PiperEngine.threadsFor(new int[] {182, 182, 182, 182, 725, 725, 725, 725, 1024}, 9));
        // Typical 2+6 mid-range phone: only the two big cores.
        assertEquals(2, PiperEngine.threadsFor(new int[] {400, 400, 400, 400, 400, 400, 1024, 1024}, 8));
        // All cores alike: capped at 4.
        assertEquals(6, PiperEngine.threadsFor(new int[] {1024, 1024, 1024, 1024, 1024, 1024}, 6));
        // Galaxy S25 Ultra (Snapdragon 8 Elite): no little cores, 6 measured fastest.
        assertEquals(6, PiperEngine.threadsFor(new int[] {765, 765, 765, 765, 765, 765, 1024, 1024}, 8));
        // No capacities exposed: half the cores, capped.
        assertEquals(4, PiperEngine.threadsFor(new int[0], 8));
        assertEquals(1, PiperEngine.threadsFor(new int[0], 1));
    }

    @Test
    public void deviceTiers() {
        final long gb = 1024L * 1024 * 1024;
        // Pixel 8: performance class 34, ~7.5 GB reported.
        assertEquals(PiperDevice.Tier.HIGH, PiperDevice.tierFor(34, 7_680_000_000L, false));
        // No declared class but 8 GB: still high.
        assertEquals(PiperDevice.Tier.HIGH, PiperDevice.tierFor(0, 7 * gb + 1, false));
        // 4-6 GB mid-range.
        assertEquals(PiperDevice.Tier.MID, PiperDevice.tierFor(0, 5 * gb, false));
        // Android Go / low-RAM flag or under 3 GB.
        assertEquals(PiperDevice.Tier.LOW, PiperDevice.tierFor(0, 2 * gb, false));
        assertEquals(PiperDevice.Tier.LOW, PiperDevice.tierFor(34, 8 * gb, true));
        assertEquals(3, PiperDevice.voicesKeptLoaded(PiperDevice.Tier.HIGH));
        assertEquals(1, PiperDevice.voicesKeptLoaded(PiperDevice.Tier.LOW));
    }

    @Test
    public void enhancedVoiceFit() {
        final long heavy = 114_199_011L; // es_AR-daniela-high
        final long light = 63_000_000L;  // es_MX-claude-high
        // Pixel 8: keeps up with a heavy model.
        assertEquals(PiperDevice.Fit.RECOMMENDED, PiperDevice.enhancedFit(PiperDevice.Tier.HIGH, 34, heavy));
        // 8 GB but no flagship processor: memory alone does not make it fast.
        assertEquals(PiperDevice.Fit.SLOW, PiperDevice.enhancedFit(PiperDevice.Tier.HIGH, 0, heavy));
        assertEquals(PiperDevice.Fit.RECOMMENDED, PiperDevice.enhancedFit(PiperDevice.Tier.HIGH, 0, light));
        assertEquals(PiperDevice.Fit.NEUTRAL, PiperDevice.enhancedFit(PiperDevice.Tier.MID, 0, light));
        assertEquals(PiperDevice.Fit.SLOW, PiperDevice.enhancedFit(PiperDevice.Tier.LOW, 34, light));
        // Galaxy S25 Ultra: Samsung declares no class; its 8 Elite counts as a flagship.
        assertEquals(33, PiperDevice.effectiveClass(0, "SM8750"));
        assertEquals(PiperDevice.Fit.RECOMMENDED, PiperDevice.enhancedFit(PiperDevice.Tier.HIGH,
                PiperDevice.effectiveClass(0, "SM8750"), heavy));
        assertEquals(0, PiperDevice.effectiveClass(0, null)); // other chips: as declared
        assertEquals(34, PiperDevice.effectiveClass(34, "SM8650"));
    }

    @Test
    public void flagshipChipsAreRecognised() {
        assertEquals("SM8750", PiperDevice.flagshipChip("QTI", "SM8750"));  // 8 Elite
        assertEquals("SM8650", PiperDevice.flagshipChip("QTI", "SM8650"));  // 8 Gen 3
        assertEquals("SM8850", PiperDevice.flagshipChip("qti", "sm8850"));  // 8 Elite Gen 5
        assertEquals(null, PiperDevice.flagshipChip("QTI", "SM8550"));      // 8 Gen 2: as declared
        assertEquals(null, PiperDevice.flagshipChip("QTI", "SM8450"));      // 8 Gen 1
        assertEquals(null, PiperDevice.flagshipChip("QTI", "SM7450"));      // mid-range
        assertEquals(null, PiperDevice.flagshipChip("Google", "Tensor G3"));
        assertEquals(null, PiperDevice.flagshipChip("QTI", null));
    }

    @Test
    public void compactKeyReplacesTheQuality() {
        assertEquals("hi_IN-kavya-compact", PiperCatalog.compactKey("hi_IN-kavya-medium"));
        assertEquals("en_US-ljspeech-compact", PiperCatalog.compactKey("en_US-ljspeech-high"));
        assertTrue(PiperCatalog.isOffered("compact"));
    }

    @Test
    public void leadInGoesAfterBosAndIsCutByItsFrames() throws Exception {
        final PiperVoiceConfig config = PiperVoiceConfig.parse("en_US-test-medium",
                "{\"audio\":{\"sample_rate\":22050},\"phoneme_type\":\"text\","
                        + "\"phoneme_id_map\":{\"_\":[0],\"^\":[1],\"$\":[2],\"a\":[5]}}");
        final java.util.List<Integer> starts = new java.util.ArrayList<>(java.util.Arrays.asList(2));
        final long[] ids = PiperEngine.withLeadIn(new long[] {1, 0, 5, 0, 2}, config, 3, starts);
        org.junit.Assert.assertArrayEquals(new long[] {1, 0, 0, 0, 0, 5, 0, 2}, ids);
        org.junit.Assert.assertEquals(Integer.valueOf(5), starts.get(0));
        final float[] durations = {2, 1, 1, 1, 3, 4, 1, 0};
        org.junit.Assert.assertEquals(5, PiperEngine.cutLeadIn(durations, 3)); // BOS + 3 blanks
        org.junit.Assert.assertArrayEquals(new float[] {0, 0, 0, 0, 3, 4, 1, 0}, durations, 0f);
        org.junit.Assert.assertEquals(0, PiperEngine.cutLeadIn(null, 3));
    }

    @Test
    public void groupedNumbersParseAsOneNumber() {
        // DIGITS matches group commas; Long.parseLong must never see them.
        org.junit.Assert.assertEquals("100000", PiperEngine.toAscii("1,00,000"));
        org.junit.Assert.assertEquals("1234", PiperEngine.toAscii("१,२३४"));
    }

    @Test
    public void numberWordsNullLanguageReturnsNull() {
        org.junit.Assert.assertNull(PiperEngine.numberWords(null));
    }

    @Test
    public void punctuationOnlyChunksLackSpeechAcrossVoiceKinds() throws Exception {
        final PiperVoiceConfig tinyVoca = PiperVoiceConfig.parse("ru_RU-emma-medium",
                "{\"audio\":{\"sample_rate\":24000},\"phoneme_type\":\"tiny_voca\","
                        + "\"phoneme_id_map\":{\"_\":[0],\"^\":[1],\"$\":[2],\"<sp>\":[3],\",\": [5],\".\":[6],\"a\":[10]}}");
        assertFalse(tinyVoca.kind.hasSpeech(TinyVoca.ids("...", tinyVoca, null), tinyVoca));
        assertTrue(tinyVoca.kind.hasSpeech(TinyVoca.ids("a", tinyVoca, null), tinyVoca));

        final PiperVoiceConfig kitten = PiperVoiceConfig.parse("en_US-kitten_eleanor-medium",
                "{\"audio\":{\"sample_rate\":24000},\"phoneme_type\":\"kitten\","
                        + "\"phoneme_id_map\":{\" \":[16],\",\": [3],\".\":[4],\"a\":[43]}}");
        assertFalse(kitten.kind.hasSpeech(Kitten.ids("...", kitten, null), kitten));
        assertTrue(kitten.kind.hasSpeech(Kitten.ids("a", kitten, null), kitten));

        final PiperVoiceConfig paradee = PiperVoiceConfig.parse("pt_BR-paradee_alex-medium",
                "{\"audio\":{\"sample_rate\":24000},\"phoneme_type\":\"paradee\","
                        + "\"phoneme_id_map\":{\" \":[16],\",\": [3],\".\":[4],\"a\":[43]}}");
        assertFalse(paradee.kind.hasSpeech(Kitten.ids("...", paradee, null), paradee));
        assertTrue(paradee.kind.hasSpeech(Kitten.ids("a", paradee, null), paradee));

        final PiperVoiceConfig piper = PiperVoiceConfig.parse("en_US-test-medium",
                "{\"audio\":{\"sample_rate\":22050},\"phoneme_type\":\"espeak\","
                        + "\"phoneme_id_map\":{\"_\":[0],\"^\":[1],\"$\":[2],\",\": [3],\".\":[4],\"a\":[10]}}");
        assertFalse(piper.kind.hasSpeech(
                PiperPhonemes.toIds(java.util.Arrays.asList(".", ",", "."), piper, null, null), piper));
        assertTrue(piper.kind.hasSpeech(
                PiperPhonemes.toIds(java.util.Collections.singletonList("a"), piper, null, null), piper));
    }

    /** Three languages on a phone that keeps two voices: the third no longer pushes out one in use. */
    @Test
    public void aVoiceInUseKeepsItsPlace() {
        final long now = 100 * PiperEngine.IN_USE_NANOS;
        final java.util.Set<String> loaded = new java.util.LinkedHashSet<>(java.util.Arrays.asList("en", "hi"));
        final java.util.Map<String, Long> used = new java.util.HashMap<>();
        used.put("en", now - 1);
        used.put("hi", now - PiperEngine.IN_USE_NANOS / 2);
        assertFalse(PiperEngine.hasPlace(2, 2, "ta", loaded, used, now));
        assertTrue(PiperEngine.hasPlace(2, 3, "ta", loaded, used, now));
        used.put("hi", now - 2 * PiperEngine.IN_USE_NANOS);
        assertTrue(PiperEngine.hasPlace(2, 2, "ta", loaded, used, now));
    }

    /** Voices loaded in case they are wanted wait for the ones a request asked for. */
    @Test
    public void aWantedVoiceLoadsBeforeGuesses() throws Exception {
        final PiperEngine engine = PiperEngine.get();
        final PiperVoiceConfig config = PiperVoiceConfig.parse("en_US-test-medium",
                "{\"audio\":{\"sample_rate\":22050},\"phoneme_type\":\"espeak\",\"phoneme_id_map\":{\"a\":[10]}}");
        final java.util.List<String> order = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.concurrent.CountDownLatch all = new java.util.concurrent.CountDownLatch(4);
        engine.setListener(new PiperEngine.Listener() {
            @Override
            public void onLoaded(String key, long millis) {
            }

            @Override
            public void onLoadFailed(String key, Throwable error) { // no such file: the order is what counts
                order.add(key);
                all.countDown();
            }

            @Override
            public void onMissingPhonemes(String key, java.util.List<String> phonemes) {
            }
        });
        try {
            final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            engine.runOnLoader(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            final java.io.File none = new java.io.File("build/no-such-voice/model.onnx");
            engine.preloadIfRoom("guess 1", none, config);
            engine.preloadIfRoom("guess 2", none, config);
            engine.preloadIfRoom("guess, then wanted", none, config);
            engine.preload("wanted", none, config);
            engine.preload("guess, then wanted", none, config);
            go.countDown();
            assertTrue(all.await(20, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(java.util.Arrays.asList("guess, then wanted", "wanted", "guess 1", "guess 2"), order);
        } finally {
            engine.setListener(null);
        }
    }
}
