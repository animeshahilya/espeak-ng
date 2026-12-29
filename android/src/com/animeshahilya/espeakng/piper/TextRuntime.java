/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;

import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * What runs a kind of voice that reads text itself ({@link VoiceKind#readsText}):
 * opened once per model file and shared by the voices on it. {@link PiperModel}
 * holds its lock around every call.
 */
interface TextRuntime extends Closeable {
    /** A chunk of text as the numbers the phrase cache knows it by; empty when it says nothing. */
    long[] ids(String text);

    /** The voice whose files are in {@code voiceDir}. */
    Speaker speaker(File voiceDir) throws IOException;

    @Override
    void close();

    interface Speaker {
        /**
         * The audio of {@link #ids}, the same each time (the phrase cache relies on it), with
         * {@code out} also handed out while it is made. Null when cancelled, or when {@code out}
         * returns false.
         */
        float[] synthesize(long[] ids, OrtSession.RunOptions run, BooleanSupplier cancelled,
                           PiperModel.Frames out) throws OrtException;
    }
}
