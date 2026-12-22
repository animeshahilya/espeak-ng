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
        assertEquals(0, PiperDownloads.parseCatalog(String.format(entry, "../../files/x")).size());
        assertEquals(0, PiperDownloads.parseCatalog(entry.replace("\"md5_digest\": \"%s\"", "")).size());
        assertEquals(1, PiperDownloads.parseCatalog(
                String.format(entry, "0123456789abcdef0123456789abcdef")).size());
    }

    @Test
    public void parsesEntriesAndRejectsUnsafeKeys() throws Exception {
        final List<PiperDownloads.CatalogVoice> voices = PiperDownloads.parseCatalog(CATALOG);
        assertEquals(1, voices.size());
        final PiperDownloads.CatalogVoice v = voices.get(0);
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
        final List<PiperDownloads.CatalogVoice> voices = PiperDownloads.parseCatalog("{"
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
        assertTrue(PiperDownloads.isEnhanced(voices.get(1).quality));
        assertTrue(PiperDownloads.isLight(voices.get(3).quality));
    }

    /** base_url is honored only in the bundled list: the remote catalog cannot redirect downloads. */
    @Test
    public void baseUrlOnlyFromBundledList() throws Exception {
        final String json = "{\"ta_IN-x-medium\": {\"key\": \"ta_IN-x-medium\", \"name\": \"x\","
                + " \"language\": {\"code\": \"ta_IN\", \"family\": \"ta\"}, \"quality\": \"medium\","
                + " \"base_url\": \"https://huggingface.co/someone/voice/resolve/abc/\","
                + " \"source\": \"someone\", \"license\": \"MIT\","
                + " \"files\": {\"a.onnx\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}, \"a.onnx.json\": {\"md5_digest\": \"0123456789abcdef0123456789abcdef\"}}}}";
        final PiperDownloads.CatalogVoice remote = PiperDownloads.parseCatalog(json).get(0);
        assertEquals(PiperDownloads.REPO_BASE, remote.baseUrl);
        assertEquals(null, remote.source);
        final PiperDownloads.CatalogVoice bundled = PiperDownloads.parseCatalog(json, true).get(0);
        assertEquals("https://huggingface.co/someone/voice/resolve/abc/", bundled.baseUrl);
        assertEquals("someone", bundled.source);
        assertEquals(PiperDownloads.EXTRA_SAMPLES + bundled.key + ".mp3", bundled.sampleUrl());
        // Anything but a Hugging Face repo is dropped.
        assertEquals(0, PiperDownloads.parseCatalog(json.replace("https://huggingface.co/",
                "http://evil.example/"), true).size());
    }

    /** The shipped extras file parses, every entry is kept, and each is pinned with checksums. */
    @Test
    public void bundledExtrasParse() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperDownloads.EXTRA_CATALOG_ASSET)), "UTF-8");
        final List<PiperDownloads.CatalogVoice> voices = PiperDownloads.parseCatalog(json, true);
        assertEquals(192, voices.size()); // 188 + 3 Emma tiny-voca voices (emma-v1) + Telugu Google (int8-v7)
        // Every bundled voice stays listed, except Urdu's beside tiny-urdu-tts
        // (ONLY_KEPT): Aegis and Fasih stay bundled for installed copies.
        final List<PiperDownloads.CatalogVoice> listed = PiperDownloads.keptFirst(voices, keptAsset());
        assertEquals(voices.size() - 2, listed.size());
        final List<String> urdu = new java.util.ArrayList<>();
        for (PiperDownloads.CatalogVoice v : listed) {
            if ("ur".equals(v.family)) {
                urdu.add(v.key);
            }
        }
        assertEquals(java.util.Collections.singletonList("ur_PK-tiny_urdu-medium"), urdu);
        for (PiperDownloads.CatalogVoice v : voices) {
            if (PiperDownloads.RESPIN_SYSPIN_RELEASES.equals(v.baseUrl)) {
                // Release assets: each path starts with its tag; the MD5s pin the bytes.
                // Every model is the INT8-weight build (int8-v1; int8-v2 for the
                // voices rhasspy retrained in 2026-11, int8-v3 for the community voices
                // added 2026-11-19, int8-v4 for the voices rhasspy retrained again
                // that scored better, 2026-11-26, int8-v5 for the 2026-12-08 retrains).
                // One version of every voice: no Compact twins listed
                assertFalse(v.key, PiperDownloads.isCompact(v.quality));
                assertFalse(v.key, v.modelPath.startsWith("syspin-v2/"));
                if (v.modelPath.startsWith("int8-v1/vits-")) {
                    // SYSPIN / Rasa: one version, the Compact model under the Standard key
                    assertTrue(v.key, v.key.endsWith("-medium"));
                    assertTrue(v.key, v.modelPath.matches("int8-v1/vits-[^/]+-compact\\.onnx"));
                    assertEquals(v.key, "piper-v2/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyurdu-v1/")) {
                    // tiny-urdu-tts: a tiny-voca fine-tune with its own model and config
                    assertEquals(v.key, "tinyurdu-v1/tiny-urdu-tts.onnx", v.modelPath);
                    assertEquals(v.key, "tinyurdu-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyru-v1/")) {
                    // tiny-voca-ru: one shared two-voice Russian model, a config per voice
                    assertEquals(v.key, "tinyru-v1/tiny-voca-ru.onnx", v.modelPath);
                    assertEquals(v.key, "tinyru-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyvanya-v1/")) {
                    // Tiny Vanya: a model per voice (F1, M1), a config per voice
                    assertTrue(v.key, v.modelPath.matches("tinyvanya-v1/tiny-vanya-[fm]1\\.onnx"));
                    assertEquals(v.key, "tinyvanya-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("ckb-v1/")) {
                    // Sorani Vekol: a letter voice with its own config
                    assertEquals(v.key, "ckb-v1/vekol-ckb.onnx", v.modelPath);
                    assertEquals(v.key, "ckb-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyindic-v1/")) {
                    // RL10x Indic: one shared model for every Indian language, a config per language
                    assertEquals(v.key, "tinyindic-v1/tiny-voca-indic.onnx", v.modelPath);
                    assertEquals(v.key, "tinyindic-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyvc-v")) {
                    // community tiny-voca models: one shared model per language, a config per voice
                    final String rel = v.modelPath.substring(0, v.modelPath.indexOf('/') + 1);
                    assertTrue(v.key, rel.matches("tinyvc-v[12]/"));
                    assertEquals(v.key, rel + "tiny-voca-" + v.family + ".onnx", v.modelPath);
                    assertEquals(v.key, rel + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("paradee-v1/")) {
                    // Paradee 8M: single- or multi-speaker ONNX, a config per voice
                    assertTrue(v.key, v.modelPath.matches("paradee-v1/paradee-[a-z0-9_-]+\\.onnx"));
                    assertEquals(v.key, "paradee-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("emma-v1/")) {
                    // Emma tiny-voca: shared model per language, a config per voice
                    assertTrue(v.key, v.modelPath.matches("emma-v1/emma-(en|ru)\\.onnx"));
                    assertEquals(v.key, "emma-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith("tinyvoca-v1/")) {
                    // tiny-voca: one shared two-voice model, a config per voice
                    assertEquals(v.key, "tinyvoca-v1/tiny-voca.onnx", v.modelPath);
                    assertEquals(v.key, "tinyvoca-v1/" + v.key + ".onnx.json", v.configPath);
                } else if (v.modelPath.startsWith(PiperDownloads.KITTEN_RELEASE_PREFIX)) {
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
                    assertTrue(v.key, v.modelPath.matches("int8-v[1-7]/" + java.util.regex.Pattern.quote(v.key) + "\\.onnx"));
                    assertEquals(v.key, v.modelPath + ".json", v.configPath);
                }
            } else {
                assertTrue(v.key, v.baseUrl.matches("https://huggingface\\.co/[^/]+/[^/]+/resolve/[0-9a-f]{40}/"));
            }
            assertEquals(v.key, 32, v.modelMd5.length());
            assertTrue(v.key, v.modelSize > 5_000_000L);
            assertTrue(v.key, v.license != null && v.source != null);
        }
    }

    private static java.util.Map<String, java.util.Set<String>> keptAsset() throws Exception {
        return PiperDownloads.parseKept(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperDownloads.KEPT_ASSET)), "UTF-8"));
    }

    /** A bundled entry replaces Piper's of the same key (its INT8 copy); the rest keep their order. */
    @Test
    public void bundledEntryReplacesPipersOfTheSameKey() {
        final List<PiperDownloads.CatalogVoice> piper = new java.util.ArrayList<>();
        final List<PiperDownloads.CatalogVoice> extras = new java.util.ArrayList<>();
        for (String key : new String[] {"hi_IN-priyamvada-medium", "hi_IN-pratham-medium"}) {
            final PiperDownloads.CatalogVoice v = new PiperDownloads.CatalogVoice();
            v.key = key;
            piper.add(v);
        }
        final PiperDownloads.CatalogVoice small = new PiperDownloads.CatalogVoice();
        small.key = "hi_IN-priyamvada-medium";
        small.baseUrl = PiperDownloads.RESPIN_SYSPIN_RELEASES;
        extras.add(small);
        final List<PiperDownloads.CatalogVoice> out = PiperDownloads.mergeExtras(piper, extras);
        assertEquals(2, out.size());
        assertSame(small, out.get(0));
        assertEquals("hi_IN-pratham-medium", out.get(1).key);
    }

    /** A slow voice is listed and marked, never hidden; Light (low/x_low) voices are offered. */
    @Test
    public void slowVoicesAreMarkedNotHidden() throws Exception {
        final String json = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets", PiperDownloads.EXTRA_CATALOG_ASSET)), "UTF-8");
        int letters = 0;
        for (PiperDownloads.CatalogVoice v : PiperDownloads.parseCatalog(json, true)) {
            final boolean letter = v.modelPath.contains("/vits-");
            letters += letter ? 1 : 0;
            // SYSPIN/Rasa: slow only on a phone below flagship speed.
            assertEquals(v.key, letter, PiperDownloads.mayBeSlow(v, false));
            assertFalse(v.key, PiperDownloads.mayBeSlow(v, true));
        }
        assertTrue(letters > 10);
        assertTrue(PiperDownloads.isOffered("low"));
        assertTrue(PiperDownloads.isOffered("x_low"));
        assertFalse(PiperDownloads.isOffered("unknown"));
    }

    @Test
    public void recommendedIsTheBestGradedVoiceThatKeepsUpHere() throws Exception {
        final java.util.Map<String, java.util.Set<String>> kept = PiperDownloads.parseKept(
                "{\"ta\": [\"ta_IN-rasa_male-medium\", \"ta_IN-rasa_female-medium\"]}");
        final List<PiperDownloads.CatalogVoice> tamil = new java.util.ArrayList<>();
        for (String key : new String[] {"ta_IN-other-medium", "ta_IN-rasa_female-medium",
                "ta_IN-rasa_male-medium"}) {
            final PiperDownloads.CatalogVoice v = new PiperDownloads.CatalogVoice();
            v.key = key;
            v.family = "ta";
            tamil.add(v);
        }
        // The kept list's order is the ranking, whatever order the catalog has.
        assertEquals("ta_IN-rasa_male-medium",
                PiperDownloads.recommended(tamil, kept.get("ta"), v -> false));
        // Too slow here: the next best graded voice; none graded keeps up: none.
        assertEquals("ta_IN-rasa_female-medium", PiperDownloads.recommended(tamil, kept.get("ta"),
                v -> v.key.equals("ta_IN-rasa_male-medium")));
        assertNull(PiperDownloads.recommended(tamil, kept.get("ta"), v -> v.key.contains("rasa")));
        // A language never graded recommends nothing.
        assertNull(PiperDownloads.recommended(tamil, kept.get("hi"), v -> false));
        // RL10x Indic (tinyindic-v1, 2026-12-08), IndicConformer in one run with each language's
        // voices, two rounds: ta 1.1/1.4% vs Rasa female 2.3/3.7, kn 1.0 vs Chetan 1.7, bn 3.4/2.3
        // vs Anirban 3.1/9.6; first in te ta kn ml gu mr pa bn, the Rasa voices after it.
        for (String lang : new String[] {"te", "ta", "kn", "ml", "gu", "mr", "pa", "bn"}) {
            assertTrue(lang, keptAsset().get(lang).iterator().next().endsWith("-tiny_voca_indic-medium"));
        }
        assertTrue(keptAsset().get("ta").contains("ta_IN-rasa_male-medium"));
        assertTrue(keptAsset().get("kn").contains("kn_IN-chetan-medium"));
        // Hindi: Kitten Nano Ananya (S25 3.7% CER, PC 3.5%) over Rohan (8.6%).
        assertEquals("hi_IN-kitten_ananya-medium", keptAsset().get("hi").iterator().next());
        // Kitten Nano kitten-v2 graded first (PC, 2026-11-30): en Vincent 2.5% vs HFC 6.2%,
        // de Lukas 9.6% vs Thorsten 14.2%, pt Juliana 3.3% vs Faber 9.3%, it Davide 5.7% vs Serena 6.8%.
        assertEquals("de_DE-kitten_lukas-medium", keptAsset().get("de").iterator().next());
        assertEquals("pt_BR-kitten_juliana-medium", keptAsset().get("pt").iterator().next());
        assertEquals("it_IT-kitten_davide-medium", keptAsset().get("it").iterator().next());
        assertEquals("af_ZA-google-medium", keptAsset().get("af").iterator().next());
        assertEquals("ku_TR-berfin_renas-medium", keptAsset().get("ku").iterator().next());
        // Community tiny-voca (tinyvc-v1, 2026-12-08), graded in one run with the voices before
        // them: ar assistant female 7.8% vs ClArTTS 12.3% (with its vowel marks), es F2 4.0%
        // vs Claude 6.2%, fr F1 8.3% vs Siwis 10.5%.
        assertEquals("ar_JO-tiny_voca_assistant_f-medium", keptAsset().get("ar").iterator().next());
        assertEquals("es_ES-tiny_voca_f-medium", keptAsset().get("es").iterator().next());
        assertEquals("fr_FR-tiny_voca_f-medium", keptAsset().get("fr").iterator().next());
        assertEquals("si_LK-google-medium", keptAsset().get("si").iterator().next());
        assertEquals("sw_KE-tiny_voca_f-medium", keptAsset().get("sw").iterator().next());
        assertEquals("tr_TR-dfki-medium", keptAsset().get("tr").iterator().next());
        assertEquals("uz_UZ-cv30fd02-medium", keptAsset().get("uz").iterator().next());
    }

    @Test
    public void keptVoicesComeFirstAndNoneIsHidden() throws Exception {
        final java.util.Map<String, java.util.Set<String>> kept =
                PiperDownloads.parseKept("{\"hi\": [\"hi_IN-rohan-medium\", \"hi_IN-priyamvada-medium\"]}");
        final List<PiperDownloads.CatalogVoice> in = new java.util.ArrayList<>();
        for (String key : new String[] {"bho_IN-kajal-medium", "hi_IN-pratham-medium",
                "hi_IN-rohan-medium", "hi_IN-arjun-medium"}) {
            final PiperDownloads.CatalogVoice v = new PiperDownloads.CatalogVoice();
            v.key = key;
            v.family = key.substring(0, key.indexOf('_'));
            in.add(v);
        }
        final List<String> out = new java.util.ArrayList<>();
        for (PiperDownloads.CatalogVoice v : PiperDownloads.keptFirst(in, kept)) {
            out.add(v.key);
        }
        // Every voice stays; within Hindi the kept one first, the rest in order.
        assertEquals(java.util.Arrays.asList("bho_IN-kajal-medium", "hi_IN-rohan-medium",
                "hi_IN-pratham-medium", "hi_IN-arjun-medium"), out);
        // Several kept ones stand in their graded order, not by name.
        assertEquals(java.util.Arrays.asList("hi_IN-rohan-medium", "hi_IN-arjun-medium", "hi_IN-pratham-medium"),
                PiperDownloads.keptFirst(in.subList(1, 4), PiperDownloads.parseKept(
                        "{\"hi\": [\"hi_IN-rohan-medium\", \"hi_IN-arjun-medium\"]}"))
                        .stream().map(v -> v.key).collect(java.util.stream.Collectors.toList()));
        // English: tiny-voca read best in one run with every other engine (2026-12-22).
        assertEquals("en_US-tiny_voca_assistant_m-medium", keptAsset().get("en").iterator().next());
        // No cap on kept voices per language: the first is the recommended one.
        // Indian English Rahul and Kannada's SYSPIN pair stay (users asked back).
        assertTrue(keptAsset().get("en").contains("en_IN-rahul-medium"));
        assertTrue(keptAsset().get("kn").contains("kn_IN-vikram-medium"));
    }

    /** Voice engines: every bundled voice falls under the switch that names it. */
    @Test
    public void everyVoiceHasItsEngine() throws Exception {
        final java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        final List<PiperDownloads.CatalogVoice> voices = new java.util.ArrayList<>();
        for (String asset : new String[] {PiperDownloads.EXTRA_CATALOG_ASSET, PiperDownloads.POCKET_CATALOG_ASSET}) {
            voices.addAll(PiperDownloads.parseCatalog(new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("assets", asset)), "UTF-8"), true));
        }
        for (PiperDownloads.CatalogVoice v : voices) {
            counts.merge(PiperDownloads.engine(v), 1, Integer::sum);
        }
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(PiperDownloads.ENGINES)), counts.keySet());
        assertEquals(34, (int) counts.get("tiny_voca"));
        assertEquals(30, (int) counts.get("letters"));
        assertEquals(6, (int) counts.get("paradee"));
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
        assertEquals("Libritts R", PiperDownloads.nameFromKey("en_US-libritts_r-medium"));
        assertEquals("Amy", PiperDownloads.nameFromKey("en_US-amy-low"));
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
