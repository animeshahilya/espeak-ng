/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.onnxruntime.OrtException;

/**
 * The kinds of natural voice, and all that differs between them from text to
 * model ids. {@link PiperEngine} asks the kind and never which one it is.
 *
 * <p>To add an engine: a row here, its case in {@link PiperVoiceConfig#isSupported}
 * (the compiler asks for it), and one in {@link ModelInputs} if its model takes
 * inputs no other does; one that reads text itself brings a {@link TextRuntime} instead. EngineGoldenTest runs every kind end to end. The NVDA
 * add-on's table is KINDS in natural.py.
 */
public enum VoiceKind {
    /** Piper's VITS voices, read from eSpeak's IPA. */
    PIPER("espeak", PiperEngine.MAX_MODEL_SPEED, 0, s -> s, VoiceKind::piperIds),
    /**
     * VITS voices that read letters (SYSPIN, Rasa, Ninada). At most 270 in one run, as in the add-on:
     * eSpeak does not cut their text, and 3100 letters without a full stop took 12 s to the first sound.
     */
    TEXT("text", PiperEngine.MAX_MODEL_SPEED, 270, s -> s, VoiceKind::piperIds),
    /**
     * piper1-gpl's Lithuanian voices: eSpeak's IPA per word with the stress
     * moved to the dictionary's syllable and pitch accent ({@link LithuanianPhonemes}).
     */
    LITHUANIAN("lithuanian", PiperEngine.MAX_MODEL_SPEED, 0, s -> s, VoiceKind::piperIds),
    TINY_VOCA("tiny_voca", TinyVoca.MAX_SPEED, VoiceKind.POSITIONS, TinyVoca::pace,
            (ipa, config, missing, starts) -> TinyVoca.ids(ipa, config, starts)),
    /** The RL10x Indic model: tiny-voca's, with a front end of its own in the config ({@link TinyIndic}). */
    TINY_INDIC("tiny_voca", TinyIndic.MAX_SPEED, VoiceKind.POSITIONS, TinyIndic::pace,
            (ipa, config, missing, starts) -> TinyIndic.ids(ipa, config, starts)),
    /** KittenTTS 2, and Kokoro and Kale exported to the same inputs. */
    KITTEN("kitten", Kitten.MAX_SPEED, VoiceKind.POSITIONS, TinyIndic::pace,
            (ipa, config, missing, starts) -> Kitten.ids(ipa, config, starts)),
    PARADEE("paradee", Kitten.MAX_SPEED, VoiceKind.POSITIONS, TinyIndic::pace,
            (ipa, config, missing, starts) -> Kitten.ids(ipa, config, starts)),
    /** Kyutai Pocket TTS: text in, its own runtime and tokens ({@link Pocket}). */
    POCKET("pocket", Pocket::load),
    /** Gradium Phonon: text in, its own native engine ({@link Phonon}). */
    PHONON("phonon", Phonon::load),
    /** Phonemizers this app does not have (pinyin, OpenJTalk...): refused before the model is downloaded. */
    UNKNOWN("", PiperEngine.MAX_MODEL_SPEED, 0, s -> s, VoiceKind::piperIds);

    /**
     * Kitten and Paradee (PLBERT) have 512 positions (513 ids fail:
     * "/bert/Expand: invalid expand shape") and tiny-voca takes 512 tokens; ids
     * run a little past the phonemes (word gaps, start/end), so 400 leaves room.
     */
    private static final int POSITIONS = 400;

    private interface Pace {
        float of(float asked);
    }

    private interface Ids {
        long[] of(String ipa, PiperVoiceConfig config, List<String> missing, List<Integer> wordStarts);
    }

    interface Loader {
        TextRuntime load(File model, int threads) throws OrtException;
    }

    /** "phoneme_type" in the voice's config. */
    final String phonemeType;
    /** The fastest the model itself is asked to speak; libsonic does the rest. */
    final float maxSpeed;
    /** The most phonemes one model run may take, 0 for no limit. */
    final int maxChunkPhonemes;
    private final Pace pace;
    private final Ids ids;
    /** Opens the kind's own runtime, for kinds that read text themselves; null for the others. */
    final Loader runtime;

    /** Text in, no rate input: libsonic does rate and pitch. */
    VoiceKind(String phonemeType, Loader runtime) {
        this.phonemeType = phonemeType;
        this.maxSpeed = 1f;
        this.maxChunkPhonemes = 0;
        this.pace = s -> s;
        this.ids = null;
        this.runtime = runtime;
    }

    VoiceKind(String phonemeType, float maxSpeed, int maxChunkPhonemes, Pace pace, Ids ids) {
        this.phonemeType = phonemeType;
        this.maxSpeed = maxSpeed;
        this.maxChunkPhonemes = maxChunkPhonemes;
        this.pace = pace;
        this.ids = ids;
        this.runtime = null;
    }

