package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * A small model that reads the text for a voice ({@link JaYomi}, {@link HebrewReader}, {@link WordStress}), over its
 * optimized copy, written at the first load and memory-mapped after ({@link #optimizedCopy}).
 */
final class ReaderModel implements AutoCloseable {
    final OrtSession session;
    /**
     * Never read: it keeps the mapping alive while ONNX Runtime reads the weights from it.
     * proguard-rules.pro names it, or R8 drops it and the next run reads freed memory.
     */
    @SuppressWarnings({"FieldCanBeLocal", "unused"})
    private final ByteBuffer mapped;

    private ReaderModel(OrtSession session, ByteBuffer mapped) {
        this.session = session;
        this.mapped = mapped;
    }

    /** Readers are short work: no more than four threads. */
    static int threads() {
        return Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
    }

    /**
     * Where a graph's optimized copy goes: beside the real file, which for an installed voice is
     * the shared store's {@code <md5>.onnx}, so {@code <md5>.<runtime version>.ort}. Null when the
     * name is not an .onnx one.
     */
    static File optimizedCopy(File model) {
        try {
            final File real = model.getCanonicalFile();
            final String name = real.getName();
            if (!name.endsWith(".onnx")) {
                return null;
            }
            return new File(real.getParentFile(),
                    name.substring(0, name.length() - ".onnx".length()) + "." + PiperModel.env().getVersion() + ".ort");
        } catch (IOException e) {
            return null;
        }
    }

    static ReaderModel open(File model, int threads) throws OrtException {
        final File ort = optimizedCopy(model);
        if (ort != null && !ort.isFile()) {
            ModelFiles.saveOptimized(model, ort, threads);
        }
        if (ort != null && ort.isFile()) {
            try {
                final ByteBuffer bytes = ModelFiles.map(ort);
                return new ReaderModel(PiperModel.open(null, bytes, threads), bytes);
            } catch (Exception e) {
                ModelFiles.dropUnloadable(ort); // safe for shared store: only deletes after a second failure
            }
        }
        return new ReaderModel(PiperModel.open(model, null, threads), null);
    }

    /** What is taken from a run's answer. */
    interface Answer<T> {
        T of(OrtSession.Result r) throws OrtException;
    }

    /** A reader shared by the loaded copies of its voice. Its own lock: opening or running one never holds up another. */
    private static final class Shared {
        ReaderModel reader;
        int users;
        boolean closed;
    }

    private static final Map<File, Shared> OPEN = new HashMap<>();

    /** A voice that reads with this model was loaded: {@link #close} belongs to it. */
    static void use(File model) {
        synchronized (OPEN) {
            OPEN.computeIfAbsent(model, f -> new Shared()).users++;
        }
    }

    /** One run of a voice's reader, opened at the first; null once it was closed meanwhile. */
    static <T> T run(File model, Map<String, OnnxTensor> feeds, Answer<T> answer) throws OrtException {
        final Shared shared;
        synchronized (OPEN) {
            shared = OPEN.get(model);
        }
        if (shared == null) {
            return null;
        }
        synchronized (shared) {
            if (shared.closed) {
                return null;
            }
            if (shared.reader == null) {
                shared.reader = open(model, threads());
            }
            try (OrtSession.Result r = shared.reader.session.run(feeds)) {
                return answer.of(r);
            }
        }
    }

    /** With the last voice that uses it, and not while it reads. */
    static void close(File model) {
        final Shared shared;
        synchronized (OPEN) {
            shared = OPEN.get(model);
            if (shared == null || --shared.users > 0) {
                return;
            }
            OPEN.remove(model);
        }
        synchronized (shared) {
            shared.closed = true;
            if (shared.reader != null) {
                shared.reader.close();
            }
        }
    }

    @Override
    public void close() {
        PiperModel.closeQuietly(session);
    }
}
