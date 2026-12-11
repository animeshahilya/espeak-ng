/*
 * Copyright (C) 2026 eSpeak NG contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.animeshahilya.espeakng.test;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/**
 * The WAV readings the device tests kept re-deriving inline (header sample
 * rate, sample count, seconds, peak/RMS): 16-bit mono PCM after a 44-byte
 * header, as the framework writes it.
 */
public final class Wav {
    private Wav() {
    }

    /** Sample rate from a WAV header's bytes (little-endian at offset 24). */
    public static int sampleRate(byte[] wav) {
        return (wav[24] & 0xff) | (wav[25] & 0xff) << 8 | (wav[26] & 0xff) << 16;
    }

    /** Sample rate of the WAV at {@code f}, from its header alone. */
    public static int sampleRate(File f) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            final byte[] header = new byte[44];
            raf.readFully(header);
            return sampleRate(header);
        }
    }

    /** 16-bit samples after the 44-byte header. */
    public static long sampleCount(File f) {
        return (f.length() - 44) / 2;
    }

    /** Seconds of audio in the WAV at {@code f}, from header rate and length. */
    public static double seconds(File f) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            final byte[] header = new byte[44];
            raf.readFully(header);
            return (raf.length() - 44) / 2.0 / sampleRate(header);
        }
    }

    /** {sampleRate, sampleCount, peak, rmsX1000} of a whole WAV in memory. */
    public static long[] stats(byte[] all) {
        assertTrue("no WAV header", all.length > 44);
        final int rate = sampleRate(all);
        long peak = 0;
        double sq = 0;
        final int n = (all.length - 44) / 2;
        for (int i = 0; i < n; i++) {
            final int s = (short) ((all[44 + 2 * i] & 0xff) | (all[45 + 2 * i] << 8));
            peak = Math.max(peak, Math.abs(s));
            sq += (double) s * s;
        }
        return new long[]{rate, n, peak, n == 0 ? 0 : (long) (Math.sqrt(sq / n) * 1000)};
    }

    /** {@link #stats(byte[])} for a WAV file. */
    public static long[] stats(File f) throws Exception {
        return stats(Files.readAllBytes(f.toPath()));
    }
}
