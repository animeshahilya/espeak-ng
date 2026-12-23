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
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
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
    /** PiperDownloads.SOURCE_FILE: the installed model and config MD5s. */
    static final String SOURCE_FILE = "source";

    public final PiperVoiceConfig config;
    public final File file;
    /** Which model bytes these are ({@link #ModelFiles.stamp(File)}): the original may be gone. */
    public final String stamp;
    private final SessionGroup group;
    /** A Kitten voice's style pack (its companion style.bin), opened at first use. */
    private volatile Kitten.Style kittenStyle;
    private boolean closed;
    /** A Pocket voice's starting state (each voice of the shared runtime has its own); null otherwise. */
    volatile Pocket.Voice pocketVoice;

    /**
     * Group of ONNX Runtime sessions and memory-mapped buffers.
     * Can be shared across multiple PiperModel instances that use the same underlying
     * ONNX model file (e.g. multi-speaker AI4Bharat Rasa voices).
     */
    static final class SessionGroup {
        /** The encoder (the whole model for voices that don't split); null for Pocket. */
        final OrtSession session;
        final OrtSession decoder;
        final ByteBuffer mapped;
        final ByteBuffer mappedDecoder;
        final String[] boundary;
        volatile boolean hasSpeakerInput;
        volatile boolean hasDurations;
        /** The model takes MMS's inputs ({@link #hasMmsInputs}), not Piper's. */
        volatile boolean mmsInputs;
        /** The model takes tiny-voca's inputs ({@link #hasTinyVocaInputs}). */
        volatile boolean tinyVocaInputs;
        /** Tiny Vanya's graphs also take a per-token pitch ("pitch_offset"). */
        volatile boolean pitchOffsetInput;
        /** The model takes KittenTTS 2's inputs ({@link #hasKittenInputs}). */
        volatile boolean kittenInputs;
        /** The model takes Paradee's inputs ({@link #hasParadeeInputs}). */
        volatile boolean paradeeInputs;
        /** A Paradee multi-speaker model also takes a {@code voice} id. */
        volatile boolean hasVoiceInput;
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private int refCount = 1;
        private boolean closed;
        volatile double decodeSpeed;
        /** Pocket TTS voices: one runtime per model file, a voice state per voice. */
        final Pocket pocket;

        SessionGroup(Pocket pocket) {
            this.pocket = pocket;
            this.session = null;
            this.mapped = null;
            this.decoder = null;
            this.mappedDecoder = null;
            this.hasSpeakerInput = false;
            this.boundary = new String[0];
            this.hasDurations = false;
        }

        SessionGroup(OrtSession session, ByteBuffer mapped, OrtSession decoder,
                     ByteBuffer mappedDecoder) {
            this.pocket = null;
            this.session = session;
            this.mapped = mapped;
            this.decoder = decoder;
            this.mappedDecoder = mappedDecoder;
            this.boundary = decoder != null ? decoder.getInputNames().toArray(new String[0]) : new String[0];
            if (session != null) {
                readNames(session);
            }
        }

        private void readNames(OrtSession session) {
            final java.util.Set<String> names = session.getInputNames();
            mmsInputs = hasMmsInputs(names);
            tinyVocaInputs = hasTinyVocaInputs(names);
            pitchOffsetInput = names.contains("pitch_offset");
            kittenInputs = hasKittenInputs(names);
            paradeeInputs = hasParadeeInputs(names);
            hasVoiceInput = names.contains("voice");
            hasSpeakerInput = names.contains("sid");
            hasDurations = session.getOutputNames().size() > (decoder != null ? boundary.length : 1);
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
                if (pocket != null) {
                    pocket.close();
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

    /** One model run: audio in about [-1, 1], and frames per phoneme id if known. */
    static final class Output {
        final float[] audio;
        /** Frames per phoneme id (x config.hopLength = samples), or null. */
        final float[] durations;

        Output(float[] audio, float[] durations) {
            this.audio = audio;
            this.durations = durations;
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
    }

    /**
     * Creates a new PiperModel sharing the existing ONNX Runtime session and memory-mapped
     * weights with a new voice configuration (e.g. different speaker id and phoneme map
     * over the same multi-speaker model).
     *
     * @param voiceFile the new voice's own model.onnx: a Pocket voice's state is read beside it
     */
    PiperModel withConfig(PiperVoiceConfig newConfig, File voiceFile) {
        if (newConfig == null) {
            return null;
        }
        Pocket.Voice newVoice = null;
        if (group.pocket != null) {
            try {
                newVoice = Pocket.Voice.load((voiceFile != null ? voiceFile : file).getParentFile(), group.pocket);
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
        final PiperModel m = new PiperModel(newConfig, voiceFile != null ? voiceFile : file, group);
        m.pocketVoice = newVoice;
        return m;
    }

    /** True for a Pocket TTS voice (text in, its own runtime). */
    boolean isPocket() {
        return group.pocket != null;
    }

    /** Pocket ids for a chunk: {frames after its end, tokens...} ({@link Pocket#ids}). */
    long[] pocketIds(String text) {
        return group.pocket.ids(text);
    }

    /** Whether this and {@code other} run on one shared session (see {@link #withConfig}). */
    boolean sharesSessionWith(PiperModel other) {
        return other != null && group == other.group;
    }

    /** True when runs report each id's frames (see {@link PiperAlignment}). */
    boolean hasDurations() {
        return group.hasDurations;
    }

    /** True for VITS models whose output depends on noise_scale / noise_w style parameters. */
    boolean usesNoise() {
        return !group.tinyVocaInputs && !group.kittenInputs && !group.paradeeInputs && group.pocket == null;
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
        if (config.isPocket()) {
            final Pocket runtime = Pocket.load(onnx, threads);
            final PiperModel model = new PiperModel(config, onnx, new SessionGroup(runtime));
            try {
                model.pocketVoice = Pocket.Voice.load(onnx.getParentFile(), runtime);
                model.warmUp();
            } catch (IOException e) {
                model.close();
                throw new OrtException("No Pocket voice for " + onnx.getParent() + ": " + e);
            } catch (OrtException | RuntimeException e) {
                model.close();
                throw e;
            }
            return model;
        }
        final File optimized = ModelFiles.derivedFile(onnx, OPTIMIZED_SUFFIX);
        final File encoder = ModelFiles.derivedFile(onnx, ENCODER_SUFFIX);
        final File decoderFile = ModelFiles.derivedFile(onnx, DECODER_SUFFIX);
        if (!optimized.isFile() && !(encoder.isFile() && decoderFile.isFile())) {
            final File sharedEnc = ModelFiles.sharedDerivedFile(onnx, ENCODER_SUFFIX);
            final File sharedDec = ModelFiles.sharedDerivedFile(onnx, DECODER_SUFFIX);
            final File sharedOpt = ModelFiles.sharedDerivedFile(onnx, OPTIMIZED_SUFFIX);
            if (sharedEnc != null && sharedEnc.isFile() && sharedDec != null && sharedDec.isFile()) {
                PiperDownloads.linkOrCopy(sharedEnc, encoder);
                PiperDownloads.linkOrCopy(sharedDec, decoderFile);
            } else if (sharedOpt != null && sharedOpt.isFile()) {
                PiperDownloads.linkOrCopy(sharedOpt, optimized);
            }
        }
        if (!optimized.isFile() && !(encoder.isFile() && decoderFile.isFile()) && !onnx.isFile()) {
            ModelFiles.adoptOlderOptimized(onnx, optimized, encoder, decoderFile);
        }
        // The optimized copy keeps its INT8 weights (folded to float, an 18 MB
        // Kitten voice took 67 MB). A foldsWeights() voice folds at every load
        // instead, which needs ONNX format: see ModelFiles.makeFoldable.
        if (!optimized.isFile() && !(encoder.isFile() && decoderFile.isFile()) && onnx.isFile()) {
            ModelFiles.buildOptimized(onnx, optimized, encoder, decoderFile, threads);
        }
        if (config.foldsWeights() && optimized.isFile()) {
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
                fromOptimized = false;
                encoder.delete(); // stale or damaged: rebuilt at the next load
                decoderFile.delete();
            }
        }
        if (session == null && optimized.isFile()) {
            try {
                if (config.foldsWeights()) {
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
                fromOptimized = false;
                optimized.delete(); // stale or damaged: rebuilt at the next load
            }
        }
        if (session == null) {
            if (!onnx.isFile()) {
                // Neither the original nor a working optimized copy: the
                // service downloads the voice again (PiperDownloads.restoreMissing).
                throw new OrtException("No model for " + onnx.getParent());
            }
            session = open(onnx, null, threads, config.foldsWeights());
        }
        final SessionGroup group = new SessionGroup(session, mapped, decoder, mappedDecoder);
        final PiperModel model = new PiperModel(config, onnx, group);
        try {
            model.warmUp();
        } catch (OrtException | RuntimeException e) {
            model.close();
            throw e;
        }
        if (mapped != null || fromOptimized) {
            ModelFiles.dropOriginal(onnx);
        }
        return model;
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

    /** @param foldWeights see {@link PiperVoiceConfig#foldsWeights}; the mapped copy already has them folded */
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
     * {@link PiperVoiceConfig#foldsWeights}: int8 weights turned into float once, at optimization.
     * Does nothing, without a word, for a model in ORT format: ONNX Runtime never optimizes those.
     */
    static void foldWeights(OrtSession.SessionOptions options, boolean fold) throws OrtException {
        if (fold) {
            options.addConfigEntry("session.disable_quant_qdq", "1");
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

    /** A few phonemes through the model: first-run setup off the speech path, and a real test. */
    private void warmUp() throws OrtException {
        if (group.pocket != null) {
            infer(pocketIds("Hi."), config.lengthScale, 0, 1f, 1f, null);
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
        if (pad == null || bos == null || eos == null || vowel == null) {
            return;
        }
        final long[] ids = {bos[0], pad[0], vowel[0], pad[0], vowel[0], pad[0], eos[0]};
        infer(ids, config.lengthScale, config.defaultSpeakerId, 1f, 1f, null);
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

    /** ONNX Runtime work, given the options to run with. */
    private interface Run<T> {
        T with(OrtSession.RunOptions options) throws OrtException;
    }

    /**
     * Runs with the handle's options, so stop() can end it, or with options of
     * its own when nobody can stop it; work stop() ended comes back null.
     * Closes {@code inputs} (if any) afterwards.
     */
    private static <T> T cancellable(RunHandle handle, Map<String, OnnxTensor> inputs, Run<T> run)
            throws OrtException {
        // With the handle's options while they live (so stop() reaches this
        // run); once its close() has freed them (a late render queued before
        // the stop), with options of our own rather than freed memory.
        final boolean useHandle = handle != null && handle.acquire();
        final OrtSession.RunOptions own = useHandle ? null : runOptions();
        try {
            return run.with(useHandle ? handle.options : own);
        } catch (OrtException e) {
            if (cancelled(handle)) {
                return null; // RunOptions.setTerminate() surfaces as an exception
            }
            throw e;
        } finally {
            if (inputs != null) {
                closeAll(inputs);
            }
            if (own != null) {
                own.close();
            }
            if (useHandle) {
                handle.release();
            }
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
     * @param noise  multiplier of the voice's noise_scale (speaking style)
     * @param noiseW multiplier of the voice's noise_w (rhythm variation)
     * @return null when the model was closed or the run cancelled
     */
    Output infer(long[] ids, float lengthScale, int speakerId, float noise, float noiseW,
                 RunHandle handle) throws OrtException {
        if (group.pocket != null) {
            return inferPocket(ids, handle);
        }
        if (group.decoder != null) {
            final Encoded e = encode(ids, lengthScale, speakerId, noise, noiseW, handle);
            final float[] audio = e == null ? null : decode(e, 0, e.frames, handle);
            return audio == null ? null : new Output(audio, e.durations);
        }
        group.lock.readLock().lock();
        try {
            if (closed || group.isClosed() || cancelled(handle)) {
                return null;
            }
            final Map<String, OnnxTensor> inputs = new HashMap<>();
            return cancellable(handle, inputs, run -> {
                putInputs(env(), inputs, ids, lengthScale, speakerId, noise, noiseW);
                try (OrtSession.Result r = group.session.run(inputs, run)) {
                    final float[] audio = floats(r.get(0));
                    if (audio == null) {
                        return null;
                    }
                    final float[] durations = group.hasDurations ? floats(r.get(1)) : null;
                    return new Output(audio, durations != null && durations.length == ids.length
                            ? durations : null);
                }
            });
        } finally {
            group.lock.readLock().unlock();
        }
    }

    /** Audio handed out while it is made; false stops the run. */
    interface Frames {
        boolean frame(float[] audio);
    }

    /**
     * A Pocket chunk as {@link #infer}, its audio handed to {@code frames} as
     * each prefix decode finishes ({@link Pocket#synthesize}).
     *
     * @return true when the whole chunk was made, false when stopped
     */
    boolean streamFrames(long[] ids, RunHandle handle, Frames frames) throws OrtException {
        group.lock.readLock().lock();
        try {
            final Pocket.Voice v = pocketVoice;
            if (closed || group.isClosed() || v == null || cancelled(handle)) {
                return false;
            }
            final Boolean done = cancellable(handle, null, run -> group.pocket.synthesize(ids, v,
                    Arrays.hashCode(ids), run, () -> cancelled(handle), frames) != null);
            return Boolean.TRUE.equals(done) && !cancelled(handle);
        } finally {
            group.lock.readLock().unlock();
        }
    }

    /** True for voices that hand audio out while they make it (Pocket): {@link #streamFrames}. */
    boolean streamsFrames() {
        return group.pocket != null;
    }

    /**
     * A Pocket chunk: noise seeded by the chunk (the same chunk reads the same
     * way each time, which the phrase cache relies on); rate and pitch are libsonic's.
     */
    private Output inferPocket(long[] ids, RunHandle handle) throws OrtException {
        group.lock.readLock().lock();
        try {
            final Pocket.Voice v = pocketVoice;
            if (closed || group.isClosed() || v == null || cancelled(handle)) {
                return null;
            }
            return cancellable(handle, null, run -> {
                final float[] audio = group.pocket.synthesize(ids, v, Arrays.hashCode(ids), run,
                        () -> cancelled(handle));
                return audio == null ? null : new Output(audio, null);
            });
        } finally {
            group.lock.readLock().unlock();
        }
    }

    /**
     * A split model's encoder: phoneme ids to the latent the decoder reads.
     * Same arguments as {@link #infer}.
     *
     * @return null when the model was closed or the run cancelled
     */
    Encoded encode(long[] ids, float lengthScale, int speakerId, float noise, float noiseW,
                   RunHandle handle) throws OrtException {
        group.lock.readLock().lock();
        try {
            if (closed || group.isClosed() || cancelled(handle)) {
                return null;
            }
            final Map<String, OnnxTensor> inputs = new HashMap<>();
            return cancellable(handle, inputs, run -> {
                putInputs(env(), inputs, ids, lengthScale, speakerId, noise, noiseW);
                try (OrtSession.Result r = group.session.run(inputs, run)) {
                    final float[][] tensors = new float[group.boundary.length][];
                    final long[][] shapes = new long[group.boundary.length][];
                    for (int i = 0; i < group.boundary.length; i++) {
                        final OnnxValue v = r.get(i);
                        tensors[i] = floats(v);
                        if (tensors[i] == null) {
                            return null;
                        }
                        shapes[i] = ((OnnxTensor) v).getInfo().getShape();
                    }
                    if (shapes[0].length != 3) {
                        return null;
                    }
                    final float[] durations = group.hasDurations ? floats(r.get(group.boundary.length)) : null;
                    return new Encoded(tensors, shapes,
                            durations != null && durations.length == ids.length ? durations : null);
                }
            });
        } finally {
            group.lock.readLock().unlock();
        }
    }

    private static void closeAll(Map<String, OnnxTensor> tensors) {
        for (OnnxTensor t : tensors.values()) {
            t.close();
        }
        tensors.clear();
    }

    /**
     * Audio for latent frames [from, to) of an encoded chunk: decoded with
     * {@link #DECODE_OVERLAP} frames of context on each side, which are
     * cropped, so consecutive pieces join exactly.
     *
     * @return null when the model was closed or the run cancelled
     */
    float[] decode(Encoded e, int from, int to, RunHandle handle) throws OrtException {
        group.lock.readLock().lock();
        try {
            if (closed || group.isClosed() || cancelled(handle)) {
                return null;
            }
            final int start = Math.max(0, from - DECODE_OVERLAP);
            final int end = Math.min(e.frames, to + DECODE_OVERLAP);
            final int span = end - start;
            if (span <= 0) {
                return new float[0];
            }
            final Map<String, OnnxTensor> inputs = new HashMap<>();
            return cancellable(handle, inputs, run -> {
                putDecoderInputs(inputs, e, start, span);
                final long started = System.nanoTime();
                try (OrtSession.Result r = group.decoder.run(inputs, run)) {
                    final float[] audio = floats(r.get(0));
                    if (audio == null) {
                        return null;
                    }
                    noteDecodeSpeed(audio.length, started);
                    final int hop = Math.max(1, audio.length / span);
                    final int fromIdx = Math.max(0, Math.min(audio.length, (from - start) * hop));
                    final int toIdx = Math.max(fromIdx, Math.min(audio.length, audio.length - (end - to) * hop));
                    return Arrays.copyOfRange(audio, fromIdx, toIdx);
                }
            });
        } finally {
            group.lock.readLock().unlock();
        }
    }

    /**
     * The decoder's inputs: latent frames [start, start+span) (zeros past the
     * chunk's end) and the encoder's other outputs as they are.
     */
    private void putDecoderInputs(Map<String, OnnxTensor> inputs, Encoded e, int start, int span)
            throws OrtException {
        final int have = Math.min(span, e.frames - start);
        final float[] latent = new float[e.channels * span];
        for (int c = 0; c < e.channels; c++) {
            System.arraycopy(e.tensors[0], c * e.frames + start, latent, c * span, have);
        }
        final OrtEnvironment env = env();
        inputs.put(group.boundary[0], OnnxTensor.createTensor(env, FloatBuffer.wrap(latent),
                new long[] {1, e.channels, span}));
        for (int i = 1; i < group.boundary.length; i++) {
            inputs.put(group.boundary[i], OnnxTensor.createTensor(env, FloatBuffer.wrap(e.tensors[i]),
                    e.shapes[i]));
        }
    }

    /** Piper's input names (piper's export, also Coqui's through sherpa-onnx). */
    static boolean hasPiperInputs(java.util.Set<String> names) {
        return names.containsAll(java.util.Arrays.asList("input", "input_lengths", "scales"));
    }

    /**
     * Facebook's MMS (and icefall) VITS, as sherpa-onnx exports it: the same
     * model with ids as "x"/"x_length" and the three scales as separate
     * one-value inputs (offline-tts-vits-model.cc, RunVits).
     */
    static boolean hasMmsInputs(java.util.Set<String> names) {
        return names.containsAll(java.util.Arrays.asList(
                "x", "x_length", "noise_scale", "length_scale", "noise_scale_w"));
    }

    /**
     * tiny-voca ({@link TinyVoca}): tokens and stress, its voice index, a speed instead of scales;
     * or the RL10x Indic model ({@link TinyIndic}): a nasal flag in stress's place, plus each
     * token's language and a style.
     */
    static boolean hasTinyVocaInputs(java.util.Set<String> names) {
        return names.containsAll(java.util.Arrays.asList("tokens", "voice", "speed",
                "pitch_shift", "pitch_range"))
                && (names.contains("stress") || names.containsAll(java.util.Arrays.asList("nasal", "langs", "style")));
    }

    /** KittenTTS 2 ({@link Kitten}): ids, a style row, a speed instead of scales. */
    static boolean hasKittenInputs(java.util.Set<String> names) {
        return names.size() == 3 && names.containsAll(java.util.Arrays.asList("input_ids", "style", "speed"));
    }

    /** Paradee: ids, a speed scalar, and optional speaker {@code voice} (no Kitten style pack). */
    static boolean hasParadeeInputs(java.util.Set<String> names) {
        return names.containsAll(java.util.Arrays.asList("input_ids", "speed"))
                && !names.contains("style");
    }

    private Kitten.Style kittenStyle() throws OrtException {
        Kitten.Style s = kittenStyle;
        if (s == null) {
            synchronized (this) {
                s = kittenStyle;
                if (s == null) {
                    try {
                        s = new Kitten.Style(new File(file.getParentFile(), Kitten.STYLE));
                    } catch (java.io.IOException e) {
                        throw new OrtException("Kitten style pack unavailable: " + e.getMessage());
                    }
                    kittenStyle = s;
                }
            }
        }
        return s;
    }

    private void putInputs(OrtEnvironment env, Map<String, OnnxTensor> inputs, long[] ids,
                           float lengthScale, int speakerId, float noise, float noiseW)
            throws OrtException {
        if (group.kittenInputs) {
            inputs.put("input_ids", OnnxTensor.createTensor(env, LongBuffer.wrap(ids), new long[] {1, ids.length}));
            inputs.put("style", OnnxTensor.createTensor(env, FloatBuffer.wrap(kittenStyle().row(ids.length,
                            config.numSpeakers > 1 ? speakerId : 0, config.numSpeakers)),
                    new long[] {1, Kitten.DIM}));
            inputs.put("speed", scalar(env, 1f / Math.max(0.05f, lengthScale)));
            return;
        }
        if (group.paradeeInputs) {
            inputs.put("input_ids", OnnxTensor.createTensor(env, LongBuffer.wrap(ids), new long[] {1, ids.length}));
            inputs.put("speed", scalar(env, 1f / Math.max(0.05f, lengthScale)));
            if (group.hasVoiceInput) {
                final int vid = config.numSpeakers > 1 ? speakerId : config.defaultSpeakerId;
                inputs.put("voice", OnnxTensor.createTensor(env,
                        LongBuffer.wrap(new long[] {vid}), new long[] {1}));
            }
            return;
        }
        if (group.tinyVocaInputs) {
            final long[] shape = {1, ids.length};
            inputs.put("tokens", OnnxTensor.createTensor(env, LongBuffer.wrap(TinyVoca.tokens(ids)), shape));
            final boolean indic = config.tinyIndic != null;
            inputs.put(indic ? "nasal" : "stress",
                    OnnxTensor.createTensor(env, LongBuffer.wrap(TinyVoca.stress(ids)), shape));
            // One voice per config over the shared file, as the Rasa speakers; an imported file lists all of its own
            inputs.put("voice", OnnxTensor.createTensor(env, LongBuffer.wrap(
                    new long[] {config.numSpeakers > 1 ? speakerId : config.defaultSpeakerId}), new long[] {1}));
            // The Indic export takes these three as true scalars (shape []), tiny-voca as [1]
            final long[] one = indic ? new long[0] : new long[] {1};
            inputs.put("speed", scalar(env, 1f / Math.max(0.05f, lengthScale), one));
            inputs.put("pitch_shift", scalar(env, 0f, one)); // pitch is libsonic's, as for every voice
            inputs.put("pitch_range", scalar(env, 1f, one));
            if (group.pitchOffsetInput) {
                // Tiny Vanya: the voice's own pitch, per token (its card's default)
                final float[] pitch = new float[ids.length];
                java.util.Arrays.fill(pitch, config.tinyVocaPitchOffset);
                inputs.put("pitch_offset", OnnxTensor.createTensor(env, FloatBuffer.wrap(pitch), shape));
            }
            if (indic) {
                final long[] langs = new long[ids.length];
                java.util.Arrays.fill(langs, config.tinyIndic.language);
                inputs.put("langs", OnnxTensor.createTensor(env, LongBuffer.wrap(langs), shape));
                inputs.put("style", OnnxTensor.createTensor(env, LongBuffer.wrap(new long[] {0}), new long[] {1}));
            }
            return;
        }
        final boolean mms = group.mmsInputs;
        inputs.put(mms ? "x" : "input", OnnxTensor.createTensor(env, LongBuffer.wrap(ids),
                new long[] {1, ids.length}));
        inputs.put(mms ? "x_length" : "input_lengths", OnnxTensor.createTensor(env,
                LongBuffer.wrap(new long[] {ids.length}), new long[] {1}));
        final float noiseScale = config.noiseScale * noise;
        final float noiseWScale = config.noiseW * noiseW;
        if (mms) {
            inputs.put("noise_scale", scalar(env, noiseScale));
            inputs.put("length_scale", scalar(env, lengthScale));
            inputs.put("noise_scale_w", scalar(env, noiseWScale));
        } else {
            inputs.put("scales", OnnxTensor.createTensor(env, FloatBuffer.wrap(new float[] {
                    noiseScale, lengthScale, noiseWScale}), new long[] {3}));
        }
        if (group.hasSpeakerInput) {
            // A one-voice config over a multi-speaker file (each Rasa voice)
            // names its speaker as the default.
            final int sid = config.numSpeakers > 1 ? speakerId : config.defaultSpeakerId;
            inputs.put("sid", OnnxTensor.createTensor(env,
                    LongBuffer.wrap(new long[] {sid}), new long[] {1}));
        }
    }

    private static OnnxTensor scalar(OrtEnvironment env, float value) throws OrtException {
        return scalar(env, value, new long[] {1});
    }

    private static OnnxTensor scalar(OrtEnvironment env, float value, long[] shape) throws OrtException {
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(new float[] {value}), shape);
    }

    private static float[] floats(OnnxValue value) {
        if (!(value instanceof OnnxTensor)) {
            return null;
        }
        final FloatBuffer buffer = ((OnnxTensor) value).getFloatBuffer();
        if (buffer == null) {
            // tiny-voca's durations are int64 frames
            final LongBuffer longs = ((OnnxTensor) value).getLongBuffer();
            if (longs == null) {
                return null;
            }
            final float[] out = new float[longs.remaining()];
            for (int i = 0; i < out.length; i++) {
                out[i] = longs.get();
            }
            return out;
        }
        final float[] out = new float[buffer.remaining()];
        buffer.get(out);
        return out;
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
    }
}

