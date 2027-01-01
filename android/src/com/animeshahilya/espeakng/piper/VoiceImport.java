/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.util.FileUtils;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * A natural voice the user picked instead of downloading from the catalog:
 * a sherpa-onnx voice archive (vits-piper-*.tar.bz2, vits-coqui-*.tar.bz2),
 * a .zip or .tar.gz of one, or the files themselves (the .onnx with its
 * .onnx.json or tokens.txt). Two kinds load like the catalog's voices:
 * Piper voices (eSpeak phonemes) and Coqui VITS voices that read letters
 * (like SYSPIN), Facebook's MMS among them (its own input names, see
 * {@link ModelInputs#MMS}). Without a Piper config, one is written
 * from tokens.txt and the model's sherpa-onnx metadata, the way the
 * SYSPIN/Rasa configs were (sherpa-onnx-respin-syspin build_piper_configs.py).
 * tiny-voca voices (the .onnx with the .json that lists its symbols) and
 * KittenTTS 2 voices (the .onnx with its voices_*.npz) get a config too, and
 * so do Paradee voices (the .onnx, best with its config.json); each voice in
 * such a file is a speaker, picked in the voice's Speaker setting.
 * A Pocket TTS voice made with its makers' "export-voice" (.safetensors) needs
 * the model it was made for, which is downloaded once for all of them; so does
 * a Phonon voice (.safetensors, as Gradium publishes them).
 * Other sherpa-onnx models (Kokoro, Matcha...) take other inputs and are
 * refused.
 *
 * <p>An imported voice is an ordinary installed voice under the key
 * "&lt;language&gt;-&lt;name&gt;-imported", which no catalog lists: update
 * checks and restores pass it by, and it keeps its original model
 * ({@link PiperVoiceStore#IMPORTED_FILE}), since it could never be
 * downloaded again.
 */
public final class VoiceImport {
    private static final String TAG = "VoiceImport";
    /** Quality and key suffix of an imported voice. */
    public static final String QUALITY = "imported";
    /** Larger than any VITS voice (Piper high ~120 MB, SYSPIN ~115). */
    static final long MAX_BYTES = 1024L * 1024 * 1024;
    private static final String TOKENS = "tokens.txt";
    private static final String JSON_SUFFIX = ".json";
    private static final String ONNX_SUFFIX = ".onnx";
    private static final String NPZ_SUFFIX = ".npz";
    private static final String STATE_SUFFIX = ".safetensors";
    private static final String GGUF_SUFFIX = PhononImport.MODEL_SUFFIX;
    /** A minute of Pocket's prompt is about 25 MB; its whole model, which is no voice, over 70. */
    private static final long MAX_STATE_BYTES = 32L * 1024 * 1024;
    /** A voice config is a few kB (a multi-speaker one ~100 kB); larger .json files are kept out. */
    static final long MAX_JSON_BYTES = 4L * 1024 * 1024;

    /** Why an import failed, as a message for the user. */
    public static final class ImportException extends IOException {
        public final int messageRes;
        private final Object[] args;
        /** With {@code piper_import_language}: the only ones to choose from; null: any. */
        public List<String> languages;

        ImportException(int messageRes, String detail, Object... args) {
            super(detail);
            this.messageRes = messageRes;
            this.args = args;
        }

        public String message(Context context) {
            return context.getString(messageRes, args);
        }
    }

    private VoiceImport() {
    }

    /** What an import installed, and what it could not: {file, reason} for the user. */
    public static final class Result {
        public final List<PiperVoiceStore.Installed> voices = new java.util.ArrayList<>();
        public final List<String[]> failed = new java.util.ArrayList<>();
    }

    /** One voice's files, unpacked, checked and given a config: ready to move into the store. */
    private static final class Ready {
        final File folder;
        final String picked;
        final Hint hint;
        final JSONObject config;

        Ready(File folder, String picked, Hint hint, JSONObject config) {
            this.folder = folder;
            this.picked = picked;
            this.hint = hint;
            this.config = config;
        }
    }

    /**
     * Installs the voices in {@code uris}: archives of one voice each, or
     * voices' files. One that fails does not stop the others.
     * Blocking: off the main thread.
     *
     * @param language the language the user said the voice speaks (ISO 639,
     *                 "hi"), used only where its files do not say; null to
     *                 refuse such a voice with {@code piper_import_language},
     *                 so the caller can ask (as VoxSherpa's import does)
     * @throws ImportException if nothing was installed, or a language must be asked first
     */
    public static synchronized Result install(Context appContext, Context storageContext,
                                                                 List<Uri> uris, List<String> names,
                                                                 String language)
            throws ImportException { // synchronized: one staging folder
        if (!com.animeshahilya.espeakng.BuildConfig.NATURAL_VOICES) {
            throw new ImportException(R.string.piper_import_lite, "lite build");
        }
        final File root = new File(PiperVoiceStore.root(storageContext), "import");
        FileUtils.deleteRecursively(root);
        final File loose = new File(root, "files");
        //noinspection ResultOfMethodCallIgnored
        loose.mkdirs();
        final Result result = new Result();
        try {
            final long[] budget = {MAX_BYTES};
            final PhononImport phonon = new PhononImport(appContext);
            final java.util.Map<File, String> voices = new java.util.LinkedHashMap<>(); // folder -> archive's name
            for (int i = 0; i < uris.size(); i++) {
                final File staging = new File(root, "pick" + i);
                //noinspection ResultOfMethodCallIgnored
                staging.mkdirs();
                final InputStream opened;
                try {
                    opened = appContext.getContentResolver().openInputStream(uris.get(i));
                } catch (SecurityException | java.io.FileNotFoundException e) {
                    // The sending app's permission ended or never covered it: not a damaged file.
                    throw new ImportException(R.string.piper_import_unreadable, String.valueOf(e));
                }
                try (InputStream in = opened) {
                    if (in != null) {
                        unpack(in, names.get(i), staging, budget);
                    }
                } catch (ImportException e) {
                    if (uris.size() == 1) {
                        throw e;
                    }
                    result.failed.add(new String[] {names.get(i), e.message(appContext)});
                    continue;
                }
                if (!PhononImport.hasModel(staging) && (voiceStates(staging).length > 0
                        || onnxCount(staging) > 0 && (hasConfig(staging) || kittenVoices(staging) != null))) {
                    for (File folder : separate(staging)) {
                        voices.put(folder, names.get(i));
                    }
                } else if (uris.size() > 1 && FileUtils.isEmptyDir(staging)) {
                    voices.put(staging, names.get(i)); // nothing of a voice in it: said, not passed over
                } else {
                    moveInto(staging, loose);
                }
            }
            if (PhononImport.hasModel(loose)) {
                if (!Phonon.isAvailable()) {
                    throw new ImportException(R.string.piper_import_unsupported, "no Phonon engine");
                }
                phonon.takeModel(loose, PiperVoiceStore.sharedDir(storageContext), true);
                if (voices.isEmpty() && FileUtils.isEmptyDir(loose)) {
                    for (JSONObject v : phonon.voicesFor(language)) {
                        fetchPhononVoice(storageContext, v, loose);
                    }
                }
            }
            final String[] rest = loose.list();
            if (voices.isEmpty() && !result.failed.isEmpty() && (rest == null || rest.length == 0)) {
                return result; // every file was refused, each with its reason
            }
            if (voices.isEmpty() || (rest != null && rest.length > 0)) {
                for (File folder : separate(loose)) {
                    voices.put(folder, uris.size() == 1 ? names.get(0) : null);
                }
            }
            final List<Ready> ready = new java.util.ArrayList<>();
            ImportException first = null;
            for (java.util.Map.Entry<File, String> v : voices.entrySet()) {
                try {
                    ready.add(prepare(appContext, storageContext, v.getKey(), v.getValue(), names, language, phonon));
                } catch (ImportException e) {
                    if (e.messageRes == R.string.piper_import_language && language == null) {
                        throw e; // asked before anything is installed, so the retry repeats nothing
                    }
                    first = first != null ? first : e;
                    result.failed.add(new String[] {nameOf(v.getKey(), v.getValue()), e.message(appContext)});
                }
            }
            if (ready.isEmpty() && first != null && voices.size() == 1) {
                throw first; // it says what is wrong itself
            }
            for (Ready r : ready) {
                try {
                    result.voices.add(store(appContext, storageContext, r));
                } catch (ImportException e) {
                    if (voices.size() == 1) {
                        throw e;
                    }
                    result.failed.add(new String[] {r.picked, e.message(appContext)});
                }
            }
            return result;
        } catch (ImportException e) {
            throw e;
        } catch (JSONException | IOException | RuntimeException e) {
            Log.w(TAG, "Import failed", e);
            throw new ImportException(R.string.piper_import_failed, String.valueOf(e));
        } finally {
            FileUtils.deleteRecursively(root);
        }
    }

    private static void move(File from, File to) throws IOException {
        java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** Moves the files in {@code from} to {@code to}; two models of one name are refused, as in one archive. */
    private static void moveInto(File from, File to) throws IOException {
        final File[] files = from.listFiles();
        for (File f : files != null ? files : new File[0]) {
            final File dest = new File(to, f.getName());
            if (dest.exists() && !f.getName().endsWith(JSON_SUFFIX)) {
                throw new ImportException(R.string.piper_import_several, "two files named " + f.getName());
            }
            move(f, dest);
        }
    }

    /**
     * The voices in one folder, each in a folder of its own: every model
     * with its own config ("x.onnx" and "x.onnx.json") is one. Files that do
     * not pair up stay together, for {@link #prepare} to take or refuse.
     */
    static List<File> separate(File folder) throws IOException {
        final List<File> out = new java.util.ArrayList<>();
        for (File state : voiceStates(folder)) {
            final File own = ownFolder(folder, out);
            move(state, new File(own, state.getName()));
            out.add(own);
        }
        if (!out.isEmpty() && FileUtils.isEmptyDir(folder)) {
            return out;
        }
        final File[] models = folder.listFiles((d, n) -> n.endsWith(ONNX_SUFFIX)
                && piperConfig(new File(d, n + JSON_SUFFIX)) != null);
        if (models == null || models.length < 2) {
            out.add(folder);
            return out;
        }
        java.util.Arrays.sort(models);
        for (File m : models) {
            final File own = ownFolder(folder, out);
            final File config = new File(own, m.getName() + JSON_SUFFIX);
            move(new File(folder, m.getName() + JSON_SUFFIX), config);
            move(m, new File(own, m.getName()));
            final Map<String, JSONObject> beside = companions(piperConfig(config));
            beside.put(PiperVoiceConfig.JAPANESE, new JSONObject());
            for (Map.Entry<String, JSONObject> c : beside.entrySet()) {
                final File file = companion(folder, c.getKey(), c.getValue()); // may serve several voices
                if (file != null) {
                    java.nio.file.Files.copy(file.toPath(), new File(own, file.getName()).toPath());
                }
            }
            out.add(own);
        }
        if (onnxCount(folder) > 0 || hasConfig(folder)) {
            out.add(folder);
        }
        return out;
    }

    private static File ownFolder(File folder, List<File> made) throws IOException {
        final File own = new File(folder.getParentFile(), folder.getName() + "-" + made.size());
        if (!own.isDirectory() && !own.mkdirs()) {
            throw new IOException("Cannot create " + own);
        }
        return own;
    }

    /** A config's files beside the model (Pocket's, Kitten's style, a dictionary) by name, wherever its engine lists them. */
    private static Map<String, JSONObject> companions(JSONObject config) {
        final Map<String, JSONObject> out = new java.util.LinkedHashMap<>();
        for (String engine : new String[] {"pocket", "phonon", "kitten", "tiny_voca"}) {
            final JSONObject block = config == null ? null : config.optJSONObject(engine);
            final JSONObject files = block == null ? null : block.optJSONObject("files");
            for (java.util.Iterator<String> it = files == null ? java.util.Collections.emptyIterator() : files.keys();
                 it.hasNext(); ) {
                final String name = it.next();
                if (files.optJSONObject(name) != null) {
                    out.put(name, files.optJSONObject(name));
                }
            }
        }
        return out;
    }

    /** A companion among the picked files, under its own name or the one it is published as; null if not picked. */
    private static File companion(File folder, String name, JSONObject info) {
        final String path = info.optString("path");
        for (String n : new String[] {name, path.substring(path.lastIndexOf('/') + 1)}) {
            final File f = new File(folder, n);
            if (!n.isEmpty() && f.isFile()) {
                return f;
            }
        }
        return null;
    }

    /**
     * Puts the picked companions under the names the voice loads them by, and
     * records what they are; one not picked is downloaded after, if our
     * releases have it ({@link PiperDownloads#fetchCompanionFiles}).
     */
    private static java.util.Set<String> placeCompanions(File staging, JSONObject config)
            throws IOException, JSONException {
        final Map<String, JSONObject> wanted = companions(config);
        for (Map.Entry<String, JSONObject> c : wanted.entrySet()) {
            final File picked = companion(staging, c.getKey(), c.getValue());
            if (picked == null) {
                if (c.getValue().optString("path").isEmpty()) {
                    throw new ImportException(R.string.piper_import_missing_file, "no " + c.getKey(), c.getKey());
                }
                continue;
            }
            final File file = new File(staging, c.getKey());
            if (!picked.equals(file)) {
                move(picked, file);
            }
            final String md5 = PiperDownloads.md5(file);
            if (!md5.equalsIgnoreCase(c.getValue().optString("md5_digest"))) {
                c.getValue().put("path", ""); // not the published one: never replaced by it
            }
            c.getValue().put("size_bytes", file.length()).put("md5_digest", md5);
        }
        return wanted.keySet();
    }

    // Voices without their model: Pocket's from "pocket-tts export-voice", and Phonon's

    private static File[] voiceStates(File folder) {
        final File[] files = folder.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(STATE_SUFFIX));
        if (files == null) {
            return new File[0];
        }
        java.util.Arrays.sort(files);
        return files;
    }

    /** What a .safetensors file says it holds; its data follows. */
    private static JSONObject stateHeader(byte[] file) throws JSONException {
        final long length = file.length < 8 ? 0
                : java.nio.ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
        if (length <= 0 || length > file.length - 8) {
            throw new JSONException("header " + length);
        }
        return new JSONObject(new String(file, 8, (int) length, StandardCharsets.UTF_8));
    }

    /** Whether the file is a Phonon voice; one this app's model cannot use is refused. */
    static boolean isPhononVoice(byte[] file) throws ImportException {
        String problem;
        try {
            final JSONObject head = stateHeader(file);
            if (!Phonon.isVoice(head)) {
                return false;
            }
            problem = Phonon.voiceProblem(head,
                    file.length - 8 - java.nio.ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong());
        } catch (JSONException e) {
            return false; // no such file at all: pocketState says so
        }
        if (problem != null) {
            throw new ImportException(R.string.piper_import_phonon_other, problem);
        }
        return true;
    }

    /**
     * Pocket's voice.bin from the voice its makers' tool writes: the model's
     * memory after hearing the speaker, one "...layers.N.self_attn/cache" table
     * per layer [2, 1, positions, heads, size], of which "offset" are filled.
     * As sherpa-onnx-respin-syspin build_pocket.py voice_cache: the same bytes
     * for the voices we ship.
     *
     * @throws ImportException when it is no such voice, or one for another Pocket model
     */
    static byte[] pocketState(byte[] file, JSONObject pocket) throws ImportException {
        try {
            final java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            final JSONObject head = stateHeader(file);
            final int data = 8 + (int) in.getLong();
            final int layers = pocket.getInt("layers");
            final int heads = pocket.getInt("heads");
            final int size = pocket.getInt("head_dim");
            final java.util.TreeMap<Integer, String> names = new java.util.TreeMap<>();
            for (java.util.Iterator<String> it = head.keys(); it.hasNext(); ) {
                final String name = it.next();
                final Matcher m = POCKET_LAYER.matcher(name);
                if (m.find()) {
                    names.put(Integer.parseInt(m.group(1)), name);
                }
            }
            if (names.size() != layers) {
                throw new JSONException(names.size() + " layers");
            }
            int filled = -1;
            java.nio.ByteBuffer out = null;
            for (String name : names.values()) {
                final JSONObject cache = head.getJSONObject(name);
                final JSONArray shape = cache.getJSONArray("shape");
                final boolean half = "F16".equals(cache.getString("dtype"));
                if (shape.length() != 5 || shape.getInt(0) != 2 || shape.getInt(1) != 1 || shape.getInt(3) != heads
                        || shape.getInt(4) != size || !half && !"F32".equals(cache.getString("dtype"))) {
                    throw new JSONException(name + " " + cache);
                }
                final JSONObject offset = head.getJSONObject(name.substring(0, name.length() - "cache".length()) + "offset");
                final int positions = shape.getInt(2);
                final long used = in.getLong(data + offset.getJSONArray("data_offsets").getInt(0));
                if (used < 1 || used > positions || filled != -1 && filled != used) {
                    throw new JSONException("offset " + used + " of " + positions);
                }
                if (out == null) {
                    filled = (int) used;
                    out = java.nio.ByteBuffer.allocate(Math.multiplyExact(4 * layers * heads * size, filled))
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                }
                final int start = data + cache.getJSONArray("data_offsets").getInt(0);
                final int width = half ? 2 : 4;
                for (int kv = 0; kv < 2; kv++) {
                    final int from = start + kv * positions * heads * size * width;
                    for (int i = 0; i < filled * heads * size; i++) {
                        final short value = half ? in.getShort(from + i * 2) : Pocket.floatToHalf(in.getFloat(from + i * 4));
                        if ((value & 0x7c00) == 0x7c00) {
                            throw new JSONException("not a number in " + name);
                        }
                        out.putShort(value);
                    }
                }
            }
            return out.array();
        } catch (JSONException | IndexOutOfBoundsException | java.nio.BufferUnderflowException
                 | ArithmeticException e) {
            throw new ImportException(R.string.piper_import_pocket_other, String.valueOf(e),
                    pocket.optString("model"));
        }
    }

    private static final Pattern POCKET_LAYER = Pattern.compile("layers\\.(\\d{1,3})\\.self_attn/cache$");

    /** The config of a Pocket voice made with its makers' tool; {@code voice} is its voice.bin. */
    static JSONObject configFromPocket(JSONObject pocket, String name, File voice) throws IOException, JSONException {
        final JSONObject files = new JSONObject(pocket.getJSONObject("files").toString());
        files.put(Pocket.VOICE, new JSONObject().put("path", "").put("size_bytes", voice.length())
                .put("md5_digest", PiperDownloads.md5(voice)));
        return new JSONObject().put("phoneme_type", VoiceKind.POCKET.phonemeType).put("dataset", name)
                .put("audio", new JSONObject().put("sample_rate", pocket.getInt("sample_rate")).put("quality", QUALITY))
                .put("language", new JSONObject().put("code", "en_US").put("family", "en").put("region", "US")
                        .put("name_english", "English").put("name_native", "English"))
                .put("num_speakers", 1).put("speaker_id_map", new JSONObject())
                .put("inference", new JSONObject().put("noise_scale", 0.667).put("length_scale", 1.0).put("noise_w", 0.8))
                .put("pocket", new JSONObject().put("voice", name).put("model", pocket.getString("model")).put("files", files));
    }

    /** One of Gradium's voices, for a model that came without any. */
    private static void fetchPhononVoice(Context storageContext, JSONObject voice, File folder)
            throws IOException, JSONException {
        final JSONObject file = PhononImport.fileOf(voice);
        final File shared;
        try {
            shared = PiperDownloads.fetchShared(storageContext, file.getString("path"), file.getString("md5_digest"),
                    file.getLong("size_bytes"), ".bin");
        } catch (IOException e) {
            throw new ImportException(R.string.piper_import_missing_file, String.valueOf(e), "default-voice.safetensors");
        }
        java.nio.file.Files.copy(shared.toPath(),
                new File(folder, Hint.slug(voice.getString("name")) + STATE_SUFFIX).toPath());
    }

    /** One voice that came without its model, which was picked too or is downloaded here, once for all of them. */
    private static Ready prepareState(Context appContext, Context storageContext, File staging, File state,
                                      String archive, String language, PhononImport imported)
            throws IOException, JSONException {
        final JSONObject pocket = maps(appContext).getJSONObject("pocket");
        if (state.length() > MAX_STATE_BYTES) {
            throw new ImportException(R.string.piper_import_pocket_other, state.length() + " bytes",
                    pocket.getString("model"));
        }
        final byte[] made = java.nio.file.Files.readAllBytes(state.toPath());
        Hint hint = Hint.named(state.getName());
        final boolean phonon = isPhononVoice(made);
        final File voice = new File(staging, phonon ? Phonon.VOICE : Pocket.VOICE);
        FileUtils.write(voice, phonon ? made : pocketState(made, pocket));
        final JSONObject config;
        final JSONObject model;
        if (phonon) {
            if (!Phonon.isAvailable()) {
                throw new ImportException(R.string.piper_import_unsupported, "no Phonon engine");
            }
            final PhononImport.Plan plan = imported.plan(PiperDownloads.md5(voice), voice.length(), hint.slug, language);
            hint = Hint.named(plan.name);
            config = plan.config;
            model = plan.model;
        } else {
            config = configFromPocket(pocket, hint.slug, voice);
            model = pocket.getJSONObject("onnx");
        }
        //noinspection ResultOfMethodCallIgnored
        state.delete();
        final Map<String, JSONObject> files = new java.util.LinkedHashMap<>(companions(config));
        files.remove(voice.getName());
        files.put(PiperVoiceStore.MODEL_FILE, model);
        long bytes = 0;
        for (JSONObject f : files.values()) {
            bytes += f.getLong("size_bytes");
        }
        for (Map.Entry<String, JSONObject> f : files.entrySet()) {
            final String name = f.getKey();
            final File shared;
            try {
                shared = PiperDownloads.fetchShared(storageContext, f.getValue().getString("path"),
                        f.getValue().getString("md5_digest"), f.getValue().getLong("size_bytes"),
                        name.substring(name.lastIndexOf('.')));
            } catch (IOException e) {
                throw new ImportException(R.string.piper_import_model_download, String.valueOf(e),
                        phonon ? "Phonon" : "Pocket", Math.round(bytes / 1e6));
            }
            if (!SharedModels.linkOrCopy(shared, new File(staging, name))) {
                throw new IOException("Cannot link " + name);
            }
        }
        return new Ready(staging, archive != null ? archive : state.getName(), hint, config);
    }

    /** What to call a voice that failed: the archive picked, else its model or config. */
    private static String nameOf(File folder, String archive) {
        final String[] files = folder.list();
        if (archive != null || files == null || files.length == 0) {
            return String.valueOf(archive);
        }
        java.util.Arrays.sort(files, java.util.Comparator.comparing((String n) -> !n.endsWith(ONNX_SUFFIX))
                .thenComparing(n -> n));
        return files[0];
    }

    /** Checks one voice's files and writes the config it will use. */
    private static Ready prepare(Context appContext, Context storageContext, File staging, String archive,
                                 List<String> names, String language, PhononImport phonon) throws ImportException {
        try {
            final File[] states = voiceStates(staging);
            if (states.length > 0) { // on its own: separate() saw to it
                return prepareState(appContext, storageContext, staging, states[0], archive, language, phonon);
            }
            final File model = pickModel(staging);
            final File json = model == null ? null : pickConfig(staging, model);
            final File tokens = new File(staging, TOKENS);
            if (json != null && model.equals(companion(staging, Pocket.DECODER, new JSONObject()))) {
                throw new ImportException(R.string.piper_import_no_model, "only Pocket's decoder");
            }
            final boolean tinyVoca = json == null && !tokens.isFile() && tinyVocaSymbols(staging) != null;
            final File kittenStyles = json == null ? kittenVoices(staging) : null;
            final java.util.Set<String> inputs = json == null && !tokens.isFile() && !tinyVoca && kittenStyles == null
                    && model != null ? inputsOf(model) : java.util.Collections.emptySet();
            final boolean paradee = ModelInputs.of(inputs) == ModelInputs.PARADEE;
            if (json == null && !tinyVoca && kittenStyles == null && !paradee) {
                for (String name : names) {
                    if (KITTEN_2.matcher(name).find()) {
                        throw new ImportException(R.string.piper_import_kitten_voices, "kitten without voices");
                    }
                }
                // Not a Piper voice by its files: say what it is when its names tell.
                final String kind = otherKind(names, staging);
                if (kind != null) {
                    throw new ImportException(R.string.piper_import_other_kind, "kind " + kind, kind);
                }
            }
            if (model == null) {
                throw new ImportException(hasConfig(staging) ? R.string.piper_import_only_config
                        : R.string.piper_import_no_model, "no .onnx");
            }
            if (json == null && !tokens.isFile() && !tinyVoca && kittenStyles == null && !paradee) {
                throw new ImportException(R.string.piper_import_no_config, "no config or tokens",
                        model.getName());
            }
            final String picked = archive != null ? archive : model.getName();
            Hint hint = Hint.of(model.getName(), picked);
            if (json != null && !json.getName().equals(model.getName() + JSON_SUFFIX)
                    && Hint.of(json.getName()).family != null) {
                hint = Hint.of(json.getName()); // one model of many voices ("pocket-flow.onnx"): the config names this one
            }
            if (kittenStyles != null) {
                hint = hint.orLanguageOf(kittenStyles.getName()); // Mini is one model for every language
            }
            if ((tinyVoca || kittenStyles != null || paradee) && onnxCount(staging) > 1) {
                if (tinyVoca && new File(staging, "vocoder.onnx").isFile()) {
                    throw new ImportException(R.string.piper_import_unsupported, "separate vocoder.onnx");
                }
                throw new ImportException(R.string.piper_import_several, "several models");
            }
            if (tinyVoca) {
                hint = hint.saying(tinyVocaLanguage(staging));
            }
            if (paradee) {
                hint = hint.saying(sharedLanguage(paradeeVoices(staging, maps(appContext)).values()));
            }
            if (language != null && hint.family == null) {
                hint = hint.withFamily(language);
            }
            final Map<String, String> meta = checkModel(model);
            final JSONObject config = json != null
                    ? new JSONObject(FileUtils.readText(json))
                    : kittenStyles != null ? configFromKitten(staging, kittenStyles, hint, maps(appContext))
                    : tinyVoca ? configFromTinyVoca(staging, hint, maps(appContext))
                    : paradee ? configFromParadee(staging, inputs.contains("voice"), hint, maps(appContext))
                    : configFromTokens(FileUtils.readText(tokens), meta);
            fillLanguage(config, hint);
            final JSONObject audio = config.optJSONObject("audio") != null
                    ? config.getJSONObject("audio") : new JSONObject();
            audio.put("quality", QUALITY);
            config.put("audio", audio);
            final PiperVoiceConfig parsed = PiperVoiceConfig.parse("x-x-" + QUALITY, config.toString());
            if (!parsed.isSupported()) {
                throw new ImportException(R.string.piper_import_unsupported, "config not supported");
            }
            final java.util.Set<String> beside = placeCompanions(staging, config);
            final File[] files = staging.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.equals(model) && !beside.contains(f.getName())) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
            if (!model.renameTo(new File(staging, PiperVoiceStore.MODEL_FILE))) {
                throw new IOException("Cannot rename " + model);
            }
            return new Ready(staging, picked, hint, config);
        } catch (ImportException e) {
            throw e;
        } catch (JSONException | IOException | RuntimeException e) {
            Log.w(TAG, "Import failed", e);
            throw new ImportException(R.string.piper_import_failed, String.valueOf(e));
        }
    }

    /**
     * The key of the imported voice these files already are: the same model
     * (and Kitten style, and speaker of the model) for the same language. Importing it again used to
     * add "Amy 2"; now it takes the old one's place and keeps its settings.
     */
    static String sameVoice(File voices, String code, File folder, JSONObject config) throws IOException {
        final File[] installed = voices.listFiles((d, n) -> n.startsWith(code + "-") && n.endsWith("-" + QUALITY));
        if (installed == null || installed.length == 0) {
            return null;
        }
        final String model = PiperDownloads.md5(new File(folder, PiperVoiceStore.MODEL_FILE));
        for (File v : installed) {
            if (model.equals(modelMd5(v)) && speakerOf(config) == speakerOf(v)
                    && sameFile(new File(v, Kitten.STYLE), new File(folder, Kitten.STYLE))
                    && sameFile(new File(v, Pocket.VOICE), new File(folder, Pocket.VOICE))) {
                return v.getName();
            }
        }
        return null;
    }

    /**
     * The MD5 of the model a voice came with. From its "source" record where
     * there is one: the model itself moves to the shared store and goes once
     * its optimized copy loads.
     */
    private static String modelMd5(File voice) throws IOException {
        final File source = new File(voice, PiperVoiceStore.SOURCE_FILE);
        if (source.isFile()) {
            return FileUtils.readText(source).trim().split("\n")[0];
        }
        final File model = new File(voice, PiperVoiceStore.MODEL_FILE);
        return model.isFile() ? PiperDownloads.md5(model) : null;
    }

    /** Which voice of its model a config names: several voices can come as one model with a config each. */
    private static int speakerOf(JSONObject config) {
        return config.optInt("default_speaker_id", 0);
    }

    private static int speakerOf(File voice) {
        try {
            return speakerOf(new JSONObject(FileUtils.readText(new File(voice, PiperVoiceStore.CONFIG_FILE))));
        } catch (IOException | JSONException e) {
            return 0; // no settings to tell it by
        }
    }

    private static boolean sameFile(File a, File b) throws IOException {
        return a.isFile() == b.isFile() && a.length() == b.length()
                && (!a.isFile() || PiperDownloads.md5(a).equals(PiperDownloads.md5(b)));
    }

    /** Moves a checked voice into the store under a free key. */
    private static PiperVoiceStore.Installed store(Context appContext, Context storageContext, Ready r)
            throws ImportException {
        final JSONObject config = r.config;
        try {
            final String code = config.getJSONObject("language").getString("code");
            final File voices = PiperVoiceStore.voicesDir(storageContext);
            final String slug = slugOf(r.hint, config);
            final String again = sameVoice(voices, code, r.folder, config);
            String key = again != null ? again : code + "-" + slug + "-" + QUALITY;
            for (int n = 2; again == null && new File(voices, key).exists(); n++) {
                key = code + "-" + slug + "_" + n + "-" + QUALITY;
            }
            FileUtils.write(new File(r.folder, PiperVoiceStore.CONFIG_FILE), config.toString(1));
            FileUtils.write(new File(r.folder, PiperVoiceStore.IMPORTED_FILE), r.picked);
            final File dest = new File(voices, key);
            //noinspection ResultOfMethodCallIgnored
            voices.mkdirs();
            final File old = new File(r.folder.getParentFile(), r.folder.getName() + "-old");
            if (again != null) {
                PiperEngine.get().unload(key);
                PiperEngine.get().deleteCachedPhrases(key);
                move(dest, old); // deleted with the staging folder
            }
            if (!r.folder.renameTo(dest)) {
                if (again != null) {
                    move(old, dest);
                }
                throw new IOException("Cannot move " + r.folder + " to " + dest);
            }
            PiperDownloads.announceInstalled(appContext, storageContext, key);
            final PiperVoiceStore.Installed installed = PiperVoiceStore.find(storageContext, key);
            if (installed == null) {
                FileUtils.deleteRecursively(dest);
                PiperVoiceStore.invalidate();
                throw new ImportException(R.string.piper_import_unsupported, "not listed after install");
            }
            // Its optimized copy now, not at its first use (as after a download).
            EspeakApp.runAsync(() -> {
                PiperDownloads.fetchVoiceExtras(appContext, storageContext); // files its config names, if not picked too
                PiperEngine.get().prepare(installed.key, installed.model(), installed.config);
            });
            Log.i(TAG, "Imported " + key + " from " + r.picked);
            return installed;
        } catch (ImportException e) {
            throw e; // it says what is wrong itself
        } catch (JSONException | IOException | RuntimeException e) {
            Log.w(TAG, "Import failed", e);
            throw new ImportException(R.string.piper_import_failed, String.valueOf(e));
        }
    }

    /**
     * Whether a picked file belongs to a natural voice rather than to
     * eSpeak: a model or its settings by name, any .tar.bz2 or .tar.gz (eSpeak voices
     * come as plain files or .zip), or a .zip with a model in it.
     */
    public static boolean isNaturalVoiceFile(String name, InputStream raw) throws IOException {
        final String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(ONNX_SUFFIX) || n.endsWith(GGUF_SUFFIX) || n.endsWith(JSON_SUFFIX) || n.endsWith(NPZ_SUFFIX) || n.equals(TOKENS)
                || n.endsWith(STATE_SUFFIX) || n.equals(PiperVoiceConfig.JAPANESE)) {
            return true;
        }
        final BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
        in.mark(4);
        final int a = in.read();
        final int b = in.read();
        in.reset();
        if ((a == 'B' && b == 'Z') || (a == 0x1f && b == 0x8b)) {
            return true;
        }
        if (a == 'P' && b == 'K') {
            final ZipInputStream zip = new ZipInputStream(in);
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                final String entry = e.getName().toLowerCase(Locale.ROOT);
                if (entry.endsWith(ONNX_SUFFIX) || entry.endsWith(STATE_SUFFIX) || entry.endsWith(GGUF_SUFFIX)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Keeps the voice's files from one picked file, by what its bytes are
     * (names from content providers are unreliable): bzip2/gzip tar, zip,
     * plain tar, or a single file.
     */
    static void unpack(InputStream raw, String name, File staging, long[] budget) throws IOException {
        final BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
        in.mark(512);
        final byte[] head = new byte[263];
        int n = 0;
        int r;
        while (n < head.length && (r = in.read(head, n, head.length - n)) > 0) {
            n += r;
        }
        in.reset();
        if (n >= 3 && head[0] == 'B' && head[1] == 'Z' && head[2] == 'h') {
            // Closed so the native decoder is freed; unclosed, every .tar.bz2
            // import leaked one for the life of the TTS process.
            try (com.animeshahilya.espeakng.util.Bzip2InputStream bz2 = new com.animeshahilya.espeakng.util.Bzip2InputStream(in)) {
                unpackTar(bz2, staging, budget);
            }
        } else if (n >= 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b) {
            try (GZIPInputStream gzip = new GZIPInputStream(in, 64 * 1024)) {
                unpackTar(gzip, staging, budget);
            }
        } else if (n >= 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4
                && !zipKind(head, n).equals("npz")) { // Kitten's voices file is itself a zip
            if (zipKind(head, n).equals("torch")) {
                throw new ImportException(R.string.piper_import_training_file, "torch", String.valueOf(name));
            }
            try (ZipInputStream zip = new ZipInputStream(in)) {
                for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                    if (!e.isDirectory()) {
                        keep(zip, e.getName(), staging, budget);
                    }
                }
            }
        } else if (n == head.length && new String(head, 257, 5, StandardCharsets.US_ASCII).equals("ustar")) {
            unpackTar(in, staging, budget);
        } else {
            final boolean npz = zipKind(head, n).equals("npz") && head[0] == 'P';
            final String called = npz ? String.valueOf(name) : nameByContent(name, head, n);
            keep(in, npz && !called.toLowerCase(Locale.ROOT).endsWith(NPZ_SUFFIX) ? called + NPZ_SUFFIX : called,
                    staging, budget);
        }
    }

    private static final String[] KNOWN = {ONNX_SUFFIX, GGUF_SUFFIX, JSON_SUFFIX, NPZ_SUFFIX, STATE_SUFFIX, ".bin", ".txt", ".dic"};

    /**
     * The name of a file picked on its own, with the ending its first bytes call for when it has
     * none we know: apps hand files over as "document" or "Linda.safetensors.txt".
     *
     * @throws ImportException for a file that is plainly no voice, saying what it is
     */
    static String nameByContent(String name, byte[] head, int n) throws ImportException {
        final String shown = name == null ? "" : name;
        final String start = new String(head, 0, Math.min(n, 8), StandardCharsets.ISO_8859_1);
        if (start.startsWith("Rar!") || start.startsWith("7z\u00bc\u00af") || start.startsWith("\u00fd7zXZ")) {
            throw new ImportException(R.string.piper_import_archive, "archive", shown);
        }
        if (start.startsWith("RIFF") || start.startsWith("OggS") || start.startsWith("fLaC") || start.startsWith("ID3")
                || start.startsWith("ftyp", 4)) {
            throw new ImportException(R.string.piper_import_recording, "recording", shown);
        }
        if (n > 1 && head[0] == (byte) 0x80 && head[1] >= 2 && head[1] <= 5) { // a Python pickle: older .pt and .pth
            throw new ImportException(R.string.piper_import_training_file, "pickle", shown);
        }
        final long length = n < 9 ? 0 : java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
        final String ending = length > 1 && length < 100L * 1024 * 1024 && head[8] == '{' ? STATE_SUFFIX
                // ONNX: field 1, the format's version, then the maker's name, version or the graph
                : n > 2 && head[0] == 8 && head[1] > 0 && head[1] < 32
                        && (head[2] == 0x12 || head[2] == 0x1a || head[2] == 0x3a) ? ONNX_SUFFIX
                : start.startsWith("GGUF") ? GGUF_SUFFIX
                : start.startsWith("{") ? JSON_SUFFIX : null;
        if (ending == null || shown.toLowerCase(Locale.ROOT).endsWith(ending)) {
            return shown;
        }
        String base = shown.replaceAll("(?i)\\.txt$", "");
        if (!base.toLowerCase(Locale.ROOT).endsWith(ending)) {
            base += ending;
        }
        return base;
    }

    /** What a zip on its own is, by its first entry's name: "npz" for Kitten's voices, "torch" for PyTorch's files. */
    private static String zipKind(byte[] head, int n) {
        final int length = n < 30 ? 0 : (head[26] & 0xff) | (head[27] & 0xff) << 8;
        final String first = new String(head, 30, Math.max(0, Math.min(length, n - 30)), StandardCharsets.UTF_8);
        return first.endsWith(".npy") ? "npz" : first.endsWith("/data.pkl") ? "torch" : "";
    }

    /**
     * A tar archive's regular files (ustar, with GNU long names, as
     * sherpa-onnx packs them); links, folders and PAX records are skipped.
     */
    static void unpackTar(InputStream in, File staging, long[] budget) throws IOException {
        final byte[] header = new byte[512];
        String longName = null;
        while (readBlock(in, header) && header[0] != 0) { // two zero blocks end it
            final String sizeField = text(header, 124, 12).trim();
            final long size = sizeField.isEmpty() ? 0 : Long.parseLong(sizeField, 8);
            final char type = (char) header[156];
            String name = text(header, 0, 100);
            if ("ustar".equals(text(header, 257, 5)) && header[345] != 0) {
                name = text(header, 345, 155) + "/" + name;
            }
            if (longName != null) {
                name = longName;
                longName = null;
            }
            final Entry body = new Entry(in, size);
            if (type == 'L') {
                final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                final byte[] buf = new byte[512];
                for (int r; (r = body.read(buf)) > 0; ) {
                    bytes.write(buf, 0, r);
                }
                longName = new String(bytes.toByteArray(), StandardCharsets.UTF_8).replace("\0", "");
            } else if (type == '0' || type == 0) {
                keep(body, name, staging, budget);
            }
            body.skipRest();
            skipFully(in, (512 - size % 512) % 512);
        }
    }

    private static boolean readBlock(InputStream in, byte[] block) throws IOException {
        int n = 0;
        for (int r; n < block.length && (r = in.read(block, n, block.length - n)) > 0; ) {
            n += r;
        }
        if (n != 0 && n != block.length) {
            throw new java.io.EOFException("tar archive ends inside a header");
        }
        return n == block.length;
    }

    /** A NUL-terminated header field. */
    private static String text(byte[] header, int off, int len) {
        int end = off;
        while (end < off + len && header[end] != 0) {
            end++;
        }
        return new String(header, off, end - off, StandardCharsets.UTF_8);
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        final byte[] buf = new byte[8192];
        while (n > 0) {
            final int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r <= 0) {
                throw new java.io.EOFException("tar archive ends inside an entry");
            }
            n -= r;
        }
    }

    /** One tar entry's bytes: reads stop at its end; the archive stream stays open. */
    private static final class Entry extends InputStream {
        private final InputStream in;
        private long left;

        Entry(InputStream in, long size) {
            this.in = in;
            this.left = size;
        }

        @Override
        public int read() throws IOException {
            final byte[] one = new byte[1];
            return read(one, 0, 1) <= 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) {
                return -1;
            }
            final int r = in.read(b, off, (int) Math.min(len, left));
            if (r <= 0) {
                throw new java.io.EOFException("tar archive ends inside an entry");
            }
            left -= r;
            return r;
        }

        void skipRest() throws IOException {
            skipFully(in, left);
            left = 0;
        }

        @Override
        public void close() {
            // The archive stream belongs to the caller.
        }
    }

    /**
     * Writes {@code in} to the staging folder if its name is a voice file;
     * skips it otherwise. Every small .json is kept: a config is known by
     * what it holds, not its name (Hugging Face repos also use config.json,
     * and a browser may save "voice (1).onnx.json").
     */
    private static void keep(InputStream in, String path, File staging, long[] budget) throws IOException {
        String name = path == null ? "" : path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
        for (String ending : KNOWN) { // "VOICE.ONNX" is one too
            if (name.toLowerCase(Locale.ROOT).endsWith(ending)) {
                name = name.substring(0, name.length() - ending.length()) + ending;
            }
        }
        final boolean json = name.endsWith(JSON_SUFFIX);
        if (!(name.endsWith(ONNX_SUFFIX) || json || name.equals(TOKENS) || name.endsWith(NPZ_SUFFIX)
                || name.endsWith(GGUF_SUFFIX) || name.endsWith(".bin") || name.toLowerCase(Locale.ROOT).endsWith(STATE_SUFFIX)
                || name.equals(PiperVoiceConfig.JAPANESE))
                || name.startsWith(".")) {
            return; // espeak-ng-data, scripts, model cards: not needed
        }
        final File file = new File(staging, name);
        if (!json && file.exists()) { // "model.onnx" of two voices: never half of each
            throw new ImportException(R.string.piper_import_several, "two files named " + name);
        }
        long written = 0;
        try (OutputStream out = new FileOutputStream(file)) {
            final byte[] buf = new byte[64 * 1024];
            for (int r; (r = in.read(buf)) > 0; ) {
                budget[0] -= r;
                if (budget[0] < 0) {
                    throw new IOException("Import larger than " + MAX_BYTES + " bytes");
                }
                written += r;
                if (json && written > MAX_JSON_BYTES) {
                    break; // not a config; the caller skips the rest of the entry
                }
                out.write(buf, 0, r);
            }
        }
        if (json && written > MAX_JSON_BYTES) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    /**
     * The voice's Piper config: the model's own ("x.onnx" + ".json"), else
     * the one Piper config among the picked files, whatever its name; null
     * if there is none.
     *
     * @throws ImportException when the files hold several voices
     */
    static File pickConfig(File staging, File model) throws ImportException {
        final File[] models = staging.listFiles((d, n) -> n.endsWith(ONNX_SUFFIX));
        int voices = 0;
        for (File m : models != null ? models : new File[0]) {
            if (piperConfig(new File(staging, m.getName() + JSON_SUFFIX)) != null) {
                voices++;
            }
        }
        if (voices > 1) {
            throw new ImportException(R.string.piper_import_several, voices + " voices");
        }
        final File own = new File(staging, model.getName() + JSON_SUFFIX);
        if (piperConfig(own) != null) {
            return own;
        }
        File found = null;
        for (File f : jsonFiles(staging)) {
            if (piperConfig(f) != null) {
                if (found != null) {
                    throw new ImportException(R.string.piper_import_several, "several configs");
                }
                found = f;
            }
        }
        return found;
    }

    /** Whether the picked files hold a voice config but no model. */
    static boolean hasConfig(File staging) {
        if (new File(staging, TOKENS).isFile() || tinyVocaSymbols(staging) != null) {
            return true;
        }
        for (File f : jsonFiles(staging)) {
            if (piperConfig(f) != null) {
                return true;
            }
        }
        return false;
    }

    static File[] jsonFiles(File staging) {
        final File[] files = staging.listFiles((d, n) -> n.endsWith(JSON_SUFFIX));
        return files != null ? files : new File[0];
    }

    /** {@code file} as a voice's config (the phoneme id map, or Pocket's block, is what only it has), else null. */
    static JSONObject piperConfig(File file) {
        if (!file.isFile() || file.length() > MAX_JSON_BYTES) {
            return null;
        }
        try {
            final JSONObject config = new JSONObject(FileUtils.readText(file));
            return config.optJSONObject("phoneme_id_map") != null || config.optJSONObject("pocket") != null
                    ? config : null;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    /** The staged .json files that parse: objects, or a list wrapped as {"symbols": [...]}. */
    private static List<JSONObject> jsonObjects(File staging) {
        final List<JSONObject> out = new java.util.ArrayList<>();
        for (File f : jsonFiles(staging)) {
            try {
                final String text = f.length() > MAX_JSON_BYTES ? "" : FileUtils.readText(f).trim();
                out.add(text.startsWith("[") ? new JSONObject().put("symbols", new JSONArray(text))
                        : new JSONObject(text));
            } catch (IOException | JSONException ignored) {
                // not JSON: no settings
            }
        }
        return out;
    }

    /** A voice's own settings file, or the blocks its makers put them in. */
    private static Object field(List<JSONObject> files, String... names) {
        for (JSONObject file : files) {
            for (JSONObject part : new JSONObject[] {file, file.optJSONObject("config"), file.optJSONObject("model")}) {
                for (String name : names) {
                    if (part != null && !part.isNull(name)) {
                        return part.opt(name);
                    }
                }
            }
        }
        return null;
    }

    /**
     * A tiny-voca voice's symbols by id, from any of the ways its makers
     * write them (a "symbols" list, a "vocab" map, a file that is only the
     * list); null when the files hold none.
     */
    static Map<String, Integer> tinyVocaSymbols(File staging) {
        for (JSONObject file : jsonObjects(staging)) {
            final Map<String, Integer> ids = new java.util.LinkedHashMap<>();
            final JSONObject vocab = file.optJSONObject("vocab");
            if (vocab != null) {
                for (java.util.Iterator<String> it = vocab.keys(); it.hasNext(); ) {
                    final String s = it.next();
                    ids.put(s, vocab.optInt(s, -1));
                }
            }
            final JSONArray symbols = vocab != null ? null : file.optJSONArray("symbols");
            for (int i = 0; symbols != null && i < symbols.length(); i++) {
                final JSONObject entry = symbols.optJSONObject(i); // {"id": 5, "symbol": ","}
                ids.put(entry != null ? entry.optString("symbol") : symbols.optString(i),
                        entry != null ? entry.optInt("id", -1) : i);
            }
            if (ids.keySet().containsAll(java.util.Arrays.asList("<pad>", "<bos>", "<eos>", TinyVoca.WORD_GAP))
                    && (ids.containsKey(".") || (ids.containsKey("_") && isJaYomiSymbols(ids)))
                    && !ids.containsValue(-1)) {
                return ids;
            }
        }
        return null;
    }

    /** The language a tiny-voca voice's settings name ("da-DK", "da"), or null. */
    private static String tinyVocaLanguage(File staging) {
        final Object said = field(jsonObjects(staging), "locale", "language", "espeak_voice");
        return said instanceof String ? (String) said : null;
    }

    /** {@code assets/piper/import_maps.json}: how eSpeak's sounds fit the symbols of other makers' voices. */
    private static JSONObject maps(Context context) throws IOException, JSONException {
        try (InputStream in = context.getAssets().open("piper/import_maps.json")) {
            return new JSONObject(FileUtils.read(in));
        }
    }

    /** Whether {@code text} is made only of the voice's symbols ({@code keys}: longest first). */
    private static boolean spellable(String text, List<String> keys) {
        outer:
        for (int i = 0; i < text.length(); ) {
            for (String k : keys) {
                if (text.startsWith(k, i)) {
                    i += k.length();
                    continue outer;
                }
            }
            return false;
        }
        return true;
    }

    /**
     * eSpeak's sounds in the symbols a tiny-voca voice has: the respellings
     * graded for its eSpeak voice, then for each sound it has no symbol for
     * the nearest one it has. A sound that is also part of a longer symbol
     * ("\u0251" of "\u0251\u02d0") goes in "fallback", used only where the longer one
     * did not match; the rest in "replace". Checked against every voice the
     * catalog ships from the same files: the same ids.
     */
    static JSONObject respell(String espeakVoice, java.util.Set<String> symbols, JSONObject maps) throws JSONException {
        final List<String> keys = new java.util.ArrayList<>();
        for (String s : symbols) {
            if (!s.startsWith("<") && !s.isEmpty()) {
                keys.add(s);
            }
        }
        keys.sort((x, y) -> y.length() - x.length());
        final Map<String, String> all = new java.util.LinkedHashMap<>();
        final JSONObject graded = maps.getJSONObject("by_voice").optJSONObject(espeakVoice);
        for (java.util.Iterator<String> it = graded != null ? graded.keys()
                : java.util.Collections.emptyIterator(); it.hasNext(); ) {
            final String from = it.next();
            if (spellable(graded.getString(from), keys)) {
                all.put(from, graded.getString(from));
            }
        }
        final JSONObject nearest = maps.getJSONObject("nearest");
        for (java.util.Iterator<String> it = nearest.keys(); it.hasNext(); ) {
            final String from = it.next();
            final JSONArray to = nearest.getJSONArray(from);
            for (int i = 0; i < to.length() && !symbols.contains(from) && !all.containsKey(from); i++) {
                if (spellable(to.getString(i), keys)) {
                    all.put(from, to.getString(i));
                }
            }
        }
        final JSONObject replace = new JSONObject();
        final JSONObject fallback = new JSONObject();
        for (Map.Entry<String, String> e : all.entrySet()) {
            final String from = e.getKey();
            boolean inside = false;
            for (String k : keys) {
                inside |= k.contains(from);
            }
            if (!inside || symbols.contains(from)) {
                replace.put(from, e.getValue());
            } else if (from.length() == 1 && symbols.contains(e.getValue())) {
                fallback.put(from, e.getValue());
            }
        }
        return new JSONObject().put("replace", replace).put("fallback", fallback).put("stress", true);
    }

    /** eSpeak's voice for a language the files or the user named. */
    private static String espeakVoice(Hint hint, boolean brazilian) {
        if (hint.family == null) {
            return "";
        }
        switch (hint.family) {
            case "en":
                return "GB".equals(hint.region) ? "en-gb" : "en-us";
            case "pt":
                return "BR".equals(hint.region) || hint.region == null && brazilian ? "pt-br" : "pt";
            case "no":
                return "nb";
            case "zh":
                return "cmn";
            default:
                return hint.family;
        }
    }

    /** What every config written here has; without a language when none is known ({@link #fillLanguage} asks). */
    private static JSONObject newConfig(String type, Map<String, Integer> ids, int sampleRate, int hop,
                                        List<String> voices, Hint hint, String espeakVoice) throws JSONException {
        final JSONObject map = new JSONObject();
        for (Map.Entry<String, Integer> e : ids.entrySet()) {
            map.put(e.getKey(), new JSONArray().put(e.getValue()));
        }
        final JSONObject speakers = new JSONObject();
        for (int i = 0; i < voices.size(); i++) {
            if (!voices.get(i).matches("\\d+")) { // "0", "1"...: no names, the app numbers them itself
                speakers.put(voices.get(i), i);
            }
        }
        final JSONObject config = new JSONObject().put("phoneme_type", type).put("dataset", type)
                .put("espeak", new JSONObject().put("voice", espeakVoice)).put("phoneme_id_map", map)
                .put("audio", new JSONObject().put("sample_rate", sampleRate)).put("hop_length", hop)
                .put("num_speakers", Math.max(1, voices.size())).put("default_speaker_id", 0)
                .put("speaker_id_map", speakers)
                .put("inference", new JSONObject().put("noise_scale", 0.667).put("length_scale", 1.0)
                        .put("noise_w", 0.8));
        if (hint.family != null) {
            final String region = "pt-br".equals(espeakVoice) ? "BR" : hint.region;
            config.put("language", new JSONObject().put("family", hint.family)
                    .put("code", region != null ? hint.family + "_" + region : hint.family));
        }
        return config;
    }

    /** Whether a Japanese tiny-voca symbol table is chibi-tts/ja-yomi layout (not japanese.dic). */
    static boolean isJaYomiSymbols(Map<String, Integer> symbols) {
        return symbols.keySet().containsAll(java.util.Arrays.asList("N", "cl", "ky", "ch", "ts"));
    }

    /** A config for a tiny-voca voice as its maker publishes it; each voice in the file is a speaker. */
    static JSONObject configFromTinyVoca(File staging, Hint hint, JSONObject maps) throws JSONException {
        final List<JSONObject> files = jsonObjects(staging);
        final Map<String, Integer> symbols = tinyVocaSymbols(staging);
        final List<String> voices = new java.util.ArrayList<>();
        final Object named = field(files, "voices", "speakers");
        for (int i = 0; named instanceof JSONArray && i < ((JSONArray) named).length(); i++) {
            voices.add(((JSONArray) named).optString(i));
        }
        final Object rate = field(files, "sample_rate");
        final Object hop = field(files, "hop");
        final Object pitchOffset = field(files, "pitch_offset");
        final String espeakVoice = espeakVoice(hint, symbols.containsKey("t\u0283"));
        final boolean jaYomi = "ja".equals(hint.family) && isJaYomiSymbols(symbols);
        final JSONObject respelled;
        if (jaYomi) {
            final int closeId = symbols.containsKey("_") ? symbols.get("_") : symbols.get(TinyVoca.WORD_GAP);
            symbols.put(".", closeId);
            symbols.put(",", closeId);
            symbols.put("\u0274", symbols.get("N")); // lowercase alias so readIds never treats 'N' as a pitch marker
            respelled = new JSONObject()
                    .put("reader", PiperVoiceConfig.JA_YOMI)
                    .put("replace", new JSONObject())
                    .put("fallback", new JSONObject())
                    .put("stress", false)
                    .put("files", new JSONObject(maps.getJSONObject("ja_yomi_files").toString()));
        } else if ("ja".equals(hint.family)) {
            // Its symbols are what the dictionary's kana become (japanese.c): nothing to respell
            respelled = new JSONObject().put("replace", new JSONObject()).put("fallback", new JSONObject()).put("stress", true)
                    .put("files", new JSONObject(maps.getJSONObject("japanese_files").toString()));
        } else {
            respelled = respell(espeakVoice, symbols.keySet(), maps);
            if (!symbols.containsKey(",") && (symbols.containsKey("_") || symbols.containsKey(TinyVoca.WORD_GAP))) {
                symbols.put(",", symbols.containsKey("_") ? symbols.get("_") : symbols.get(TinyVoca.WORD_GAP));
            }
        }
        if (pitchOffset instanceof Number) {
            respelled.put("pitch_offset", ((Number) pitchOffset).doubleValue());
        }
        symbols.put(PiperVoiceConfig.PAD, symbols.get("<pad>"));
        symbols.put(PiperVoiceConfig.BOS, symbols.get("<bos>"));
        symbols.put(PiperVoiceConfig.EOS, symbols.get("<eos>"));
        return newConfig(VoiceKind.TINY_VOCA.phonemeType, symbols,
                rate instanceof Number ? ((Number) rate).intValue() : 24000,
                hop instanceof Number ? ((Number) hop).intValue() : 256, voices, hint, espeakVoice)
                .put("tiny_voca", respelled);
    }

    private static final Pattern KITTEN_2 = Pattern.compile("(?i)^kitten[-_]tts[-_]2");

    /** KittenTTS 2's voices file ("voices_de.npz"), or null. */
    static File kittenVoices(File staging) throws ImportException {
        final File[] files = staging.listFiles((d, n) -> n.endsWith(NPZ_SUFFIX));
        if (files != null && files.length > 1) {
            throw new ImportException(R.string.piper_import_several, "several .npz");
        }
        return files == null || files.length == 0 ? null : files[0];
    }

    /**
     * The ids Kitten and Paradee share, one per IPA character: from the vocab
     * picked with the model (vocab.json, a config's "vocab", a tokenizer.json),
     * else the usual one.
     */
    private static Map<String, Integer> misakiIds(File staging, JSONObject maps, int end) throws JSONException {
        JSONObject vocab = maps.getJSONObject("kitten_vocab");
        for (JSONObject file : jsonObjects(staging)) {
            final JSONObject tokenizer = file.optJSONObject("model");
            for (JSONObject v : new JSONObject[] {file, file.optJSONObject("vocab"),
                    tokenizer != null ? tokenizer.optJSONObject("vocab") : null}) {
                if (v != null && v.opt("\u02c8") instanceof Integer) {
                    vocab = v;
                }
            }
        }
        final Map<String, Integer> ids = new java.util.LinkedHashMap<>();
        for (java.util.Iterator<String> it = vocab.keys(); it.hasNext(); ) {
            final String s = it.next();
            ids.put(s, vocab.getInt(s));
        }
        ids.put(PiperVoiceConfig.PAD, 0);
        ids.put(PiperVoiceConfig.BOS, 0);
        ids.put(PiperVoiceConfig.EOS, end);
        return ids;
    }

    /**
     * A Paradee model's voices in the order of their ids, each with its language
     * ("en-us") or "": what its config says, else its name's first letter when it
     * is one of Kokoro's ("pf_dora" speaks Brazilian Portuguese).
     */
    static Map<String, String> paradeeVoices(File staging, JSONObject maps) throws JSONException {
        final List<JSONObject> files = jsonObjects(staging);
        final Object listed = field(files, "voices");
        final Object said = field(files, "languages");
        final Object teacher = field(files, "teacher_voice");
        final JSONArray names = listed instanceof JSONArray ? (JSONArray) listed
                : teacher instanceof String ? new JSONArray().put(teacher) : new JSONArray();
        final JSONObject byLetter = maps.getJSONObject("kokoro_languages");
        final Map<String, String> voices = new java.util.LinkedHashMap<>();
        for (int i = 0; i < names.length(); i++) {
            final String name = names.optString(i);
            final String letter = name.matches("[a-z][fm]_.+") ? byLetter.optString(name.substring(0, 1)) : "";
            voices.put(name, said instanceof JSONObject ? ((JSONObject) said).optString(name, letter) : letter);
        }
        return voices;
    }

    /** The language all of a model's voices speak ("en" for American and British ones), or null. */
    static String sharedLanguage(java.util.Collection<String> languages) {
        final java.util.Set<String> codes = new java.util.HashSet<>(languages);
        final java.util.Set<String> families = new java.util.HashSet<>();
        for (String code : codes) {
            families.add(code.split("-")[0]);
        }
        return families.size() != 1 || families.contains("") ? null
                : (codes.size() == 1 ? codes : families).iterator().next();
    }

    /**
     * A Paradee voice's config; a model of several languages starts with a voice of the chosen one.
     *
     * @param several the model is told which voice speaks; else it has one, though its
     *                config may list every voice its maker published (Paradee-8M-PtBr)
     */
    static JSONObject configFromParadee(File staging, boolean several, Hint hint, JSONObject maps)
            throws JSONException {
        final Map<String, Integer> ids = misakiIds(staging, maps, 0);
        final JSONObject more = maps.getJSONObject("paradee_symbols").optJSONObject(String.valueOf(hint.family));
        for (java.util.Iterator<String> it = more != null ? more.keys()
                : java.util.Collections.emptyIterator(); it.hasNext(); ) {
            final String s = it.next();
            ids.putIfAbsent(s, more.getInt(s));
        }
        final Map<String, String> languages = several ? paradeeVoices(staging, maps)
                : java.util.Collections.emptyMap();
        final List<String> voices = new java.util.ArrayList<>(languages.keySet());
        int first = 0;
        while (first < voices.size() && !languages.get(voices.get(first)).split("-")[0].equals(hint.family)) {
            first++;
        }
        return newConfig(VoiceKind.PARADEE.phonemeType, ids, 24000, 600, voices, hint, espeakVoice(hint, true))
                .put("default_speaker_id", first < voices.size() ? first : 0)
                .put("paradee", new JSONObject());
    }

    /**
     * A config for a KittenTTS 2 voice as KittenML publishes it, and its
     * style pack: the .npz holds one table of 256-float rows per voice, which
     * go one after another into {@link Kitten#STYLE}; each voice is a speaker.
     */
    static JSONObject configFromKitten(File staging, File npz, Hint hint, JSONObject maps)
            throws IOException, JSONException, ImportException {
        final List<String> voices = new java.util.ArrayList<>();
        final File style = new File(staging, Kitten.STYLE);
        int rows = 0;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(npz);
             OutputStream out = new java.io.BufferedOutputStream(new FileOutputStream(style))) {
            for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                final ZipEntry entry = e.nextElement();
                if (!entry.getName().endsWith(".npy") || voices.size() >= 64) {
                    continue;
                }
                try (java.io.DataInputStream in = new java.io.DataInputStream(
                        new BufferedInputStream(zip.getInputStream(entry)))) {
                    final byte[] magic = new byte[8];
                    in.readFully(magic);
                    final int length = magic[6] == 1 ? Short.reverseBytes(in.readShort()) & 0xffff
                            : Integer.reverseBytes(in.readInt());
                    final byte[] head = new byte[Math.max(0, Math.min(length, 64 * 1024))];
                    in.readFully(head);
                    final Matcher m = NPY.matcher(new String(head, StandardCharsets.US_ASCII));
                    if (!m.find() || rows != 0 && rows != Integer.parseInt(m.group(1))) {
                        throw new ImportException(R.string.piper_import_unsupported, "npy " + entry.getName());
                    }
                    rows = Integer.parseInt(m.group(1));
                    final byte[] row = new byte[Kitten.DIM * 4];
                    for (int i = 0; i < rows; i++) {
                        in.readFully(row);
                        out.write(row);
                    }
                }
                voices.add(entry.getName().substring(0, entry.getName().length() - 4));
            }
        }
        if (rows == 0) {
            throw new ImportException(R.string.piper_import_unsupported, "no voices in " + npz.getName());
        }
        final Map<String, Integer> ids = misakiIds(staging, maps, Kitten.END);
        final JSONObject folds = maps.getJSONObject("kitten_replace");
        final JSONObject file = new JSONObject().put("path", "").put("size_bytes", style.length())
                .put("md5_digest", PiperDownloads.md5(style));
        return newConfig(VoiceKind.KITTEN.phonemeType, ids, 24000, 600, voices, hint, espeakVoice(hint, true))
                .put("kitten", new JSONObject().put("rows", rows).put("dim", Kitten.DIM)
                        .put("replace", folds.has(String.valueOf(hint.family)) ? folds.get(hint.family) : folds.get(""))
                        .put("files", new JSONObject().put(Kitten.STYLE, file)));
    }

    /** A little-endian float32 table of 256 columns, in numpy's header. */
    private static final Pattern NPY = Pattern.compile(
            "'descr': '<f4', 'fortran_order': False, 'shape': \\((\\d{1,5}), 256\\)");

    /**
     * Voice kinds this app cannot run, by a word in their files' names
     * (sherpa-onnx's "kokoro-multi-lang-v1_0", "vits-mms-hin", Hugging Face's
     * "kitten_tts_nano_v0_8.onnx"). Short words must be a whole word.
     */
    private static final String[][] OTHER_KINDS = {
            {"kokoro", "Kokoro"}, {"kitten", "Older Kitten TTS"}, {"matcha", "Matcha-TTS"},
            {"supertonic", "Supertonic"}, {"zipvoice", "ZipVoice"}, {"cosyvoice", "CosyVoice"},
            {"pocket", "Pocket TTS ONNX"}, {"=melo", "MeloTTS"}, {"=f5", "F5-TTS"},
    };

    /**
     * What kind of voice the picked files are, when their names (or a
     * Kokoro config's own keys) say it is one this app cannot run; null
     * otherwise.
     */
    static String otherKind(List<String> picked, File staging) {
        final java.util.List<String> names = new java.util.ArrayList<>(picked);
        final String[] staged = staging.list();
        if (staged != null) {
            names.addAll(java.util.Arrays.asList(staged));
        }
        for (String name : names) {
            for (String word : name.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
                for (String[] kind : OTHER_KINDS) {
                    final boolean whole = kind[0].startsWith("=");
                    if (whole ? word.equals(kind[0].substring(1)) : word.startsWith(kind[0])) {
                        return kind[1];
                    }
                }
            }
        }
        for (File f : jsonFiles(staging)) { // Hugging Face's Kokoro: model.onnx + config.json
            try {
                if (f.length() < MAX_JSON_BYTES && new JSONObject(FileUtils.readText(f)).has("istftnet")) {
                    return "Kokoro";
                }
            } catch (IOException | JSONException ignored) {
                // not JSON: not a kind we know
            }
        }
        return null;
    }

    private static int onnxCount(File staging) {
        final String[] models = staging.list((d, n) -> n.endsWith(ONNX_SUFFIX)
                && !JaYomi.READING.equalsIgnoreCase(n) && !JaYomi.ACCENT.equalsIgnoreCase(n));
        return models == null ? 0 : models.length;
    }

    /** The voice's model: the .onnx with a config beside it, else the largest (never vocoder.onnx or ja-yomi companions). */
    static File pickModel(File staging) {
        final File[] models = staging.listFiles((d, n) -> n.endsWith(ONNX_SUFFIX)
                && !JaYomi.READING.equalsIgnoreCase(n) && !JaYomi.ACCENT.equalsIgnoreCase(n));
        if (models == null || models.length == 0) {
            return null;
        }
        File best = null;
        for (File m : models) {
            if (piperConfig(new File(staging, m.getName() + JSON_SUFFIX)) != null) {
                return m;
            }
            if ("vocoder.onnx".equalsIgnoreCase(m.getName())) {
                continue;
            }
            if (best == null || m.length() > best.length()) {
                best = m;
            }
        }
        return best != null ? best : models[0];
    }

    /** What {@link Pocket}'s flow model takes; its makers' own exports differ. */
    private static final java.util.Set<String> POCKET_INPUTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "tokens", "latent", "noise", "past", "offset"));

    /** A model's input names; none when it cannot be opened ({@link #checkModel} says why). */
    private static java.util.Set<String> inputsOf(File model) {
        try (ai.onnxruntime.OrtSession.SessionOptions options = new ai.onnxruntime.OrtSession.SessionOptions()) {
            options.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.NO_OPT);
            try (ai.onnxruntime.OrtSession s = PiperModel.env().createSession(model.getAbsolutePath(), options)) {
                return s.getInputNames();
            }
        } catch (ai.onnxruntime.OrtException e) {
            return java.util.Collections.emptySet();
        }
    }

    /**
     * Opens the model once, as the app will: refuses what this app's ONNX
     * Runtime cannot run (a missing operator) or a model with other inputs
     * than Piper's. Returns its metadata (sherpa-onnx writes the voice's
     * facts there).
     */
    private static Map<String, String> checkModel(File model) throws ImportException {
        try (ai.onnxruntime.OrtSession.SessionOptions options = new ai.onnxruntime.OrtSession.SessionOptions()) {
            options.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.NO_OPT);
            try (ai.onnxruntime.OrtSession s = PiperModel.env().createSession(model.getAbsolutePath(), options)) {
                final java.util.Set<String> inputs = s.getInputNames();
                final ModelInputs known = ModelInputs.of(inputs);
                if (known == ModelInputs.KITTEN && !s.getOutputNames().contains("durations")) {
                    throw new ImportException(R.string.piper_import_other_kind, "kitten 0.x", "Older Kitten TTS");
                }
                if (known == null && !POCKET_INPUTS.equals(inputs)) {
                    throw new ImportException(R.string.piper_import_unsupported, "inputs " + inputs);
                }
                return s.getMetadata().getCustomMetadata();
            }
        } catch (ai.onnxruntime.OrtException e) {
            throw new ImportException(R.string.piper_import_unsupported, String.valueOf(e));
        }
    }

    /**
     * A Piper config from sherpa-onnx's tokens.txt ("symbol id" lines) and
     * the model's metadata. Piper voices keep their ids (they include "_",
     * "^" and "$"); Coqui letter voices map those three to the blank, which
     * reproduces the add_blank input they were trained on.
     */
    static JSONObject configFromTokens(String tokensText, Map<String, String> meta)
            throws JSONException, ImportException {
        if (meta.containsKey("model_type") && !"vits".equals(meta.get("model_type"))) {
            throw new ImportException(R.string.piper_import_unsupported, "model_type " + meta.get("model_type"));
        }
        final int sampleRate = intOf(meta, "sample_rate", 0);
        if (sampleRate <= 0) {
            throw new ImportException(R.string.piper_import_unsupported, "no sample_rate");
        }
        final JSONObject ids = new JSONObject();
        for (String line : tokensText.split("\n")) {
            line = line.replace("\r", ""); // CRLF tokens.txt (SYSPIN's) would end every symbol in \r
            final int space = line.lastIndexOf(' ');
            if (space < 0 || line.trim().isEmpty()) {
                continue;
            }
            final String symbol = space == 0 ? " " : line.substring(0, space);
            try {
                ids.put(symbol, new JSONArray().put(Integer.parseInt(line.substring(space + 1).trim())));
            } catch (NumberFormatException e) {
                throw new ImportException(R.string.piper_import_failed, "tokens.txt line: " + line);
            }
        }
        final JSONObject config = new JSONObject();
        final String voice = meta.get("voice");
        final String comment = meta.get("comment");
        if ("piper".equals(comment) || "1".equals(meta.get("has_espeak"))) {
            if (voice == null || voice.isEmpty() || !ids.has(PiperVoiceConfig.PAD)
                    || !ids.has(PiperVoiceConfig.BOS) || !ids.has(PiperVoiceConfig.EOS)) {
                throw new ImportException(R.string.piper_import_unsupported, "piper without voice or pad");
            }
            config.put("phoneme_type", VoiceKind.PIPER.phonemeType);
            config.put("espeak", new JSONObject().put("voice", voice));
        } else if ("characters".equals(meta.get("frontend")) && intOf(meta, "add_blank", 0) == 1) {
            final JSONArray blank = new JSONArray().put(intOf(meta, "blank_id", 0));
            final JSONObject letters = new JSONObject();
            for (java.util.Iterator<String> it = ids.keys(); it.hasNext(); ) {
                final String s = it.next();
                if (!(s.startsWith("<") && s.endsWith(">") && s.length() > 2)) {
                    letters.put(s, ids.get(s));
                }
            }
            letters.put(PiperVoiceConfig.PAD, blank).put(PiperVoiceConfig.BOS, blank)
                    .put(PiperVoiceConfig.EOS, blank);
            config.put("phoneme_type", VoiceKind.TEXT.phonemeType);
            config.put("phoneme_id_map", letters);
        } else {
            throw new ImportException(R.string.piper_import_unsupported, "frontend " + meta.get("frontend"));
        }
        if (!config.has("phoneme_id_map")) {
            config.put("phoneme_id_map", ids);
        }
        config.put("audio", new JSONObject().put("sample_rate", sampleRate));
        config.put("num_speakers", Math.max(1, intOf(meta, "n_speakers", 1)));
        config.put("inference", new JSONObject().put("noise_scale", 0.667).put("length_scale", 1.0)
                .put("noise_w", 0.8));
        final String family = familyOf(meta.get("language"));
        if (family != null) {
            config.put("language", new JSONObject().put("family", family));
        }
        if ("mms".equals(comment)) {
            config.put("dataset", "mms"); // its name when the files give none ("model.onnx")
        }
        return config;
    }

    /**
     * Makes sure the config names its language as the app keys voices
     * ("code" with region where known, "family"): from the config, its
     * eSpeak voice, or the file name.
     */
    static void fillLanguage(JSONObject config, Hint hint) throws JSONException, ImportException {
        JSONObject language = config.optJSONObject("language");
        if (language == null) {
            language = new JSONObject();
            config.put("language", language);
        }
        String family = language.optString("family", "");
        if (family.isEmpty()) {
            final JSONObject espeak = config.optJSONObject("espeak");
            final String voice = espeak != null ? espeak.optString("voice", "") : "";
            family = !voice.isEmpty() ? voice.split("-")[0] : hint.family;
        }
        if (family == null || !family.matches("[a-z]{2,3}")) {
            throw new ImportException(R.string.piper_import_language, "language unknown");
        }
        family = twoLetter(family);
        String code = language.optString("code", "");
        if (!code.matches("[a-z]{2,3}_[A-Z]{2}")) {
            code = hint.region != null && family.equals(hint.family) ? family + "_" + hint.region : family;
        }
        language.put("family", family).put("code", code);
    }

    /**
     * The key's name part: the file name's, else (model.onnx + config.json,
     * as Hugging Face repos name them) the config's dataset.
     */
    static String slugOf(Hint hint, JSONObject config) {
        if (!Hint.NO_NAME.equals(hint.slug)) {
            return hint.slug;
        }
        final String dataset = Hint.slug(config.optString("dataset", ""));
        return dataset.isEmpty() ? hint.slug : dataset;
    }

    /** "Bengali" -> "bn" (sherpa-onnx's metadata names languages in English); null if unknown. */
    static String familyOf(String englishName) {
        if (englishName == null || englishName.trim().isEmpty()) {
            return null;
        }
        final String name = englishName.trim();
        if (name.matches("[a-z]{2,3}")) {
            return twoLetter(name); // MMS writes ISO 639-3: "eng"
        }
        for (String iso : Locale.getISOLanguages()) {
            if (Locale.forLanguageTag(iso).getDisplayLanguage(Locale.ENGLISH).equalsIgnoreCase(name)) {
                return iso;
            }
        }
        return null;
    }

    /**
     * A language's two-letter code where it has one ("hin" -> "hi"), as the
     * app keys voices; the code itself otherwise ("bho" stays).
     */
    static String twoLetter(String code) {
        if (code.length() == 3) {
            for (String iso : Locale.getISOLanguages()) {
                try {
                    if (code.equals(Locale.forLanguageTag(iso).getISO3Language())) {
                        return iso;
                    }
                } catch (java.util.MissingResourceException ignored) {
                    // no ISO 639-3 code known for it
                }
            }
        }
        return code;
    }

    /** Languages without a two-letter code that a voice may speak (Android has no such list). */
    public static final List<String> THREE_LETTER_LANGUAGES = java.util.Collections.unmodifiableList(
            java.util.Arrays.asList("bho", "bpy", "brx", "chr", "ckb", "crh", "doi", "hak", "haw", "hne",
                    "kaa", "kok", "ltg", "mag", "mai", "mni", "nog", "pap", "quc", "shn", "yue"));

    /**
     * Whether {@code code} names a language ("en", "hin"), not a voice. Android
     * knows hundreds of three-letter ones, "sam" and "ada" among them, so only
     * those above count - except in an MMS voice's name, which is a code.
     */
    static boolean isLanguage(String code, boolean mms) {
        return !twoLetter(code).equals(code)
                || (mms || code.length() == 2 || THREE_LETTER_LANGUAGES.contains(code))
                && !Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).equals(code);
    }

    private static int intOf(Map<String, String> meta, String key, int fallback) {
        try {
            return Integer.parseInt(meta.get(key).trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** What a file name says: "vits-piper-en_US-amy-low.tar.bz2" -> en, US, "amy". */
    static final class Hint {
        final String original;
        final String family;
        final String region;
        final String slug;

        private Hint(String original, String family, String region, String slug) {
            this.original = original;
            this.family = family;
            this.region = region;
            this.slug = slug;
        }

        private static final Pattern EXTENSION = Pattern.compile(
                "(?i)(\\.tar)?\\.(bz2|gz|tgz|zip|tar|onnx|json|npz|safetensors)$");
        private static final Pattern PREFIX = Pattern.compile("^(vits|piper|coqui|mimic3|mms|sherpa-onnx"
                + "|kitten[-_]tts([-_]2)?([-_](nano|mini|pico))?|tiny[-_]voca|voices)[-_]");
        private static final Pattern LANG = Pattern.compile("^([a-z]{2,3})(?:_([A-Z]{2}))?[-_](.+)$");
        private static final Pattern QUALITY_SUFFIX = Pattern.compile("[-_](x_low|low|medium|high|int8|int4|fp16|onnx)$");

        static Hint of(String fileName) {
            final String original = fileName == null ? "" : fileName;
            String s = original;
            for (String prev = null; !s.equals(prev); ) {
                prev = s;
                s = EXTENSION.matcher(s).replaceAll("");
            }
            for (String prev = null; !s.equals(prev); ) {
                prev = s;
                s = PREFIX.matcher(s).replaceAll("");
            }
            String family = null;
            String region = null;
            final Matcher m = LANG.matcher(s);
            final boolean mms = original.contains("mms");
            // A language the platform knows: in "amy-low.onnx", "amy" is the voice's name.
            if (m.matches() && isLanguage(m.group(1), mms)) {
                family = twoLetter(m.group(1));
                region = m.group(2);
                s = m.group(3);
                if (region == null && s.matches("(?i)br|pt|us|gb")) { // "tiny-voca-pt-br"
                    region = s.toUpperCase(Locale.ROOT);
                    s = "";
                }
            } else if (s.matches("[a-z]{2,3}") && isLanguage(s, mms)) {
                family = twoLetter(s); // "vits-mms-hin": the language alone
                s = "";
            } else {
                for (String word : s.split("[^A-Za-z]+")) { // "tiny-voca-arabic-v2.1"
                    if (family == null && word.length() > 3) {
                        family = familyOf(word);
                    }
                }
            }
            for (String prev = null; !s.equals(prev); ) {
                prev = s;
                s = QUALITY_SUFFIX.matcher(s).replaceAll("");
            }
            String slug = slug(s);
            if (slug.isEmpty() || slug.matches("model|int4|int8|nano|mini|pico")) {
                slug = NO_NAME;
            }
            return new Hint(original, family, region, slug);
        }

        /** A Pocket or Phonon voice's file: all of it is the name ("german_teacher" speaks English too), and English its language. */
        static Hint named(String fileName) {
            final String slug = slug(EXTENSION.matcher(fileName).replaceAll(""));
            return new Hint(fileName, "en", "US", slug.isEmpty() ? NO_NAME : slug);
        }

        /** The name part of a voice's file when it names none ("model.onnx"). */
        static final String NO_NAME = "voice";

        static String slug(String name) {
            return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        }

        /**
         * The model's own name first: Piper names it "en_GB-jenny_dioco-medium.onnx"
         * whatever the archive is called (a MultiVoice export is
         * "MultiVoice-Sherpa-ONNX-vits-piper-....zip"); the picked file's name
         * when the model's says no language ("model.onnx" in Coqui archives).
         */
        static Hint of(String modelName, String picked) {
            final Hint model = of(modelName);
            return model.family != null ? model : of(picked);
        }

        /** This file, in the language another one's name says when its own says none. */
        Hint orLanguageOf(String fileName) {
            final Hint other = of(fileName);
            return family != null || other.family == null ? this
                    : new Hint(original, other.family, other.region, slug);
        }

        /** This file, in the language its settings say ("da-DK", "da", "Danish"; null: nothing). */
        Hint saying(String language) {
            final Matcher m = Pattern.compile("([a-z]{2,3})(?:[-_]([A-Za-z]{2}))?")
                    .matcher(language != null ? language.trim() : "");
            if (m.matches() && isLanguage(m.group(1), false)) {
                return new Hint(original, twoLetter(m.group(1)),
                        m.group(2) != null ? m.group(2).toUpperCase(Locale.ROOT) : null, slug);
            }
            final String family = language != null && !m.matches() ? familyOf(language) : null;
            return family != null ? new Hint(original, family, null, slug) : this;
        }

        /** The same file, in the language the user chose for it. */
        Hint withFamily(String family) {
            return new Hint(original, family, null, slug);
        }
    }
}
