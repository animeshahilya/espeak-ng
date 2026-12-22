package com.animeshahilya.espeakng.tts;

import com.animeshahilya.espeakng.text.LanguageRuns;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** Who reads which part of a mixed-language text (both of TtsService's paths). */
public class RunPlanTest {

    /** Voices as strings: natural "N:key", eSpeak "E:voice". */
    private static final class Fake implements RunPlan.Readers<String> {
        final Map<String, String> chosen = new HashMap<>();
        final Set<String> loaded = new HashSet<>();
        final List<String> preloaded = new ArrayList<>();

        @Override public String naturalFor(String language) { return chosen.get(language); }
        @Override public boolean isLoaded(String key) { return loaded.contains(key); }
        @Override public void preload(String key) { preloaded.add(key); }
        /** eSpeak voices that read another language too (English reads Devanagari itself). */
        final Map<String, String> espeak = new HashMap<>();
        @Override public String espeakVoiceFor(String language) {
            return espeak.containsKey(language) ? espeak.get(language) : "espeak-" + language;
        }
        final Map<String, String> mixed = new HashMap<>();
        @Override public String whenMixed(String language) {
            return mixed.containsKey(language) ? mixed.get(language) : RunPlan.MIXED_DEFAULT;
        }
    }

    private static List<LanguageRuns.Run> runs(String... langAndText) {
        final List<LanguageRuns.Run> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < langAndText.length; i += 2) {
            out.add(new LanguageRuns.Run(start, langAndText[i + 1], langAndText[i]));
            start += langAndText[i + 1].codePointCount(0, langAndText[i + 1].length());
        }
        return out;
    }

    private static String describe(List<RunPlan.Segment<String>> plan) {
        final StringBuilder sb = new StringBuilder();
        for (RunPlan.Segment<String> s : plan) {
            sb.append(s.isNatural() ? "N:" + s.naturalKey : "E:" + s.espeakVoice)
                    .append('@').append(s.start).append('[').append(s.text).append("] ");
        }
        return sb.toString().trim();
    }

    /** "Natural voices only": eSpeak's runs go to their natural voice, or to the voice around them. */
    @Test
    public void withoutEspeakTheSurroundingVoiceReadsTheRest() {
        assertEquals(RunPlan.MIXED_SURROUNDING, RunPlan.withoutEspeak(RunPlan.MIXED_DEFAULT, false, true));
        assertEquals(RunPlan.MIXED_SURROUNDING, RunPlan.withoutEspeak(RunPlan.MIXED_ESPEAK, false, true));
        assertEquals(RunPlan.MIXED_DEFAULT, RunPlan.withoutEspeak(RunPlan.MIXED_ESPEAK, true, true));
        // A letter-reading voice would leave the words out: eSpeak keeps them.
        assertEquals(RunPlan.MIXED_DEFAULT, RunPlan.withoutEspeak(RunPlan.MIXED_DEFAULT, false, false));
        assertEquals("te_IN-google-medium", RunPlan.withoutEspeak("te_IN-google-medium", false, true));
    }

    @Test
    public void ownNaturalVoiceLoadedReadsEverything() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        f.loaded.add("priya");
        final List<RunPlan.Segment<String>> plan = RunPlan.plan(runs("hin", "नमस्ते दुनिया"), "hin", f, true, true);
        assertEquals("N:priya@0[नमस्ते दुनिया]", describe(plan));
    }

    @Test
    public void ownNaturalVoiceNotLoadedLeavesEspeakAndIsNotPreloadedHere() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        final List<RunPlan.Segment<String>> plan = RunPlan.plan(runs("hin", "नमस्ते"), "hin", f, true, true);
        assertEquals("E:espeak-hin@0[नमस्ते]", describe(plan));
        // The request's own voice is preloaded by the caller, before planning.
        assertTrue(f.preloaded.isEmpty());
    }

    @Test
    public void hindiInsideEnglishGoesToTheHindiVoice() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        f.loaded.add("priya");
        final List<RunPlan.Segment<String>> plan = RunPlan.plan(
                runs("eng", "I said ", "hin", "नमस्ते ", "eng", "to him."), "eng", f, true, true);
        assertEquals("E:espeak-eng@0[I said ] N:priya@7[नमस्ते ] E:espeak-eng@14[to him.]", describe(plan));
    }

    @Test
    public void unloadedVoiceOfAnotherLanguageStartsLoadingOnlyWhenAllowed() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        RunPlan.plan(runs("eng", "a ", "hin", "क ख"), "eng", f, true, true);
        assertEquals(Arrays.asList("priya"), f.preloaded);

        final Fake g = new Fake();
        g.chosen.put("hin", "priya");
        final List<RunPlan.Segment<String>> plan = RunPlan.plan(runs("eng", "a ", "hin", "क ख"), "eng", g, true, false);
        assertTrue(g.preloaded.isEmpty());
        assertEquals("E:espeak-eng@0[a ] E:espeak-hin@2[क ख]", describe(plan));
    }

    @Test
    public void loneLetterInAnotherLanguageStaysWithEspeak() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        f.chosen.put("eng", "amy");
        f.loaded.add("priya");
        f.loaded.add("amy");
        final List<LanguageRuns.Run> text = runs("hin", "क्ष", "eng", ", deleted");
        assertEquals("E:espeak-hin@0[क्ष] N:amy@3[, deleted]",
                describe(RunPlan.plan(text, "eng", f, true, true)));
        // Setting off ("eSpeak for single letters"): the natural voice reads it.
        assertEquals("N:priya@0[क्ष] N:amy@3[, deleted]",
                describe(RunPlan.plan(text, "eng", f, false, true)));
    }

    @Test
    public void wordOfOneSyllableInASentenceKeepsItsNaturalVoice() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        f.chosen.put("eng", "amy");
        f.loaded.add("priya");
        f.loaded.add("amy");
        assertEquals("N:amy@0[Meeting ] N:priya@8[है]",
                describe(RunPlan.plan(runs("eng", "Meeting ", "hin", "है"), "hin", f, true, true)));
        assertEquals("N:amy@0[Office ] N:priya@7[में ] N:amy@11[meeting ] N:priya@19[है।]",
                describe(RunPlan.plan(runs("eng", "Office ", "hin", "में ", "eng", "meeting ", "hin", "है।"),
                        "eng", f, true, true)));
        // A longer Hindi word elsewhere: the bare "व" is a word too.
        assertEquals("N:priya@0[राम ] N:amy@4[sir ] N:priya@8[व ] N:amy@10[madam]",
                describe(RunPlan.plan(runs("hin", "राम ", "eng", "sir ", "hin", "व ", "eng", "madam"),
                        "hin", f, true, true)));
        // Still letters: what TalkBack names when typing and deleting.
        assertEquals("E:espeak-hin@0[कि] N:amy@2[, deleted]",
                describe(RunPlan.plan(runs("hin", "कि", "eng", ", deleted"), "eng", f, true, true)));
        assertEquals("E:espeak-hin@0[क ] N:amy@2[deleted]",
                describe(RunPlan.plan(runs("hin", "क ", "eng", "deleted"), "eng", f, true, true)));
    }

    @Test
    public void neighbouringRunsWithOneReaderAreOneSegment() {
        final Fake f = new Fake();
        // Bhojpuri and Hindi both read by the same voice; digits by eSpeak.
        f.chosen.put("hin", "rasa");
        f.chosen.put("bho", "rasa");
        f.loaded.add("rasa");
        final List<RunPlan.Segment<String>> plan = RunPlan.plan(
                runs("hin", "एक ", "bho", "दूसरा ", "zxx", "10", "hin", " तीन"), "hin", f, true, true);
        assertEquals("N:rasa@0[एक दूसरा ] E:espeak-zxx@9[10] N:rasa@11[ तीन]", describe(plan));
    }

    @Test
    public void loneLetterRecognition() {
        assertTrue(RunPlan.isLoneLetter("क्ष"));
        assertTrue(RunPlan.isLoneLetter(" a, "));
        assertTrue(RunPlan.isLoneLetter("कि"));
        assertFalse(RunPlan.isLoneLetter("ab"));
        assertFalse(RunPlan.isLoneLetter(" , "));
        assertFalse(RunPlan.isLoneLetter(""));
    }

    /** English inside Hindi, with natural voices for both: the card decides who reads the English. */
    private static Fake hindiAndEnglish() {
        final Fake f = new Fake();
        f.chosen.put("hin", "priya");
        f.chosen.put("eng", "amy");
        f.chosen.put("eng2", "rahul");
        f.loaded.add("priya");
        f.loaded.add("amy");
        f.loaded.add("rahul");
        return f;
    }

    private static final List<LanguageRuns.Run> MIXED = runs("hin", "मेरा ", "eng", "meeting ", "hin", "है ना");

    @Test
    public void mixedDefaultIsTheLanguagesOwnVoice() {
        assertEquals("N:priya@0[मेरा ] N:amy@5[meeting ] N:priya@13[है ना]",
                describe(RunPlan.plan(MIXED, "hin", hindiAndEnglish(), true, true)));
    }

    @Test
    public void mixedEspeakKeepsTheLanguageWithEspeak() {
        final Fake f = hindiAndEnglish();
        f.mixed.put("eng", RunPlan.MIXED_ESPEAK);
        assertEquals("N:priya@0[मेरा ] E:espeak-eng@5[meeting ] N:priya@13[है ना]",
                describe(RunPlan.plan(MIXED, "hin", f, true, true)));
        // Its own text is untouched: English requests still go to Amy.
        assertEquals("N:amy@0[hello]", describe(RunPlan.plan(runs("eng", "hello"), "eng", f, true, true)));
    }

    @Test
    public void mixedSurroundingIsReadByTheRequestsVoice() {
        final Fake f = hindiAndEnglish();
        f.mixed.put("eng", RunPlan.MIXED_SURROUNDING);
        assertEquals("N:priya@0[मेरा meeting है ना]", describe(RunPlan.plan(MIXED, "hin", f, true, true)));
        // Its natural voice not loaded yet: eSpeak in the request's language, still one piece.
        f.loaded.remove("priya");
        assertEquals("E:espeak-hin@0[मेरा meeting है ना]", describe(RunPlan.plan(MIXED, "hin", f, true, true)));
    }

    @Test
    public void mixedCanNameAnotherVoice() {
        final Fake f = hindiAndEnglish();
        f.mixed.put("eng", "rahul");
        assertEquals("N:priya@0[मेरा ] N:rahul@5[meeting ] N:priya@13[है ना]",
                describe(RunPlan.plan(MIXED, "hin", f, true, true)));
        // Not loaded: eSpeak reads it meanwhile, and the voice starts loading.
        f.loaded.remove("rahul");
        assertEquals("N:priya@0[मेरा ] E:espeak-eng@5[meeting ] N:priya@13[है ना]",
                describe(RunPlan.plan(MIXED, "hin", f, true, true)));
        assertTrue(f.preloaded.contains("rahul"));
    }

    @Test
    public void segmentsKnowTheirTextsLanguage() {
        final Fake f = hindiAndEnglish();
        f.mixed.put("eng", RunPlan.MIXED_ESPEAK);
        assertEquals("[eng]", languages(RunPlan.plan(MIXED, "hin", f, true, true).get(1)));
        // Read by the request's voice: as its language, in one segment.
        f.mixed.put("eng", RunPlan.MIXED_SURROUNDING);
        assertEquals("[hin, hin, hin]", languages(RunPlan.plan(MIXED, "hin", f, true, true).get(0)));
        // One eSpeak voice reading two languages: one segment, both languages.
        final Fake e = new Fake();
        e.espeak.put("hin", "espeak-eng");
        final List<RunPlan.Segment<String>> one = RunPlan.plan(runs("eng", "Hello ", "hin", "नमस्ते"), "eng", e, true, true);
        assertEquals("E:espeak-eng@0[Hello नमस्ते]", describe(one));
        assertEquals("[eng, hin]", languages(one.get(0)));
    }

    private static String languages(RunPlan.Segment<String> segment) {
        final List<String> out = new java.util.ArrayList<>();
        for (LanguageRuns.Run run : segment.runs) {
            out.add(run.language);
        }
        return out.toString();
    }
}
