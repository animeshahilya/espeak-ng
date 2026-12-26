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
import ai.onnxruntime.OrtSession;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * A natural voice's model files on the phone: the ORT-format optimized copies built from the original, the shared copies voices with the same bytes use, what identifies the bytes, and what can be deleted.
 */
public final class ModelFiles {
    private static final String TAG = "PiperModelFiles";

    private ModelFiles() {
    }

    /**
     * Deletes the downloaded model once its optimized copy has loaded: the
     * phone kept both, twice the space (Piper medium 17 + 18 MB). Kept where
     * a voice has no {@code source} record: it could not be matched to its
     * catalog entry again, or was imported (no catalog has it).
     */
    static void dropOriginal(File onnx) {
        final File dir = onnx.getParentFile();
        if (!new File(dir, PiperVoiceStore.SOURCE_FILE).isFile()
                || new File(dir, PiperVoiceStore.IMPORTED_FILE).isFile()) {
            return;
        }
        try {
            java.nio.file.Files.deleteIfExists(onnx.toPath()); // the voice's own copy, or its link into the store
            dropSharedOriginal(dir, PiperModel.env().getVersion());
        } catch (IOException | RuntimeException ignored) {
            // Kept; tried again at the next load.
        }
    }

    /**
     * The same for the shared store's original, which every downloaded model moves into. Voices still linked to it
     * (not used yet) are linked to the optimized copy first: deleting it under them left them with nothing to load.
     * Stays while an imported voice, or one of unknown origin, uses it.
     */
    static void dropSharedOriginal(File voiceDir, String version) throws IOException {
        final String md5 = sourceMd5(voiceDir);
        final File voices = voiceDir.getParentFile();
        final File store = voices == null ? null : new File(voices.getParentFile(), PiperVoiceStore.SHARED_DIR);
        final File original = new File(store, md5 + ".onnx");
        if (md5 == null || !original.isFile() || !hasSharedOptimized(store, md5, version)) {
            return;
        }
        final java.util.List<File> linked = new java.util.ArrayList<>();
        final File[] dirs = voices.listFiles();
        for (File dir : dirs == null ? new File[0] : dirs) {
            final File model = new File(dir, PiperVoiceStore.MODEL_FILE);
            if (model.isFile() && SharedModels.sameFile(model, original)) {
                if (!md5.equals(sourceMd5(dir)) || new File(dir, PiperVoiceStore.IMPORTED_FILE).isFile()) {
                    return;
                }
                linked.add(model);
            }
        }
        for (File model : linked) {
            for (String suffix : new String[] {PiperModel.ENCODER_SUFFIX, PiperModel.DECODER_SUFFIX, PiperModel.OPTIMIZED_SUFFIX}) {
                final File copy = new File(store, md5 + "." + version + suffix);
                if (copy.isFile() && !SharedModels.linkOrCopy(copy,
                        new File(model.getParentFile(), PiperModel.OPTIMIZED_PREFIX + version + suffix))) {
                    return;
                }
            }
            java.nio.file.Files.deleteIfExists(model.toPath());
        }
        java.nio.file.Files.deleteIfExists(original.toPath());
    }

    /**
     * After an ONNX Runtime update, with the original deleted: takes the
     * optimized copy an older runtime wrote (ORT format loads in newer
     * runtimes) under the current name. If it fails to load, the caller
     * deletes it and the voice is downloaded again.
     */
    static void adoptOlderOptimized(File onnx, File optimized, File encoder, File decoder) {
        final File dir = onnx.getParentFile();
        final File[] old = dir == null ? null : dir.listFiles((d, n) -> n.startsWith(PiperModel.OPTIMIZED_PREFIX)
                && n.endsWith(PiperModel.ENCODER_SUFFIX) && !n.equals(encoder.getName()));
        if (old != null) {
            for (File enc : old) {
                final File dec = new File(dir, enc.getName().replace(PiperModel.ENCODER_SUFFIX, PiperModel.DECODER_SUFFIX));
                if (dec.isFile() && enc.renameTo(encoder) && dec.renameTo(decoder)) {
                    return;
                }
            }
        }
        final File[] whole = dir == null ? null : dir.listFiles((d, n) -> n.startsWith(PiperModel.OPTIMIZED_PREFIX)
                && n.endsWith(PiperModel.OPTIMIZED_SUFFIX) && !n.equals(optimized.getName()));
        if (whole != null && whole.length > 0) {
            //noinspection ResultOfMethodCallIgnored
            whole[0].renameTo(optimized);
        }
    }

    /**
     * Identifies a model's bytes for caches and session sharing: the MD5 the
     * voice was installed with ({@code source}), else the file's size and
     * time. Works with the original deleted.
     */
    static String stamp(File onnx) {
        final String md5 = sourceMd5(onnx.getParentFile());
        return md5 != null ? md5 : onnx.length() + ":" + onnx.lastModified();
    }

    private static final java.util.Map<String, Object[]> sSourceMd5Cache =
            new java.util.HashMap<>();

