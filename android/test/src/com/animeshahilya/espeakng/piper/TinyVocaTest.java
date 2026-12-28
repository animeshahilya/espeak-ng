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
import java.util.List;

import org.junit.Test;

/**
 * tiny-voca ids from eSpeak IPA. Expected ids come from the PC adapter the
 * voices were graded with (scratch/voice-eval/tinyvoca.py, tokenize), packed
 * as id | stress << 16; the config is the hosted one (sherpa-onnx-respin-syspin
 * build_tinyvoca.py, tinyvoca-v1).
 */
public class TinyVocaTest {
    private static PiperVoiceConfig config() throws Exception {
        return config("en_US-tiny_voca_m2-medium", "tiny_voca_m2.onnx.json");
    }

    private static PiperVoiceConfig config(String key, String file) throws Exception {
        return PiperVoiceConfig.parse(key, resource(file));
    }

    private static String resource(String file) throws Exception {
        return new String(Files.readAllBytes(Paths.get("test", "resources", file)), StandardCharsets.UTF_8);
    }

    @Test
    public void configReadsAsAnEspeakVoiceOfItsOwnKind() throws Exception {
        final PiperVoiceConfig c = config();
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertTrue(c.kind.usesEspeak());
        assertTrue(c.isSupported());
        assertEquals("en-us", c.espeakVoice);
        assertEquals(24000, c.sampleRate);
        assertEquals(1, c.defaultSpeakerId);
        assertEquals("Tiny Voca Man 2", c.displayName());
        // Squeezed past 1.25 it is less clear than libsonic stretching (S25 check set)
        assertEquals(1.25f, c.kind.maxSpeed, 0f);
    }

