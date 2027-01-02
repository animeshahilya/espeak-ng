/*
 * Copyright (C) 2027 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import android.content.Context;

import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.piper.VoiceImport.ImportException;
import com.animeshahilya.espeakng.util.FileUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Which model an imported Phonon voice speaks with. A voice's file fits the models of every
 * language, and the lists in the app say which language Gradium made it for, so the model of that
 * language is downloaded with it. Someone who has a model already, or one the app does not offer,
 * picks its three files: model.q8.gguf, config.json and tokenizer.json.
 */
final class PhononImport {
    static final String MODEL_SUFFIX = ".gguf";
    /** A picked model: its files are in the shared store. */
    static final class Model {
        final List<String> languages;
        /** model.onnx, phonon.json and tokenizer.json, each {size_bytes, md5_digest} and no "path". */
        final JSONObject files;

        Model(List<String> languages, JSONObject files) {
            this.languages = languages;
            this.files = files;
        }
    }

    /** Gradium's voices, as the lists in the app have them. */
    private final List<JSONObject> listed = new ArrayList<>();
    /** The model among the picked files, if any. */
    Model picked;

    PhononImport(Context appContext) throws IOException, JSONException {
        this(new JSONObject(PiperCatalog.readAsset(appContext, PiperCatalog.PHONON_CATALOG_ASSET)),
                new JSONObject(PiperCatalog.readAsset(appContext, PiperCatalog.PHONON_LANGUAGES_ASSET)));
    }

    PhononImport(JSONObject... lists) throws JSONException {
        for (JSONObject list : lists) {
            for (Iterator<String> it = list.keys(); it.hasNext(); ) {
                listed.add(list.getJSONObject(it.next()));
            }
        }
    }

    /** A listed voice's own file: {path, size_bytes, md5_digest}. */
    static JSONObject fileOf(JSONObject voice) throws JSONException {
        return new JSONObject(voice.getString("config")).getJSONObject("phonon").getJSONObject("files")
                .getJSONObject(Phonon.VOICE);
    }

    static boolean hasModel(File folder) {
        return models(folder).length > 0;
    }

