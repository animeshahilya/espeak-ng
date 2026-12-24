/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import android.content.Context;
import android.util.Log;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.text.KanjiReader;
import com.animeshahilya.espeakng.util.TolerantPreferences;


import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Model files kept once and shared by every voice that uses them, and clearing out files no voice needs. */
public final class SharedModels {
    private static final String TAG = "SharedModels";

    private SharedModels() {
    }

    /** The shared store's files and their lengths, for {@link CatalogVoice#downloadBytes}. */
    public static Map<String, Long> sharedFiles(Context storageContext) {
        final Map<String, Long> out = new HashMap<>();
        final File[] files = PiperVoiceStore.sharedDir(storageContext).listFiles();
        if (files != null) {
            for (File f : files) {
                out.put(f.getName(), f.length());
            }
        }
        return out;
    }

    /**
     * Symbolic link, falling back to a copy when links are refused. Not a
     * hardlink: Android's SELinux policy denies link() in app storage
     * (AccessDeniedException on a Pixel 8), so every "shared" install was a
     * full copy. {@link PiperModel} memory-maps through the link and keeps
     * its optimized copies beside the link, in the voice's own directory.
     * Pure java.nio so JVM unit tests cover it.
     *
     * @return true when {@code to} now holds {@code from}'s bytes
     */
    public static boolean linkOrCopy(File from, File to) {
        if (!from.isFile()) {
            return false; // a link would dangle
        }
        try {
            if ((to.exists() || java.nio.file.Files.isSymbolicLink(to.toPath())) && !to.delete()) {
                return false;
            }
            if (to.getParentFile() != null) {
                //noinspection ResultOfMethodCallIgnored
                to.getParentFile().mkdirs();
            }
            try {
                java.nio.file.Files.createSymbolicLink(to.toPath(), from.getAbsoluteFile().toPath());
                return true;
            } catch (UnsupportedOperationException | IOException | SecurityException e) {
                PiperDownloads.logw("Link unavailable, copying " + to, e);
            }
            try (InputStream in = new FileInputStream(from);
                 OutputStream out = new FileOutputStream(to)) {
                final byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            return true;
        } catch (IOException e) {
            PiperDownloads.logw("linkOrCopy failed for " + to, e);
            return false;
        }
    }

    /** Shared copy of this catalog entry's model, when present and intact. */
    public static File verifiedSharedModel(Context storageContext, PiperCatalog.CatalogVoice voice) {
        if (voice.modelMd5 == null || voice.modelMd5.isEmpty()) {
            return null;
        }
        final File shared = PiperVoiceStore.sharedModelFile(storageContext, voice.modelMd5);
        try {
            if (shared.isFile() && shared.length() == voice.modelSize
                    && voice.modelMd5.equalsIgnoreCase(PiperDownloads.md5(shared))) {
                return shared;
            }
        } catch (IOException e) {
            PiperDownloads.logw("Cannot hash shared model for " + voice.key, e);
        }
        return null;
    }

    /** How long a caller off the loader thread waits for its dedup. */
    private static final long DEDUP_WAIT_MS = 30_000;

    /** Queues a dedup on the loader thread; {@code done} (if any) counts down after it. */
    static void dedupOnLoader(Context storageContext, long[] saved,
                                      java.util.concurrent.CountDownLatch done) {
        PiperEngine.get().runOnLoader(() -> {
            try {
                final long bytes = dedupSharedModels(storageContext);
                if (saved != null) {
                    saved[0] = bytes;
                }
            } catch (RuntimeException e) {
                PiperDownloads.logw("Shared-model dedup failed", e);
            } finally {
                if (done != null) {
                    done.countDown();
                }
            }
        });
    }

    /**
     * Replaces duplicate on-disk model copies with links to one shared
     * file per MD5, then garbage-collects shared files no voice references.
     * This migrates existing installs (20 × 62 MB Rasa copies) and keeps
     * future ones deduplicated. Idempotent; blocking (hashes models).
     *
     * @return bytes of duplicate copies replaced by links, or -1 when the
     *         loader stayed busy past {@link #DEDUP_WAIT_MS} (the dedup then
     *         still runs once the loader gets to it)
     */
    static long dedupSharedModels(Context storageContext) {
        // On the loader thread: dedup renames model files into the shared
        // store and re-links voice folders, which must not race a load
        // opening the same path on the loader thread.
        if (!PiperEngine.get().isOnLoaderThread()) {
            final long[] saved = {0};
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            dedupOnLoader(storageContext, saved, done);
            try {
                // Bounded: loads queued ahead (or one that hangs in native
                // code) must not hold the caller - and any lock it holds.
                if (!done.await(DEDUP_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "Shared-model dedup still queued behind voice loads");
                    return -1;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
            return saved[0];
        }
        long saved = 0;
        try {
            final List<PiperVoiceStore.Installed> installed = PiperVoiceStore.list(storageContext);
            final java.util.Map<String, List<PiperVoiceStore.Installed>> byMd5 = new java.util.HashMap<>();
            final java.util.Map<String, String> md5Of = new java.util.HashMap<>();
            boolean anyUnreadable = false;
            for (PiperVoiceStore.Installed v : installed) {
                final String[] source = PiperDownloads.installedSource(v);
                if (source == null) {
                    anyUnreadable = true; // its shared files must survive this round
                }
                final String md5 = source != null ? source[0] : null;
                if (md5 == null || md5.isEmpty() || "null".equals(md5)) {
                    continue;
                }
                md5Of.put(v.key, md5);
                java.util.List<PiperVoiceStore.Installed> group = byMd5.get(md5.toLowerCase(Locale.ROOT));
                if (group == null) {
                    group = new ArrayList<>();
                    byMd5.put(md5.toLowerCase(Locale.ROOT), group);
                }
                group.add(v);
            }
            for (Map.Entry<String, List<PiperVoiceStore.Installed>> e : byMd5.entrySet()) {
                final List<PiperVoiceStore.Installed> group = e.getValue();
                // One voice is enough: its model moves into the store, so the
                // next voice with this file (a second Rasa voice) installs
                // without downloading 62 MB again.
                File canonical = null;
                for (PiperVoiceStore.Installed v : group) {
                    final File m = v.model();
                    if (m.isFile()) {
                        canonical = m;
                        break;
                    }
                }
                if (canonical == null) {
                    continue;
                }
                final File shared = PiperVoiceStore.sharedModelFile(storageContext, e.getKey());
                if (!shared.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    shared.getParentFile().mkdirs();
                    // Moved, not copied: no extra 62 MB, and a model the engine
                    // has memory-mapped keeps working (same inode).
                    if (!java.nio.file.Files.isSymbolicLink(canonical.toPath())
                            && canonical.renameTo(shared)) {
                        if (!linkOrCopy(shared, canonical)) {
                            //noinspection ResultOfMethodCallIgnored
                            shared.renameTo(canonical); // put the voice back as it was
                            continue;
                        }
                    } else {
                        try {
                            final File tmp = new File(shared.getPath() + ".tmp");
                            try (InputStream in = new FileInputStream(canonical);
                                 OutputStream out = new FileOutputStream(tmp)) {
                                final byte[] buf = new byte[1 << 16];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    out.write(buf, 0, n);
                                }
                            }
                            if (!tmp.renameTo(shared)) {
                                //noinspection ResultOfMethodCallIgnored
                                tmp.delete();
                                continue;
                            }
                        } catch (IOException ex) {
                            PiperDownloads.logw("Cannot publish shared model", ex);
                            continue;
                        }
                    }
                }
                for (PiperVoiceStore.Installed v : group) {
                    final File m = v.model();
                    if (m.isFile() && !sameFile(m, shared)) {
                        final long duplicateBytes = m.length();
                        if (linkOrCopy(shared, m)) {
                            saved += Math.max(0, duplicateBytes);
                        }
                    }
                }
            }
            if (!anyUnreadable) {
                collectSharedGarbage(storageContext, md5Of);
            } else {
                Log.w(TAG, "Skipping shared garbage collection: a voice source was unreadable");
            }
        } catch (RuntimeException ex) {
            PiperDownloads.logw("Shared-model dedup failed", ex);
        }
        return saved;
    }

    /** Same underlying file (a hard/symbolic link to it or same path). */
    public static boolean sameFile(File a, File b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.equals(b)) {
            return true;
        }
        try {
            if (a.exists() && b.exists()) {
                return java.nio.file.Files.isSameFile(a.toPath(), b.toPath());
            }
        } catch (IOException | SecurityException ignored) {
            // Compare the paths instead.
        }
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (IOException e) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    /** Deletes shared copies no installed voice references anymore. */
    public static void collectSharedGarbage(Context storageContext,
            Map<String, String> md5OfKey) {
        final java.util.Set<String> referenced = new java.util.HashSet<>();
        if (md5OfKey != null) {
            for (String md5 : md5OfKey.values()) {
                if (md5 != null && !md5.isEmpty() && !"null".equals(md5)) {
                    referenced.add(md5.toLowerCase(Locale.ROOT));
                }
            }
        } else {
            for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
                final String[] source = PiperDownloads.installedSource(v);
                if (source == null) {
                    // Fail safe: an unreadable source means this voice's
                    // shared files look unreferenced. Skip shared deletion
                    // this round (voice-folder garbage below still runs).
                    Log.w(TAG, "Skipping shared garbage collection: a voice source was unreadable");
                    final String runtime0 = PiperModel.loadedRuntimeVersion();
                    for (PiperVoiceStore.Installed x : PiperVoiceStore.list(storageContext)) {
                        collectVoiceGarbage(x.dir, runtime0);
                    }
                    return;
                }
                if (source[0] != null && !source[0].isEmpty()
                        && !"null".equals(source[0])) {
                    referenced.add(source[0].toLowerCase(Locale.ROOT));
                }
            }
        }
        // Pocket's and Kitten's companion files (decoder, style pack...) live in the store too.
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (v.config != null && v.config.hasCompanions()) {
                for (String[] f : v.config.companionFiles.values()) {
                    if (PiperCatalog.isMd5(f[2])) {
                        referenced.add(f[2].toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        if (KanjiReader.isOn(TolerantPreferences.of(EspeakApp.prefs(storageContext)))) {
            referenced.add(KanjiReader.MD5); // eSpeak reads with it too
        }
        final String runtime = PiperModel.loadedRuntimeVersion();
        collectSharedGarbage(PiperVoiceStore.sharedDir(storageContext), referenced, runtime);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            collectVoiceGarbage(v.dir, runtime);
        }
    }

    /** {@link #collectVoiceGarbage(File, String)} for every installed voice (service start). */
    public static void collectVoiceGarbage(Context storageContext) {
        final String runtime = PiperModel.loadedRuntimeVersion();
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            collectVoiceGarbage(v.dir, runtime);
        }
    }

    private static final java.util.regex.Pattern VOICE_VERSIONED =
            java.util.regex.Pattern.compile("model\\.(\\d+\\.\\d+\\.\\d+)\\.(.+)");

    /**
     * A voice folder's leftovers: links into the shared store whose target
     * went (a Galaxy S25 Ultra kept 1.29 links in every voice after the
     * store dropped those copies), and what another ONNX Runtime version made
     * here (optimized copies) once this
     * runtime's own copy exists. Older copies alone stay: they are adopted
     * when the original model is gone.
     */
    static void collectVoiceGarbage(File dir, String runtime) {
        final File[] files = dir != null ? dir.listFiles() : null;
        if (files == null) {
            return;
        }
        final java.util.Set<String> names = new java.util.HashSet<>();
        for (File f : files) {
            names.add(f.getName());
        }
        for (File f : files) {
            final boolean danglingLink = java.nio.file.Files.isSymbolicLink(f.toPath()) && !f.exists();
            boolean superseded = false;
            if (runtime != null) {
                final java.util.regex.Matcher m = VOICE_VERSIONED.matcher(f.getName());
                superseded = m.matches() && !runtime.equals(m.group(1))
                        && names.contains("model." + runtime + "." + m.group(2));
            }
            if (danglingLink || superseded) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    public static void collectSharedGarbage(File dir, java.util.Set<String> referenced) {
        collectSharedGarbage(dir, referenced, null);
    }

    /**
     * Also, with {@code runtime} known: a copy another ONNX Runtime version
     * wrote ({@code <md5>.<version>.enc.ort}) goes once this runtime's copy
     * of it exists (Galaxy S25 Ultra: 1.29 and 1.31 copies stayed beside
     * 1.30's).
     */
    private static final java.util.regex.Pattern VERSIONED =
            java.util.regex.Pattern.compile("([0-9a-f]{32})\\.(\\d+\\.\\d+\\.\\d+)\\.(.+)");

    static void collectSharedGarbage(File dir, java.util.Set<String> referenced, String runtime) {
        final File[] files = dir != null ? dir.listFiles() : null;
        if (files == null) {
            return;
        }
        final java.util.Set<String> names = new java.util.HashSet<>();
        for (File f : files) {
            names.add(f.getName());
        }
        for (File f : files) {
            if (runtime != null) {
                final java.util.regex.Matcher m = VERSIONED.matcher(f.getName());
                if (m.matches() && !runtime.equals(m.group(2))
                        && names.contains(m.group(1) + "." + runtime + "." + m.group(3))) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    continue;
                }
            }
            if (!f.isFile()) {
                continue;
            }
            final String name = f.getName().toLowerCase(Locale.ROOT);
            if (name.endsWith(".tmp")) {
                // A fresh one may be another voice's file being written right now.
                if (System.currentTimeMillis() - f.lastModified() > 60 * 60 * 1000L) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                continue;
            }
            final int dot = name.indexOf('.');
            final String md5 = dot > 0 ? name.substring(0, dot) : name;
            if (!referenced.contains(md5)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