    @Test
    public void idsMatchTheGradedAdapter() throws Exception {
        final PiperVoiceConfig c = config();
        final Object[][] cases = {
            {"həlˈoʊ!", new long[] {1, 31, 74, 65598, 8, 2}},
            {"ðɪs ɪz tˈaɪni vˈoʊkə, ", new long[] {1, 26, 47, 27, 3, 47, 28, 3, 19, 65596, 33, 48, 3, 24,
                65598, 21, 43, 5, 2}},
            {"sˌoʊ wiː hæv ɐbˌaʊt fˈɔːɹɾi fˈaɪv mˈɪnɪts lˈɛft.", new long[] {1, 27, 131134, 3, 38, 49, 3, 31,
                51, 24, 3, 44, 18, 131135, 19, 3, 23, 65603, 41, 48, 3, 23, 65596, 24, 3, 32, 65583, 33, 47, 19,
                27, 3, 35, 65586, 23, 19, 6, 2}},
            // syllabic n carries stress, a closing '.' is added
            {"bˈʌʔn̩ ðə kˈæt", new long[] {1, 18, 65588, 42, 75, 3, 26, 43, 3, 21, 65587, 19, 6, 2}},
            {"kjˈʊɹ, fˈaɪɚ? jɛs!", new long[] {1, 21, 37, 65607, 5, 3, 23, 65608, 7, 3, 37, 50, 27, 8, 2}},
            // Sounds the voice lacks take its nearest one (Kyrgyzstan r -> ɹ),
            // keeping their stress (blanc ɑ̃ -> ɑː, the nasal mark dropped)
            {"kˌɜːrɡɪstˈɑːn", new long[] {1, 21, 131130, 36, 22, 47, 27, 19, 65589, 33, 6, 2}},
            {"blˈɑ̃ŋk", new long[] {1, 18, 35, 65589, 34, 21, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * tiny-urdu-tts (a tiny-voca fine-tune): eSpeak's Urdu IPA respelled as its
     * Roman Urdu front end wrote it (short a "a", r "r", breathy ʱ as ʰ, no
     * aspirated ɽ so "h"), no stress. Expected ids from the hosted config's
     * mirror, sherpa-onnx-respin-syspin build_tinyurdu.py tokenize, which gives
     * the graded adapter's phonemes on all 49 corpus items.
     */
    @Test
    public void urduFineTuneRespellsAndDropsStress() throws Exception {
        final PiperVoiceConfig c = config("ur_PK-tiny_urdu-medium", "tiny_urdu.onnx.json");
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertEquals("ur", c.espeakVoice);
        assertEquals(1, c.defaultSpeakerId);
        final Object[][] cases = {
            {"ˌaːp kˈɛːseː hẽ",
                new long[] {1, 102, 17, 3, 21, 107, 27, 104, 3, 31, 111, 6, 2}},
            {"mˈẽː ˈʊrdˌuː pˈʌɽʱnaː cˈaːhtaː hũ",
                new long[] {1, 32, 112, 3, 56, 83, 20, 57, 3, 17, 101, 78, 31, 33, 102, 3, 85, 102, 31, 19, 102, 3,
                    31, 115, 6, 2}},
            {"bˈʌɽaː ɡʰˈʌɾ ʈʰˈʌnɖaː pˈaːnˌiː",
                new long[] {1, 18, 101, 78, 102, 3, 98, 101, 83, 3, 94, 101, 33, 77, 102, 3, 17, 102, 33, 49, 6, 2}},
            {"qˈʊʋʋət ɔr mʊhˈəbːət",
                new long[] {1, 79, 56, 82, 82, 101, 19, 3, 54, 83, 3, 32, 56, 31, 101, 18, 101, 19, 6, 2}},
            {"ʋˈəqt", new long[] {1, 82, 101, 79, 19, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * tiny-voca-ru (egnch/tiny-voca-ru, its own rule-based Russian IPA): eSpeak's
     * Russian respelled (ы y -> ɨ, ш ж -> ʂ ʐ, ʑ -> zʲ, dark ɭ -> l, reduced ʌ -> ə
     * for the male voice), stress 1 on the vowel (ɨ too), secondary stress dropped.
     * Expected ids from sherpa-onnx-respin-syspin build_tinyru.py tokenize, which
     * the graded adapter uses (scratch/voice-eval grade_tinyru.py).
     */
    @Test
    public void russianRespellsAndStressesYery() throws Exception {
        final PiperVoiceConfig c = config("ru_RU-tiny_voca_m-medium", "tiny_voca_ru_m.onnx.json");
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertEquals("ru", c.espeakVoice);
        assertEquals(1, c.defaultSpeakerId);
        final Object[][] cases = {
            {"tˈy prˈɑvda dˈumʌɭ, ʃto ˈja zabˈudu",
                new long[] {1, 21, 58 | 1L << 16, 3, 17, 50, 53 | 1L << 16, 31, 23, 53, 3, 23, 57 | 1L << 16, 44, 60, 48, 5, 3, 37, 21, 54, 3, 52, 53 | 1L << 16, 3, 35, 53, 19, 57 | 1L << 16, 23, 57, 6, 2}},
            {"ʒˈyʑnʲ ɕˈɑstʲjjɪ tʃʲɪtˈyrnʌttsʌtʲ",
                new long[] {1, 38, 58 | 1L << 16, 36, 47, 3, 39, 53 | 1L << 16, 33, 22, 52, 52, 56, 3, 43, 56, 21, 58 | 1L << 16, 50, 46, 60, 21, 42, 60, 22, 6, 2}},
            {"ˌavtʌmʌbˈilʲ",
                new long[] {1, 53, 31, 21, 60, 44, 60, 19, 56 | 1L << 16, 49, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * Korean, Chinese and Kazakh (community-v2) come from hangulPinyin.c as symbol + letter, not as IPA.
     * The Chinese ids are the pocket-voices front end's own (tokensFromPhones) for 你好，花儿。,
     * the Kazakh ones its maker's (phonemize) for Сәлем, қалайсың?
     */
    @Test
    public void readersOfTheAppsOwnGiveTheVoicesIds() throws Exception {
        final PiperVoiceConfig zh = config("zh_CN-tiny_voca_f-medium", "tiny_voca_zh_f.onnx.json");
        assertTrue(zh.isSupported());
        assertEquals("pinyin", zh.reader(new java.io.File("voice")));
        assertTrue(!PiperVoiceConfig.isEspeakVoice(zh.reader(new java.io.File("voice"))));
        final List<Integer> starts = new ArrayList<>();
        assertArrayEquals(new long[] {196609, 17, 589865, 21, 852017, 196612, 21, 327732, 327714, 131105, 196613, 196610},
                TinyVoca.ids("nAiJxAaʊN, xAwFaFɻC.", zh, starts));
        assertEquals(Arrays.asList(1, 6), starts);
        final PiperVoiceConfig ko = config("ko_KR-tiny_voca_m-medium", "tiny_voca_ko_m.onnx.json");
        assertEquals("hangul", ko.reader(new java.io.File("voice")));
        assertArrayEquals(new long[] {196609, 12, 65572, 131101, 13, 65569, 196611, 13, 65572, 131102, 24, 65569, 196613, 196610},
                TinyVoca.ids("tAaBlCkAiB kAaBp̚Cs͈AiB", ko, null));
        final PiperVoiceConfig kk = config("kk_KZ-tiny_voca_f-medium", "tiny_voca_kk_f.onnx.json");
        assertEquals("kazakh", kk.reader(new java.io.File("voice")));
        assertArrayEquals(new long[] {1, 34, 59, 49, 65591, 45, 5, 25, 53, 48, 53, 52, 33, 65594, 39, 7, 2},
                TinyVoca.ids("sʲAɐAlʲAeBmʲA, kAaAlAaAjAsAɨBɕA?", kk, null));
        // A reader this version does not have is refused before the download
        assertTrue(!PiperVoiceConfig.parse("zh_CN-x-medium", resource("tiny_voca_zh_f.onnx.json")
                .replace("\"pinyin\"", "\"later\"")).isSupported());
    }

    /**
     * Tiny Vanya (region23/tiny-vanya) learned eSpeak's own Russian phonemes:
     * no respelling beyond tie bars and lone eSpeak units (FALLBACK), ɵ (ё)
     * takes the stress, and its pitch rides in the config. Ids from
     * sherpa-onnx-respin-syspin build_tinyvanya.tokenize (grade_tinyvanya.py's adapter).
     */
    @Test
    public void tinyVanyaReadsEspeakRussianAsIs() throws Exception {
        final PiperVoiceConfig c = config("ru_RU-tiny_vanya_f-medium", "tiny_vanya_f.onnx.json");
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertEquals("ru", c.espeakVoice);
        assertEquals(0, c.defaultSpeakerId);
        assertEquals(-0.173f, c.tinyVocaPitchOffset, 1e-6f);
        final Object[][] cases = {
            {"tˈy prˈɑvda dˈumʌɭ, ʃto ˈja zabˈudu",
                new long[] {1, 19, 78 | 1L << 16, 3, 17, 32, 71 | 1L << 16, 24, 20, 70, 3, 20, 83 | 1L << 16, 30, 85, 34, 5, 3, 27, 19, 80, 3, 86 | 1L << 16, 3, 26, 70, 18, 83 | 1L << 16, 20, 83, 6, 2}},
            {"jˈɵɭka u prʲitʃʲˈɑɭa, aftʌmʌbʲˈiɭʲ",
                new long[] {1, 35, 82 | 1L << 16, 34, 21, 70, 3, 83, 3, 17, 51, 76, 54, 71 | 1L << 16, 34, 70, 5, 3, 70, 23, 19, 85, 30, 85, 41, 76 | 1L << 16, 52, 6, 2}},
            {"maˈjak ɪ tsˈɛntr, dʒˈɑs",
                new long[] {1, 30, 70, 86 | 1L << 16, 21, 3, 77, 3, 36, 74 | 1L << 16, 31, 19, 32, 5, 3, 38, 71 | 1L << 16, 25, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * Vietnamese (datmt24/pocket-voices): tone * 4 + place where stress goes, a gap before every
     * syllable, also inside a word. Ids from scratch/voice-eval viet_front.py, the graded reader.
     */
    @Test
    public void vietnameseReadsTonesAndSyllables() throws Exception {
        final PiperVoiceConfig c = config("vi_VN-tiny_voca_f-medium", "tiny_voca_vi_f.onnx.json");
        assertTrue(c.isSupported());
        assertEquals("vi", c.espeakVoice);
        final Object[][] cases = {
            {"t̪ˈiɛɜŋ vˈiɛ6t̪, ɗˈɛ6p!",
                new long[] {196609, 786447, 852009, 917531, 196611, 1572878, 1638441, 1703951, 196612, 1572881, 1638432, 1703965, 196615, 196610}},
            {"fˈeɪsbʊk",
                new long[] {196609, 262157, 327711, 393261, 393236, 196611, 262155, 327718, 393240, 196613, 196610}},
            {"lˈyɔ kˈyɜɔ",
                new long[] {196609, 262163, 327713, 393260, 196611, 786456, 852001, 917548, 196613, 196610}},
            {"mˈo6t̪ tʃwˈiɛɜn",
                new long[] {196609, 1572876, 1638439, 1703951, 196611, 786454, 852012, 852009, 917522, 196613, 196610}},
            {"mˈyə2jnˈam bˈaː mˈyə7j",
                new long[] {196609, 524300, 589866, 655405, 196611, 262162, 327717, 393228, 196611, 262155, 327716, 196611, 262156, 327722, 393261, 196613, 196610}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
        final List<Integer> starts = new ArrayList<>();
        TinyVoca.ids("mˈyə2jnˈam bˈaː", c, starts);
        assertEquals(Arrays.asList(1, 9), starts);
        assertEquals("Lưo trữ, nghiên cứo, rượu, LƯo", TinyTonal.respell("Lưu trữ, nghiên cứu, rượu, LƯU"));
        // Nothing to say is not sent to the model
        assertTrue(!c.kind.hasSpeech(TinyVoca.ids("ˈ", c, null), c));
        assertTrue(c.kind.hasSpeech(TinyVoca.ids("ˈaː", c, null), c));
    }

    /** Japanese (gachimoto/tiny-voca-ja): read with its dictionary (japanese.c), never without it. */
    @Test
    public void japaneseReadsWithItsDictionary() throws Exception {
        final String json = resource("tiny_voca_ja_f.onnx.json");
        final PiperVoiceConfig c = PiperVoiceConfig.parse("ja_JP-tiny_voca_f-medium", json);
        assertTrue(c.isSupported());
        assertTrue(c.hasCompanions());
        final java.io.File dir = new java.io.File("voice");
        assertEquals(new java.io.File(dir, "japanese.dic").getPath(), c.reader(dir));
        final org.json.JSONObject without = new org.json.JSONObject(json);
        without.getJSONObject("tiny_voca").remove("files");
        assertTrue(!PiperVoiceConfig.parse("ja_JP-x-medium", without.toString()).isSupported());
        assertArrayEquals(new long[] {1, 21, 65587, 79, 82, 48, 62, 3, 37, 65598, 32, 48, 32, 51, 27, 76, 6, 2}, TinyVoca.ids("kˈæɴdʑioʊ jˈoʊmimæsɯᵝ", c, null));
        assertArrayEquals(new long[] {1, 83, 65598, 62, 5, 3, 65584, 21, 48, 32, 51, 27, 76, 21, 51, 7, 2}, TinyVoca.ids("kʲˈoʊoʊ, ˈikimæsɯᵝkæ?", c, null));
    }

    /** Italian (OfficinePixel/vocina): a double consonant is written twice, ʎ and ɲ are long between vowels. */
    @Test
    public void italianDoublesLongConsonants() throws Exception {
        final PiperVoiceConfig c = config("it_IT-tiny_voca_f-medium", "tiny_voca_it_f.onnx.json");
        assertEquals("it", c.espeakVoice);
        final Object[][] cases = {
            {"impostatsiˈonɪ dˌella famˈiʎa",
                new long[] {1, 45, 28, 17, 46, 25, 19, 42, 38, 38, 36, 65582, 29, 45, 3, 20, 131115, 32, 32, 42, 3, 23, 42, 28, 65581, 33, 33, 42, 6, 2}},
            {"ˌoɲɲɪ messˈadʒːo",
                new long[] {1, 131118, 30, 30, 45, 3, 28, 43, 25, 25, 65578, 41, 41, 46, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * French (DanielSuncost/tiny-voca-fr): its rounded front vowels take the
     * stress, and eSpeak's liaison hyphen is dropped. Ids from
     * sherpa-onnx-respin-syspin build_tinyvc.tokenize, the graded adapter.
     */
    @Test
    public void frenchStressesRoundedFrontVowels() throws Exception {
        final PiperVoiceConfig c = config("fr_FR-tiny_voca_f-medium", "tiny_voca_fr_f.onnx.json");
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertEquals("fr", c.espeakVoice);
        final Object[][] cases = {
            {"lə- bˈœf ɛt øʁˈø.",
                new long[] {1, 33, 47, 3, 18, 46 | 1L << 16, 23, 3, 39, 19, 3, 45, 34, 45 | 1L << 16, 6, 2}},
            {"yn ʁˈy tʁɛ pø kɔnˈy, ",
                new long[] {1, 44, 30, 3, 34, 44 | 1L << 16, 3, 19, 34, 39, 3, 17, 45, 3, 21, 41, 30, 44 | 1L << 16, 5, 2}},
            {"a paʁˈi.",
                new long[] {1, 40, 3, 17, 40, 34, 37 | 1L << 16, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    /**
     * Arabic (oddadmix/tiny-voca-arabic-v2.1): eSpeak's back a ("a.", whose dot
     * was read as a full stop mid-word) becomes the model's ɑ, and a doubled
     * consonant (dː, s̪ː) is written twice, as the model's front end writes shadda,
     * and ص ط (eSpeak's s̪ t̪, marked only by the dental sign) are its emphatic sˤ tˤ.
     * Ids from sherpa-onnx-respin-syspin build_tinyvc.tokenize.
     */
    @Test
    public void arabicBackVowelAndDoubledConsonants() throws Exception {
        final PiperVoiceConfig c = config("ar_JO-tiny_voca_assistant_f-medium", "tiny_voca_ar_f.onnx.json");
        assertTrue(c.kind == VoiceKind.TINY_VOCA);
        assertEquals("ar", c.espeakVoice);
        final Object[][] cases = {
            {"qˈa.ːf", new long[] {1, 24, 48 | 1L << 16, 16, 6, 2}},
            {"sˈadː ʔˈiːd", new long[] {1, 26, 41 | 1L << 16, 13, 13, 3, 38, 45 | 1L << 16, 13, 6, 2}},
            {"tˈatabːˌuʕ ʔalxˈa.ːs̪ː, ",
                new long[] {1, 28, 41 | 1L << 16, 28, 41, 12, 12, 43 | 2L << 16, 39, 3, 38, 41, 20, 31, 48 | 1L << 16, 27, 27, 5, 2}},
            {"nˈut̪quh", new long[] {1, 23, 43 | 1L << 16, 29, 24, 43, 17, 6, 2}},
        };
        for (Object[] t : cases) {
            assertArrayEquals((String) t[0], (long[]) t[1], TinyVoca.ids((String) t[0], c, null));
        }
    }

    @Test
    public void wordStartsAndUnpacking() throws Exception {
        final List<Integer> starts = new ArrayList<>();
        final long[] ids = TinyVoca.ids("ðə kˈæt, sˈæt.", config(), starts);
        assertEquals(Arrays.asList(1, 4, 9), starts);
        assertArrayEquals(new long[] {1, 26, 43, 3, 21, 51, 19, 5, 3, 27, 51, 19, 6, 2}, TinyVoca.tokens(ids));
        assertArrayEquals(new long[] {0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0}, TinyVoca.stress(ids));
    }

    @Test
    public void paceFollowsThePiperVoices() {
        assertEquals(0.876f, TinyVoca.pace(1f), 1e-4f);
        assertEquals(0.5f * 0.876f, TinyVoca.pace(0.5f), 1e-4f);      // slower: the 1.0 factor
        assertEquals(1.8f * 0.772f, TinyVoca.pace(1.8f), 1e-4f);
        assertEquals(2.57f * 0.772f, TinyVoca.pace(2.57f), 1e-4f);    // the user's 450 wpm
        assertEquals(1.15f * (0.833f + 0.808f) / 2, TinyVoca.pace(1.15f), 1e-4f);
        float last = 0f;
        for (float s = 0.3f; s < 4f; s += 0.01f) {
            final float p = TinyVoca.pace(s);
            assertTrue("faster asked must stay faster at " + s, p > last);
            last = p;
        }
    }

    /** Steady and Lively move the pitch less and more; Natural leaves the voice as it was made. */
    @Test
    public void speakingStyleMovesThePitch() {
        assertEquals(0.6f, new PiperModel.Manner(1f, 0, 0.5f, 0.5f).pitchRange(), 0f);
        assertEquals(1f, new PiperModel.Manner(1f, 0, 1f, 1f).pitchRange(), 0f);
        assertEquals(1.4f, new PiperModel.Manner(1f, 0, 1.3f, 1.25f).pitchRange(), 0f);
        assertTrue(ModelInputs.TINY_VOCA.usesStyle());
        assertFalse(ModelInputs.KITTEN.usesStyle());
    }

    @Test
    public void tinyVocaInputsAreRecognised() {
        assertTrue(ModelInputs.TINY_VOCA.matches(new java.util.HashSet<>(Arrays.asList(
                "tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range"))));
    }

    @Test
    public void emmaConfigsAreSupportedAndMatchIds() throws Exception {
        final PiperVoiceConfig enF2 = config("en_US-emma_f2-medium", "emma_en_f2.onnx.json");
        assertTrue(enF2.kind == VoiceKind.TINY_VOCA);
        assertEquals("en-us", enF2.espeakVoice);
        assertEquals(24000, enF2.sampleRate);
        assertEquals(0, enF2.defaultSpeakerId);
        assertEquals("Emma Woman 2", enF2.displayName());
        assertArrayEquals(
                new long[] {1, 31, 74, 62 | 1L << 16, 8, 2},
                TinyVoca.ids("həlˈoʊ!", enF2, null));

        final PiperVoiceConfig ru = config("ru_RU-emma-medium", "emma_ru.onnx.json");
        assertTrue(ru.kind == VoiceKind.TINY_VOCA);
        assertEquals("ru", ru.espeakVoice);
        assertEquals(24000, ru.sampleRate);
        assertEquals(0, ru.defaultSpeakerId);
        assertEquals("Emma", ru.displayName());
        assertArrayEquals(
                new long[] {1, 21, 58 | 1L << 16, 3, 17, 50, 53 | 1L << 16, 31, 23, 53, 6, 2},
                TinyVoca.ids("tˈy prˈɑvda", ru, null));
    }
}
