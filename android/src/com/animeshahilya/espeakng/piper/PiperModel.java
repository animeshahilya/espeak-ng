/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;
import com.animeshahilya.espeakng.text.Tashkeel;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * One loaded Piper (VITS) model: an ONNX Runtime session plus its config.
 *
 * <p>Inference runs under a read lock and {@link #close()} takes the write
 * lock, so the model cache can evict a voice while another thread is still
 * mid-sentence with it without freeing the session under that thread.
 *
 * <p>Loading, measured on a Pixel 8 (see PiperBenchDeviceTest):
 * <ul>
 * <li>The first load saves an optimized copy of the model next to it, in
 *     ONNX Runtime's own format: graph optimizations done once instead of at
 *     every load, with Piper's duration output exposed
 *     ({@link PiperAlignment}). Loads read that copy: 2.1 -> 1.1 s for a low
 *     voice, 3.5 -> 1.3 s for a medium one. Any problem with it falls back to
 *     the original file.
 * <li>The copy is memory-mapped and its weights used in place, so a voice's
 *     ~63 MB of weights are file pages the kernel can drop and re-read under
 *     memory pressure, not private memory it must keep: native memory per
 *     voice drops from ~80 to ~15 MB. Throughput is 20-40% lower (no weight
 *     pre-packing) but still 5-10x faster than real time, which PiperEngine's
 *     rendering ahead makes inaudible; time to first sound is the same.
 * <li>A tiny warm-up run right after loading, so the first real phrase
 *     doesn't pay ONNX Runtime's first-run setup (100-170 ms).
 * <li>Each run hands its scratch memory back to the system. ONNX Runtime's
 *     arena otherwise keeps its peak, ~160 MB per voice, for the life of the
 *     process - and a screen reader's TTS service is exactly the process
 *     Android must not kill for memory. Time to first sound is unchanged.
 * <li>The optimized copy is two models ({@link PiperSplit}): encoder and
 *     decoder, so the decoder can run over pieces of a chunk and speech
 *     start after the first piece ({@link #encode}, {@link #decode}). Same
 *     weights, same audio; a voice that can't be split keeps one model.
 * </ul>
 */
public final class PiperModel implements Closeable {
    private static final String TAG = "PiperModel";

    static final String OPTIMIZED_PREFIX = "model.";
    /** One whole model, for a voice that can't be split (".opt.ort" before the split: rebuilt). */
    static final String OPTIMIZED_SUFFIX = ".whole.ort";
    static final String ENCODER_SUFFIX = ".enc.ort";
    static final String DECODER_SUFFIX = ".dec.ort";
    /**
     * Latent frames of context decoded on each side of a piece and cropped:
     * enough for the decoder's receptive field. Measured (Priyamvada, Daniela
     * high, VCTK): 12 joins exactly, 8 leaves -26 to -69 dB of error, the 3
     * of Sonata's RT voices -13 to -33 dB.
     */
    static final int DECODE_OVERLAP = 12;

    public final PiperVoiceConfig config;
    public final File file;
    /** Which model bytes these are ({@link #ModelFiles.stamp(File)}): the original may be gone. */
    public final String stamp;
    private final SessionGroup group;
    /** See {@link #readerOf}. */
    final File reader;
    /** A Kitten voice's style pack (its companion style.bin), opened at first use. */
    private volatile Kitten.Style kittenStyle;
    private boolean closed;
    /** A text-in voice's own part of the shared runtime; null otherwise. */
    private volatile TextRuntime.Speaker speaker;

    /**
     * Group of ONNX Runtime sessions and memory-mapped buffers.
     * Can be shared across multiple PiperModel instances that use the same underlying
     * ONNX model file (e.g. multi-speaker AI4Bharat Rasa voices).
     */
    static final class SessionGroup {
        /** The encoder (the whole model for voices that don't split); null with a {@link #runtime}. */
        final OrtSession session;
        final OrtSession decoder;
        final ByteBuffer mapped;
        final ByteBuffer mappedDecoder;
        final String[] boundary;
        /** The model's input names, and which layout they are (Piper's if none is known). */
        final java.util.Set<String> inputNames;
        final ModelInputs inputs;
        final boolean hasDurations;
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private int refCount = 1;
        private boolean closed;
        volatile double decodeSpeed;
        /** Text-in voices: one runtime per model file, a {@link TextRuntime.Speaker} per voice. */
        final TextRuntime runtime;

        SessionGroup(TextRuntime runtime) {
            this.runtime = runtime;
            this.session = null;
            this.mapped = null;
            this.decoder = null;
            this.mappedDecoder = null;
            this.boundary = new String[0];
            this.inputNames = java.util.Collections.emptySet();
            this.inputs = null;
            this.hasDurations = false;
        }

        SessionGroup(OrtSession session, ByteBuffer mapped, OrtSession decoder,
                     ByteBuffer mappedDecoder) {
            this.runtime = null;
            this.session = session;
            this.mapped = mapped;
            this.decoder = decoder;
            this.mappedDecoder = mappedDecoder;
            this.boundary = decoder != null ? decoder.getInputNames().toArray(new String[0]) : new String[0];
            this.inputNames = session.getInputNames();
            final ModelInputs known = ModelInputs.of(inputNames);
            this.inputs = known != null ? known : ModelInputs.PIPER;
            this.hasDurations = session.getOutputNames().size() > (decoder != null ? boundary.length : 1);
        }

        /** False once the sessions are closed: there is nothing left to share. */
        synchronized boolean acquire() {
            if (closed) {
                return false;
            }
            refCount++;
            return true;
        }

        void release() {
            synchronized (this) {
                refCount--;
                if (refCount > 0 || closed) {
                    return;
                }
                closed = true;
            }
            lock.writeLock().lock();
            try {
                closeQuietly(session);
                closeQuietly(decoder);
                if (runtime != null) {
                    runtime.close();
                }
            } finally {
                lock.writeLock().unlock();
            }
        }

        boolean isClosed() {
            synchronized (this) {
                return closed;
            }
        }
    }

    /** One model run: audio in about [-1, 1], and frames per phoneme id (x config.hopLength = samples) or null. */
    record Output(float[] audio, float[] durations) {
    }

    /**
     * How a chunk is said.
     *
     * @param lengthScale the voice's length_scale over the model's share of the speed
     * @param noise       multiplier of the voice's noise_scale (speaking style)
     * @param noiseW      multiplier of the voice's noise_w (rhythm variation)
     */
    record Manner(float lengthScale, int speaker, float noise, float noiseW) {
        static Manner normal(PiperVoiceConfig config) {
            return new Manner(config.lengthScale, config.defaultSpeakerId, 1f, 1f);
        }

        /** For models that take a speed. */
        float speed() {
            return 1f / Math.max(0.05f, lengthScale);
        }

        /** For models that take one: how far the melody moves, from the speaking style's noise. */
        float pitchRange() {
            return noise < 1f ? 0.6f : noise > 1f ? 1.4f : 1f;
        }
    }

    /** A chunk through the encoder: the latent (1 x channels x frames) and what else the decoder reads. */
    static final class Encoded {
        final float[][] tensors;
        final long[][] shapes;
        final int channels;
        final int frames;
        /** Frames per phoneme id, or null. */
        final float[] durations;

        Encoded(float[][] tensors, long[][] shapes, float[] durations) {
            this.tensors = tensors;
            this.shapes = shapes;
            this.channels = (int) shapes[0][1];
            this.frames = (int) shapes[0][2];
            this.durations = durations;
        }
    }

    PiperModel(PiperVoiceConfig config, File file, SessionGroup group) {
        this.config = config;
        this.file = file;
        this.stamp = ModelFiles.stamp(file);
        this.group = group;
        if (config.tashkeel) {
            Tashkeel.retain(file.getParentFile());
        }
        reader = readerOf(config, file);
        if (isJapanese()) {
            JaYomi.use(reader);
        } else if (reader != null) {
            ReaderModel.use(reader);
        }
    }

    /**
     * Creates a new PiperModel sharing the existing ONNX Runtime session and memory-mapped
     * weights with a new voice configuration (e.g. different speaker id and phoneme map
     * over the same multi-speaker model).
     *
     * @param voiceFile the new voice's own model.onnx: a Pocket voice's state is read beside it
     */
    PiperModel withConfig(PiperVoiceConfig newConfig, File voiceFile) {
        TextRuntime.Speaker newSpeaker = null;
        if (group.runtime != null) {
            try {
                newSpeaker = group.runtime.speaker(voiceFile.getParentFile());
            } catch (IOException e) {
                return null; // its voice state is missing: loaded on its own, which reports why
            }
        }
        synchronized (this) {
            if (closed || !group.acquire()) {
                return null;
            }
        }
        // The new voice's own file, not the loaded one's: per-voice companions
        // live beside it (a Kitten voice's style.bin, Pocket's voice state
        // above, the Tashkeel model). Keeping the first voice's file made a
        // switched-to Kitten voice speak with the first voice's style - the
        // "cannot switch Kitten voices" report - until that voice was deleted.
        final PiperModel m = new PiperModel(newConfig, voiceFile, group);
        m.speaker = newSpeaker;
        m.openReader();
        return m;
    }

    /** A chunk's ids ({@link VoiceKind#ids}), or a text-in voice's ({@link TextRuntime#ids}). */
    long[] ids(String ipa, List<String> missing, List<Integer> wordStarts) {
        return group.runtime != null ? group.runtime.ids(ipa) : config.kind.ids(ipa, config, missing, wordStarts);
    }

    /** Whether the model has an input of this name. */
    boolean takes(String input) {
        return group.inputNames.contains(input);
    }

    /** Whether this and {@code other} run on one shared session (see {@link #withConfig}). */
    boolean sharesSessionWith(PiperModel other) {
        return other != null && group == other.group;
    }

    /** True when runs report each id's frames (see {@link PiperAlignment}). */
    boolean hasDurations() {
        return group.hasDurations;
    }

    /** True for models whose output depends on the speaking style ({@link Manner#noise}). */
    boolean usesStyle() {
        return group.runtime == null && group.inputs.usesStyle();
    }

    /** True when {@link #encode}/{@link #decode} can render a chunk in pieces. */
    boolean streams() {
        return group.decoder != null;
    }

    /** How fast {@link #decode} has run on this device: audio seconds per second, 0 if never. */
    double decodeSpeed() {
        return group.decodeSpeed;
    }

    /**
     * Loads a model. Seconds of work - never on a thread a screen reader is
     * waiting on.
     *
     * @param threads intra-op threads; VITS decoders scale to about 4
     */
    static PiperModel load(File onnx, PiperVoiceConfig config, int threads)
            throws OrtException {
        if (config.kind.runtime != null) {
            final TextRuntime runtime = config.kind.runtime.load(onnx, threads);
            final PiperModel model = new PiperModel(config, onnx, new SessionGroup(runtime));
            try {
                model.speaker = runtime.speaker(onnx.getParentFile());
                model.warmUp();
            } catch (IOException e) {
                model.close();
                throw noFiles("No voice files for " + onnx.getParent(), e);
            } catch (OrtException | RuntimeException e) {
                model.close();
                throw e;
            }
            return model;
        }
        final File optimized = ModelFiles.derivedFile(onnx, OPTIMIZED_SUFFIX);
        final File encoder = ModelFiles.derivedFile(onnx, ENCODER_SUFFIX);
        final File decoderFile = ModelFiles.derivedFile(onnx, DECODER_SUFFIX);
        if (!hasCopy(optimized, encoder, decoderFile)) {
            final File sharedEnc = ModelFiles.sharedDerivedFile(onnx, ENCODER_SUFFIX);
            final File sharedDec = ModelFiles.sharedDerivedFile(onnx, DECODER_SUFFIX);
            final File sharedOpt = ModelFiles.sharedDerivedFile(onnx, OPTIMIZED_SUFFIX);
            if (sharedEnc != null && sharedEnc.isFile() && sharedDec != null && sharedDec.isFile()) {
                SharedModels.linkOrCopy(sharedEnc, encoder);
                SharedModels.linkOrCopy(sharedDec, decoderFile);
            } else if (sharedOpt != null && sharedOpt.isFile()) {
                SharedModels.linkOrCopy(sharedOpt, optimized);
            }
        }
        if (!hasCopy(optimized, encoder, decoderFile) && !onnx.isFile()) {
            ModelFiles.adoptOlderOptimized(onnx, optimized, encoder, decoderFile);
        }
        // The optimized copy keeps its INT8 weights (folded to float, an 18 MB
        // Kitten voice took 67 MB). A foldsWeights() voice folds at every load
        // instead, which needs ONNX format: see ModelFiles.makeFoldable.
        if (!hasCopy(optimized, encoder, decoderFile) && onnx.isFile()) {
            ModelFiles.buildOptimized(onnx, optimized, encoder, decoderFile, threads);
        }
        if (config.kind.foldsWeights() && optimized.isFile()) {
            ModelFiles.makeFoldable(optimized, threads);
        }
        OrtSession session = null;
        ByteBuffer mapped = null;
        OrtSession decoder = null;
        ByteBuffer mappedDecoder = null;
        boolean fromOptimized = false;
        if (encoder.isFile() && decoderFile.isFile()) {
            try {
                mapped = ModelFiles.map(encoder);
                session = open(null, mapped, threads);
                mappedDecoder = ModelFiles.map(decoderFile);
                decoder = open(null, mappedDecoder, threads);
                fromOptimized = true;
            } catch (IOException | OrtException e) {
                // Logged: a systematic failure (a missing slim-runtime
                // kernel for a new model kind) would otherwise delete and
                // rebuild the copies on every load in silence.
                android.util.Log.w(TAG, "Optimized split copy for " + onnx.getParent() + " failed to load", e);
                closeQuietly(session);
                closeQuietly(decoder);
                session = null;
                decoder = null;
                mapped = null;
                mappedDecoder = null;
                ModelFiles.dropUnloadable(encoder);
                ModelFiles.dropUnloadable(decoderFile);
            }
        }
        if (session == null && optimized.isFile()) {
            try {
                if (config.kind.foldsWeights()) {
                    session = open(optimized, null, threads, true);
                } else {
                    mapped = ModelFiles.map(optimized);
                    session = open(null, mapped, threads);
                }
                fromOptimized = true;
            } catch (IOException | OrtException e) {
                android.util.Log.w(TAG, "Optimized copy for " + onnx.getParent() + " failed to load", e);
                closeQuietly(session);
                session = null;
                mapped = null;
                ModelFiles.dropUnloadable(optimized);
            }
        }
        if (session == null) {
            if (!onnx.isFile()) {
                // Neither the original nor a working optimized copy: the
                // service downloads the voice again (PiperDownloads.restoreMissing).
                throw new OrtException("No model for " + onnx.getParent());
            }
            session = open(onnx, null, threads, config.kind.foldsWeights());
        }
        final SessionGroup group = new SessionGroup(session, mapped, decoder, mappedDecoder);
        final PiperModel model = new PiperModel(config, onnx, group);
        try {
            model.openReader();
            model.warmUp();
        } catch (OrtException | RuntimeException e) {
            model.close();
            throw e;
        }
        if (fromOptimized) {
            ModelFiles.dropOriginal(onnx);
        }
        return model;
    }

    /** Whether the voice folder holds an optimized copy for this runtime, whole or split. */
    private static boolean hasCopy(File optimized, File encoder, File decoder) {
        return optimized.isFile() || (encoder.isFile() && decoder.isFile());
    }

    /** The process's ONNX Runtime environment. */
    static OrtEnvironment env() {
        final OrtEnvironment env = OrtEnvironment.getEnvironment();
        sRuntimeVersion = env.getVersion();
        return env;
    }

    private static volatile String sRuntimeVersion;

    /**
     * The ONNX Runtime version, once a voice has loaded it in this process;
     * null before (asking would load the runtime, which natural voices off
     * must never do).
     */
    static String loadedRuntimeVersion() {
        return sRuntimeVersion;
    }

    static void closeQuietly(OrtSession s) {
        if (s != null) {
            try {
                s.close();
            } catch (OrtException ignored) {
                // Nothing more to release.
            }
        }
    }

    /** A session over the original .onnx ({@code model}) or the mapped optimized copy. */
    static OrtSession open(File model, ByteBuffer mapped, int threads)
            throws OrtException {
        return open(model, mapped, threads, false);
    }

    /** @param foldWeights see {@link VoiceKind#foldsWeights}; the mapped copy already has them folded */
    static OrtSession open(File model, ByteBuffer mapped, int threads, boolean foldWeights)
            throws OrtException {
        try (OrtSession.SessionOptions options = options(threads)) {
            foldWeights(options, foldWeights && mapped == null);
            if (mapped != null) {
                // Already optimized; weights read straight from the mapping.
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
                options.addConfigEntry("session.use_ort_model_bytes_directly", "1");
                options.addConfigEntry("session.use_ort_model_bytes_for_initializers", "1");
                return env().createSession(mapped, options);
            }
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (!ModelFiles.isOrtFormat(model)) {
                // Said outright: by its name ORT would take an ONNX-format copy for its own format.
                options.addConfigEntry("session.load_model_format", "ONNX");
            }
            return env().createSession(model.getAbsolutePath(), options);
        }
    }

    /**
     * {@link VoiceKind#foldsWeights}: int8 weights turned into float once, at optimization.
     * Does nothing, without a word, for a model in ORT format: ONNX Runtime never optimizes those.
     */
    private static void foldWeights(OrtSession.SessionOptions options, boolean fold) throws OrtException {
        if (fold) {
            options.addConfigEntry("session.disable_quant_qdq", "1");
            options.addConfigEntry("mlas.enable_gemm_fastmath_arm64_bfloat16", "1");
        }
    }

    static OrtSession.SessionOptions options(int threads) throws OrtException {
        final OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
        options.setIntraOpNumThreads(Math.max(1, threads));
        options.setInterOpNumThreads(1);
        // One utterance at a time, of varying length: the memory
        // pattern planner only helps fixed-shape batch inference.
        options.setMemoryPatternOptimization(false);
        options.addConfigEntry("session.force_spinning_stop", "1");
        return options;
    }

    /** The model that reads the text for this voice, one file for all the voices that link to it; null without one. */
    private static File readerOf(PiperVoiceConfig config, File voice) {
        final String name = PiperVoiceConfig.JA_YOMI.equals(config.tinyVocaReader) ? JaYomi.READING
                : PiperVoiceConfig.RENIKUD.equals(config.tinyVocaReader) ? HebrewReader.MODEL
                : config.wordStress != null ? WordStress.MODEL : null;
        if (name == null) {
            return null;
        }
        final File link = new File(voice.getParentFile(), name);
        try {
            return link.getCanonicalFile();
        } catch (IOException e) {
            return link;
        }
    }

    private boolean isJapanese() {
        return PiperVoiceConfig.JA_YOMI.equals(config.tinyVocaReader);
    }

    /** Opens it with the voice: a screen reader must not wait for it at the first sentence. */
    private void openReader() {
        try {
            if (isJapanese()) {
                JaYomi.warmUp(reader, file.getParentFile());
            } else if (PiperVoiceConfig.RENIKUD.equals(config.tinyVocaReader)) {
                HebrewReader.warmUp(reader);
            } else if (reader != null) {
                WordStress.warmUp(reader);
            }
        } catch (OrtException | RuntimeException e) {
            android.util.Log.w(TAG, "No reader for " + config.key, e); // eSpeak reads instead
        }
    }

    /** A few phonemes through the model: first-run setup off the speech path, and a real test. */
    private void warmUp() throws OrtException {
        if (group.runtime != null) {
            infer(ids("Hi.", null, null), Manner.normal(config), null);
            return;
        }
        final int[] pad = config.phonemeIdMap.get(PiperVoiceConfig.PAD);
        final int[] bos = config.phonemeIdMap.get(PiperVoiceConfig.BOS);
        final int[] eos = config.phonemeIdMap.get(PiperVoiceConfig.EOS);
        int[] vowel = config.phonemeIdMap.get("a");
        if (vowel == null) {
            vowel = config.phonemeIdMap.get("ə");
        }
        if (vowel == null) {
            // Text voices in other scripts (SYSPIN Hindi has no "a"): any letter.
            for (Map.Entry<String, int[]> e : config.phonemeIdMap.entrySet()) {
                if (e.getKey().length() == 1 && Character.isLetter(e.getKey().charAt(0))) {
                    vowel = e.getValue();
                    break;
                }
            }
        }
        if (vowel == null) {
            // Any speakable symbol if no single ASCII/letter was mapped
            for (Map.Entry<String, int[]> e : config.phonemeIdMap.entrySet()) {
                final String k = e.getKey();
                if (!PiperVoiceConfig.PAD.equals(k) && !PiperVoiceConfig.BOS.equals(k)
                        && !PiperVoiceConfig.EOS.equals(k) && !" ".equals(k)
                        && e.getValue() != null && e.getValue().length > 0) {
                    vowel = e.getValue();
                    break;
                }
            }
        }
        final boolean noEnds = config.kind == VoiceKind.TEXT && bos == null && eos == null; // Ninada
        if (pad == null || vowel == null || !noEnds && (bos == null || eos == null)) {
            return;
        }
        final long[] ids = noEnds ? new long[] {pad[0], vowel[0], pad[0], vowel[0], pad[0]}
                : new long[] {bos[0], pad[0], vowel[0], pad[0], vowel[0], pad[0], eos[0]};
        infer(ids, Manner.normal(config), null);
    }

    /**
     * Stops a run in progress from another thread; see {@link #infer}.
     * cancel() (the framework's stop, on every screen-reader swipe) races
     * the synthesis thread's close() when a request ends: terminating closed
     * RunOptions throws IllegalStateException, and in the window inside
     * close() it would touch freed native memory - either one killed the
     * whole TTS service. Both are synchronized and cancel() skips a closed run.
     * close() also defers while a run that ignored terminate is still in
     * flight (play()/discard() wait only a bounded time), freeing the
     * options from that run's own release instead.
     */
    static final class RunHandle {
        private final OrtSession.RunOptions options;
        private volatile boolean cancelled;
        private boolean closed;
        /** Runs inside {@link #cancellable} with these options right now. */
        private int active;
        /** close() arrived while a run was still in flight: free the options when it unwinds. */
        private boolean closePending;

        RunHandle() throws OrtException {
            options = runOptions();
        }

        synchronized void cancel() {
            cancelled = true;
            if (closed) {
                return;
            }
            try {
                options.setTerminate(true);
            } catch (OrtException ignored) {
                // Already finished: nothing left to stop.
            }
        }

        boolean isCancelled() {
            return cancelled;
        }

        /**
         * Marks a run starting with these options; false once closed, so the
         * caller runs with options of its own instead of touching freed
         * native memory. Pair with {@link #release} in a finally.
         */
        synchronized boolean acquire() {
            if (closed) {
                return false;
            }
            active++;
            return true;
        }

        synchronized void release() {
            if (--active == 0 && closePending) {
                closePending = false;
                closeLocked();
            }
        }

        /**
         * Frees the options, or defers the free to the last in-flight run's
         * release: play()/discard() give up waiting after a bounded time,
         * and closing under a run that ignored terminate would free the
         * RunOptions native code is still reading (use-after-free in the
         * TTS process). A leaked handle beats a freed one.
         */
        synchronized void close() {
            if (active > 0) {
                closePending = true;
                return;
            }
            closeLocked();
        }

        private void closeLocked() {
            if (!closed) {
                closed = true;
                options.close();
            }
        }
    }

    private static OrtSession.RunOptions runOptions() throws OrtException {
        final OrtSession.RunOptions options = new OrtSession.RunOptions();
        options.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0");
        return options;
    }

    private static boolean cancelled(RunHandle handle) {
        return handle != null && handle.isCancelled();
    }

    /** ONNX Runtime work: the tensors it feeds go in {@code in}, which is freed after it. */
    private interface Run<T> {
        T with(Tensors in, OrtSession.RunOptions options) throws OrtException;
    }

    /**
     * Runs under the read lock with the handle's options, so stop() can end it,
     * or with options of its own when nobody can stop it.
     *
     * @return null when the model was closed or stop() ended the run
     */
    private <T> T run(RunHandle handle, Run<T> work) throws OrtException {
        group.lock.readLock().lock();
        try {
            if (closed || group.isClosed() || cancelled(handle)) {
                return null;
            }
            // With the handle's options while they live (so stop() reaches this
            // run); once its close() has freed them (a late render queued before
            // the stop), with options of our own rather than freed memory.
            final boolean useHandle = handle != null && handle.acquire();
            final OrtSession.RunOptions own = useHandle ? null : runOptions();
            try (Tensors in = new Tensors()) {
                return work.with(in, useHandle ? handle.options : own);
            } catch (OrtException e) {
                if (cancelled(handle)) {
                    return null; // RunOptions.setTerminate() surfaces as an exception
                }
                throw e;
            } finally {
                if (own != null) {
                    own.close();
                }
                if (useHandle) {
                    handle.release();
                }
            }
        } finally {
            group.lock.readLock().unlock();
        }
    }

    /** Folds a decode's real-time factor into the voice's running estimate. */
    private void noteDecodeSpeed(int samples, long startedNanos) {
        final double speed = samples / (double) config.sampleRate
                / Math.max(1e-6, (System.nanoTime() - startedNanos) / 1e9);
        group.decodeSpeed = group.decodeSpeed == 0 ? speed : 0.7 * group.decodeSpeed + 0.3 * speed;
    }

    /**
     * Phoneme ids to audio (at config.sampleRate).
     *
     * @return null when the model was closed or the run cancelled
     */
    Output infer(long[] ids, Manner how, RunHandle handle) throws OrtException {
        if (group.runtime != null) {
            final float[] audio = speak(ids, handle, null);
            return audio == null ? null : new Output(audio, null);
        }
        if (group.decoder != null) {
            final Encoded e = encode(ids, how, handle);
            final float[] audio = e == null ? null : decode(e, 0, e.frames, handle);
            return audio == null ? null : new Output(audio, e.durations);
        }
        return run(handle, (in, options) -> {
            group.inputs.put(in, this, ids, how);
            try (OrtSession.Result r = group.session.run(in, options)) {
                final float[] audio = Tensors.floats(r.get(0));
                return audio == null ? null : new Output(audio, durations(r, 1, ids));
            }
        });
    }

    /** Frames per id from output {@code index}, or null when the model does not say. */
    private float[] durations(OrtSession.Result r, int index, long[] ids) {
        final float[] durations = group.hasDurations ? Tensors.floats(r.get(index)) : null;
        return durations != null && durations.length == ids.length ? durations : null;
    }

    /** Audio handed out while it is made; false stops the run. */
    interface Frames {
        boolean frame(float[] audio);
    }

    /**
     * A text-in voice's chunk as {@link #infer}, its audio handed to {@code frames}
     * while it is made.
     *
     * @return true when the whole chunk was made, false when stopped
     */
    boolean streamFrames(long[] ids, RunHandle handle, Frames frames) throws OrtException {
        return speak(ids, handle, frames) != null && !cancelled(handle);
    }

    /** True for voices that hand audio out while they make it: {@link #streamFrames}. */
    boolean streamsFrames() {
        return group.runtime != null;
    }

    /** A chunk through the voice's own runtime; rate and pitch are libsonic's. */
    private float[] speak(long[] ids, RunHandle handle, Frames frames) throws OrtException {
        return run(handle, (in, options) -> speaker == null ? null
                : speaker.synthesize(ids, options, () -> cancelled(handle), frames));
    }

    /**
     * A split model's encoder: phoneme ids to the latent the decoder reads.
     * Same arguments as {@link #infer}.
     *
     * @return null when the model was closed or the run cancelled
     */
    Encoded encode(long[] ids, Manner how, RunHandle handle) throws OrtException {
        return run(handle, (in, options) -> {
            group.inputs.put(in, this, ids, how);
            try (OrtSession.Result r = group.session.run(in, options)) {
                final int n = group.boundary.length;
                final float[][] tensors = new float[n][];
                final long[][] shapes = new long[n][];
                for (int i = 0; i < n; i++) {
                    tensors[i] = Tensors.floats(r.get(i));
                    if (tensors[i] == null) {
                        return null;
                    }
                    shapes[i] = ((OnnxTensor) r.get(i)).getInfo().getShape();
                }
                return shapes[0].length != 3 ? null : new Encoded(tensors, shapes, durations(r, n, ids));
            }
        });
    }

    /**
     * Audio for latent frames [from, to) of an encoded chunk: decoded with
     * {@link #DECODE_OVERLAP} frames of context on each side, which are
     * cropped, so consecutive pieces join exactly.
     *
     * @return null when the model was closed or the run cancelled
     */
    float[] decode(Encoded e, int from, int to, RunHandle handle) throws OrtException {
        final int start = Math.max(0, from - DECODE_OVERLAP);
        final int end = Math.min(e.frames, to + DECODE_OVERLAP);
        final int span = end - start;
        return run(handle, (in, options) -> {
            if (span <= 0) {
                return new float[0];
            }
            putDecoderInputs(in, e, start, span);
            final long started = System.nanoTime();
            try (OrtSession.Result r = group.decoder.run(in, options)) {
                final float[] audio = Tensors.floats(r.get(0));
                if (audio == null) {
                    return null;
                }
                noteDecodeSpeed(audio.length, started);
                final int hop = Math.max(1, audio.length / span);
                final int fromIdx = Math.max(0, Math.min(audio.length, (from - start) * hop));
                final int toIdx = Math.max(fromIdx, Math.min(audio.length, audio.length - (end - to) * hop));
                return fromIdx == 0 && toIdx == audio.length ? audio : Arrays.copyOfRange(audio, fromIdx, toIdx);
            }
        });
    }

    /**
     * The decoder's inputs: latent frames [start, start+span) (zeros past the
     * chunk's end) and the encoder's other outputs as they are.
     */
    private void putDecoderInputs(Tensors in, Encoded e, int start, int span) throws OrtException {
        final int have = Math.min(span, e.frames - start);
        final FloatBuffer latent = Tensors.direct(e.channels * span);
        for (int c = 0; c < e.channels; c++) {
            latent.position(c * span);
            latent.put(e.tensors[0], c * e.frames + start, have);
        }
        latent.rewind();
        in.put(group.boundary[0], Tensors.of(latent, 1, e.channels, span));
        for (int i = 1; i < group.boundary.length; i++) {
            in.put(group.boundary[i], e.tensors[i], e.shapes[i]);
        }
    }

    /** With its cause: ProblemReporter tells trouble with a file from a fault of the app by it. */
    private static OrtException noFiles(String what, java.io.IOException cause) {
        final OrtException e = new OrtException(what + ": " + cause);
        e.initCause(cause);
        return e;
    }

    /** A Kitten voice's style pack. */
    Kitten.Style kittenStyle() throws OrtException {
        Kitten.Style s = kittenStyle;
        if (s == null) {
            synchronized (this) {
                s = kittenStyle;
                if (s == null) {
                    try {
                        s = new Kitten.Style(new File(file.getParentFile(), Kitten.STYLE));
                    } catch (java.io.IOException e) {
                        throw noFiles("Kitten style pack unavailable", e);
                    }
                    kittenStyle = s;
                }
            }
        }
        return s;
    }

    boolean isClosed() {
        synchronized (this) {
            return closed || group.isClosed();
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        group.release();
        if (config.tashkeel) {
            Tashkeel.close(file.getParentFile());
        }
        if (isJapanese()) {
            JaYomi.close(reader);
        } else if (reader != null) {
            ReaderModel.close(reader);
        }
    }
}

