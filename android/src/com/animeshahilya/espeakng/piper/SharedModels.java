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
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
            java.nio.file.Files.copy(from.toPath(), to.toPath());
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

    /** Queues {@link #dedup} on the loader thread; {@code done} (if any) counts down after it. */
    static void dedupOnLoader(Context storageContext, java.util.concurrent.CountDownLatch done) {
        PiperEngine.get().runOnLoader(() -> {
            try {
                dedup(storageContext);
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
     * {@link #dedupOnLoader}, waited for. Never call it from the loader thread.
     *
     * @return false when the loader stayed busy past {@link #DEDUP_WAIT_MS}
     *         (the dedup then still runs once the loader gets to it)
     */
    static boolean dedupAndWait(Context storageContext) {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        dedupOnLoader(storageContext, done);
        try {
            // Bounded: loads queued ahead (or one that hangs in native
            // code) must not hold the caller - and any lock it holds.
            if (done.await(DEDUP_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                return true;
            }
            Log.w(TAG, "Shared-model dedup still queued behind voice loads");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /**
     * Replaces duplicate on-disk model copies with links to one shared
     * file per MD5, then garbage-collects shared files no voice references.
     * This migrates existing installs (20 x 62 MB Rasa copies) and keeps
     * future ones deduplicated. Idempotent; blocking (hashes models). On the
     * loader thread: it renames model files into the shared store and re-links
     * voice folders, which must not race a load opening the same path.
     */
    private static void dedup(Context storageContext) {
        final Map<String, List<PiperVoiceStore.Installed>> byMd5 = new HashMap<>();
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            final String[] source = PiperDownloads.installedSource(v);
            if (source != null && PiperCatalog.isMd5(source[0])) {
                byMd5.computeIfAbsent(source[0].toLowerCase(Locale.ROOT), md5 -> new ArrayList<>()).add(v);
            }
        }
        for (Map.Entry<String, List<PiperVoiceStore.Installed>> e : byMd5.entrySet()) {
            final File shared = PiperVoiceStore.sharedModelFile(storageContext, e.getKey());
            for (PiperVoiceStore.Installed v : e.getValue()) {
                final File model = v.model();
                // One voice is enough: its model moves into the store, so the
                // next voice with this file (a second Rasa voice) installs
                // without downloading 62 MB again.
                if (model.isFile() && !sameFile(model, shared)
                        && (shared.isFile() || publish(model, shared))) {
                    linkOrCopy(shared, model);
                }
            }
        }
        collectSharedGarbage(storageContext);
    }

    /**
     * Puts a voice's model into the shared store: moved, not copied, so it
     * takes no extra 62 MB and one the engine has memory-mapped keeps working
     * (same inode). The caller links it back.
     */
    private static boolean publish(File model, File shared) {
        //noinspection ResultOfMethodCallIgnored
        shared.getParentFile().mkdirs();
        if (!java.nio.file.Files.isSymbolicLink(model.toPath()) && model.renameTo(shared)) {
            if (linkOrCopy(shared, model)) {
                return true;
            }
            //noinspection ResultOfMethodCallIgnored
            shared.renameTo(model); // put the voice back as it was
            return false;
        }
        final File tmp = new File(shared.getPath() + ".tmp");
        try {
            java.nio.file.Files.copy(model.toPath(), tmp.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (tmp.renameTo(shared)) {
                return true;
            }
        } catch (IOException e) {
            PiperDownloads.logw("Cannot publish shared model", e);
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        return false;
    }

    /** Whether {@code file} sits directly in a folder of this name. */
    static boolean isIn(File file, String folder) {
        final File parent = file.getParentFile();
        return parent != null && folder.equals(parent.getName());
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

    /** Deletes shared copies no installed voice references anymore, and the voice folders' leftovers. */
    public static void collectSharedGarbage(Context storageContext) {
        final List<PiperVoiceStore.Installed> installed = PiperVoiceStore.list(storageContext);
        final Set<String> referenced = new HashSet<>();
        boolean allKnown = true;
        for (PiperVoiceStore.Installed v : installed) {
            final String[] source = PiperDownloads.installedSource(v);
            if (source == null) {
                allKnown = false;
            } else if (PiperCatalog.isMd5(source[0])) {
                referenced.add(source[0].toLowerCase(Locale.ROOT));
            }
            // Phonon's and Kitten's companion files (voice state, style pack...) live in the store too.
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
        if (allKnown) {
            collectSharedGarbage(PiperVoiceStore.sharedDir(storageContext), referenced, runtime);
        } else {
            // Its shared files would look unreferenced.
            Log.w(TAG, "Skipping shared garbage collection: a voice source was unreadable");
        }
        for (PiperVoiceStore.Installed v : installed) {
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

    /** An optimized copy's name, in a voice folder or (by its model's MD5) in the shared store. */
    private static final Pattern VERSIONED =
            Pattern.compile("(model|[0-9a-f]{32})\\.(\\d+\\.\\d+\\.\\d+)\\.(.+)");

    /**
     * Whether another ONNX Runtime version made this copy and this runtime's
     * own is there too (Galaxy S25 Ultra: 1.29 and 1.31 copies stayed beside
     * 1.30's). Older copies alone stay: they are adopted when the original
     * model is gone.
     */
    private static boolean superseded(String name, Set<String> names, String runtime) {
        if (runtime == null) {
            return false;
        }
        final Matcher m = VERSIONED.matcher(name);
        return m.matches() && !runtime.equals(m.group(2))
                && names.contains(m.group(1) + "." + runtime + "." + m.group(3));
    }

    /**
     * A voice folder's leftovers: superseded copies, and links into the shared
     * store whose target went (a Galaxy S25 Ultra kept 1.29 links in every
     * voice after the store dropped those copies).
     */
    static void collectVoiceGarbage(File dir, String runtime) {
        final String[] list = dir != null ? dir.list() : null;
        if (list == null) {
            return;
        }
        final Set<String> names = new HashSet<>(Arrays.asList(list));
        for (String name : list) {
            final File f = new File(dir, name);
            if (superseded(name, names, runtime)
                    || (java.nio.file.Files.isSymbolicLink(f.toPath()) && !f.exists())) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /** The shared store's: files of no {@code referenced} MD5, old unfinished ones, superseded copies. */
    static void collectSharedGarbage(File dir, Set<String> referenced, String runtime) {
        final String[] list = dir != null ? dir.list() : null;
        if (list == null) {
            return;
        }
        final Set<String> names = new HashSet<>(Arrays.asList(list));
        for (String name : list) {
            final File f = new File(dir, name);
            if (!f.isFile()) {
                continue;
            }
            // A fresh .tmp may be another voice's file being written right now.
            final boolean garbage = name.toLowerCase(Locale.ROOT).endsWith(".tmp")
                    ? System.currentTimeMillis() - f.lastModified() > 60 * 60 * 1000L
                    : superseded(name, names, runtime)
                            || !referenced.contains(name.split("\\.", 2)[0].toLowerCase(Locale.ROOT));
            if (garbage) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
