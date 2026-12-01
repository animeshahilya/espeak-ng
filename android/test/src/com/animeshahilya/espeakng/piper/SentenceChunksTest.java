package com.animeshahilya.espeakng.piper;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** {@link SentenceChunks}: how Pocket's text is cut into model runs (cases from the old SupertonicTest). */
public class SentenceChunksTest {

    private static List<String> said(String text, float speed) {
        final List<String> out = new java.util.ArrayList<>();
        for (PiperPhonemes.Chunk c : SentenceChunks.chunks(text, speed)) {
            out.add(c.ipa);
        }
        return out;
    }

    @Test
    public void dotsInsideASentenceDoNotEndIt() {
        for (String s : new String[] {"The price rose by 3.5 percent on Monday.",
                "Dr. Sharma met Mr. Gupta at the station.", "Version 1.9.7 fixes the keyboard layout.",
                "The U.S. team won the final in New York.", "Call me at 10.30 tomorrow, not at 9."}) {
            assertEquals(Collections.singletonList(s), said(s, 1f));
        }
    }

    @Test
    public void shortSentencesShareARun() {
        final String text = "The museum opens at nine in the morning. Visitors can buy tickets at the door. "
                + "Children enter free! Is it open on Sunday? Yes.";
        assertEquals(Arrays.asList("The museum opens at nine in the morning.",
                "Visitors can buy tickets at the door. Children enter free! Is it open on Sunday? Yes."),
                said(text, 1f));
    }

    @Test
    public void longSentencesSplitAtClausesFirst() {
        final String text = "When the train finally pulled into the crowded station, the passengers gathered "
                + "their bags, said goodbye to the friends they had made on the journey, and stepped out into "
                + "the warm evening air, tired but happy, and walked slowly home through the quiet streets.";
        final List<PiperPhonemes.Chunk> chunks = SentenceChunks.chunks(text, 1f);
        assertEquals("When the train finally pulled into the crowded station,", chunks.get(0).ipa);
        assertFalse(chunks.get(0).endsSentence);
        for (PiperPhonemes.Chunk c : chunks) {
            assertTrue(c.ipa, c.ipa.length() <= SentenceChunks.CHUNK + 1);
            assertTrue(c.ipa, c.ipa.endsWith(",") || c.ipa.endsWith("."));
            // Spans point at the text the chunk says.
            assertTrue(text.startsWith(c.ipa.substring(0, 10), c.start));
        }
        assertTrue(chunks.get(chunks.size() - 1).endsSentence);
        assertEquals(text.length(), chunks.get(chunks.size() - 1).end);
    }

    @Test
    public void aClauseTooLongIsCutEvenlyAtWordsWithAComma() {
        final String text = "Natural voices should start speaking quickly and keep going without gaps even when "
                + "a screen reader reads a long paragraph like this one from the beginning to the very end "
                + "of the page and then reads the next page in the same way without stopping at all.";
        final List<String> s = said(text, 1f);
        assertEquals("Natural voices should start speaking quickly and keep going,", s.get(0));
        for (int i = 0; i < s.size() - 1; i++) {
            assertTrue(s.get(i), s.get(i).endsWith(","));
        }
        // The rest in even pieces, not one full piece and a scrap.
        final int a = s.get(1).length();
        final int b = s.get(s.size() - 1).length();
        assertTrue(a + " vs " + b, Math.abs(a - b) < 30);
    }

    @Test
    public void fasterSpeechTakesLongerRuns() {
        final String text = "If you turn on the battery saver the phone limits background activity and lowers "
                + "the screen brightness.";
        assertEquals(2, said(text, 1f).size());
        assertEquals(1, said(text, 2f).size());
    }

    @Test
    public void screenReaderPhrasesStayWhole() {
        assertEquals(Collections.singletonList("Settings"), said("Settings", 1f));
        assertEquals(Collections.singletonList("Wi-Fi, on"), said("  Wi-Fi, on ", 1f));
        assertTrue(said("   ", 1f).isEmpty());
    }

    /** Pocket voices share the model and its companions: a second voice downloads only its own state. */
    @Test
    public void pocketDownloadSizeCountsOnlyWhatThePhoneLacks() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperDownloads.POCKET_CATALOG_ASSET)), StandardCharsets.UTF_8);
        final List<PiperDownloads.CatalogVoice> all = PiperDownloads.parseCatalog(json, true);
        assertEquals(21, all.size());
        final PiperDownloads.CatalogVoice v = all.get(0);
        assertEquals(Pocket.FILES.size(), v.extraFiles.size());
        final long first = v.downloadBytes(new java.util.HashMap<>());
        // Flow model, decoder, tokenizer, metadata and the voice state: about 22 MB.
        assertTrue(first + " bytes", first > 20_000_000L && first < 25_000_000L);
        final java.util.Map<String, Long> shared = new java.util.HashMap<>();
        shared.put(v.modelMd5 + ".onnx", v.modelSize);
        for (java.util.Map.Entry<String, String[]> e : v.extraFiles.entrySet()) {
            if (!e.getKey().equals(Pocket.VOICE)) {
                final String name = e.getKey();
                shared.put(e.getValue()[1] + name.substring(name.lastIndexOf('.')), Long.parseLong(e.getValue()[0]));
            }
        }
        final long second = v.downloadBytes(shared);
        assertTrue(second + " bytes", second < 2_500_000L);
    }
}
