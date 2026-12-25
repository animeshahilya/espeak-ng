/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;

/** One model run's inputs by name, freed together; and tensors to and from arrays. */
final class Tensors extends HashMap<String, OnnxTensor> implements AutoCloseable {
    private static final long[] ONE = {1};

    void put(String name, long[] values, long... shape) throws OrtException {
        put(name, of(values, shape));
    }

    void put(String name, float[] values, long... shape) throws OrtException {
        put(name, of(FloatBuffer.wrap(values), shape));
    }

    /** One value in a tensor of shape [1]. */
    void put(String name, long value) throws OrtException {
        put(name, new long[] {value}, ONE);
    }

    void put(String name, float value) throws OrtException {
        put(name, new float[] {value}, ONE);
    }

    @Override
    public void close() {
        for (OnnxTensor t : values()) {
            t.close();
        }
        clear();
    }

    static OnnxTensor of(long[] values, long... shape) throws OrtException {
        return OnnxTensor.createTensor(PiperModel.env(), LongBuffer.wrap(values), shape);
    }

    /** ONNX Runtime reads a {@link #direct} buffer where it is and copies any other into one. */
    static OnnxTensor of(FloatBuffer values, long... shape) throws OrtException {
        return OnnxTensor.createTensor(PiperModel.env(), values, shape);
    }

    /** Zeros in native memory. */
    static FloatBuffer direct(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    /** A tensor's values, the caller's to keep; int64 ones (tiny-voca's durations) as floats. Null for neither. */
    static float[] floats(OnnxValue value) {
        if (!(value instanceof OnnxTensor)) {
            return null;
        }
        final FloatBuffer buffer = ((OnnxTensor) value).getFloatBuffer();
        if (buffer != null) {
            // Already a copy made for this call: copying it again doubled the garbage of every run.
            if (buffer.hasArray() && buffer.array().length == buffer.remaining()) {
                return buffer.array();
            }
            final float[] out = new float[buffer.remaining()];
            buffer.get(out);
            return out;
        }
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
}
