package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;

import org.junit.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

public class PiperCatalogTest {

    /** Two entries in the shape of rhasspy/piper-voices' voices.json. */
    private static final String CATALOG = "{"
            + "\"hi_IN-priyamvada-medium\": {\"key\": \"hi_IN-priyamvada-medium\", \"name\": \"priyamvada\","
            + " \"language\": {\"code\": \"hi_IN\", \"family\": \"hi\", \"region\": \"IN\","
            + "  \"name_native\": \"हिन्दी\", \"name_english\": \"Hindi\","
            + "  \"country_english\": \"India\"},"
            + " \"quality\": \"medium\", \"num_speakers\": 1, \"speaker_id_map\": {},"
            + " \"files\": {"
            + "  \"hi/hi_IN/priyamvada/medium/hi_IN-priyamvada-medium.onnx\": {\"size_bytes\": 63516050,"
            + "   \"md5_digest\": \"7d5e20c2d1e72de8ed772f222e679626\"},"
            + "  \"hi/hi_IN/priyamvada/medium/hi_IN-priyamvada-medium.onnx.json\": {\"size_bytes\": 4973,"
            + "   \"md5_digest\": \"0123456789abcdef0123456789abcdef\"},"
            + "  \"hi/hi_IN/priyamvada/medium/MODEL_CARD\": {\"size_bytes\": 1, \"md5_digest\": \"x\"}},"
            + " \"aliases\": []},"
            + "\"../evil\": {\"key\": \"../evil\", \"name\": \"evil\","
            + " \"language\": {\"code\": \"en_US\", \"family\": \"en\"}, \"quality\": \"medium\","
            + " \"files\": {\"a.onnx\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}, \"a.onnx.json\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}}}"
            + "}";

    @Test
    public void rejectsMissingOrPathLikeChecksums() throws Exception {
        // The MD5 names the shared copy (shared/<md5>.onnx) and every download
        // is verified against it: no checksum or a path in it, no voice.
        final String entry = "{\"x\": {\"key\": \"x\", \"name\": \"x\","
                + " \"language\": {\"code\": \"en_US\", \"family\": \"en\"}, \"quality\": \"medium\","
                + " \"files\": {\"a.onnx\": {\"md5_digest\": \"%s\"},"
                + " \"a.onnx.json\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}}}}";
        assertEquals(0, PiperCatalog.parseCatalog(String.format(entry, "../../files/x")).size());
        assertEquals(0, PiperCatalog.parseCatalog(entry.replace("\"md5_digest\": \"%s\"", "")).size());
        assertEquals(1, PiperCatalog.parseCatalog(
                String.format(entry, "0123456789abcdef0123456789abcdef")).size());
    }

    @Test
    public void parsesEntriesAndRejectsUnsafeKeys() throws Exception {
        final List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog(CATALOG);
        assertEquals(1, voices.size());
        final PiperCatalog.CatalogVoice v = voices.get(0);
        assertEquals("hi_IN-priyamvada-medium", v.key);
        assertEquals("Priyamvada", v.displayName());
        assertEquals("hi", v.family);
        assertEquals("India", v.country);
        assertEquals(63516050L, v.modelSize);
        assertEquals("7d5e20c2d1e72de8ed772f222e679626", v.modelMd5);
        assertTrue(v.configPath.endsWith(".onnx.json"));
        assertEquals("https://rhasspy.github.io/piper-samples/samples/hi/hi_IN/priyamvada/medium/speaker_0.mp3",
                v.sampleUrl());
    }

    private static String entry(String key, String quality) {
        final String name = key.split("-")[1];
        return "\"" + key + "\": {\"key\": \"" + key + "\", \"name\": \"" + name + "\","
                + " \"language\": {\"code\": \"en_US\", \"family\": \"en\"}, \"quality\": \""
                + quality + "\", \"files\": {\"" + key + ".onnx\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}, \"" + key + ".onnx.json\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}}}";
    }

    @Test
    public void offersEveryQuality() throws Exception {
        final List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog("{"
                + entry("en_US-amy-high", "high") + ","
                + entry("en_US-amy-low", "low") + ","
                + entry("en_US-amy-x_low", "x_low") + ","
                + entry("en_US-amy-medium", "medium") + "}");
        assertEquals(4, voices.size());
        // Same voice: Standard, Enhanced, then the Light ones.
        assertEquals("en_US-amy-medium", voices.get(0).key);
        assertEquals("en_US-amy-high", voices.get(1).key);
        assertEquals("en_US-amy-low", voices.get(2).key);
        assertEquals("en_US-amy-x_low", voices.get(3).key);
        assertTrue(PiperCatalog.isEnhanced(voices.get(1).quality));
        assertTrue(PiperCatalog.isLight(voices.get(3).quality));
    }