    /**
     * {@code source}'s first line: the installed model's MD5, or null.
     * Memoized per {@code source} file (validated by its length and mtime):
     * the settings' size columns and session sharing ask every voice for it
     * repeatedly - {@code sharedWith} alone re-read them all per voice row,
     * opening a stream each time on the calling (often main) thread.
     */
    static String sourceMd5(File dir) {
        if (dir == null) {
            return null;
        }
        final File source = new File(dir, PiperVoiceStore.SOURCE_FILE);
        if (!source.isFile()) {
            return null;
        }
        final long stamp = source.lastModified();
        final long length = source.length();
        final String key = source.getAbsolutePath();
        synchronized (sSourceMd5Cache) {
            final Object[] hit = sSourceMd5Cache.get(key);
            if (hit != null && (Long) hit[0] == stamp && (Long) hit[1] == length) {
                return (String) hit[2];
            }
        }
        final String md5;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(source),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            final String line = r.readLine();
            md5 = line == null || line.trim().isEmpty() || "null".equals(line.trim())
                    ? null : line.trim().toLowerCase(java.util.Locale.ROOT);
        } catch (IOException e) {
            return null;
        }
        synchronized (sSourceMd5Cache) {
            sSourceMd5Cache.put(key, new Object[] {stamp, length, md5});
        }
        return md5;
    }

    /** Whether a voice folder still has something to load: the model or an optimized copy of it. */
    static boolean hasModel(File dir) {
        if (new File(dir, PiperVoiceStore.MODEL_FILE).isFile()) {
            return true;
        }
        final File[] ort = dir.listFiles((d, n) -> n.startsWith(PiperModel.OPTIMIZED_PREFIX) && n.endsWith(".ort"));
        if (ort != null) {
            for (File f : ort) {
                if (f.isFile()) { // a link into the shared store counts only while it resolves
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether the shared store holds an optimized copy of the model with
     * this MD5 for this runtime: enough to install another voice of it
     * (a second Rasa voice) with no model at all.
     */
    static boolean hasSharedOptimized(File sharedDir, String md5) {
        return hasSharedOptimized(sharedDir, md5, PiperModel.env().getVersion());
    }

    private static boolean hasSharedOptimized(File sharedDir, String md5, String version) {
        final String base = md5.toLowerCase(java.util.Locale.ROOT) + "." + version;
        return (new File(sharedDir, base + PiperModel.ENCODER_SUFFIX).isFile() && new File(sharedDir, base + PiperModel.DECODER_SUFFIX).isFile())
                || new File(sharedDir, base + PiperModel.OPTIMIZED_SUFFIX).isFile();
    }

    /** model.onnx -> model.<ONNX Runtime version><suffix>: a runtime update re-optimizes. */
    static File derivedFile(File onnx, String suffix) {
        return new File(onnx.getParentFile(), PiperModel.OPTIMIZED_PREFIX + PiperModel.env().getVersion() + suffix);
    }

    /**
     * File in the shared directory holding the pre-optimized model, if this
     * voice shares its model weights with others (e.g. AI4Bharat Rasa voices).
     */
    static File sharedDerivedFile(File onnx, String suffix) {
        final File dir = onnx.getParentFile();
        final String md5 = sourceMd5(dir);
        if (md5 == null) {
            return null;
        }
        final File parent = dir.getParentFile();
        if (parent == null) {
            return null;
        }
        final File sharedDir = new File("voices".equals(parent.getName()) ? parent.getParentFile() : parent,
                PiperVoiceStore.SHARED_DIR);
        if (!sharedDir.isDirectory() && !sharedDir.mkdirs()) {
            return null;
        }
        return new File(sharedDir, md5 + "." + PiperModel.env().getVersion() + suffix);
    }

    /**
     * What a new optimized copy replaces: earlier optimized copies of
     * model.onnx and unfinished ones.
     */
    static boolean staleBeforeOptimizing(String name) {
        return name.startsWith(PiperModel.OPTIMIZED_PREFIX)
                && (name.endsWith(".ort") || name.endsWith(".tmp"));
    }

    /**
     * Writes the optimized copy: encoder and decoder if the model splits,
     * else one alignment-enabled model. On any failure there is simply none.
     */
    static void buildOptimized(File onnx, File optimized, File encoder, File decoder, int threads) {
        final File dir = onnx.getParentFile();
        final File[] stale = dir.listFiles((d, n) -> staleBeforeOptimizing(n));
        if (stale != null) {
            for (File f : stale) {
                f.delete();
            }
        }
        final File sharedEnc = sharedDerivedFile(onnx, PiperModel.ENCODER_SUFFIX);
        final File sharedDec = sharedDerivedFile(onnx, PiperModel.DECODER_SUFFIX);
        final File sharedOpt = sharedDerivedFile(onnx, PiperModel.OPTIMIZED_SUFFIX);
        final File encoderSource = new File(dir, PiperModel.OPTIMIZED_PREFIX + "encoder.tmp");
        final File decoderSource = new File(dir, PiperModel.OPTIMIZED_PREFIX + "decoder.tmp");
        try {
            if (PiperSplit.split(onnx, encoderSource, decoderSource)
                    && saveOptimized(encoderSource, encoder, threads)) {
                if (saveOptimized(decoderSource, decoder, threads)) {
                    if (sharedEnc != null && !sharedEnc.isFile()) {
                        share(encoder, sharedEnc);
                        share(decoder, sharedDec);
                    }
                    return;
                }
                encoder.delete();
            }
        } catch (IOException | RuntimeException e) {
            // Not splittable: one model below. Logged (once per load at
            // most): a systematic failure here otherwise re-pays full
            // optimization on every load in silence.
            android.util.Log.w(TAG, "Split optimization failed for " + onnx.getParent(), e);
        } finally {
            encoderSource.delete();
            decoderSource.delete();
        }
        final File aligned = new File(dir, PiperModel.OPTIMIZED_PREFIX + "aligned.tmp");
        try {
            if (saveOptimized(PiperAlignment.addDurationOutput(onnx, aligned) ? aligned : onnx, optimized,
                    threads)) {
                if (sharedOpt != null && !sharedOpt.isFile()) {
                    share(optimized, sharedOpt);
                }
            }
        } catch (IOException | RuntimeException e) {
            // No optimized copy: loads read the original.
            android.util.Log.w(TAG, "Optimized copy failed for " + onnx.getParent(), e);
        } finally {
            aligned.delete();
        }
    }

    /**
     * Moves a freshly built file into the shared store and links it back, so
     * the real bytes live in the shared dir (kept while any voice of that
     * model is installed) rather than inside the first voice's dir, where
     * deleting that voice left every other voice's link dangling.
     */
    private static void share(File built, File shared) {
        if (built.renameTo(shared) && !SharedModels.linkOrCopy(shared, built)) {
            shared.renameTo(built); // keep this voice working without a share
        }
    }

    /** Whether a model is in ONNX Runtime's own format, by its flatbuffer identifier (names can lie). */
    static boolean isOrtFormat(File model) {
        final byte[] head = new byte[8];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(model))) {
            in.readFully(head);
        } catch (IOException e) {
            return false;
        }
        return head[4] == 'O' && head[5] == 'R' && head[6] == 'T' && head[7] == 'M';
    }

    /**
     * Turns an optimized copy into ONNX format, in place (in the shared store
     * for a linked one). ONNX Runtime skips every optimization for a model in
     * its own format, so {@link PiperModel#foldWeights} did nothing there and
     * Kitten unpacked its weights on every run (2.17 and 2.18: a phrase took
     * 155 ms instead of 85 on a Pixel 11 Pro). On failure the copy stays as
     * it is: slower, but it speaks.
     */
    static void makeFoldable(File optimized, int threads) {
        if (!isOrtFormat(optimized)) {
            return;
        }
        try {
            final File real = optimized.getCanonicalFile();
            saveOptimized(real, real, threads, "ONNX");
        } catch (IOException e) {
            android.util.Log.w(TAG, "No foldable copy of " + optimized, e);
        }
    }

    /** {@code source} graph-optimized into ONNX Runtime's format at {@code out}. */
    static boolean saveOptimized(File source, File out, int threads) {
        return saveOptimized(source, out, threads, "ORT");
    }

    private static boolean saveOptimized(File source, File out, int threads, String format) {
        final File partial = new File(out.getParentFile(), out.getName() + ".tmp");
        try (OrtSession.SessionOptions options = PiperModel.options(threads)) {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            options.setOptimizedModelFilePath(partial.getAbsolutePath());
            options.addConfigEntry("session.save_model_format", format);
            PiperModel.env().createSession(source.getAbsolutePath(), options).close();
            if (partial.renameTo(out)) {
                return true;
            }
        } catch (OrtException | RuntimeException e) {
            // Falls through: no copy.
            android.util.Log.w(TAG, "Saving optimized copy " + out.getName() + " failed", e);
        }
        partial.delete();
        return false;
    }

    /** Shared copies that failed to load once already ({@link #dropUnloadable}). */
    private static final java.util.Set<String> sUnloadable = new java.util.HashSet<>();

    /**
     * An optimized copy that did not load, stale or damaged: it is made again
     * at the next load. One linked from the shared store goes there only when
     * it fails a second time: the first may have been a lack of memory, but a
     * damaged one that stayed was linked again by every load, and the voice
     * never came back.
     */
    static void dropUnloadable(File copy) {
        try {
            final File real = copy.getCanonicalFile();
            if (!real.equals(copy.getAbsoluteFile())
                    && SharedModels.isIn(real, PiperVoiceStore.SHARED_DIR)) {
                synchronized (sUnloadable) {
                    if (!sUnloadable.add(real.getPath())) {
                        sUnloadable.remove(real.getPath());
                        //noinspection ResultOfMethodCallIgnored
                        real.delete();
                    }
                }
            }
        } catch (IOException e) {
            android.util.Log.w(TAG, "Cannot resolve " + copy, e);
        }
        //noinspection ResultOfMethodCallIgnored
        copy.delete();
    }

    static ByteBuffer map(File file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            return raf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
        }
    }
}
