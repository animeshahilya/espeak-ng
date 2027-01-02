/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.util.FileUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import ai.onnxruntime.OrtException;

/**
 * Gradium's Phonon on the CPU: the English 31M (Apache-2.0) the app downloads, and its models of
 * other languages the user imports ({@link PhononImport}), run by its makers' own engine
 * (libphonon.so, tools/phonon): 80 ms frames of 24 kHz audio, each handed out as it is made.
 * Text goes in as it is; the engine reads numbers and symbols itself. One model for every
 * voice, 256 KB a voice.
 */
final class Phonon implements TextRuntime {
    static final String CONFIG = "phonon.json";
    static final String TOKENIZER = "tokenizer.json";
    static final String VOICE = "voice.bin";
    static final List<String> FILES = Arrays.asList(CONFIG, TOKENIZER, VOICE);
    /** More bring no sooner first sound on a Galaxy S25 Ultra (28 ms with two), only more heat. */
    static final int MAX_THREADS = 2;

    /** What encoded the voices this model speaks with (its config's embeddings_ext); others speak nonsense. */
    private static final String VOICE_ENCODER = "ba7a5a45@300";
    private static final String VOICE_TENSOR = "speaker_wavs";
    private static final int VOICE_CHANNELS = 512;

    private long handle;

    private Phonon(long handle) {
        this.handle = handle;
    }

    /** Text only (JVM tests): no engine. */
    static Phonon forText() {
        return new Phonon(0);
    }

    private static final class Library {
        static final boolean LOADED = load();

        private static boolean load() {
            try {
                System.loadLibrary("phonon");
                return true;
            } catch (UnsatisfiedLinkError e) {
                return false; // a build without natural voices
            }
        }
    }

    /** Whether this build has the engine. */
    static boolean isAvailable() {
        return Library.LOADED;
    }

    /** What the voice in this folder speaks ("fr"): how numbers are read, and what a model of several languages is told. */
    private static String language(File voiceDir) {
        try {
            return new JSONObject(FileUtils.readText(new File(voiceDir, PiperVoiceStore.CONFIG_FILE)))
                    .getJSONObject("language").getString("family");
        } catch (IOException | JSONException e) {
            return "en"; // the model the app downloads
        }
    }

    static Phonon load(File model, int threads) throws OrtException {
        final File dir = model.getParentFile();
        try {
            return new Phonon(nativeLoad(named(model).getPath(), new File(dir, CONFIG).getPath(),
                    new File(dir, TOKENIZER).getPath(), language(dir), Math.min(MAX_THREADS, threads)));
        } catch (IOException e) {
            throw new OrtException("Phonon did not load: " + e.getMessage());
        }
    }

    /** The engine tells the model's format by its name, and every voice's model is model.onnx here. */
    static File named(File model) throws IOException {
        final File gguf = new File(model.getParentFile(), "model.gguf");
        if (!gguf.exists() && !SharedModels.linkOrCopy(model, gguf)) {
            throw new IOException("no " + gguf);
        }
        return gguf;
    }

    /** The text's code points: the engine makes its own tokens. */
    @Override
    public long[] ids(String text) {
        final String said = text.trim();
        return said.codePoints().anyMatch(Character::isLetterOrDigit)
                ? said.codePoints().asLongStream().toArray() : new long[0];
    }

    /** Whether the model with these settings speaks with the voices this app knows. */
    static boolean fits(JSONObject settings) {
        final JSONArray encoders = settings.optJSONArray("embeddings_ext");
        for (int i = 0; encoders != null && i < encoders.length(); i++) {
            if (VOICE_ENCODER.equals(encoders.optString(i))) {
                return true;
            }
        }
        return encoders == null;
    }

    /** Whether a .safetensors file with this header holds a Phonon voice, of this model or another. */
    static boolean isVoice(JSONObject header) {
        return header.has(VOICE_TENSOR);
    }

    /** What is wrong with a voice file of {@code data} bytes after {@code header}; null when this model can use it. */
    static String voiceProblem(JSONObject header, long data) throws JSONException {
        // The same encoder for the models of every language (Gradium's voice list, 2026-12-22).
        final JSONObject meta = header.optJSONObject("__metadata__");
        if (meta != null) { // a file that does not say is taken, as the engine does
            final String made = meta.has("sig") && meta.has("epoch")
                    ? meta.getString("sig") + "@" + meta.getString("epoch") : VOICE_ENCODER;
            if (!VOICE_ENCODER.equals(meta.optString("model_ext", made))) {
                return "encoder " + meta;
            }
        }
        final JSONObject voice = header.getJSONObject(VOICE_TENSOR);
        final JSONArray shape = voice.getJSONArray("shape");
        final JSONArray at = voice.getJSONArray("data_offsets");
        final int n = shape.length();
        final boolean fits = "F32".equals(voice.getString("dtype")) && (n == 2 || n == 3 && shape.getInt(0) == 1)
                && shape.getInt(n - 2) == VOICE_CHANNELS && shape.getInt(n - 1) > 0 && at.getLong(0) >= 0
                && at.getLong(1) - at.getLong(0) == 4L * VOICE_CHANNELS * shape.getInt(n - 1) && at.getLong(1) <= data;
        return fits ? null : voice.toString();
    }

    static String text(long[] ids) {
        final StringBuilder out = new StringBuilder(ids.length);
        for (long id : ids) {
            out.appendCodePoint((int) id);
        }
        return out.toString();
    }

    private static final float[] EMPTY = new float[0];

    @Override
    public Speaker speaker(File voiceDir) throws IOException {
        final File voice = new File(voiceDir, VOICE);
        if (!voice.isFile()) {
            throw new IOException("no " + voice);
        }
        final String language = language(voiceDir);
        return (ids, run, cancelled, out) -> {
            // When streaming (out != null), PiperModel.streamFrames ignores the returned array and
            // PiperEngine accumulates frames itself; skip a duplicate list and concat.
            final List<float[]> made = out == null ? new ArrayList<>() : null;
            try {
                final boolean whole = nativeSpeak(handle, voice.getPath(), language, text(ids), audio -> {
                    if (made != null) {
                        made.add(audio);
                    }
                    return !cancelled.getAsBoolean() && (out == null || out.frame(audio));
                });
                if (!whole) {
                    return null;
                }
                return made != null ? PiperAudio.concat(made) : EMPTY;
            } catch (IOException e) {
                throw new OrtException("Phonon: " + e.getMessage());
            }
        };
    }

    @Override
    public void close() {
        nativeFree(handle);
        handle = 0;
    }

    private static native long nativeLoad(String model, String config, String tokenizer, String language, int threads)
            throws IOException;

    /** Calls {@code frames} by name (see proguard-rules.pro). */
    private static native boolean nativeSpeak(long handle, String voice, String language, String text,
                                              PiperModel.Frames frames)
            throws IOException;

    private static native void nativeFree(long handle);
}