    static VoiceKind of(String phonemeType, boolean indic) {
        for (VoiceKind kind : values()) {
            if (kind != UNKNOWN && kind.phonemeType.equals(phonemeType)) {
                return kind == TINY_VOCA && indic ? TINY_INDIC : kind;
            }
        }
        return UNKNOWN;
    }

    /** What people call this kind ("Phonon"), for a voice whose name does not say; null when there is no one name. */
    public String maker() {
        return switch (this) {
            case PIPER, LITHUANIAN -> "Piper";
            case TINY_VOCA, TINY_INDIC -> "Tiny Voca";
            case KITTEN -> "Kitten";
            case PARADEE -> "Paradee";
            case POCKET -> "Pocket";
            case PHONON -> "Phonon";
            case TEXT, UNKNOWN -> null;
        };
    }

    /** Phonemes come from eSpeak NG. */
    public boolean usesEspeak() {
        return this != TEXT && !readsText() && this != UNKNOWN;
    }

    /** Whole sentences in, numbers and all; the voice's own runtime reads them. */
    public boolean readsText() {
        return runtime != null;
    }

    /**
     * Kitten's int8 weights are dequantized once when the model is loaded
     * (session.disable_quant_qdq, ModelFiles.makeFoldable) instead of on every run: ORT otherwise keeps
     * 222 DequantizeLinear nodes, ALBERT's shared ones redone per layer - 61
     * of 139 ms of a lone word (PC). Lone word 119 -> 58 ms, 60 ids 243 -> 190,
     * +41 MB while loaded. Not for Piper/SYSPIN/Rasa: their INT8 decoders run
     * integer kernels, and folding makes Enhanced/Compact voices 2x slower.
     * The float weights then multiply in bfloat16 where the phone can (Pixel 11 Pro: 3-10% sooner).
     * Kokoro (PC): "Yes" 209 -> 113 ms, 9 s of speech 905 -> 773, 417 -> 554 MB in use.
     */
    boolean foldsWeights() {
        return this == KITTEN;
    }

    /** The speed that makes this kind as fast as a Piper voice asked for {@code asked}. */
    float pace(float asked) {
        return pace.of(asked);
    }

    /** The part of {@code speed} the model does itself: none for kinds that read text. */
    float modelSpeed(float speed) {
        return readsText() ? 1f : Math.max(PiperEngine.MIN_MODEL_SPEED, Math.min(maxSpeed, speed));
    }

    /**
     * A chunk's IPA (or letters) as the model's ids. A text-in kind's come from its
     * loaded runtime: {@link PiperModel#ids}.
     *
     * @param missing    receives phonemes the voice does not have
     * @param wordStarts receives the id index where each word starts
     */
    long[] ids(String ipa, PiperVoiceConfig config, List<String> missing, List<Integer> wordStarts) {
        return ids.of(ipa, config, missing, wordStarts);
    }

    private static long[] piperIds(String ipa, PiperVoiceConfig config, List<String> missing,
                                   List<Integer> wordStarts) {
        return PiperPhonemes.toIds(PiperPhonemes.tokenize(ipa, config), config, missing, wordStarts);
    }

    private static final String[] NON_SPEECH_SYMBOLS = {
            PiperVoiceConfig.BOS, PiperVoiceConfig.EOS, "<sp>", PiperVoiceConfig.PAD,
            " ", ",", ".", "?", "!", ";", ":", "—", "…", "\"", "“", "”", "(", ")",
            // Letter voices' own marks (Indic, Arabic, CJK) and quotes.
            "'", "‘", "’", "-", "–", "।", "॥", "،", "؛", "؟", "۔", "。", "¿", "¡"
    };

    /** The ids that say nothing: blanks, word gaps and punctuation. */
    Set<Long> nonSpeechIds(Map<String, int[]> phonemeIdMap) {
        final Set<Long> out = new HashSet<>();
        for (String symbol : NON_SPEECH_SYMBOLS) {
            for (int id : phonemeIdMap.getOrDefault(symbol, new int[0])) {
                out.add((long) id);
            }
        }
        if (this == KITTEN || this == PARADEE) {
            out.add(0L);
            out.add((long) Kitten.END);
        }
        return out;
    }

    /** Whether a chunk's ids say anything; a run over marks alone makes noise. */
    boolean hasSpeech(long[] ids, PiperVoiceConfig config) {
        if (readsText()) {
            return ids.length > 0; // TextRuntime.ids found something to say
        }
        final boolean packed = this == TINY_VOCA || this == TINY_INDIC;
        for (long id : ids) {
            if (!config.nonSpeechIds.contains(packed ? TinyVoca.token(id) : id)) {
                return true;
            }
        }
        return false;
    }
}
