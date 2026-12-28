/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OrtException;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * The input layouts of the models this app runs, told apart by their names:
 * one voice kind's models can differ (a letter voice is Piper's or MMS's
 * export), and an imported model is checked before it is kept.
 */
enum ModelInputs {
    /** KittenTTS 2 ({@link Kitten}): ids, a style row, a speed instead of scales. */
    KITTEN {
        @Override
        boolean matches(Set<String> names) {
            return names.size() == 3 && names.containsAll(Arrays.asList("input_ids", "style", "speed"));
        }

        @Override
        void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException {
            final int voices = model.config.numSpeakers;
            in.put("input_ids", ids, 1, ids.length);
            in.put("style", model.kittenStyle().row(ids.length, voices > 1 ? how.speaker() : 0, voices),
                    1, Kitten.DIM);
            in.put("speed", how.speed());
        }
    },
    /** Paradee: ids, a speed, and in a model of several speakers which one (no Kitten style pack). */
    PARADEE {
        @Override
        boolean matches(Set<String> names) {
            return names.containsAll(Arrays.asList("input_ids", "speed")) && !names.contains("style");
        }

        @Override
        void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException {
            in.put("input_ids", ids, 1, ids.length);
            in.put("speed", how.speed());
            if (model.takes("voice")) {
                in.put("voice", speaker(model.config, how));
            }
        }
    },
    /**
     * tiny-voca ({@link TinyVoca}): tokens and stress, its voice index, a speed instead of scales;
     * or the RL10x Indic model ({@link TinyIndic}): a nasal flag in stress's place, plus each
     * token's language and a style. A variant with inputs of its own (noise, voice_boost) is
     * neither: it would fail at every run.
     */
    TINY_VOCA {
        private final List<String> known = Arrays.asList("tokens", "stress", "voice",
                "speed", "pitch_shift", "pitch_range", "pitch_offset", "nasal", "langs", "style");

        @Override
        boolean matches(Set<String> names) {
            return names.containsAll(Arrays.asList("tokens", "voice", "speed", "pitch_shift", "pitch_range"))
                    && (names.contains("stress") || names.containsAll(Arrays.asList("nasal", "langs", "style")))
                    && known.containsAll(names);
        }

        @Override
        void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException {
            final PiperVoiceConfig config = model.config;
            final boolean indic = config.kind == VoiceKind.TINY_INDIC;
            final int n = ids.length;
            in.put("tokens", TinyVoca.tokens(ids), 1, n);
            in.put(indic ? "nasal" : "stress", TinyVoca.stress(ids), 1, n);
            in.put("voice", speaker(config, how));
            // The Indic export takes these three as true scalars (shape []), tiny-voca as [1]
            final long[] one = indic ? new long[0] : new long[] {1};
            in.put("speed", new float[] {how.speed()}, one);
            in.put("pitch_shift", new float[] {0}, one); // pitch is libsonic's, as for every voice
            // A tone language's words are told apart by pitch: its range stays the voice's own
            in.put("pitch_range", new float[] {config.tinyVocaTones != null ? 1f : how.pitchRange()}, one);
            if (model.takes("pitch_offset")) {
                // Tiny Vanya: the voice's own pitch, per token (its card's default)
                final float[] pitch = new float[n];
                Arrays.fill(pitch, config.tinyVocaPitchOffset);
                in.put("pitch_offset", pitch, 1, n);
            }
            if (indic) {
                final long[] languages = new long[n];
                Arrays.fill(languages, config.tinyIndic.language);
                in.put("langs", languages, 1, n);
                in.put("style", 0L);
            }
        }
    },
    /**
     * Facebook's MMS (and icefall) VITS, as sherpa-onnx exports it: the same
     * model with ids as "x"/"x_length" and the three scales as separate
     * one-value inputs (offline-tts-vits-model.cc, RunVits).
     */
    MMS {
        @Override
        boolean matches(Set<String> names) {
            return names.containsAll(Arrays.asList(
                    "x", "x_length", "noise_scale", "length_scale", "noise_scale_w"));
        }

        @Override
        void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException {
            in.put("x", ids, 1, ids.length);
            in.put("x_length", (long) ids.length);
            in.put("noise_scale", model.config.noiseScale * how.noise());
            in.put("length_scale", how.lengthScale());
            in.put("noise_scale_w", model.config.noiseW * how.noiseW());
            putSid(in, model, how);
        }
    },
    /** Piper's own export, also Coqui's through sherpa-onnx. */
    PIPER {
        @Override
        boolean matches(Set<String> names) {
            return names.containsAll(Arrays.asList("input", "input_lengths", "scales"));
        }

        @Override
        void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException {
            in.put("input", ids, 1, ids.length);
            in.put("input_lengths", (long) ids.length);
            in.put("scales", new float[] {model.config.noiseScale * how.noise(), how.lengthScale(),
                    model.config.noiseW * how.noiseW()}, 3);
            putSid(in, model, how);
        }
    };

    abstract boolean matches(Set<String> names);

    /** One run's inputs for {@code ids}. */
    abstract void put(Tensors in, PiperModel model, long[] ids, PiperModel.Manner how) throws OrtException;

    /** The layout these input names are, or null for a model this app cannot feed. */
    static ModelInputs of(Set<String> names) {
        for (ModelInputs inputs : values()) {
            if (inputs.matches(names)) {
                return inputs;
            }
        }
        return null;
    }

    /** The output depends on the speaking style: VITS's noise_scale and noise_w, tiny-voca's pitch_range. */
    boolean usesStyle() {
        return this == PIPER || this == MMS || this == TINY_VOCA;
    }

    /**
     * The speaker to ask a shared model for: a one-voice config over a file of
     * several (each Rasa voice, tiny-voca's) names its own as the default; an
     * imported file lists all of its own.
     */
    private static long speaker(PiperVoiceConfig config, PiperModel.Manner how) {
        return config.numSpeakers > 1 ? how.speaker() : config.defaultSpeakerId;
    }

    private static void putSid(Tensors in, PiperModel model, PiperModel.Manner how) throws OrtException {
        if (model.takes("sid")) {
            in.put("sid", speaker(model.config, how));
        }
    }
}