    /** base_url is honored only in the bundled list: the remote catalog cannot redirect downloads. */
    @Test
    public void baseUrlOnlyFromBundledList() throws Exception {
        final String json = "{\"ta_IN-x-medium\": {\"key\": \"ta_IN-x-medium\", \"name\": \"x\","
                + " \"language\": {\"code\": \"ta_IN\", \"family\": \"ta\"}, \"quality\": \"medium\","
                + " \"base_url\": \"https://huggingface.co/someone/voice/resolve/abc/\","
                + " \"source\": \"someone\", \"license\": \"MIT\","
                + " \"files\": {\"a.onnx\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}, \"a.onnx.json\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}}}}";
        final PiperCatalog.CatalogVoice remote = PiperCatalog.parseCatalog(json).get(0);
        assertEquals(PiperCatalog.REPO_BASE, remote.baseUrl);
        assertEquals(null, remote.source);
        final PiperCatalog.CatalogVoice bundled = PiperCatalog.parseCatalog(json, true).get(0);
        assertEquals("https://huggingface.co/someone/voice/resolve/abc/", bundled.baseUrl);
        assertEquals("someone", bundled.source);
        assertEquals(PiperCatalog.EXTRA_SAMPLES + bundled.key + ".mp3", bundled.sampleUrl());
        // Anything but a Hugging Face repo is dropped.
        assertEquals(0, PiperCatalog.parseCatalog(json.replace("https://huggingface.co/",
                "http://evil.example/"), true).size());
    }

