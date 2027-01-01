package com.animeshahilya.espeakng.piper;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/** Importing a sherpa-onnx or Piper voice the user picked (VoiceImport). */
public class VoiceImportTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void fileNamesGiveLanguageAndName() {
        VoiceImport.Hint h = VoiceImport.Hint.of("vits-piper-en_US-amy-low.tar.bz2");
        assertEquals("en", h.family);
        assertEquals("US", h.region);
        assertEquals("amy", h.slug);
        h = VoiceImport.Hint.of("vits-coqui-bn-custom_female.tar.bz2");
        assertEquals("bn", h.family);
        assertNull(h.region);
        assertEquals("custom_female", h.slug);
        h = VoiceImport.Hint.of("de_DE-thorsten-high.onnx");
        assertEquals("de", h.family);
        assertEquals("thorsten", h.slug);
        h = VoiceImport.Hint.of("amy-low.onnx");
        assertNull(h.family); // a name, not a language
        assertEquals("amy", h.slug);
        h = VoiceImport.Hint.of("model.onnx");
        assertNull(h.family);
        assertEquals("voice", h.slug);
    }

    @Test
    public void modelNameComesBeforeArchiveName() {
        // A MultiVoice export: the archive's name does not start with the voice's.
        VoiceImport.Hint h = VoiceImport.Hint.of("en_GB-jenny_dioco-medium.onnx",
                "MultiVoice-Sherpa-ONNX-vits-piper-en_GB-jenny_dioco-medium.zip");
        assertEquals("en", h.family);
        assertEquals("GB", h.region);
        assertEquals("jenny_dioco", h.slug);
        // Coqui archives name the model "model.onnx": the archive tells.
        h = VoiceImport.Hint.of("model.onnx", "vits-coqui-bn-custom_female.tar.bz2");
        assertEquals("bn", h.family);
        assertEquals("custom_female", h.slug);
    }

    private static Map<String, String> meta(String... kv) {
        final Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    public void piperTokensKeepTheirIdsAndEspeakVoice() throws Exception {
        final String tokens = "_ 0\r\n^ 1\r\n$ 2\r\n 3\r\na 14\r\nə 59\r\n";
        final JSONObject c = VoiceImport.configFromTokens(tokens, meta("model_type", "vits", "comment", "piper",
                "voice", "en-us", "sample_rate", "22050", "n_speakers", "1", "language", "English"));
        assertEquals("espeak", c.getString("phoneme_type"));
        assertEquals("en-us", c.getJSONObject("espeak").getString("voice"));
        final JSONObject ids = c.getJSONObject("phoneme_id_map");
        assertEquals(3, ids.getJSONArray(" ").getInt(0)); // the space line, CR stripped
        assertEquals(59, ids.getJSONArray("ə").getInt(0));
        VoiceImport.fillLanguage(c, VoiceImport.Hint.of("vits-piper-en_US-amy-low.tar.bz2"));
        assertEquals("en_US", c.getJSONObject("language").getString("code"));
        final PiperVoiceConfig parsed = PiperVoiceConfig.parse("en_US-amy-imported", c.toString());
        assertTrue(parsed.isSupported());
        assertEquals("Amy", parsed.displayName());
    }

    @Test
    public void coquiLetterVoicesMapPadAndEndsToTheBlank() throws Exception {
        final String tokens = "<PAD> 0\nক 1\n<BOS> 2\n<BLNK> 3\nা 4\n 5\n";
        final JSONObject c = VoiceImport.configFromTokens(tokens, meta("model_type", "vits", "comment", "coqui",
                "frontend", "characters", "add_blank", "1", "blank_id", "3", "sample_rate", "22050",
                "n_speakers", "0", "language", "Bengali"));
        assertEquals("text", c.getString("phoneme_type"));
        final JSONObject ids = c.getJSONObject("phoneme_id_map");
        assertFalse(ids.has("<PAD>"));
        assertEquals(3, ids.getJSONArray("_").getInt(0));
        assertEquals(3, ids.getJSONArray("^").getInt(0));
        assertEquals(1, c.getInt("num_speakers"));
        VoiceImport.fillLanguage(c, VoiceImport.Hint.of("vits-coqui-bn-custom_female.tar.bz2"));
        assertEquals("bn", c.getJSONObject("language").getString("family"));
        assertTrue(PiperVoiceConfig.parse("bn-custom_female-imported", c.toString()).isSupported());
    }

    @Test
    public void otherModelsAreRefused() {
        assertRefused(meta("model_type", "vits", "comment", "mms", "frontend", "characters", "add_blank", "0",
                "sample_rate", "16000"));
        assertRefused(meta("model_type", "kokoro", "sample_rate", "24000"));
        assertRefused(meta("model_type", "vits", "comment", "piper", "sample_rate", "22050")); // no voice
    }

    private static void assertRefused(Map<String, String> meta) {
        try {
            VoiceImport.configFromTokens("_ 0\n^ 1\n$ 2\na 3\n", meta);
            fail("accepted " + meta);
        } catch (VoiceImport.ImportException expected) {
            // refused
        } catch (Exception e) {
            fail(String.valueOf(e));
        }
    }

    @Test
    public void unknownLanguageIsRefused() throws Exception {
        final JSONObject c = new JSONObject().put("phoneme_type", "text");
        try {
            VoiceImport.fillLanguage(c, VoiceImport.Hint.of("model.onnx"));
            fail();
        } catch (VoiceImport.ImportException expected) {
            // refused: the settings screen then asks the user
        }
        // The language the user picked.
        VoiceImport.fillLanguage(c, VoiceImport.Hint.of("model.onnx").withFamily("bho"));
        assertEquals("bho", c.getJSONObject("language").getString("family"));
        assertEquals("bho", c.getJSONObject("language").getString("code"));
        assertEquals("ta", VoiceImport.familyOf("Tamil"));
        assertNull(VoiceImport.familyOf("Klingonese"));
    }

    @Test
    public void archivesKeepOnlyTheVoiceFiles() throws Exception {
        // (.tar.bz2 decodes natively: VoiceImportDeviceTest covers it on a phone.)
        final ByteArrayOutputStream gz = new ByteArrayOutputStream();
        final String longDir = "vits-piper-en_US-a-folder-name-well-past-the-hundred-letters-a-tar-header-holds"
                + "-for-a-file-name-so-gnu-tar-writes-it-separately/";
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(gz))) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
            put(tar, longDir + "en_US-amy-low.onnx", "weights");
            put(tar, "vits-piper-en_US-amy-low/en_US-amy-low.onnx.json", "{}");
            put(tar, "vits-piper-en_US-amy-low/tokens.txt", "_ 0\n");
            put(tar, "vits-piper-en_US-amy-low/espeak-ng-data/phontab", "x");
            put(tar, "vits-piper-en_US-amy-low/MODEL_CARD", "x");
        }
        final File staging = tmp.newFolder("gz");
        VoiceImport.unpack(new ByteArrayInputStream(gz.toByteArray()), "x.tar.gz", staging,
                new long[] {VoiceImport.MAX_BYTES});
        assertEquals(3, staging.list().length);
        assertEquals("en_US-amy-low.onnx", VoiceImport.pickModel(staging).getName());
        assertEquals("weights", new String(java.nio.file.Files.readAllBytes(
                new File(staging, "en_US-amy-low.onnx").toPath()), StandardCharsets.UTF_8));
        assertEquals("_ 0\n", new String(java.nio.file.Files.readAllBytes(
                new File(staging, "tokens.txt").toPath()), StandardCharsets.UTF_8));

        final ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipBytes)) {
            zip.putNextEntry(new ZipEntry("v/model.onnx"));
            zip.write("weights".getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("v/model.int8.onnx"));
            zip.write("w".getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("v/tokens.txt"));
            zip.write("_ 0\n".getBytes(StandardCharsets.UTF_8));
        }
        final File z = tmp.newFolder("zip");
        VoiceImport.unpack(new ByteArrayInputStream(zipBytes.toByteArray()), "v.zip", z,
                new long[] {VoiceImport.MAX_BYTES});
        assertEquals("model.onnx", VoiceImport.pickModel(z).getName()); // the larger one

        try { // another voice's model.onnx, picked with it
            VoiceImport.unpack(new ByteArrayInputStream(zipBytes.toByteArray()), "w.zip", z,
                    new long[] {VoiceImport.MAX_BYTES});
            fail("two files of one name");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_several, e.messageRes);
        }

        final File small = tmp.newFolder("small");
        try {
            VoiceImport.unpack(new ByteArrayInputStream(zipBytes.toByteArray()), "v.zip", small, new long[] {4});
            fail("over the size limit");
        } catch (java.io.IOException expected) {
            // refused
        }
    }

    private static final String PIPER_CONFIG = "{\"phoneme_type\": \"espeak\", \"phoneme_id_map\": {\"_\": [0]}}";

    private File staged(String name, String... files) throws Exception {
        final File dir = tmp.newFolder(name);
        for (int i = 0; i < files.length; i += 2) {
            java.nio.file.Files.write(new File(dir, files[i]).toPath(), files[i + 1].getBytes(StandardCharsets.UTF_8));
        }
        return dir;
    }

    @Test
    public void configIsFoundByWhatItHolds() throws Exception {
        // Hugging Face repos: config.json beside model.onnx; a browser's "(1)" copy.
        File dir = staged("hf", "model.onnx", "w", "config.json", PIPER_CONFIG);
        assertEquals("config.json", VoiceImport.pickConfig(dir, VoiceImport.pickModel(dir)).getName());
        dir = staged("browser", "en_US-amy-medium.onnx", "w", "en_US-amy-medium (1).onnx.json", PIPER_CONFIG);
        assertEquals("en_US-amy-medium (1).onnx.json",
                VoiceImport.pickConfig(dir, VoiceImport.pickModel(dir)).getName());
        // A MultiVoice export's multivoice.json is not a config; the model's own is.
        dir = staged("multivoice", "a.onnx", "w", "a.onnx.json", PIPER_CONFIG,
                "multivoice.json", "{\"voices\": []}");
        assertEquals("a.onnx.json", VoiceImport.pickConfig(dir, VoiceImport.pickModel(dir)).getName());
        // Kokoro's config.json is JSON but no Piper config.
        dir = staged("kokoro", "model.onnx", "w", "config.json", "{\"istftnet\": {}, \"vocab\": {}}");
        assertNull(VoiceImport.pickConfig(dir, VoiceImport.pickModel(dir)));
    }

    @Test
    public void mmsLanguagesAndNames() {
        // MMS writes ISO 639-3; the app keys voices by the two-letter code where there is one.
        assertEquals("en", VoiceImport.twoLetter("eng"));
        assertEquals("hi", VoiceImport.twoLetter("hin"));
        assertEquals("bho", VoiceImport.twoLetter("bho")); // none
        assertEquals("en", VoiceImport.familyOf("eng"));
        assertNull(VoiceImport.familyOf("unknown")); // willwade's Hindi says this
        // sherpa-onnx's archive names give the language alone.
        VoiceImport.Hint h = VoiceImport.Hint.of("vits-mms-hin.tar.bz2");
        assertEquals("hi", h.family);
        assertEquals(VoiceImport.Hint.NO_NAME, h.slug);
        h = VoiceImport.Hint.of("vits-mms-eng.tar.bz2");
        assertEquals("en", h.family);
        assertNull(VoiceImport.Hint.of("amy-low.onnx").family); // still a name, not a language
        assertEquals("MMS", PiperVoiceConfig.titleCase("mms"));
        assertEquals("MMS 2", PiperVoiceConfig.titleCase("mms_2"));
        assertEquals("Jenny Dioco", PiperVoiceConfig.titleCase("jenny_dioco"));
        assertEquals(" A", PiperVoiceConfig.titleCase("_a")); // one space per separator, as before
    }

    @Test
    public void namesAreReadable() {
        assertEquals("Tiny Voca Woman", PiperVoiceConfig.titleCase("tiny_voca_f"));
        assertEquals("Tiny Voca Woman 7", PiperVoiceConfig.titleCase("tiny_voca_f07"));
        assertEquals("Tiny Voca Man 2", PiperVoiceConfig.titleCase("tiny_voca_m2"));
        assertEquals("KSS", PiperVoiceConfig.titleCase("kss"));
        assertEquals("Z\u00fcrich", PiperVoiceConfig.titleCase("zuerich"));
        assertEquals("F", PiperVoiceConfig.titleCase("f")); // a name of its own, not a speaker
    }

    @Test
    public void theSameVoiceAgainIsFound() throws Exception {
        final File voices = tmp.newFolder("voices");
        final File one = new File(voices, "hi_IN-amy-imported");
        assertTrue(one.mkdirs());
        write(new File(one, PiperVoiceStore.MODEL_FILE), "weights");
        final org.json.JSONObject first = new org.json.JSONObject().put("default_speaker_id", 0);
        final File same = staged("same", PiperVoiceStore.MODEL_FILE, "weights");
        assertEquals("hi_IN-amy-imported", VoiceImport.sameVoice(voices, "hi_IN", same, first));
        assertNull(VoiceImport.sameVoice(voices, "en_US", same, first)); // one model, another language
        assertNull(VoiceImport.sameVoice(voices, "hi_IN",
                staged("other", PiperVoiceStore.MODEL_FILE, "weightz"), first)); // same length, other voice
        assertNull(VoiceImport.sameVoice(voices, "hi_IN", // one Kitten model, another voice
                staged("kitten", PiperVoiceStore.MODEL_FILE, "weights", Kitten.STYLE, "s"), first));
        assertNull(VoiceImport.sameVoice(voices, "hi_IN", same, // one model of several voices, the third
                new org.json.JSONObject().put("default_speaker_id", 2)));
        assertNull(VoiceImport.sameVoice(new File(voices, "none"), "hi_IN", same, first));
        // Later only the record of the model is left (its optimized copy speaks).
        write(new File(one, PiperVoiceStore.SOURCE_FILE),
                PiperDownloads.md5(new File(one, PiperVoiceStore.MODEL_FILE)) + "\nconfig");
        assertTrue(new File(one, PiperVoiceStore.MODEL_FILE).delete());
        assertEquals("hi_IN-amy-imported", VoiceImport.sameVoice(voices, "hi_IN", same, first));
    }

    private static void write(File f, String text) throws Exception {
        java.nio.file.Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void mmsInputsAreTold() {
        final java.util.Set<String> mms = new java.util.HashSet<>(java.util.Arrays.asList(
                "x", "x_length", "noise_scale", "length_scale", "noise_scale_w"));
        assertTrue(ModelInputs.MMS.matches(mms));
        assertFalse(ModelInputs.PIPER.matches(mms));
        final java.util.Set<String> piper = new java.util.HashSet<>(java.util.Arrays.asList(
                "input", "input_lengths", "scales", "sid"));
        assertTrue(ModelInputs.PIPER.matches(piper));
        assertFalse(ModelInputs.MMS.matches(piper));
        final java.util.Set<String> tv = new java.util.HashSet<>(java.util.Arrays.asList(
                "tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range"));
        assertTrue(ModelInputs.TINY_VOCA.matches(tv));
        final java.util.Set<String> paradee = new java.util.HashSet<>(java.util.Arrays.asList(
                "input_ids", "speed", "voice"));
        assertTrue(ModelInputs.PARADEE.matches(paradee));
    }

    private static JSONObject importMaps() throws Exception {
        return new JSONObject(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("assets/piper/import_maps.json")), StandardCharsets.UTF_8));
    }

    @Test
    public void tinyVocaModelJsonBuildsSupportedConfig() throws Exception {
        final File dir = staged("tv", "model.json", "{\"symbols\":[\"<pad>\",\"<bos>\",\"<eos>\",\"<sp>\",\".\",\"a\"],"
                + "\"sample_rate\":24000,\"hop\":256,\"voices\":[\"F2\",\"M2\"]}");
        final VoiceImport.Hint unnamed = VoiceImport.Hint.of("model.onnx", "model.onnx");
        JSONObject c = VoiceImport.configFromTinyVoca(dir, unnamed, importMaps());
        try { // it never passes for English: the user is asked
            VoiceImport.fillLanguage(c, unnamed);
            fail("language unknown");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_language, e.messageRes);
        }
        final VoiceImport.Hint hint = unnamed.withFamily("en");
        c = VoiceImport.configFromTinyVoca(dir, hint, importMaps());
        VoiceImport.fillLanguage(c, hint);
        final JSONObject ids = c.getJSONObject("phoneme_id_map");
        assertEquals(0, ids.getJSONArray("_").getInt(0));
        assertEquals(1, ids.getJSONArray("^").getInt(0));
        assertEquals(2, ids.getJSONArray("$").getInt(0));
        assertEquals("en-us", c.getJSONObject("espeak").getString("voice"));
        final PiperVoiceConfig config = PiperVoiceConfig.parse("en-x-imported", c.toString());
        assertTrue(config.isSupported() && config.kind == VoiceKind.TINY_VOCA);
        assertEquals(24000, config.sampleRate);
        assertEquals(2, config.numSpeakers);
    }

    private static Map<String, String> sorted(JSONObject o) throws Exception {
        final Map<String, String> out = new java.util.TreeMap<>();
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            final String k = it.next();
            out.put(k, o.getString(k));
        }
        return out;
    }

    /** The settings files makers publish, and what nvda-addon's naturalImport.py (graded) makes of them. */
    @Test
    public void makersTinyVocaFilesMapAsInTheNvdaAddOn() throws Exception {
        final org.json.JSONArray cases = new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("test/resources/tiny_voca_import_cases.json")), StandardCharsets.UTF_8));
        for (int i = 0; i < cases.length(); i++) {
            final JSONObject one = cases.getJSONObject(i);
            final String name = one.getString("name");
            final File dir = staged("case" + i, "settings.json", one.getString("settings"));
            final VoiceImport.Hint hint = VoiceImport.Hint.of("model.onnx", "model.onnx")
                    .withFamily(one.getString("language"));
            final JSONObject c = VoiceImport.configFromTinyVoca(dir, hint, importMaps());
            final JSONObject want = one.getJSONObject("expected");
            assertEquals(name, want.getString("voice"), c.getJSONObject("espeak").getString("voice"));
            assertEquals(name, want.getInt("speakers"), c.getInt("num_speakers"));
            for (String part : new String[] {"replace", "fallback"}) {
                assertEquals(name + " " + part, sorted(want.getJSONObject(part)),
                        sorted(c.getJSONObject("tiny_voca").getJSONObject(part)));
            }
        }
    }

    /** Paradee files as their makers publish them; nvda-addon's test reads the same cases. */
    @Test
    public void makersParadeeFilesGetAConfig() throws Exception {
        final org.json.JSONArray cases = new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("test/resources/paradee_import_cases.json")), StandardCharsets.UTF_8));
        for (int i = 0; i < cases.length(); i++) {
            final JSONObject one = cases.getJSONObject(i);
            final String name = one.getString("name");
            final File dir = tmp.newFolder("paradee" + i);
            final JSONObject files = one.getJSONObject("files");
            for (java.util.Iterator<String> it = files.keys(); it.hasNext(); ) {
                final String file = it.next();
                java.nio.file.Files.write(new File(dir, file).toPath(),
                        files.getJSONObject(file).toString().getBytes(StandardCharsets.UTF_8));
            }
            final String shared = VoiceImport.sharedLanguage(VoiceImport.paradeeVoices(dir, importMaps()).values());
            VoiceImport.Hint hint = VoiceImport.Hint.of(one.getString("model")).saying(shared);
            assertEquals(name + ": asks for the language", !one.isNull("asked"), hint.family == null);
            if (hint.family == null) {
                hint = hint.withFamily(one.getString("asked"));
            }
            final JSONObject c = VoiceImport.configFromParadee(dir, one.getBoolean("several"), hint, importMaps());
            VoiceImport.fillLanguage(c, hint);
            final JSONObject want = one.getJSONObject("expected");
            assertEquals(name, want.getString("voice"), c.getJSONObject("espeak").getString("voice"));
            assertEquals(name, want.getString("code"), c.getJSONObject("language").getString("code"));
            assertEquals(name, want.getInt("default"), c.getInt("default_speaker_id"));
            assertEquals(name, Math.max(1, want.getJSONArray("speakers").length()), c.getInt("num_speakers"));
            final JSONObject ids = c.getJSONObject("phoneme_id_map");
            for (String s : new String[] {"_", "^", "$"}) {
                assertEquals(name, 0, ids.getJSONArray(s).getInt(0));
            }
            assertEquals(name, 156, ids.getJSONArray("\u02c8").getInt(0));
            assertEquals(name, want.getJSONObject("more").length() > 0, ids.has("\u026d"));
            final PiperVoiceConfig config = PiperVoiceConfig.parse("x-paradee-imported", c.toString());
            assertTrue(name, config.isSupported() && config.kind == VoiceKind.PARADEE);
        }
    }

    /** A Japanese tiny-voca voice reads kanji with the dictionary our own Japanese voices have. */
    @Test
    public void japaneseTinyVocaBringsItsDictionary() throws Exception {
        final File dir = staged("ja", "model.json",
                "{\"symbols\":[\"<pad>\",\"<bos>\",\"<eos>\",\"<sp>\",\".\",\"a\",\"\u0255\"]}");
        final JSONObject c = VoiceImport.configFromTinyVoca(dir,
                VoiceImport.Hint.of("model.onnx").withFamily("ja"), importMaps());
        assertEquals(0, c.getJSONObject("tiny_voca").getJSONObject("replace").length());
        final JSONObject file = c.getJSONObject("tiny_voca").getJSONObject("files")
                .getJSONObject(PiperVoiceConfig.JAPANESE);
        assertEquals(com.animeshahilya.espeakng.text.KanjiReader.MD5, file.getString("md5_digest"));
        assertTrue(PiperVoiceConfig.parse("ja-x-imported", c.toString()).hasCompanions());
    }

    /** A chibi-tts Japanese voice (no ".", uses "_") auto-detects ja_yomi and attaches its companion files. */
    @Test
    public void chibiJapaneseTinyVocaUsesJaYomi() throws Exception {
        final File dir = staged("ja_yomi", "model.json",
                "{\"symbols\":[\"<pad>\",\"<bos>\",\"<eos>\",\"<sp>\",\"<unk>\",\"_\",\"?\",\"!\",\"a\",\"N\",\"cl\",\"ky\",\"ch\",\"ts\"]}");
        final JSONObject c = VoiceImport.configFromTinyVoca(dir,
                VoiceImport.Hint.of("model.onnx").withFamily("ja"), importMaps());
        final JSONObject tv = c.getJSONObject("tiny_voca");
        assertEquals(PiperVoiceConfig.JA_YOMI, tv.getString("reader"));
        assertFalse(tv.getBoolean("stress"));
        assertTrue(tv.getJSONObject("files").has(JaYomi.READING));
        assertTrue(tv.getJSONObject("files").has(JaYomi.ACCENT));
        assertTrue(tv.getJSONObject("files").has(JaYomi.META));
        final JSONObject map = c.getJSONObject("phoneme_id_map");
        assertEquals(map.getJSONArray("N").getInt(0), map.getJSONArray("\u0274").getInt(0));
        assertEquals(5, map.getJSONArray(".").getInt(0));
        assertEquals(5, map.getJSONArray(",").getInt(0));
        final PiperVoiceConfig parsed = PiperVoiceConfig.parse("ja_JP-tiny_voca_test-imported", c.toString());
        assertTrue(parsed.isSupported());
    }

    private static byte[] npy(int rows, float value) throws Exception {
        final byte[] head = ("{'descr': '<f4', 'fortran_order': False, 'shape': (" + rows + ", 256), }\n")
                .getBytes(StandardCharsets.US_ASCII);
        final java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(10 + head.length + rows * 1024)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 0x93).put("NUMPY".getBytes(StandardCharsets.US_ASCII)).put((byte) 1).put((byte) 0)
                .putShort((short) head.length).put(head);
        while (b.hasRemaining()) {
            b.putFloat(value);
        }
        return b.array();
    }

    @Test
    public void kittenVoicesBecomeSpeakers() throws Exception {
        final ByteArrayOutputStream npz = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(npz)) {
            zip.putNextEntry(new ZipEntry("anna.npy"));
            zip.write(npy(3, 1f));
            zip.putNextEntry(new ZipEntry("lukas.npy"));
            zip.write(npy(3, 2f));
        }
        final File dir = tmp.newFolder("kitten");
        // A loose .npz is kept whole, not opened as a .zip of a voice.
        VoiceImport.unpack(new ByteArrayInputStream(npz.toByteArray()), "voices_de.npz", dir,
                new long[] {VoiceImport.MAX_BYTES});
        final File styles = VoiceImport.kittenVoices(dir);
        assertNotNull(styles);
        final VoiceImport.Hint hint = VoiceImport.Hint.of("kitten_tts_2_mini.onnx").orLanguageOf(styles.getName());
        assertEquals("de", hint.family);
        final JSONObject c = VoiceImport.configFromKitten(dir, styles, hint, importMaps());
        VoiceImport.fillLanguage(c, hint);
        assertEquals("kitten", VoiceImport.slugOf(hint, c));
        final PiperVoiceConfig config = PiperVoiceConfig.parse("de-kitten-imported", c.toString());
        assertTrue(config.isSupported() && config.hasCompanions());
        assertEquals(2, config.numSpeakers);
        final Kitten.Style style = new Kitten.Style(new File(dir, Kitten.STYLE));
        assertEquals(1f, style.row(99, 0, 2)[0], 0f);
        assertEquals(2f, style.row(1, 1, 2)[255], 0f);
        assertEquals(2f, style.row(99, 1, 2)[0], 0f);
    }

    @Test
    public void makersFileNamesGiveLanguage() {
        VoiceImport.Hint h = VoiceImport.Hint.of("kitten_tts_2_nano_de.onnx");
        assertEquals("de", h.family);
        assertEquals("voice", h.slug);
        h = VoiceImport.Hint.of("tiny-voca-pt-br.onnx");
        assertEquals("pt", h.family);
        assertEquals("BR", h.region);
        assertEquals("ar", VoiceImport.Hint.of("tiny-voca-arabic-v2.1.onnx").family);
        h = VoiceImport.Hint.of("model.onnx", "model.onnx").saying("da-DK");
        assertEquals("da", h.family);
        assertEquals("DK", h.region);
        assertNull(VoiceImport.Hint.of("model.onnx", "model.onnx").saying(null).family);
        assertNull(VoiceImport.Hint.of("sam.onnx").family); // a name; Android calls it Samaritan Aramaic
        assertNull(VoiceImport.Hint.of("ada-tiny.onnx").family);
        assertEquals("ckb", VoiceImport.Hint.of("tiny-voca-ckb.onnx").family);
    }

    @Test
    public void unnamedFilesTakeTheConfigsDataset() throws Exception {
        final JSONObject config = new JSONObject("{\"dataset\": \"Jenny Dioco\"}");
        assertEquals("jenny_dioco", VoiceImport.slugOf(VoiceImport.Hint.of("model.onnx", "model.onnx"), config));
        assertEquals("amy", VoiceImport.slugOf(VoiceImport.Hint.of("en_US-amy-low.onnx", "x"), config));
        assertEquals("voice", VoiceImport.slugOf(VoiceImport.Hint.of("model.onnx", "model.onnx"),
                new JSONObject()));
    }

    @Test
    public void twoVoicesAreRefusedNotHalfImported() throws Exception {
        final File dir = staged("two", "a.onnx", "w", "a.onnx.json", PIPER_CONFIG,
                "b.onnx", "w", "b.onnx.json", PIPER_CONFIG);
        try {
            VoiceImport.pickConfig(dir, VoiceImport.pickModel(dir));
            fail("two voices");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_several, e.messageRes);
        }
        // Two loose configs for one model: which one is unknowable.
        final File loose = staged("loose", "model.onnx", "w", "x.json", PIPER_CONFIG, "y.json", PIPER_CONFIG);
        try {
            VoiceImport.pickConfig(loose, VoiceImport.pickModel(loose));
            fail("two configs");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_several, e.messageRes);
        }
    }

    @Test
    public void severalVoicesArePairedByName() throws Exception {
        final File dir = staged("several", "b.onnx", "w", "b.onnx.json", PIPER_CONFIG,
                "a.onnx", "w", "a.onnx.json", PIPER_CONFIG);
        final java.util.List<File> voices = VoiceImport.separate(dir);
        assertEquals(2, voices.size());
        assertArrayEquals(new String[] {"a.onnx", "a.onnx.json"}, sorted(voices.get(0)));
        assertArrayEquals(new String[] {"b.onnx", "b.onnx.json"}, sorted(voices.get(1)));
        // The Japanese dictionary goes with each of them
        for (File voice : VoiceImport.separate(staged("ja", "f.onnx", "w", "f.onnx.json", PIPER_CONFIG,
                "m.onnx", "w", "m.onnx.json", PIPER_CONFIG, "japanese.dic", "d"))) {
            assertTrue(new File(voice, "japanese.dic").isFile());
        }
        // A third model without its config stays, to be refused by name
        final File odd = staged("odd", "a.onnx", "w", "a.onnx.json", PIPER_CONFIG,
                "b.onnx", "w", "b.onnx.json", PIPER_CONFIG, "c.onnx", "w");
        assertEquals(3, VoiceImport.separate(odd).size());
        assertArrayEquals(new String[] {"c.onnx"}, sorted(odd));
        // One voice with a second, unpaired copy of its model is still one voice
        final File one = staged("one", "a.onnx", "w", "a.onnx.json", PIPER_CONFIG, "a.int8.onnx", "w");
        assertEquals(java.util.Collections.singletonList(one), VoiceImport.separate(one));
    }

    private static String[] sorted(File dir) {
        final String[] names = dir.list();
        java.util.Arrays.sort(names);
        return names;
    }

    @Test
    public void otherKindsAreNamed() throws Exception {
        final File empty = tmp.newFolder("empty");
        assertEquals("Kokoro", VoiceImport.otherKind(
                java.util.Collections.singletonList("kokoro-multi-lang-v1_0.tar.bz2"), empty));
        assertNull(VoiceImport.otherKind( // MMS imports (ModelInputs.MMS)
                java.util.Collections.singletonList("vits-mms-hin.tar.bz2"), empty));
        assertEquals("Older Kitten TTS", VoiceImport.otherKind(
                java.util.Collections.singletonList("kitten_tts_nano_v0_8.onnx"), empty));
        assertEquals("Kokoro", VoiceImport.otherKind(java.util.Arrays.asList("model.onnx", "config.json"),
                staged("hfkokoro", "config.json", "{\"istftnet\": {}}")));
        // Whole words only for short names; Piper and Coqui voices are not "other".
        assertNull(VoiceImport.otherKind(java.util.Collections.singletonList("vits-piper-en_US-hemms-low.tar.bz2"),
                empty));
        assertNull(VoiceImport.otherKind(java.util.Collections.singletonList("vits-coqui-bn-custom_female.tar.bz2"),
                empty));
    }

    @Test
    public void onlyAConfigIsToldApartFromNothing() throws Exception {
        assertTrue(VoiceImport.hasConfig(staged("cfg", "en_US-amy-medium.onnx.json", PIPER_CONFIG)));
        assertTrue(VoiceImport.hasConfig(staged("tok", "tokens.txt", "_ 0\n")));
        assertFalse(VoiceImport.hasConfig(staged("none", "readme.json", "{}")));
    }

    @Test
    public void largeJsonIsNotKept() throws Exception {
        final ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipBytes)) {
            zip.putNextEntry(new ZipEntry("voices.json"));
            zip.write(new byte[(int) VoiceImport.MAX_JSON_BYTES + 1]);
            zip.putNextEntry(new ZipEntry("v.onnx.json"));
            zip.write(PIPER_CONFIG.getBytes(StandardCharsets.UTF_8));
        }
        final File dir = tmp.newFolder("bigjson");
        VoiceImport.unpack(new ByteArrayInputStream(zipBytes.toByteArray()), "v.zip", dir,
                new long[] {VoiceImport.MAX_BYTES});
        assertArrayEquals(new String[] {"v.onnx.json"}, dir.list()); // and the entry after it still read
    }

    private static void put(TarArchiveOutputStream tar, String name, String text) throws Exception {
        final byte[] b = text.getBytes(StandardCharsets.UTF_8);
        final TarArchiveEntry e = new TarArchiveEntry(name);
        e.setSize(b.length);
        tar.putArchiveEntry(e);
        tar.write(b);
        tar.closeArchiveEntry();
    }

    private static byte[] zipOf(String... names) throws Exception {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (String name : names) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(1);
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** The Backup page's import takes both kinds and must tell them apart. */
    @Test
    public void naturalVoiceFilesAreToldFromEspeakOnes() throws Exception {
        final byte[] text = "language variant\nname Max\n".getBytes("UTF-8");
        assertTrue(VoiceImport.isNaturalVoiceFile("hi.onnx", new ByteArrayInputStream(text)));
        assertTrue(VoiceImport.isNaturalVoiceFile("hi.onnx.json", new ByteArrayInputStream(text)));
        assertTrue(VoiceImport.isNaturalVoiceFile("a.zip",
                new ByteArrayInputStream(zipOf("v/readme", "v/hi.onnx"))));
        assertTrue(VoiceImport.isNaturalVoiceFile("download", new ByteArrayInputStream(new byte[] {'B', 'Z', 'h'})));
        assertFalse(VoiceImport.isNaturalVoiceFile("a.zip",
                new ByteArrayInputStream(zipOf("en_dict", "voices/!v/Max"))));
        assertFalse(VoiceImport.isNaturalVoiceFile("Max", new ByteArrayInputStream(text)));
        assertFalse(VoiceImport.isNaturalVoiceFile("en_dict", new ByteArrayInputStream(new byte[0])));
        assertFalse(VoiceImport.isNaturalVoiceFile(null, new ByteArrayInputStream(text)));
    }

    // Pocket voices from "pocket-tts export-voice"

    /** A voice in its makers' layout: {@code positions} tables, {@code used} of them filled. */
    private static byte[] pocketExport(int layers, int heads, int positions, int used) throws Exception {
        final JSONObject head = new JSONObject();
        final int bytes = 2 * positions * heads * 64 * 4;
        for (int i = 0; i < layers; i++) {
            final String layer = "transformer.layers." + i + ".self_attn/";
            head.put(layer + "offset", new JSONObject().put("dtype", "I64").put("shape", new org.json.JSONArray("[1]"))
                    .put("data_offsets", new org.json.JSONArray("[0,8]")));
            head.put(layer + "cache", new JSONObject().put("dtype", "F32")
                    .put("shape", new org.json.JSONArray(new int[] {2, 1, positions, heads, 64}))
                    .put("data_offsets", new org.json.JSONArray(new int[] {8 + i * bytes, 8 + (i + 1) * bytes})));
        }
        final byte[] text = head.toString().getBytes(StandardCharsets.UTF_8);
        final java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(8 + text.length + 8 + layers * bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.putLong(text.length).put(text).putLong(used);
        for (int i = 0; i < layers; i++) {
            for (int kv = 0; kv < 2; kv++) {
                for (int p = 0; p < positions; p++) {
                    for (int d = 0; d < heads * 64; d++) {
                        out.putFloat(p < used ? i * 100 + kv * 10 + p : Float.NaN); // not filled: NaN, as theirs
                    }
                }
            }
        }
        return out.array();
    }

    private static JSONObject pocketModel() throws Exception {
        return new JSONObject(new String(java.nio.file.Files.readAllBytes(
                new File("assets/piper/import_maps.json").toPath()), StandardCharsets.UTF_8)).getJSONObject("pocket");
    }

    @Test
    public void exportedPocketVoiceKeepsWhatIsFilled() throws Exception {
        final byte[] state = VoiceImport.pocketState(pocketExport(8, 8, 5, 3), pocketModel());
        assertEquals(8 * 2 * 3 * 8 * 64 * 2, state.length);
        final java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(state).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        final int position = 8 * 64 * 2;
        assertEquals(2f, Pocket.halfToFloat(b.getShort(2 * position)), 0);
        assertEquals(10f, Pocket.halfToFloat(b.getShort(3 * position)), 0); // the values follow the filled keys
        assertEquals(712f, Pocket.halfToFloat(b.getShort(state.length - 2)), 0);
        final File voice = tmp.newFile("voice.bin");
        java.nio.file.Files.write(voice.toPath(), state);
        final JSONObject config = VoiceImport.configFromPocket(pocketModel(), "my_voice", voice);
        final PiperVoiceConfig parsed = PiperVoiceConfig.parse("en_US-my_voice-imported", config.toString());
        assertTrue(parsed.isSupported());
        assertTrue(parsed.kind == VoiceKind.POCKET);
        assertEquals("My voice", parsed.displayName().substring(0, 1) + parsed.displayName().substring(1).toLowerCase(java.util.Locale.ROOT));
    }

    @Test
    public void otherPocketModelsVoicesAreRefused() throws Exception {
        final byte[] cut = java.util.Arrays.copyOf(pocketExport(8, 8, 5, 3), 9000);
        for (byte[] file : new byte[][] {pocketExport(6, 16, 5, 3), pocketExport(8, 2, 5, 3), pocketExport(8, 8, 5, 0),
                pocketExport(8, 8, 5, 6), cut, new byte[3], new byte[100]}) {
            try {
                VoiceImport.pocketState(file, pocketModel());
                fail(file.length + " bytes were taken for a voice");
            } catch (VoiceImport.ImportException e) {
                assertEquals(com.animeshahilya.espeakng.R.string.piper_import_pocket_other, e.messageRes);
            }
        }
    }

    @Test
    public void floatsHalveAsNumpys() {
        for (int h = 0; h < 0x7c00; h++) {
            final float f = Pocket.halfToFloat((short) h);
            assertEquals(h, Pocket.floatToHalf(f));
            assertEquals((short) (h | 0x8000), Pocket.floatToHalf(-f));
            if (h < 0x7bff) { // halfway to the next: the even one
                final float next = Pocket.halfToFloat((short) (h + 1));
                assertEquals((h & 1) == 0 ? h : h + 1, Pocket.floatToHalf((float) (((double) f + next) / 2)));
            }
        }
        assertEquals(0x7c00, Pocket.floatToHalf(70000f));
    }

    private static String called(String name, byte[] head) throws Exception {
        return VoiceImport.nameByContent(name, java.util.Arrays.copyOf(head, 263), Math.min(263, head.length));
    }

    @Test
    public void filesAreKnownByTheirContent() throws Exception {
        final byte[] onnx = {8, 8, 0x12, 7, 'p', 'y', 't', 'o', 'r', 'c', 'h'};
        assertEquals("document.onnx", called("document", onnx));
        assertEquals("amy.onnx", called("amy.onnx", onnx));
        assertEquals("Linda.safetensors", called("Linda.safetensors.txt", phononVoice(512, "", 0)));
        assertEquals("1000012.safetensors", called("1000012", phononVoice(512, "", 0)));
        assertEquals("voice.json", called("voice.json", "{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("notes.txt", called("notes.txt", "a line".getBytes(StandardCharsets.UTF_8)));
        final Object[][] refused = {{"RIFF....WAVE", com.animeshahilya.espeakng.R.string.piper_import_recording},
                {"\0\0\0 ftypM4A ", com.animeshahilya.espeakng.R.string.piper_import_recording},
                {"Rar!....", com.animeshahilya.espeakng.R.string.piper_import_archive},
                {"\u0080\2.......", com.animeshahilya.espeakng.R.string.piper_import_training_file}};
        for (Object[] r : refused) {
            try {
                called("x", ((String) r[0]).getBytes(StandardCharsets.ISO_8859_1));
                fail(r[0] + " was taken");
            } catch (VoiceImport.ImportException e) {
                assertEquals(r[1], e.messageRes);
            }
        }
    }

    @Test
    public void unpackTakesCapitalsAndNamelessKittenVoices() throws Exception {
        final File staging = tmp.newFolder("staging");
        final byte[] onnx = {8, 8, 0x12, 7, 'p', 'y', 't', 'o', 'r', 'c', 'h'};
        VoiceImport.unpack(new ByteArrayInputStream(onnx), "AMY.ONNX", staging, new long[] {1 << 20});
        VoiceImport.unpack(new ByteArrayInputStream(zipOf("max.npy")), "voices", staging, new long[] {1 << 20});
        assertTrue(new File(staging, "AMY.onnx").isFile());
        assertTrue(new File(staging, "voices.npz").isFile());
        try {
            VoiceImport.unpack(new ByteArrayInputStream(zipOf("archive/data.pkl")), "amy.pth", staging, new long[] {1 << 20});
            fail("a training file was taken");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_training_file, e.messageRes);
        }
    }

    /** A Phonon voice as Gradium publishes them, {@code channels} by 125, cut short by {@code missing} bytes. */
    private static byte[] phononVoice(int channels, String encoder, int missing) {
        final int bytes = 4 * channels * 125;
        final byte[] head = ("{\"speaker_wavs\":{\"dtype\":\"F32\",\"shape\":[1," + channels + ",125],\"data_offsets\":[0,"
                + bytes + "]},\"__metadata__\":{" + encoder + "}}").getBytes(StandardCharsets.UTF_8);
        return java.nio.ByteBuffer.allocate(8 + head.length + bytes - missing).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putLong(head.length).put(head).array();
    }

    @Test
    public void phononVoicesAreToldApartAndChecked() throws Exception {
        final String ours = "\"sig\":\"ba7a5a45\",\"epoch\":\"300\"";
        assertTrue(VoiceImport.isPhononVoice(phononVoice(512, ours, 0)));
        assertTrue(VoiceImport.isPhononVoice(phononVoice(512, "", 0))); // older ones do not say
        assertFalse(VoiceImport.isPhononVoice(pocketExport(8, 8, 5, 3)));
        assertFalse(VoiceImport.isPhononVoice(new byte[3]));
        for (byte[] file : new byte[][] {phononVoice(256, ours, 0), phononVoice(512, ours, 4),
                phononVoice(512, "\"sig\":\"0e03182e\",\"epoch\":\"200\"", 0),
                phononVoice(512, "\"model_ext\":\"0e03182e@200\"", 0)}) {
            try {
                VoiceImport.isPhononVoice(file);
                fail("taken for a voice of this model");
            } catch (VoiceImport.ImportException e) {
                assertEquals(com.animeshahilya.espeakng.R.string.piper_import_phonon_other, e.messageRes);
            }
        }
    }

    private static JSONObject asset(String name) throws Exception {
        return new JSONObject(new String(java.nio.file.Files.readAllBytes(
                new File("assets/piper/" + name).toPath()), StandardCharsets.UTF_8));
    }

    /** A model as Gradium publishes it: three files that matter among others. */
    private PhononImport phononModel(String languages, File folder) throws Exception {
        final PhononImport out = new PhononImport(asset("phonon_voices.json"), asset("phonon_languages.json"));
        write(new File(folder, "model.q8.gguf"), "GGUF, the larger one");
        write(new File(folder, "model.q4k.gguf"), "GGUF");
        write(new File(folder, "config (1).json"), "{\"flow_lm\":{},\"mimi\":{},\"languages\":[" + languages
                + "],\"embeddings_ext\":[\"ba7a5a45@300\"]}");
        write(new File(folder, "tokenizer.5.0.0.json"), "{\"model\":{\"vocab\":[1]}}");
        write(new File(folder, "tokenizer.json"), "{\"model\":{\"vocab\":[]}}");
        write(new File(folder, "tokenizer_config.json"), "{\"model\":\"x\"}");
        return out;
    }

    private static String md5Of(String key) throws Exception {
        return PhononImport.fileOf(asset(key.startsWith("en") ? "phonon_voices.json" : "phonon_languages.json")
                .getJSONObject(key)).getString("md5_digest");
    }

    private static String languageOf(PhononImport.Plan plan) throws Exception {
        return plan.config.getJSONObject("language").getString("code");
    }

    @Test
    public void phononSpeaksTheLanguageOfThePickedModel() throws Exception {
        final File folder = tmp.newFolder("french");
        final File shared = tmp.newFolder("shared");
        final PhononImport phonon = phononModel("\"fr\"", folder);
        assertTrue(PhononImport.hasModel(folder));
        phonon.takeModel(folder, shared, false);
        assertEquals(0, folder.list().length);
        assertEquals(3, shared.list().length);
        final JSONObject model = phonon.picked.files.getJSONObject(PiperVoiceStore.MODEL_FILE);
        assertEquals(20, model.getInt("size_bytes"));
        assertEquals(PiperVoiceStore.sharedFileName(model.getString("md5_digest")),
                shared.list((d, n) -> n.endsWith(".onnx"))[0]);

        // A woman and a man of Gradium's when no voice was picked with it.
        final java.util.List<JSONObject> voices = phonon.voicesFor(null);
        assertEquals(2, voices.size());
        assertTrue(voices.get(0).getString("description").contains("woman"));
        assertFalse(voices.get(1).getString("description").contains("woman"));
        assertEquals("fr", voices.get(0).getJSONObject("language").getString("family"));

        final PhononImport.Plan plan = phonon.plan(md5Of("fr_FR-phonon_noemie-q8"), 256136, "b6fvjaiokjdqiti4", null);
        final PiperVoiceConfig config = PiperVoiceConfig.parse("fr_FR-noemie-imported", plan.config.toString());
        assertTrue(config.kind == VoiceKind.PHONON);
        assertEquals("Noemie", config.displayName());
        assertEquals("fr", config.languageFamily);
        assertTrue(config.companionFiles.keySet().containsAll(Phonon.FILES));
        assertEquals("", config.companionFiles.get(Phonon.CONFIG)[0]); // theirs, never fetched over
        assertEquals("", plan.model.getString("path"));
        // A voice nobody lists, or one of another language, speaks what the model speaks.
        assertEquals("fr_FR", languageOf(phonon.plan("none", 1, "mine", null)));
        assertEquals("fr_FR", languageOf(phonon.plan(md5Of("de_DE-phonon_anton-q8"), 1, "x", null)));
    }

    @Test
    public void phononModelOfSeveralLanguagesAsksOnlyWhenItMust() throws Exception {
        final File folder = tmp.newFolder("many");
        final PhononImport phonon = phononModel("\"en\",\"fr\",\"uz\"", folder);
        phonon.takeModel(folder, tmp.newFolder("store"), false);
        assertEquals("fr_FR", languageOf(phonon.plan(md5Of("fr_FR-phonon_noemie-q8"), 1, "x", null)));
        assertEquals("uz", languageOf(phonon.plan("none", 1, "mine", "uz"))); // not one of Gradium's
        assertEquals("en", phonon.voicesFor("en").get(0).getJSONObject("language").getString("family"));
        for (String language : new String[] {null, "ja"}) {
            try {
                phonon.plan("none", 1, "mine", language);
                fail("no language, or one the model has not");
            } catch (VoiceImport.ImportException e) {
                assertEquals(language == null ? com.animeshahilya.espeakng.R.string.piper_import_language
                        : com.animeshahilya.espeakng.R.string.piper_import_unsupported, e.messageRes);
                assertEquals(language == null ? 3 : 0, e.languages == null ? 0 : e.languages.size());
            }
        }
    }

    @Test
    public void phononVoiceAloneGetsTheModelOfItsLanguage() throws Exception {
        final PhononImport phonon = new PhononImport(asset("phonon_voices.json"), asset("phonon_languages.json"));
        final PhononImport.Plan hindi = phonon.plan(md5Of("hi_IN-phonon_neha-q8"), 256136, "sqgpizx5a9sgawkg", null);
        assertEquals("neha", hindi.name);
        assertEquals("hi_IN", languageOf(hindi));
        assertTrue(PiperDownloads.sharedUrl(hindi.model.getString("path"))
                .startsWith("https://modelscope.cn/models/gradium/phonon-40m-hi/resolve/"));
        final PhononImport.Plan english = phonon.plan(md5Of("en_GB-phonon_maeve-q8"), 256136, "x", null);
        assertEquals("en_GB", languageOf(english));
        assertTrue(PiperDownloads.sharedUrl(english.model.getString("path"))
                .startsWith("https://huggingface.co/gradium/phonon-31m-en/resolve/"));
        // One nobody lists could speak any of them: asked, among those only.
        try {
            phonon.plan("none", 256136, "linda", null);
            fail("guessed the language");
        } catch (VoiceImport.ImportException e) {
            assertEquals(com.animeshahilya.espeakng.R.string.piper_import_language, e.messageRes);
            assertEquals(15, e.languages.size());
        }
        final PhononImport.Plan linda = phonon.plan("none", 256136, "linda", "en");
        assertEquals("Linda", PiperVoiceConfig.parse("en_US-linda-imported", linda.config.toString()).displayName());
    }

    @Test
    public void phononModelNeedsItsFiles() throws Exception {
        for (String missing : new String[] {"config (1).json", "tokenizer"}) {
            final File folder = tmp.newFolder();
            final PhononImport phonon = phononModel("\"fr\"", folder);
            for (File f : folder.listFiles((d, n) -> n.startsWith(missing))) {
                assertTrue(f.delete());
            }
            try {
                phonon.takeModel(folder, tmp.newFolder(), false);
                fail("taken without " + missing);
            } catch (VoiceImport.ImportException e) {
                assertEquals(com.animeshahilya.espeakng.R.string.piper_import_missing_file, e.messageRes);
            }
            assertTrue(new File(folder, "model.q8.gguf").isFile());
        }
    }

    @Test
    public void phononVoicesOfOtherLanguagesAreListedRight() throws Exception {
        final String json = asset("phonon_languages.json").toString();
        final java.util.List<PiperCatalog.CatalogVoice> voices = PiperCatalog.parseCatalog(json, true, true);
        assertEquals(asset("phonon_languages.json").length(), voices.size()); // none refused
        final java.util.Set<String> languages = new java.util.TreeSet<>();
        final java.util.Set<String> models = new java.util.TreeSet<>();
        for (PiperCatalog.CatalogVoice v : voices) {
            assertTrue(v.key, v.personal && "CC BY-NC 4.0".equals(v.license) && "phonon".equals(PiperCatalog.engine(v)));
            assertEquals(v.key, PiperCatalog.phononUrl(v.modelPath), v.baseUrl + v.modelPath);
            assertTrue(v.key, v.description.matches("[A-Z].*(wo)?man.*|[A-Z].*man"));
            assertTrue(v.key, v.sampleUrl() == null || v.sampleUrl().startsWith("https://huggingface.co/gradium/phonon-voices/"));
            final PiperVoiceConfig config = PiperVoiceConfig.parse(v.key, new String(v.config, StandardCharsets.UTF_8));
            assertTrue(v.key, config.kind == VoiceKind.PHONON && config.companionFiles.keySet().containsAll(Phonon.FILES));
            languages.add(v.family);
            models.add(v.family + v.modelMd5);
        }
        assertEquals("[ar, de, es, fi, fr, hi, it, ja, ko, nl, no, pl, pt, sv]", languages.toString());
        assertEquals(14, models.size());
        assertEquals("model.gguf", called("model", "GGUFx".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void exportedPocketVoicesAreEachAVoice() throws Exception {
        final File folder = tmp.newFolder("picked");
        write(new File(folder, "anna.safetensors"), "x");
        write(new File(folder, "my german friend.safetensors"), "y");
        assertEquals(2, VoiceImport.separate(folder).size());
        final VoiceImport.Hint h = VoiceImport.Hint.named("my german friend.safetensors");
        assertEquals("en", h.family); // the model speaks English whoever's voice it is
        assertEquals("my_german_friend", h.slug);
        assertTrue(VoiceImport.isNaturalVoiceFile("anna.safetensors", new ByteArrayInputStream(new byte[] {1, 2, 3, 4})));
    }

    /** Our own Pocket files, picked as they are published: the decoder and the voice are found by those names. */
    @Test
    public void publishedPocketFilesPairUp() throws Exception {
        final File folder = tmp.newFolder("published");
        final String config = new String(java.nio.file.Files.readAllBytes(
                new File("test/resources/pocket_alba.onnx.json").toPath()), StandardCharsets.UTF_8);
        for (String name : new String[] {"a", "b"}) {
            write(new File(folder, name + ".onnx"), name);
            write(new File(folder, name + ".onnx.json"), config);
        }
        write(new File(folder, "pocket-voice-alba.bin"), "voice");
        write(new File(folder, "decoder.onnx"), "decoder");
        for (File own : VoiceImport.separate(folder).subList(0, 2)) {
            assertTrue(new File(own, "pocket-voice-alba.bin").isFile());
            assertTrue(new File(own, "decoder.onnx").isFile());
        }
    }
}
