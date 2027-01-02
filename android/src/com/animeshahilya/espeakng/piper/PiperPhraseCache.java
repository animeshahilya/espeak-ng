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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Natural-voice audio for chunks a screen reader repeats ("Button",
 * "Double-tap to activate"): the model's raw output, so a repeat skips the
 * model run (tens to hundreds of ms) and only gets the cheap post-processing
 * (level, trim, speed, pitch) - which is why volume, rate and pitch changes
 * keep working on cached audio.
 *
 * <p>Keyed on what the model reads - the voice's model file, speaker, model
 * speed, style and the chunk's phoneme ids - so a dictionary edit, a voice
 * update or another style simply misses; nothing has to invalidate it.
 * Short chunks only (reading stays out), kept from their first sighting:
 * replaying a TalkBack trace of real Pixel screens, that raised the ceiling
 * from 46% to 64% of chunks; it is memory only (gone with the process), which
 * is what makes that acceptable. Least recently used out.
 *
 * <p>Optionally a second tier on storage ({@link #setDisk}), so phrases
 * survive Android restarting the speech service: written only once seen
 * twice (it persists), read back into memory on a memory miss, each file
 * carrying its full key (checked on read), oldest out past the cap.
 * Pure Java: unit-tested on the JVM.
 */
public final class PiperPhraseCache {
    /** What one model run is a function of (its random noise aside). */
    public static final class Key {
        public final String voice;
        public final long[] ids;
        public final int speaker;
        public final float lengthScale;
        public final float noise;
        public final float noiseW;
        private final int hash;

        public Key(String voice, long[] ids, int speaker, float lengthScale, float noise, float noiseW) {
            this.voice = voice;
            this.ids = ids;
            this.speaker = speaker;
            this.lengthScale = lengthScale;
            this.noise = noise;
            this.noiseW = noiseW;
            int h = voice.hashCode();
            h = 31 * h + Arrays.hashCode(ids);
            h = 31 * h + speaker;
            h = 31 * h + Float.floatToIntBits(lengthScale);
            h = 31 * h + Float.floatToIntBits(noise);
            hash = 31 * h + Float.floatToIntBits(noiseW);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key)) {
                return false;
            }
            final Key k = (Key) o;
            return hash == k.hash && speaker == k.speaker && lengthScale == k.lengthScale
                    && noise == k.noise && noiseW == k.noiseW && voice.equals(k.voice)
                    && Arrays.equals(ids, k.ids);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** A cached model run: audio in about [-1, 1] and frames per id (or null). */
    public static final class Entry {
        public final float[] audio;
        public final float[] durations;

        public Entry(float[] audio, float[] durations) {
            this.audio = audio;
            this.durations = durations;
        }
    }

    /**
     * As kept: 16-bit samples, half the memory of floats (twice the phrases in
     * the budget), far finer than the model's own noise floor.
     */
    private static final class Stored {
        final short[] audio;
        final float scale;
        final float[] durations;
        volatile boolean onDisk;

        Stored(float[] audio, float[] durations) {
            float peak = 1e-9f;
            for (float x : audio) {
                if (!Float.isNaN(x) && !Float.isInfinite(x)) {
                    peak = Math.max(peak, Math.abs(x));
                }
            }
            scale = peak / 32767f;
            final float invScale = (scale > 0 && !Float.isNaN(scale) && !Float.isInfinite(scale))
                    ? 1.0f / scale : 1.0f;
            this.audio = new short[audio.length];
            for (int i = 0; i < audio.length; i++) {
                final float sample = audio[i];
                if (Float.isNaN(sample) || Float.isInfinite(sample)) {
                    this.audio[i] = 0;
                    continue;
                }
                long rounded = Math.round(sample * invScale);
                if (rounded > 32767) rounded = 32767;
                else if (rounded < -32768) rounded = -32768;
                this.audio[i] = (short) rounded;
            }
            this.durations = durations == null ? null : durations.clone();
        }

        Stored(short[] audio, float scale, float[] durations, boolean onDisk) {
            this.audio = audio;
            this.scale = scale;
            this.durations = durations;
            this.onDisk = onDisk;
        }

        Entry toEntry() {
            final float s = (!Float.isNaN(scale) && !Float.isInfinite(scale) && scale > 0)
                    ? scale : 1.0f / 32767f;
            final float[] out = new float[audio.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = audio[i] * s;
            }
            return new Entry(out, durations == null ? null : durations.clone());
        }

        long bytes() {
            return 2L * audio.length + (durations == null ? 0 : 4L * durations.length) + 64;
        }
    }

    private final long maxBytes;
    private final int maxSamplesPerEntry;
    private final Map<Key, Stored> entries = new LinkedHashMap<>(64, 0.75f, true);
    /** How often recent chunks were seen; bounded, access-ordered. */
    private final Map<Key, Integer> seen;
    /** Known .pcm filenames in {@link #diskDir}; null until scanned once. */
    private volatile Set<String> diskFiles;
    /** Cached sanitized voice-key prefixes (avoids regex work per lookup). */
    private final Map<String, String> sanitizedPrefixes = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 64;
        }
    };
    /**
     * One process-wide writer for the storage tier: a write is a file stream
     * plus rename (and every 20th a folder scan), none of which may stall the
     * render thread that found the miss. Reads stay synchronous - ~8 ms from
     * storage still beats re-rendering the chunk by 10-50x, which is the
     * whole point of the second tier. Stored entries are immutable, so
     * handing them across is safe.
     */
    private static final ExecutorService DISK_WRITER = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "piper-cache-disk");
        t.setDaemon(true);
        return t;
    });
    /** File names with a write already queued or running: same bytes, no second write. */
    private static final Set<String> PENDING_DISK_WRITES = ConcurrentHashMap.newKeySet();
    private long bytes;
    private File diskDir;
    private long diskMaxBytes;
    private int diskAdmitAfter;
    /** Completions only (touched on the disk writer alone): every 20th trims. */
    private int diskWrites;
    private static final int MAGIC = 0x50435031; // "PCP1"

    /**
     * @param maxBytes           memory budget for the audio
     * @param maxSamplesPerEntry longer chunks are not kept (reading, not UI)
     * @param seenCapacity       recent chunks whose sightings are counted
     */
    public PiperPhraseCache(long maxBytes, int maxSamplesPerEntry, final int seenCapacity) {
        this.maxBytes = maxBytes;
        this.maxSamplesPerEntry = maxSamplesPerEntry;
        this.seen = new LinkedHashMap<Key, Integer>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Integer> eldest) {
                return size() > seenCapacity;
            }
        };
    }

    /**
     * Keeps phrases on storage too: in {@code dir}, at most {@code maxBytes},
     * written once seen {@code admitAfter} times.
     */
    public synchronized void setDisk(File dir, long maxBytes, int admitAfter) {
        diskDir = dir;
        diskMaxBytes = maxBytes;
        diskAdmitAfter = admitAfter;
        diskFiles = null;
        if (dir != null) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
    }

    private Set<String> ensureDiskFiles(File dir) {
        Set<String> files = diskFiles;
        if (files != null) {
            return files;
        }
        files = ConcurrentHashMap.newKeySet();
        final String[] names = dir.list((d, n) -> n.endsWith(".pcm"));
        if (names != null) {
            for (String n : names) {
                files.add(n);
            }
        }
        diskFiles = files;
        return files;
    }

    private static String sanitizePrefix(String voiceKey) {
        final int n = voiceKey.length();
        StringBuilder sb = null;
        for (int i = 0; i < n; i++) {
            final char c = voiceKey.charAt(i);
            final boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
            if (!ok) {
                if (sb == null) {
                    sb = new StringBuilder(n);
                    sb.append(voiceKey, 0, i);
                }
                sb.append('_');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb != null ? sb.toString() : voiceKey;
    }

    private String voicePrefix(String voice) {
        final int bar = voice.indexOf('|');
        final String voiceKey = bar > 0 ? voice.substring(0, bar) : voice;
        String cached = sanitizedPrefixes.get(voiceKey);
        if (cached == null) {
            cached = sanitizePrefix(voiceKey);
            sanitizedPrefixes.put(voiceKey, cached);
        }
        return cached;
    }

    /** A copy of the cached run for {@code key} (the caller's processing may alter it), or null. */
    public synchronized Entry get(Key key) {
        Stored e = entries.get(key);
        if (e == null && diskDir != null) {
            e = readDisk(key);
            if (e != null) {
                put(key, e);
            }
        }
        if (e == null) {
            return null;
        }
        // A hit is a sighting too: once heard often enough, it goes to storage.
        if (diskDir != null && !e.onDisk) {
            final Integer n = seen.get(key);
            final int count = n == null ? 1 : n + 1;
            seen.put(key, count);
            if (count >= diskAdmitAfter) {
                writeDiskAsync(key, e);
            }
        }
        return e.toEntry();
    }

    /** A model run just made for {@code key}: counted, and kept unless too long. */
    public synchronized void offer(Key key, float[] audio, float[] durations) {
        final Integer n = seen.get(key);
        final int count = n == null ? 1 : n + 1;
        seen.put(key, count);
        if (audio == null || audio.length > maxSamplesPerEntry) {
            return;
        }
        Stored e = entries.get(key);
        if (e == null) {
            e = new Stored(audio, durations);
            put(key, e);
        }
        if (diskDir != null && !e.onDisk && count >= diskAdmitAfter) {
            writeDiskAsync(key, e);
        }
    }

    /** Queues the storage write; the caller (often the render thread) never waits on it. */
    private void writeDiskAsync(Key key, Stored e) {
        final File dir = diskDir;
        final long maxBytes = diskMaxBytes;
        if (dir == null || e.onDisk) {
            return;
        }
        final File file = diskFile(dir, key);
        final String name = file.getName();
        final Set<String> known = ensureDiskFiles(dir);
        if (known.contains(name)) {
            e.onDisk = true;
            return;
        }
        if (!PENDING_DISK_WRITES.add(name)) {
            return;
        }
        DISK_WRITER.execute(() -> {
            try {
                writeDisk(dir, file, known, maxBytes, key, e);
            } finally {
                PENDING_DISK_WRITES.remove(name);
            }
        });
    }

    /** Test hook: waits until previously queued disk writes and deletes complete. */
    static void awaitDisk() throws Exception {
        DISK_WRITER.submit(() -> {
        }).get(30, TimeUnit.SECONDS);
    }

    private void put(Key key, Stored e) {
        final Stored old = entries.put(key, e);
        if (old == null) {
            bytes += e.bytes();
        } else {
            bytes += (e.bytes() - old.bytes());
        }
        final Iterator<Map.Entry<Key, Stored>> it = entries.entrySet().iterator();
        while (bytes > maxBytes && it.hasNext()) {
            bytes -= it.next().getValue().bytes();
            it.remove();
        }
    }

    /** "<voice key>-<hash of the whole key>.pcm": a voice's files share its key's prefix. */
    private File diskFile(File dir, Key key) {
        final MessageDigest md = FileUtils.digest("SHA-1");
        md.update(key.voice.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final byte[] idBytes = new byte[key.ids.length * 8];
        int p = 0;
        for (long id : key.ids) {
            for (int b = 0; b < 8; b++) {
                idBytes[p++] = (byte) (id >>> (8 * b));
            }
        }
        md.update(idBytes);
        md.update((key.speaker + ":" + key.lengthScale + ":" + key.noise + ":" + key.noiseW)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final String hex = FileUtils.hex(md.digest()).substring(0, 20);
        return new File(dir, voicePrefix(key.voice) + "-" + hex + ".pcm");
    }

    private static void readFully(DataInputStream in, byte[] dst) throws IOException {
        in.readFully(dst);
    }

    private Stored readDisk(Key key) {
        final Set<String> known = ensureDiskFiles(diskDir);
        if (known.isEmpty()) {
            return null;
        }
        final File f = diskFile(diskDir, key);
        if (!known.contains(f.getName())) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 8192))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("Invalid cache magic in " + f);
            }
            if (!key.voice.equals(in.readUTF()) || in.readInt() != key.speaker
                    || in.readFloat() != key.lengthScale || in.readFloat() != key.noise
                    || in.readFloat() != key.noiseW) {
                return null;
            }
            final int nIds = in.readInt();
            if (nIds < 0 || nIds > 10_000) {
                throw new IOException("Corrupt nIds (" + nIds + ") in " + f);
            }
            final byte[] idBuf = new byte[nIds * 8];
            readFully(in, idBuf);
            final long[] ids = new long[nIds];
            ByteBuffer.wrap(idBuf).asLongBuffer().get(ids);
            if (!Arrays.equals(ids, key.ids)) {
                return null; // a hash collision: never play another phrase
            }
            final int nd = in.readInt();
            if (nd > 50_000 || nd < -1) {
                throw new IOException("Corrupt durations count (" + nd + ") in " + f);
            }
            final float[] durations;
            if (nd < 0) {
                durations = null;
            } else {
                durations = new float[nd];
                final byte[] dBuf = new byte[nd * 4];
                readFully(in, dBuf);
                ByteBuffer.wrap(dBuf).asFloatBuffer().get(durations);
            }
            final float scale = in.readFloat();
            final int audioLen = in.readInt();
            if (audioLen < 0 || audioLen > maxSamplesPerEntry * 2) {
                throw new IOException("Corrupt audioLen (" + audioLen + ") in " + f);
            }
            final short[] audio = new short[audioLen];
            final byte[] aBuf = new byte[audioLen * 2];
            readFully(in, aBuf);
            ByteBuffer.wrap(aBuf).asShortBuffer().get(audio);
            return new Stored(audio, scale, durations, true);
        } catch (Throwable e) {
            known.remove(f.getName());
            //noinspection ResultOfMethodCallIgnored
            f.delete(); // damaged
            return null;
        }
    }

    /** Runs on the disk writer: stream + rename, then the periodic cap trim. */
    private void writeDisk(File dir, File f, Set<String> known, long maxBytes, Key key, Stored e) {
        if (known.contains(f.getName())) {
            e.onDisk = true;
            return;
        }
        final File tmp = new File(dir, f.getName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 8192))) {
            out.writeInt(MAGIC);
            out.writeUTF(key.voice);
            out.writeInt(key.speaker);
            out.writeFloat(key.lengthScale);
            out.writeFloat(key.noise);
            out.writeFloat(key.noiseW);
            out.writeInt(key.ids.length);
            final byte[] idBuf = new byte[key.ids.length * 8];
            ByteBuffer.wrap(idBuf).asLongBuffer().put(key.ids);
            out.write(idBuf);
            out.writeInt(e.durations == null ? -1 : e.durations.length);
            if (e.durations != null) {
                final byte[] dBuf = new byte[e.durations.length * 4];
                ByteBuffer.wrap(dBuf).asFloatBuffer().put(e.durations);
                out.write(dBuf);
            }
            out.writeFloat(e.scale);
            out.writeInt(e.audio.length);
            final byte[] aBuf = new byte[e.audio.length * 2];
            ByteBuffer.wrap(aBuf).asShortBuffer().put(e.audio);
            out.write(aBuf);
        } catch (IOException ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        known.add(f.getName());
        e.onDisk = true;
        if (++diskWrites % 20 == 1) {
            trimDisk(dir, known, maxBytes);
        }
    }

    /** Oldest files out until the folder is under its cap. Runs on the disk writer. */
    private static void trimDisk(File dir, Set<String> known, long maxBytes) {
        final File[] files = dir.listFiles((d, n) -> n.endsWith(".pcm"));
        if (files == null) {
            return;
        }
        long total = 0;
        for (File f : files) {
            total += f.length();
        }
        if (total <= maxBytes) {
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= maxBytes) {
                break;
            }
            total -= f.length();
            known.remove(f.getName());
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /** A deleted voice: its phrases leave storage too (files, on the disk writer). */
    public synchronized void deleteVoice(String voiceKey) {
        forget(voiceKey + "|");
        final File dir = diskDir;
        if (dir == null) {
            return;
        }
        final String prefix = sanitizePrefix(voiceKey) + "-";
        final Set<String> known = diskFiles;
        final File[] files = dir.listFiles((d, n) -> n.startsWith(prefix));
        if (files == null || files.length == 0) {
            return;
        }
        if (known != null) {
            for (File f : files) {
                known.remove(f.getName());
            }
        }
        DISK_WRITER.execute(() -> {
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        });
    }

    /** Drops a voice's audio (unloaded, deleted or updated). */
    public synchronized void forget(String voicePrefix) {
        final Iterator<Map.Entry<Key, Stored>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<Key, Stored> e = it.next();
            if (e.getKey().voice.startsWith(voicePrefix)) {
                bytes -= e.getValue().bytes();
                it.remove();
            }
        }
        seen.keySet().removeIf(k -> k.voice.startsWith(voicePrefix));
    }

    public synchronized long bytes() {
        return bytes;
    }

    public synchronized void clear() {
        entries.clear();
        seen.clear();
        bytes = 0;
    }

    public synchronized int size() {
        return entries.size();
    }
}