    /** The shipped extras file parses, every entry is kept, and each is pinned with checksums. */
    @Test
    public void bundledExtrasParse() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperCatalog.EXTRA_CATALOG_ASSET)), "UTF-8");
        final List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog(json, true);
        assertEquals(409, voices.size()); // clean open-license, ASR-graded voices only (personal moved to personal_voices.json)
        // Every bundled voice stays listed, except Urdu's beside tiny-urdu-tts
        // (ONLY_KEPT): Aegis and Fasih stay bundled for installed copies.
        final List<PiperCatalog.CatalogVoice> listed = PiperCatalog.keptFirst(voices, keptAsset());
        assertEquals(voices.size() - 2, listed.size());
        final List<String> urdu = new java.util.ArrayList<>();
        for (PiperCatalog.CatalogVoice v : listed) {
            if ("ur".equals(v.family)) {
                urdu.add(v.key);
            }
        }
        assertEquals(java.util.Arrays.asList("ur_PK-tiny_voca_f-medium", "ur_PK-tiny_voca_m-medium",
                "ur_PK-tiny_urdu-medium"), urdu);
        for (PiperCatalog.CatalogVoice v : voices) {
            if (PiperCatalog.RESPIN_SYSPIN_RELEASES.equals(v.baseUrl)) {
                // Release assets: each path starts with its tag; the MD5s pin the bytes.
                // Every model is the INT8-weight build (int8-v1; int8-v2 for the
                // voices rhasspy retrained in 2026-11, int8-v3 for the community voices
                // added 2026-11-19, int8-v4 for the voices rhasspy retrained again
                // that scored better, 2026-11-26, int8-v5 for the 2026-12-08 retrains, int8-v8 for seven more, int8-v9 for the rest
                // of Piper's own whose licence allows it).
                // One version of every voice: no Compact twins listed
                assertFalse(v.key, PiperCatalog.isCompact(v.quality));
                assertFalse(v.key, v.modelPath.startsWith("syspin-v2/"));
                if (v.modelPath.startsWith("int8-v1/vits-")) {
                    // SYSPIN / Rasa: one version, the Compact model under the Standard key
                    assertTrue(v.key, v.key.endsWith("-medium"));
                    assertTrue(v.key, v.modelPath.matches("int8-v1/vits-[^/]+-compact\\.onnx"));
                    assertEquals(v.key, "piper-v2/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.matches("int8-v9/(tiny-urdu-tts|(gu|ml)-hansda)\\.onnx")) {
                    // tiny-voca voices that were released at full size: a smaller model, the same config
                    assertTrue(v.key, v.configPath.matches("(tinyurdu-v1|community-v6)/" + java.util.regex.Pattern.quote(v.key)
                            + "\\.onnx\\.json"));
                } else if (v.modelPath.startsWith("fast-v1/")) {
                    // tiny-voca and Paradee: the quicker graphs, one model for all of a
                    // family's voices. A voice from before keeps its config in its first release.
                    assertTrue(v.key, v.modelPath.matches(
                            "fast-v1/((tiny-(voca|vanya)|emma|paradee)[a-z0-9_-]*|ru_RU-natasha-medium|el_GR-rapunzelina-medium)\\.onnx"));
                    assertTrue(v.key, v.configPath.matches("[a-z]+-v\\d/" + java.util.regex.Pattern.quote(v.key)
                            + "\\.onnx\\.json"));
                } else if (v.modelPath.startsWith("community-v1/")) {
                    // tiny-voca from other people: one model for a language's voices, a config each
                    assertTrue(v.key, v.modelPath.matches("community-v1/(tiny-ava-fa|vocina-it|tiny-voca-ja|tiny-voca-vi(-quynh-anh)?)\\.onnx"));
                    assertEquals(v.key, "community-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v2/")) {
                    assertTrue(v.key, v.modelPath.matches("community-v2/(pocket-voices-(zh|ko)|nano-uzbek|tiny-voca-(id|de|kk|f2-m2|pt)|glas-bg|ada-en)\\.onnx"));
                    // A smaller file of voices released before: their configs stay where they were
                    assertEquals(v.key, (v.modelPath.contains("f2-m2") ? "tinyvoca-v1/" : v.modelPath.endsWith("-pt.onnx") ? "tinyvc-v2/" : "community-v2/") + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v3/")) {
                    // German: one model for its three voices
                    assertEquals(v.key, "community-v3/kartoffel-piko-de.onnx", v.modelPath);
                    assertEquals(v.key, "community-v3/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v4/")) {
                    // Clean-license eSpeak-compatible tiny-voca voices from TinyVocaAndroid v1.7.0
                    assertTrue(v.key, v.modelPath.matches("community-v4/[a-z0-9-]+\\.onnx"));
                    assertEquals(v.key, "community-v4/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v5/")) {
                    // Open-license HD tiny-voca + Vocos voices (English, Kazakh)
                    assertTrue(v.key, v.modelPath.matches("community-v5/(kokoro-hd-en|tiny-voca-kk-hd)\\.onnx"));
                    assertEquals(v.key, "community-v5/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v6/")) {
                    // Round 2 ASR-graded winners from TinyVocaAndroid v1.7.0 (EN micro/48k, ES LatAm, BN, SI, GU, ML)
                    assertTrue(v.key, v.modelPath.matches("community-v6/[a-z0-9-]+\\.onnx"));
                    assertEquals(v.key, "community-v6/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v8/")) {
                    // Belarusian and Hebrew (each with a model that reads for it) and the smallest English voice
                    assertTrue(v.key, v.modelPath.matches("community-v8/(be-smallbe|he-ah|en-pico|kartoffel-nano-de)\\.onnx"));
                    // The Belarusian configs name a faster word-stress model, released after
                    assertEquals(v.key, (v.key.startsWith("be_") ? "community-v9/" : "community-v8/") + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("community-v7/")) {
                    // Japanese chibi-tts winners using on-demand chibi-yomi frontend (reading.onnx + accent.onnx + yomi.json)
                    assertTrue(v.key, v.modelPath.matches("community-v7/ja-(professor|uchinoko)\\.onnx"));
                    assertEquals(v.key, "community-v7/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("ckb-v1/")) {
                    // Sorani Vekol: a letter voice with its own config
                    assertEquals(v.key, "ckb-v1/vekol-ckb.onnx", v.modelPath);
                    assertEquals(v.key, "ckb-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("ninada-v1/")) {
                    // Ninada: letter voices, one model and config each
                    assertEquals(v.key, "ninada-v1/" + v.key + ".onnx", v.modelPath);
                    assertEquals(v.key, v.modelPath + ".json", v.configPath);
                } else if (v.key.contains("-kokoro_")) {
                    // Kokoro: one model for American and British voices
                    assertEquals(v.key, "kitten-v3/kokoro-turbo.onnx", v.modelPath);
                    assertEquals(v.key, "kitten-v3/" + v.key + ".onnx.json", v.configPath);
                } else if (v.key.contains("-kale_")) {
                    // Kale: one model for its ten voices
                    assertEquals(v.key, "kitten-v4/kale-tiny.onnx", v.modelPath);
                    assertEquals(v.key, "kitten-v4/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith(PiperCatalog.KITTEN_RELEASE_PREFIX)) {
                    // Kitten Nano: one shared model per language, a config per voice
                    final String release = "hi".equals(v.family) ? "kitten-v1/" : "kitten-v2/";
                    assertEquals(v.key, release + "kitten-2-nano-" + v.family + ".onnx", v.modelPath);
                    assertEquals(v.key, release + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.endsWith("-compact.onnx")) {
                    // Piper "high": the Compact model under the Standard key and config
                    assertTrue(v.key, v.key.endsWith("-high"));
                    assertEquals(v.key, "int8-v1/" + v.key.replace("-high", "-compact") + ".onnx", v.modelPath);
                    assertEquals(v.key, "int8-v1/" + v.key + ".onnx.json", v.configPath);
                } else {
                    // A Piper or community voice under its own key, model and
                    // config from the same release
                    assertTrue(v.key, v.modelPath.matches("int8-v[1-9]/" + java.util.regex.Pattern.quote(v.key) + "\\.onnx"));
                    assertEquals(v.key, v.modelPath + ".json", v.configPath);
                }
            } else {
                assertTrue(v.key, v.baseUrl.matches("https://huggingface\\.co/[^/]+/[^/]+/resolve/[0-9a-f]{40}/"));
            }
            assertEquals(v.key, 32, v.modelMd5.length());
            assertTrue(v.key, v.modelSize > 2_000_000L);
            assertTrue(v.key, v.license != null && v.source != null);
        }
    }

    private static java.util.Map<String, java.util.Set<String>> keptAsset() throws Exception {
        return PiperCatalog.parseKept(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperCatalog.KEPT_ASSET)), "UTF-8"));
    }

    /** A bundled entry replaces Piper's of the same key (its INT8 copy); the rest keep their order. */
    @Test
    public void bundledEntryReplacesPipersOfTheSameKey() {
        final List<PiperCatalog.CatalogVoice> piper = new java.util.ArrayList<>();
        final List<PiperCatalog.CatalogVoice> extras = new java.util.ArrayList<>();
        for (String key : new String[] {"hi_IN-priyamvada-medium", "hi_IN-pratham-medium"}) {
            final PiperCatalog.CatalogVoice v = new PiperCatalog.CatalogVoice();
            v.key = key;
            piper.add(v);
        }
        final PiperCatalog.CatalogVoice small = new PiperCatalog.CatalogVoice();
        small.key = "hi_IN-priyamvada-medium";
        small.baseUrl = PiperCatalog.RESPIN_SYSPIN_RELEASES;
        extras.add(small);
        final List<PiperCatalog.CatalogVoice> out = PiperCatalog.mergeExtras(piper, extras);
        assertEquals(2, out.size());
        assertSame(small, out.get(0));
        assertEquals("hi_IN-pratham-medium", out.get(1).key);
    }

    /** A slow voice is listed and marked, never hidden; Light (low/x_low) voices are offered. */
    @Test
    public void slowVoicesAreMarkedNotHidden() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperCatalog.EXTRA_CATALOG_ASSET)), "UTF-8");
        int letters = 0;
        for (PiperCatalog.CatalogVoice v : PiperCatalog.parseCatalog(json, true)) {
            final boolean letter = v.modelPath.contains("/vits-");
            letters += letter ? 1 : 0;
            // SYSPIN/Rasa: slow only on a phone below flagship speed.
            assertEquals(v.key, letter || PiperCatalog.isForLongReading(v), PiperCatalog.mayBeSlow(v, false));
            assertFalse(v.key, PiperCatalog.mayBeSlow(v, true));
        }
        assertTrue(letters > 10);
        assertTrue(PiperCatalog.isOffered("low"));
        assertTrue(PiperCatalog.isOffered("x_low"));
        assertFalse(PiperCatalog.isOffered("unknown"));
    }

    private static String shortKeys(int count, String home, String slow, String always) {
        final List<PiperCatalog.CatalogVoice> ranked = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            final PiperCatalog.CatalogVoice v = new PiperCatalog.CatalogVoice();
            v.key = String.valueOf((char) ('a' + i));
            v.region = i < 7 ? "US" : "GB";
            ranked.add(v);
        }
        final StringBuilder out = new StringBuilder();
        for (PiperCatalog.CatalogVoice v : PiperCatalog.shortList(ranked, home,
                v -> slow.contains(v.key), v -> always.contains(v.key))) {
            out.append(v.key);
        }
        return out.toString();
    }

    @Test
    public void aLongLanguageOpensWithItsBestFewVoices() {
        assertEquals("abcde", shortKeys(10, "US", "", ""));
        assertEquals("the ones downloading are always listed", "abcdefj", shortKeys(10, "US", "", "fj"));
        assertEquals("one from the phone's country", "abcdh", shortKeys(10, "GB", "", ""));
        assertEquals("slow ones only when nothing else is left", "bdefg", shortKeys(10, "US", "ac", ""));
        assertEquals("abcde", shortKeys(10, "US", "abcdefghij", ""));
        assertEquals("abcdefg", shortKeys(7, "US", "", ""));
        assertEquals("", shortKeys(0, "US", "", ""));
    }

    @Test
    public void recommendedIsTheBestGradedVoiceThatKeepsUpHere() throws Exception {
        final java.util.Map<String, java.util.Set<String>> kept = PiperCatalog.parseKept(
                "{\"ta\": [\"ta_IN-rasa_male-medium\", \"ta_IN-rasa_female-medium\"]}");
        final List<PiperCatalog.CatalogVoice> tamil = new java.util.ArrayList<>();
        for (String key : new String[] {"ta_IN-other-medium", "ta_IN-rasa_female-medium",
                "ta_IN-rasa_male-medium"}) {
            final PiperCatalog.CatalogVoice v = new PiperCatalog.CatalogVoice();
            v.key = key;
            v.family = "ta";
            tamil.add(v);
        }
        // The kept list's order is the ranking, whatever order the catalog has.
        assertEquals("ta_IN-rasa_male-medium",
                PiperCatalog.recommended(tamil, kept.get("ta"), v -> false));
        // Too slow here: the next best graded voice; none graded keeps up: none.
        assertEquals("ta_IN-rasa_female-medium", PiperCatalog.recommended(tamil, kept.get("ta"),
                v -> v.key.equals("ta_IN-rasa_male-medium")));
        assertNull(PiperCatalog.recommended(tamil, kept.get("ta"), v -> v.key.contains("rasa")));
        // A language never graded recommends nothing.
        assertNull(PiperCatalog.recommended(tamil, kept.get("hi"), v -> false));
        // RL10x Indic (tinyindic-v1, 2026-12-08), IndicConformer in one run with each language's
        // voices, two rounds: ta 1.1/1.4% vs Rasa female 2.3/3.7, kn 1.0 vs Chetan 1.7, bn 3.4/2.3
        // vs Anirban 3.1/9.6; first in te ta kn ml gu mr pa bn, the Rasa voices after it.
        for (String lang : new String[] {"te", "ta", "kn", "ml", "mr", "pa", "or", "sd", "mni"}) {
            assertTrue(lang, keptAsset().get(lang).iterator().next().endsWith("-tiny_voca_indic-medium"));
        }
        assertTrue(keptAsset().get("ta").contains("ta_IN-rasa_male-medium"));
        assertTrue(keptAsset().get("kn").contains("kn_IN-chetan-medium"));
        // Hindi: Kitten Nano Ananya (S25 3.7% CER, PC 3.5%) over Rohan (8.6%).
        assertEquals("hi_IN-kitten_ananya-medium", keptAsset().get("hi").iterator().next());
        // Kitten Nano kitten-v2 graded first (PC, 2026-11-30): en Vincent 2.5% vs HFC 6.2%,
        // pt Juliana 3.3% vs Faber 9.3%, it Davide 5.7% vs Serena 6.8%.
        // Kartoffel Nano s04 (2027-01-01): 5.3% vs Kartoffel Piko 7.9-9.3
        assertEquals("de_DE-tiny_voca_m4-medium", keptAsset().get("de").iterator().next());
        assertEquals("pt_BR-kitten_juliana-medium", keptAsset().get("pt").iterator().next());
        assertTrue(keptAsset().get("it").contains("it_IT-kitten_davide-medium"));
        assertEquals("it_IT-tiny_voca_f-medium", keptAsset().get("it").iterator().next());
        assertEquals("fa_IR-tiny_ava_mana-medium", keptAsset().get("fa").iterator().next());
        assertEquals("vi_VN-tiny_voca_m-medium", keptAsset().get("vi").iterator().next());
        assertEquals("af_ZA-google-medium", keptAsset().get("af").iterator().next());
        assertEquals("ku_TR-berfin_renas-medium", keptAsset().get("ku").iterator().next());
        // Community tiny-voca (tinyvc-v1, 2026-12-08), graded in one run with the voices before
        // them: ar assistant female 7.8% vs ClArTTS 12.3% (with its vowel marks), es F2 4.0%
        // vs Claude 6.2%, fr F1 8.3% vs Siwis 10.5%.
        assertEquals("ar_JO-tiny_voca_assistant_f-medium", keptAsset().get("ar").iterator().next());
        // 2026-12-31 ASR grading (Parakeet/Omnilingual/IndicConformer): es_US latam_m2 2.6% beats es_ES M 2.9%,
        // pl tiny_voca_gosia 6.6%, nl tiny_voca_f 11.2% (30.8x), uz lumo_bekzod 9.3%, bn swara_m 3.5%, si f 26.0%, gu yash 9.2%.
        assertEquals("es_US-tiny_voca_latam_m2-medium", keptAsset().get("es").iterator().next());
        assertEquals("pl_PL-tiny_voca_gosia-medium", keptAsset().get("pl").iterator().next());
        assertEquals("nl_NL-tiny_voca_f-medium", keptAsset().get("nl").iterator().next());
        assertEquals("uz_UZ-tiny_voca_lumo_bekzod-medium", keptAsset().get("uz").iterator().next());
        assertEquals("bn_IN-tiny_voca_swara_m-medium", keptAsset().get("bn").iterator().next());
        assertEquals("gu_IN-tiny_voca_yash-medium", keptAsset().get("gu").iterator().next());
        assertEquals("ja_JP-tiny_voca_professor-medium", keptAsset().get("ja").iterator().next());
        // 2026-12-23, two rounds: fr light F 7.1/9.2% vs tiny-voca F 9.0/10.7; tr Clarvia F 11.8/10.2,
        // M 15.9/8.1 vs DFKI 20.3/13.4; one round: el M 6.3 vs Joy 25.3, ur F 4.4 vs tiny-urdu 10.3.
        assertEquals("fr_FR-tiny_voca_light_f-medium", keptAsset().get("fr").iterator().next());
        assertEquals("el_GR-tiny_voca_m-medium", keptAsset().get("el").iterator().next());
        assertEquals("ur_PK-tiny_voca_f-medium", keptAsset().get("ur").iterator().next());
        assertEquals("si_LK-tiny_voca_f-medium", keptAsset().get("si").iterator().next());
        assertEquals("sw_KE-tiny_voca_f-medium", keptAsset().get("sw").iterator().next());
        assertEquals("tr_TR-tiny_voca_clarvia_f-medium", keptAsset().get("tr").iterator().next());
        // community-v2 (2026-12-26), 40 labels and 40 sentences each: zh F vs Huayan, ko M vs KSS,
        // id M vs news_tts, bg M1 vs Dimitar, uz Nilufar vs cv30fd02 (numbers in docs/natural-voices.md).
        assertEquals("zh_CN-tiny_voca_f-medium", keptAsset().get("zh").iterator().next());
        assertEquals("ko_KR-tiny_voca_m-medium", keptAsset().get("ko").iterator().next());
        assertEquals("id_ID-tiny_voca_m-medium", keptAsset().get("id").iterator().next());
        assertEquals("bg_BG-glas_m1-medium", keptAsset().get("bg").iterator().next());
        assertEquals("uz_UZ-tiny_voca_lumo_bekzod-medium", keptAsset().get("uz").iterator().next());
    }

    @Test
    public void keptVoicesComeFirstAndNoneIsHidden() throws Exception {
        final java.util.Map<String, java.util.Set<String>> kept =
                PiperCatalog.parseKept("{\"hi\": [\"hi_IN-rohan-medium\", \"hi_IN-priyamvada-medium\"]}");
        final List<PiperCatalog.CatalogVoice> in = new java.util.ArrayList<>();
        for (String key : new String[] {"bho_IN-kajal-medium", "hi_IN-pratham-medium",
                "hi_IN-rohan-medium", "hi_IN-arjun-medium"}) {
            final PiperCatalog.CatalogVoice v = new PiperCatalog.CatalogVoice();
            v.key = key;
            v.family = key.substring(0, key.indexOf('_'));
            in.add(v);
        }
        final List<String> out = new java.util.ArrayList<>();
        for (PiperCatalog.CatalogVoice v : PiperCatalog.keptFirst(in, kept)) {
            out.add(v.key);
        }
        // Every voice stays; within Hindi the kept one first, the rest in order.
        assertEquals(java.util.Arrays.asList("bho_IN-kajal-medium", "hi_IN-rohan-medium",
                "hi_IN-pratham-medium", "hi_IN-arjun-medium"), out);
        // Several kept ones stand in their graded order, not by name.
        assertEquals(java.util.Arrays.asList("hi_IN-rohan-medium", "hi_IN-arjun-medium", "hi_IN-pratham-medium"),
                PiperCatalog.keptFirst(in.subList(1, 4), PiperCatalog.parseKept(
                        "{\"hi\": [\"hi_IN-rohan-medium\", \"hi_IN-arjun-medium\"]}"))
                        .stream().map(v -> v.key).collect(java.util.stream.Collectors.toList()));
        // English: tiny-voca read best in one run with every other engine (2026-12-22).
        assertEquals("en_US-tiny_voca_assistant_m-medium", keptAsset().get("en").iterator().next());
        // No cap on kept voices per language: the first is the recommended one.
        // Indian English Rahul and Kannada's SYSPIN pair stay (users asked back).
        assertTrue(keptAsset().get("en").contains("en_IN-rahul-medium"));
        assertTrue(keptAsset().get("kn").contains("kn_IN-vikram-medium"));
    }

    /** Personal/non-commercial voices live in their own Android-only catalog and are marked personal. */
    @Test
    public void personalVoicesParseAndAreMarkedPersonal() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperCatalog.PERSONAL_CATALOG_ASSET)), "UTF-8");
        final List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog(json, true, true);
        assertEquals(9, voices.size());
        for (PiperCatalog.CatalogVoice v : voices) {
            assertTrue(v.key, v.personal);
            assertTrue(v.key, v.modelPath.matches("(fast-v1/emma-(en|ru)|phoebe-v1/phoebe-(hd-en|ru)|personal-v1/(john-anastasia-en|denis-nastya-ru))\\.onnx"));
            assertTrue(v.key, v.configPath.matches("(emma-v1|phoebe-v1|personal-v1)/" + java.util.regex.Pattern.quote(v.key) + "\\.onnx\\.json"));
            assertEquals(v.key, 32, v.modelMd5.length());
            assertTrue(v.key, v.license != null && v.source != null);
        }
    }

    /** Voice engines: every bundled voice falls under the switch that names it. */
    @Test
    public void everyVoiceHasItsEngine() throws Exception {
        final java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        final List<PiperCatalog.CatalogVoice> voices = new java.util.ArrayList<>();
        for (String asset : new String[] {PiperCatalog.EXTRA_CATALOG_ASSET, PiperCatalog.PERSONAL_CATALOG_ASSET,
                PiperCatalog.POCKET_CATALOG_ASSET, PiperCatalog.PHONON_CATALOG_ASSET, PiperCatalog.PHONON_LANGUAGES_ASSET}) {
            voices.addAll(PiperCatalog.parseCatalog(new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("assets", asset)), "UTF-8"), true,
                    PiperCatalog.PERSONAL_CATALOG_ASSET.equals(asset)));
        }
        for (PiperCatalog.CatalogVoice v : voices) {
            counts.merge(PiperCatalog.engine(v), 1, Integer::sum);
        }
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(PiperCatalog.ENGINES)), counts.keySet());
        assertEquals(132, (int) counts.get("tiny_voca")); // 76 + 25 cv4 + 2 cv5 + 16 cv6 + 2 cv7 + 5 cv8 + 2 phoebe-v1 + 4 personal-v1
        assertEquals(29, (int) counts.get("letters"));
        assertEquals(7, (int) counts.get("pocket"));
        assertEquals(9, (int) counts.get("paradee"));
        assertEquals(6, (int) counts.get("kokoro"));
        assertEquals(10, (int) counts.get("kale"));
        assertEquals(42 + 123, (int) counts.get("phonon"));
        assertEquals(6 + 42 + 123, voices.stream().filter(PiperCatalog::isForLongReading).count());
    }

    /** Phonon's voices come from their makers: every address pinned to a commit, one model for all. */
    @Test
    public void phononVoicesInstallFromTheirMakers() throws Exception {
        final List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog(new String(
                java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("assets",
                        PiperCatalog.PHONON_CATALOG_ASSET)), "UTF-8"), true);
        final java.util.Set<String> models = new java.util.HashSet<>();
        final java.util.Set<String> names = new java.util.HashSet<>();
        final java.util.Set<String> speakers = new java.util.HashSet<>();
        final String pinned = "https://huggingface\\.co/gradium/[a-z0-9-]+/resolve/[0-9a-f]{40}/.+";
        for (PiperCatalog.CatalogVoice v : voices) {
            models.add(v.modelMd5);
            names.add(v.displayName());
            assertTrue(v.key, (v.baseUrl + v.modelPath).matches(pinned));
            // Five have no recording by their makers: ours is played
            assertTrue(v.key, v.sampleUrl().matches(pinned) || v.sampleUrl().equals(PiperCatalog.EXTRA_SAMPLES + v.key + ".mp3"));
            assertFalse(v.key, v.description.isEmpty());
            assertFalse(v.key, PiperDownloads.isRetiredKey(v.key));
            final PiperVoiceConfig c = PiperVoiceConfig.parse(v.key, new String(v.config, "UTF-8"));
            assertEquals(VoiceKind.PHONON, c.kind);
            assertEquals(v.displayName(), c.displayName());
            assertTrue(v.key, c.companionFiles.keySet().containsAll(Phonon.FILES));
            for (java.util.Map.Entry<String, String[]> f : c.companionFiles.entrySet()) {
                assertTrue(v.key, PiperDownloads.sharedUrl(f.getValue()[0]).matches(pinned));
                assertTrue(v.key, PiperCatalog.isSafePath(f.getValue()[0]));
                assertEquals(v.key, v.extraFiles.get(f.getKey())[1], f.getValue()[2]);
            }
            speakers.add(c.companionFiles.get(Phonon.VOICE)[2]);
        }
        assertEquals(42, voices.size());
        assertEquals(1, models.size());
        assertEquals(42, names.size());
        assertEquals(42, speakers.size());
        assertTrue(names.contains("Phonon The Thing Under The Stairs"));
    }

    /** What reaches Phonon's engine is the text itself, whatever the script; marks alone say nothing. */
    @Test
    public void phononIdsAreTheText() {
        final Phonon p = Phonon.forText();
        assertEquals("Café, 3 \uD83D\uDE00 ok?", Phonon.text(p.ids(" Café, 3 \uD83D\uDE00 ok? ")));
        assertTrue(VoiceKind.PHONON.hasSpeech(p.ids("A"), null));
        assertFalse(VoiceKind.PHONON.hasSpeech(p.ids("...!"), null));
    }

    /** The update that removed QNN: which voice folders and NPU files go. */
    @Test
    public void retiredVoicesAndNpuLeftoversAreRecognised() {
        assertTrue(PiperDownloads.isRetiredKey("en_US-phonon_easton-medium"));
        assertTrue(PiperDownloads.isRetiredKey("hi_IN-supertonic_female_1-medium"));
        assertFalse(PiperDownloads.isRetiredKey("en_US-pocket_alba-medium"));
        assertFalse(PiperDownloads.isRetiredKey("en_US-amy-medium"));
        for (String npu : new String[] {"npu.onnx", "npu.onnx.md5", "npudec.onnx.size", "npuenc.onnx",
                "model.1.30.0.npuenc.4521.ctx.onnx", "model.1.30.0.npuenc.4521.ctx_qnn.bin",
                "model.1.30.0.npuq.1500000.onnx", "model.1.30.0.npumid.88.ort", "model.1.30.0.npuq-r4.15.failed",
                "model.1.30.0.boundary"}) {
            assertTrue(npu, PiperDownloads.isNpuLeftover(npu));
        }
        for (String kept : new String[] {"model.onnx", "model.onnx.json", "source", "model.1.30.0.enc.ort",
                "model.1.30.0.dec.ort", "model.1.30.0.whole.ort", "decoder.onnx", "voice.bin", "style.bin",
                "tokenizer.json", "pocket.json"}) {
            assertFalse(kept, PiperDownloads.isNpuLeftover(kept));
        }
    }

    @Test
    public void nameFromKey() {
        assertEquals("Libritts R", PiperCatalog.nameFromKey("en_US-libritts_r-medium"));
        assertEquals("Amy", PiperCatalog.nameFromKey("en_US-amy-low"));
    }

    @Test
    public void md5() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72",
                PiperDownloads.md5("abc".getBytes()));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void languageKeysBridgeLegacyCodes() {
        // Piper says "id", Java may say "in": both must meet at "ind".
        assertEquals(PiperVoiceStore.languageKey("id"), PiperVoiceStore.languageKey(new Locale("in")));
        assertEquals("zho", PiperVoiceStore.languageKey("zh"));
        assertEquals("zho", PiperVoiceStore.languageKey("cmn"));
        assertEquals("nor", PiperVoiceStore.languageKey("no"));
        assertEquals("nor", PiperVoiceStore.languageKey("nb"));
        assertEquals("nor", PiperVoiceStore.languageKey(new Locale("nb", "NO")));
        assertEquals("hin", PiperVoiceStore.languageKey("hi"));
        assertEquals(PiperVoiceStore.languageKey("en"), PiperVoiceStore.languageKey(Locale.US));
    }

    /** rhasspy's pt_PT-tugão: its sample and files are only found percent-encoded. */
    @Test
    public void nonAsciiUrlsArePercentEncoded() {
        assertEquals("https://rhasspy.github.io/piper-samples/samples/pt/pt_PT/tug%C3%A3o/medium/speaker_0.mp3",
                PiperDownloads.asciiUrl("https://rhasspy.github.io/piper-samples/samples/pt/pt_PT/tugão/medium/speaker_0.mp3"));
        final String plain = "https://huggingface.co/rhasspy/piper-voices/resolve/main/voices.json";
        assertSame(plain, PiperDownloads.asciiUrl(plain));
        assertEquals("a%F0%9F%98%80b", PiperDownloads.asciiUrl("a😀b"));
    }
}