    private static File[] models(File folder) {
        final File[] files = folder.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(MODEL_SUFFIX));
        return files == null ? new File[0] : files;
    }

    /**
     * Takes the model's three files out of {@code folder} into {@link #picked}. They go to the
     * shared store, where every voice that speaks with this model finds them.
     *
     * @param check false where there is no engine to try it with (JVM tests)
     */
    void takeModel(File folder, File shared, boolean check) throws IOException, JSONException {
        File model = null;
        for (File f : models(folder)) {
            if (model != null && f.getName().equalsIgnoreCase(model.getName())) {
                throw new ImportException(R.string.piper_import_several, "two models");
            }
            if (model == null || f.length() > model.length()) { // a whole folder has one of 8 bits and one of 4
                model = f;
            }
        }
        File config = null;
        File tokenizer = null;
        for (File f : VoiceImport.jsonFiles(folder)) {
            final JSONObject json = read(f);
            if (json.has("flow_lm") && json.has("mimi")) {
                config = f;
            } else if (json.optJSONObject("model") != null && json.getJSONObject("model").has("vocab")
                    && (tokenizer == null || f.getName().equals(Phonon.TOKENIZER))) {
                tokenizer = f;
            }
        }
        if (config == null || tokenizer == null) {
            final String missing = config == null ? "config.json" : Phonon.TOKENIZER;
            throw new ImportException(R.string.piper_import_missing_file, "no " + missing, missing);
        }
        final JSONObject settings = read(config);
        if (!Phonon.fits(settings)) {
            throw new ImportException(R.string.piper_import_unsupported, "embeddings " + settings.opt("embeddings_ext"));
        }
        final File trial = new File(folder, "trial");
        final JSONObject files = new JSONObject();
        final Object[][] parts = {{PiperVoiceStore.MODEL_FILE, model}, {Phonon.CONFIG, config}, {Phonon.TOKENIZER, tokenizer}};
        if (check) {
            try {
                //noinspection ResultOfMethodCallIgnored
                trial.mkdirs();
                for (Object[] part : parts) {
                    if (!SharedModels.linkOrCopy((File) part[1], new File(trial, (String) part[0]))) {
                        throw new IOException("Cannot link " + part[0]);
                    }
                }
                Phonon.load(new File(trial, PiperVoiceStore.MODEL_FILE),
                        Math.min(Phonon.MAX_THREADS, PiperEngine.inferenceThreads())).close();
            } catch (ai.onnxruntime.OrtException e) { // another program's .gguf has other tables
                throw new ImportException(R.string.piper_import_unsupported, String.valueOf(e));
            } finally {
                FileUtils.deleteRecursively(trial);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        shared.mkdirs();
        for (Object[] part : parts) {
            final File file = (File) part[1];
            final String name = (String) part[0];
            final String md5 = PiperDownloads.md5(file);
            files.put(name, entry(md5, file.length()));
            final File kept = new File(shared, md5 + name.substring(name.lastIndexOf('.')));
            java.nio.file.Files.move(file.toPath(), kept.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        for (File f : folder.listFiles() != null ? folder.listFiles() : new File[0]) {
            final String name = f.getName().toLowerCase(Locale.ROOT); // the rest of the model's folder
            if (name.endsWith(MODEL_SUFFIX) || name.endsWith(".json") || name.equals("model.safetensors")) {
                FileUtils.deleteRecursively(f);
            }
        }
        picked = new Model(languages(settings), files);
    }

    private static JSONObject entry(String md5, long size) throws JSONException {
        return new JSONObject().put("path", "").put("size_bytes", size).put("md5_digest", md5);
    }

    private static JSONObject read(File json) {
        try {
            return new JSONObject(FileUtils.readText(json));
        } catch (IOException | JSONException e) {
            return new JSONObject(); // a list, or no JSON: none of the files looked for
        }
    }

    private static List<String> languages(JSONObject settings) {
        final List<String> out = new ArrayList<>();
        final JSONArray said = settings.optJSONArray("languages");
        for (int i = 0; said != null && i < said.length(); i++) {
            out.add("nb".equals(said.optString(i)) ? "no" : said.optString(i));
        }
        return out;
    }

    /** Gradium's voice with these bytes, or null. */
    private JSONObject named(String md5) throws JSONException {
        for (JSONObject v : listed) {
            if (md5.equalsIgnoreCase(v.getJSONObject("extra_files").getJSONObject(Phonon.VOICE).getString("md5_digest"))) {
                return v;
            }
        }
        return null;
    }

    /** Gradium's first woman and first man for the picked model, when no voice was picked with it. */
    List<JSONObject> voicesFor(String language) throws ImportException {
        final String family = familyOf(null, language);
        final JSONObject[] found = new JSONObject[2];
        for (JSONObject v : listed) {
            final int i = v.optString("description").toLowerCase(Locale.ROOT).contains("woman") ? 0 : 1;
            if (found[i] == null && family.equals(family(v))) {
                found[i] = v;
            }
        }
        final List<JSONObject> out = new ArrayList<>(Arrays.asList(found));
        out.removeIf(v -> v == null);
        if (out.isEmpty()) {
            throw new ImportException(R.string.piper_import_missing_file, "no voice for " + family, "default-voice.safetensors");
        }
        return out;
    }

    private static String family(JSONObject voice) {
        return voice == null ? null : voice.optJSONObject("language").optString("family");
    }

    /** Languages to choose from, for a voice nobody lists. */
    private ImportException ask(List<String> languages) {
        final ImportException e = new ImportException(R.string.piper_import_language, "one of " + languages);
        e.languages = languages;
        return e;
    }

    /**
     * What a voice speaks with the picked model: what it was made for, if the model can, else
     * what the model speaks, else what the user said.
     */
    private String familyOf(JSONObject voice, String language) throws ImportException {
        final String made = family(voice);
        if (picked.languages.contains(made)) {
            return made;
        }
        if (picked.languages.size() == 1) {
            return picked.languages.get(0);
        }
        if (language == null) {
            throw ask(picked.languages);
        }
        if (!picked.languages.isEmpty() && !picked.languages.contains(language)) {
            throw new ImportException(R.string.piper_import_unsupported, language + " not of " + picked.languages);
        }
        return language;
    }

    /** What a voice will speak and with which model. */
    static final class Plan {
        final String name;
        final JSONObject config;
        /** {size_bytes, md5_digest, path}; no path: it is in the shared store. */
        final JSONObject model;

        Plan(String name, JSONObject config, JSONObject model) {
            this.name = name;
            this.config = config;
            this.model = model;
        }
    }

    /**
     * @param md5      the voice file's
     * @param slug     its name, for a voice that is not one of Gradium's
     * @param language what the user said, or null
     */
    Plan plan(String md5, long size, String slug, String language) throws ImportException, JSONException {
        final JSONObject voice = named(md5);
        final String family = picked != null ? familyOf(voice, language) : voice != null ? family(voice) : language;
        JSONObject like = family != null && family.equals(family(voice)) ? voice : null;
        final List<String> languages = new ArrayList<>();
        for (JSONObject v : listed) {
            if (like == null && family(v).equals(family)) {
                like = v;
            }
            if (!languages.contains(family(v))) {
                languages.add(family(v));
            }
        }
        if (family == null) {
            throw ask(languages);
        }
        if (like == null && picked == null) {
            throw new ImportException(R.string.piper_import_unsupported, "no Phonon model for " + family);
        }
        final JSONObject config = new JSONObject((like != null ? like : listed.get(0)).getString("config"));
        final String name = voice == null ? slug : voice.getString("name").replace("phonon_", "");
        config.put("dataset", name).getJSONObject("audio").put("quality", VoiceImport.QUALITY);
        if (like == null) { // a model somebody trained for a language Gradium has not
            final Locale locale = Locale.forLanguageTag(family);
            config.put("language", new JSONObject().put("code", family).put("family", family)
                    .put("name_english", locale.getDisplayLanguage(Locale.ENGLISH))
                    .put("name_native", locale.getDisplayLanguage(locale)));
        }
        final JSONObject files = config.getJSONObject("phonon").getJSONObject("files").put(Phonon.VOICE, entry(md5, size));
        if (picked != null) {
            files.put(Phonon.CONFIG, picked.files.getJSONObject(Phonon.CONFIG))
                    .put(Phonon.TOKENIZER, picked.files.getJSONObject(Phonon.TOKENIZER));
            return new Plan(name, config, picked.files.getJSONObject(PiperVoiceStore.MODEL_FILE));
        }
        final JSONObject models = like.getJSONObject("files");
        final String path = models.keys().next();
        return new Plan(name, config, new JSONObject(models.getJSONObject(path).toString()).put("path", path));
    }
}
