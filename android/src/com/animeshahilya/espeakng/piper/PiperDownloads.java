/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;
import com.animeshahilya.espeakng.BuildConfig;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.text.Tashkeel;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.animeshahilya.espeakng.util.FileUtils;

/**
 * Getting Piper voices onto the device: the voice catalog from the official
 * rhasspy/piper-voices repository, and downloads through the system
 * DownloadManager (resumes over flaky networks, survives the settings screen
 * closing, and shows its own accessible progress notification).
 *
 * <p>This is the only network access in the app, and it only ever happens
 * when the user asks for a voice list or a voice. Speech itself stays
 * offline.
 *
 * <p>Install is two-phase so a half-downloaded voice can never be picked:
 * the small config is fetched first (and checked - voices needing a
 * phonemizer other than eSpeak are refused before 60 MB are spent), the
 * model lands in app-specific external storage, and only after its MD5
 * matches the catalog are both moved into the device-protected voice
 * directory {@link PiperVoiceStore} lists.
 */
public final class PiperDownloads {
    static final String TAG = "PiperDownloads";

    /** Log that also survives JVM unit tests (android.jar stubs throw). */
    static void logw(String message, Throwable e) {
        try {
            Log.w(TAG, message, e);
        } catch (RuntimeException stub) {
            // android.jar stub on the JVM: ignore, the return value carries the outcome.
        }
    }

    /** Sent (to this package only) when a voice is installed or removed. */
    public static final String ACTION_VOICES_CHANGED = "com.animeshahilya.espeakng.PIPER_VOICES_CHANGED";
    public static final String EXTRA_KEY = "key";
    public static final String EXTRA_ASSIGNED_LANGUAGE = "assigned";

    /** download id -> voice key, and voice key -> download id. */
    private static final String PREF_DL_ID_PREFIX = "piper_dl_id_";
    private static final String PREF_DL_KEY_PREFIX = "piper_dl_key_";

    private PiperDownloads() {
    }

    /** Download bookkeeping, excluded from settings backups. */
    public static boolean isDeviceLocalPref(String key) {
        return key != null && (key.startsWith(PREF_DL_ID_PREFIX) || key.startsWith(PREF_DL_KEY_PREFIX)
                // Crash strikes and suspensions describe this phone, not the user's choices.
                || key.startsWith("piper_crash_strikes_") || key.startsWith(PiperCrashGuard.PREF_SUSPENDED)
                // Which voices this phone used lately (startup preloading).
                || key.equals(PiperVoiceStore.PREF_RECENT)
                || key.equals(com.animeshahilya.espeakng.util.ProblemReporter.PREF_EXITS_SEEN)
                // Which files on this phone were checked, and when they were written.
                || key.startsWith(PREF_VERIFIED) || key.startsWith(PREF_TASHKEEL_STAMP)
                // Last auto-update check time: a clock time on this phone.
                || key.equals(PREF_UPDATE_CHECKED)
                // A running sleep timer's stop time: a clock time on this phone.
                || key.equals(VoiceSettings.PREF_SLEEP_STOP_AT));
    }

    public static byte[] fetch(String urlString, int maxBytes) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        fetchTo(urlString, maxBytes, out);
        return out.toByteArray();
    }

    /**
     * A URL with every non-ASCII character percent-encoded as UTF-8. rhasspy has a voice
     * with one in its path (pt_PT-tugão): sent raw, its sample was a 404 and its
     * downloads depended on each client's own encoding.
     */
    static String asciiUrl(String url) {
        StringBuilder b = null;
        for (int i = 0; i < url.length(); ) {
            final int c = url.codePointAt(i);
            final int n = Character.charCount(c);
            if (c < 0x80) {
                if (b != null) {
                    b.append((char) c);
                }
            } else {
                if (b == null) {
                    b = new StringBuilder(url.length() + 16).append(url, 0, i);
                }
                for (byte x : new String(Character.toChars(c)).getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                    b.append('%').append(Character.toUpperCase(Character.forDigit((x >> 4) & 0xf, 16)))
                            .append(Character.toUpperCase(Character.forDigit(x & 0xf, 16)));
                }
            }
            i += n;
        }
        return b == null ? url : b.toString();
    }

    /** Parses an absolute http(s) URL without the deprecated URL constructors. */
    private static java.net.URL httpUrl(String url) throws IOException {
        try {
            return java.net.URI.create(url).toURL();
        } catch (IllegalArgumentException | java.net.MalformedURLException e) {
            throw new IOException("Bad URL: " + url, e);
        }
    }

    private static void fetchTo(String urlString, long maxBytes, OutputStream out) throws IOException {
        String currentUrl = asciiUrl(urlString);
        for (int redirects = 0; redirects < 5; redirects++) {
            final HttpURLConnection conn = (HttpURLConnection) httpUrl(currentUrl).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "eSpeakNG-Android/" + BuildConfig.VERSION_NAME);
            try {
                final int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                    final String location = conn.getHeaderField("Location");
                    if (location != null && !location.isEmpty()) {
                        final java.net.URI next;
                        try {
                            next = java.net.URI.create(currentUrl).resolve(location);
                        } catch (IllegalArgumentException e) {
                            throw new IOException("Bad redirect: " + location, e);
                        }
                        // The catalog pins every model's MD5: never let a
                        // redirect move it off TLS.
                        if (!"https".equalsIgnoreCase(next.getScheme())) {
                            throw new IOException("Insecure redirect to " + next);
                        }
                        currentUrl = next.toString();
                        continue;
                    }
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code + " for " + currentUrl);
                }
                try (InputStream in = conn.getInputStream()) {
                    final byte[] buf = new byte[16384];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > maxBytes) {
                            throw new IOException("Response too large: " + currentUrl);
                        }
                        out.write(buf, 0, n);
                    }
                    return;
                }
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects for " + urlString);
    }

    /** Thrown when a voice needs a phonemizer other than eSpeak. */
    static final class UnsupportedVoiceException extends Exception {
        UnsupportedVoiceException(String key) {
            super("Voice " + key + " does not use eSpeak phonemes");
        }
    }

    private static File stagingDir(Context storageContext, String key) {
        return new File(new File(PiperVoiceStore.root(storageContext), "staging"), key);
    }

    private static File downloadTarget(Context appContext, String key) {
        final File base = appContext.getExternalFilesDir("piper");
        if (base != null && !base.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            base.mkdirs();
        }
        return base == null ? null : new File(base, key + ".onnx.part");
    }

    /**
     * Installs a voice whose model bytes are already on disk in the shared
     * store (a second Rasa voice once the first downloaded). Writes the
     * fetched config plus a link to the shared model - or, once that was
     * deleted for its optimized copy, no model at all (the load links the
     * shared optimized copy) - so no download happens. Callers must still
     * show the voice as installed.
     *
     * @return true when installed from the shared copy (no download needed)
     */
    static boolean tryInstallShared(Context appContext, Context storageContext, PiperCatalog.CatalogVoice voice,
            byte[] configBytes) {
        final File shared = SharedModels.verifiedSharedModel(storageContext, voice);
        if (shared == null && (voice.modelMd5 == null
                || !ModelFiles.hasSharedOptimized(PiperVoiceStore.sharedDir(storageContext), voice.modelMd5))) {
            return false;
        }
        try {
            final File staging = stage(storageContext, voice, configBytes);
            if (shared != null && !SharedModels.linkOrCopy(shared, new File(staging, PiperVoiceStore.MODEL_FILE))) {
                throw new IOException("Cannot link " + shared);
            }
            install(appContext, storageContext, voice.key, staging);
            return true;
        } catch (IOException | RuntimeException e) {
            logw("Shared install of " + voice.key + " failed", e);
            FileUtils.deleteRecursively(stagingDir(storageContext, voice.key));
            return false;
        }
    }

    /**
     * A fresh staging folder with everything of the voice but its model: the
     * config, and which catalog version it is ({@link #checkForUpdates}; the
     * model must match its MD5 at install time).
     */
    private static File stage(Context storageContext, PiperCatalog.CatalogVoice voice, byte[] configBytes)
            throws IOException {
        final File staging = stagingDir(storageContext, voice.key);
        FileUtils.deleteRecursively(staging);
        if (!staging.mkdirs()) {
            throw new IOException("Cannot create " + staging);
        }
        FileUtils.write(new File(staging, PiperVoiceStore.CONFIG_FILE), configBytes);
        FileUtils.write(new File(staging, PiperVoiceStore.SOURCE_FILE),
                (voice.modelMd5 + "\n" + md5(configBytes)).getBytes(StandardCharsets.UTF_8));
        return staging;
    }

    /** Moves a staged voice in, tells the app, then gets the files that go with it and makes it ready to speak. */
    private static void install(Context appContext, Context storageContext, String key, File staging)
            throws IOException {
        moveIntoPlace(staging, new File(PiperVoiceStore.voicesDir(storageContext), key));
        announceInstalled(appContext, storageContext, key);
        EspeakApp.runAsync(() -> {
            fetchVoiceExtras(appContext, storageContext);
            prepare(storageContext, key);
        });
    }

    /**
     * Voices of the engines removed with the Snapdragon build (2026-12-01):
     * Gradium Phonon (NPU only; today's CPU voices of it end in "-q8") and Supertone Supertonic
     * (a beta that needed the NPU to keep up). Their folders hold a config no runtime reads any more,
     * which {@link PiperVoiceStore#list} already skips.
     */
    static boolean isRetiredKey(String key) {
        return (key.contains("-phonon_") && key.endsWith("-medium")) || key.contains("-supertonic_");
    }

    /**
     * What the Snapdragon build left in a voice folder: hosted NPU sources and
     * their .md5/.size stamps ("npu*.onnx"), graphs compiled from them
     * ("model.<runtime>.npuenc.<size>.ctx.onnx" and its "_qnn.bin", ".npuq.",
     * ".npumid." copies), failure markers and the boundary record.
     */
    static boolean isNpuLeftover(String name) {
        return name.startsWith("npu") || name.contains(".npu") || name.endsWith(".ctx.onnx")
                || name.endsWith("_qnn.bin") || name.endsWith(".failed") || name.endsWith(".boundary");
    }

    /** Set once the retired-voice cleanup below has run to completion. */
    private static final String PREF_RETIRED_CLEANED = "piper_retired_cleaned_v1";
    /** Set once reconcile's shared-model dedup has run to completion. */
    private static final String PREF_DEDUP_SHARED_DONE = "piper_dedup_shared_v1";

    /**
     * Once after the update that removed QNN, then cheap: deletes Phonon and
     * Supertonic voices (a language one of them spoke moves to the best other
     * installed voice of that language - kept_voices order - or to eSpeak),
     * Phonon's compiled model folder and every voice's NPU files. Shared
     * files only they used go with {@link PiperVoiceStore#delete}'s
     * collection. Off the main thread.
     */
    public static void removeRetiredVoices(Context appContext, Context storageContext) {
        final File voicesDir = PiperVoiceStore.voicesDir(storageContext);
        final SharedPreferences settings = prefs(storageContext);
        // Runs once per install (the update that removed QNN), then never
        // again: nothing current can install Phonon/Supertonic or write NPU
        // files, so the scans below only ever find the same empty result.
        // The stamp is written last, after every deletion above it.
        if (settings.getBoolean(PREF_RETIRED_CLEANED, false)) {
            return;
        }
        final java.util.Set<String> orphaned = new java.util.HashSet<>();
        for (Map.Entry<String, ?> e : settings.getAll().entrySet()) {
            if (e.getKey().startsWith(PiperVoiceStore.PREF_VOICE_PREFIX) && e.getValue() instanceof String
                    && isRetiredKey((String) e.getValue())) {
                orphaned.add(e.getKey().substring(PiperVoiceStore.PREF_VOICE_PREFIX.length()));
            }
        }
        boolean removed = false;
        final File[] dirs = voicesDir.listFiles();
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir.isDirectory() && isRetiredKey(dir.getName())) {
                    PiperVoiceStore.delete(storageContext, settings, dir.getName());
                    removed = true;
                }
            }
        }
        FileUtils.deleteRecursively(new File(voicesDir.getParentFile(), "phonon"));
        settings.edit().remove("piper_supertonic_beta").apply();
        if (!orphaned.isEmpty()) {
            final Map<String, java.util.Set<String>> kept = PiperCatalog.keptVoices(appContext);
            for (String lang : orphaned) {
                if (PiperVoiceStore.assignedKey(settings, lang) != null) {
                    continue;
                }
                PiperVoiceStore.Installed best = null;
                int bestRank = Integer.MAX_VALUE;
                for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
                    if (!lang.equals(v.languageKey())) {
                        continue;
                    }
                    final int at = new ArrayList<>(kept.getOrDefault(v.config.languageFamily,
                            Collections.emptySet())).indexOf(v.key);
                    final int rank = at < 0 ? Integer.MAX_VALUE - 1 : at; // unranked: after every ranked one
                    if (best == null || rank < bestRank) {
                        best = v;
                        bestRank = rank;
                    }
                }
                if (best != null) {
                    PiperVoiceStore.assign(settings, lang, best.key);
                    Log.i(TAG, "Language " + lang + " moved from a retired voice to " + best.key);
                }
            }
        }
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            final File[] files = v.dir.listFiles();
            if (files == null) {
                continue;
            }
            for (File f : files) {
                if (isNpuLeftover(f.getName())) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    removed = true;
                }
            }
        }
        if (removed) {
            PiperVoiceStore.invalidate();
            broadcastChanged(appContext, null, null);
        }
        settings.edit().putBoolean(PREF_RETIRED_CLEANED, true).apply();
    }

    /**
     * Starts downloading a voice. Blocking for the config fetch (a few KB, unless bundled);
     * the model itself downloads in the background.
     *
     * <p>When the model bytes are already on disk in the shared store (a
     * second Rasa voice once the first downloaded), the voice is installed
     * at once and {@code -1} is returned instead of a DownloadManager id. A
     * newer version of an installed voice downloads like any other (mobile
     * data too, no charging wait) and replaces the old files only once verified.
     *
     * @return the DownloadManager id, or -1 when installed from shared bytes
     */
    public static long start(Context appContext, Context storageContext, PiperCatalog.CatalogVoice voice)
            throws IOException, JSONException, UnsupportedVoiceException {
        final byte[] configBytes = voice.config != null ? voice.config
                : fetch(voice.baseUrl + voice.configPath, 1024 * 1024);
        if (voice.configMd5 != null && !voice.configMd5.equalsIgnoreCase(md5(configBytes))) {
            throw new IOException("Config checksum mismatch for " + voice.key);
        }
        final PiperVoiceConfig config = PiperVoiceConfig.parse(voice.key,
                new String(configBytes, StandardCharsets.UTF_8));
        if (!config.isSupported()) {
            throw new UnsupportedVoiceException(voice.key);
        }

        // Under the class lock complete() holds: a re-download of the same
        // key must not rewrite staging or the download bookkeeping while
        // the previous download is finishing (its finally would forget
        // the new id and orphan it).
        synchronized (PiperDownloads.class) {
            // Second voice sharing one file (all Rasa voices): no ~62 MB download.
            if (tryInstallShared(appContext, storageContext, voice, configBytes)) {
                return -1;
            }

            stage(storageContext, voice, configBytes);
            final File target = downloadTarget(appContext, voice.key);
            if (target == null) {
                throw new IOException("External app storage unavailable");
            }
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "Could not remove stale " + target);
            }
            final DownloadManager dm = appContext.getSystemService(DownloadManager.class);
            final DownloadManager.Request request = new DownloadManager.Request(
                    Uri.parse(asciiUrl(voice.baseUrl + voice.modelPath)))
                    .setTitle(appContext.getString(R.string.piper_download_title, voice.displayName()))
                    .setDescription(appContext.getString(R.string.piper_download_description,
                            voice.nameNative, voice.country))
                    // Progress notification while downloading; completion is announced by
                    // PiperDownloadReceiver once the voice is verified and usable, which
                    // is later than the raw download finishing.
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    .setDestinationUri(Uri.fromFile(target))
                    .setAllowedOverRoaming(false);
            final long id = dm.enqueue(request);
            prefs(storageContext).edit()
                    .putString(PREF_DL_ID_PREFIX + id, voice.key)
                    .putLong(PREF_DL_KEY_PREFIX + voice.key, id)
                    .apply();
            return id;
        }
    }

    /** Progress of a voice's download, or null when none is running. */
    public static final class Progress {
        public final long downloaded;
        public final long total;
        public final int status;

        public Progress(long downloaded, long total, int status) {
            this.downloaded = downloaded;
            this.total = total;
            this.status = status;
        }

        public int percent() {
            return total > 0 ? (int) Math.min(100, downloaded * 100 / total) : 0;
        }
    }

    public static Progress progress(Context appContext, Context storageContext, String key) {
        final long id = prefs(storageContext).getLong(PREF_DL_KEY_PREFIX + key, -1);
        if (id < 0) {
            return null;
        }
        final DownloadManager dm = appContext.getSystemService(DownloadManager.class);
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (c == null || !c.moveToFirst()) {
                return null;
            }
            return new Progress(
                c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)));
        }
    }

    /** Keys with a download in flight. */
    public static List<String> pendingKeys(Context storageContext) {
        final List<String> keys = new ArrayList<>();
        for (Map.Entry<String, ?> e : prefs(storageContext).getAll().entrySet()) {
            if (e.getKey().startsWith(PREF_DL_KEY_PREFIX)) {
                keys.add(e.getKey().substring(PREF_DL_KEY_PREFIX.length()));
            }
        }
        return keys;
    }

    public static void cancel(Context appContext, Context storageContext, String key) {
        // Under the class lock complete() holds: a cancel must not delete
        // staging/target while complete() is verifying and moving them.
        synchronized (PiperDownloads.class) {
            final SharedPreferences prefs = prefs(storageContext);
            final long id = prefs.getLong(PREF_DL_KEY_PREFIX + key, -1);
            if (id >= 0) {
                appContext.getSystemService(DownloadManager.class).remove(id);
            }
            forget(prefs, id, key);
            FileUtils.deleteRecursively(stagingDir(storageContext, key));
            final File target = downloadTarget(appContext, key);
            if (target != null) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
        }
    }

    /** Outcome of {@link #complete}, for the notification/toast. */
    public enum Result { INSTALLED, FAILED, NOT_OURS }

    /**
     * Finishes a download: verifies the model against the catalog checksum
     * and moves it into place. Idempotent; blocking (hashes ~60 MB).
     * Synchronized: the completion broadcast and the settings screen's
     * reconcile() can finish the same download on two threads at once, and
     * both copied into one temp file and moved one staging folder.
     */
    public static synchronized Result complete(Context appContext, Context storageContext, long id) {
        final SharedPreferences prefs = prefs(storageContext);
        final String key = prefs.getString(PREF_DL_ID_PREFIX + id, null);
        if (key == null) {
            return Result.NOT_OURS;
        }
        final DownloadManager dm = appContext.getSystemService(DownloadManager.class);
        int status = DownloadManager.STATUS_FAILED;
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (c != null && c.moveToFirst()) {
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot query download " + id, e);
            return Result.NOT_OURS; // left pending: reconcile() retries
        }
        if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING
                || status == DownloadManager.STATUS_PAUSED) {
            return Result.NOT_OURS; // not finished yet (spurious or early broadcast)
        }
        final File target = downloadTarget(appContext, key);
        final File staging = stagingDir(storageContext, key);
        try {
            if (status != DownloadManager.STATUS_SUCCESSFUL || target == null || !target.isFile()) {
                throw new IOException("Download " + id + " ended with status " + status);
            }
            final String expectedMd5 = ModelFiles.sourceMd5(staging);
            final File model = new File(staging, PiperVoiceStore.MODEL_FILE);
            final String md5 = copyWithMd5(target, model);
            // The catalog only lists voices with an MD5, so a missing one is
            // damage: refuse it rather than install unchecked bytes.
            if (!PiperCatalog.isMd5(expectedMd5) || !expectedMd5.equalsIgnoreCase(md5)) {
                throw new IOException("Model checksum mismatch for " + key);
            }
            install(appContext, storageContext, key, staging);
            // Feed the shared store so the next voice with this file skips its
            // download, and fold any older duplicate copies into links.
            // Queued, not awaited: complete() holds the class lock, and the
            // loader may be busy with loads for a long time.
            SharedModels.dedupOnLoader(storageContext, null);
            return Result.INSTALLED;
        } catch (IOException | RuntimeException e) {
            // Runtime too: this runs on bare threads, where anything uncaught
            // kills the process - and with it the speech service.
            Log.w(TAG, "Install of " + key + " failed", e);
            FileUtils.deleteRecursively(staging);
            return Result.FAILED;
        } finally {
            if (target != null) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            forget(prefs, id, key);
            try {
                dm.remove(id); // drops the completed-download entry (file already gone)
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot remove download " + id, e);
            }
        }
    }

    /**
     * Swaps a staged voice folder into place without ever leaving the user
     * voiceless: the working folder is renamed aside first, the staging
     * folder renamed in, and only then is the old one deleted. A failed
     * rename (or a crash mid-swap, recovered at the next install) restores
     * the old voice instead of losing it with no retry: complete() forgets
     * the download bookkeeping either way.
     */
    private static void moveIntoPlace(File staging, File dest) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dest.getParentFile().mkdirs();
        final File backup = new File(dest.getParentFile(), dest.getName() + PiperVoiceStore.OLD_SUFFIX);
        if (!dest.exists() && backup.isDirectory()) {
            // A crash between the two renames: the backup is the only copy
            // of the working voice; put it back before swapping again.
            //noinspection ResultOfMethodCallIgnored
            backup.renameTo(dest);
        }
        if (!dest.exists()) {
            if (!staging.renameTo(dest)) {
                throw new IOException("Cannot move " + staging + " to " + dest);
            }
            return;
        }
        FileUtils.deleteRecursively(backup); // stale leftover of an older swap
        //noinspection ResultOfMethodCallIgnored
        if (!dest.renameTo(backup)) {
            throw new IOException("Cannot set aside " + dest);
        }
        try {
            if (!staging.renameTo(dest)) {
                throw new IOException("Cannot move " + staging + " to " + dest);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            backup.renameTo(dest); // the working voice stands
            throw e;
        }
        FileUtils.deleteRecursively(backup);
    }

    /** Finishes downloads whose completion broadcast was missed (process death). */
    public static void reconcile(Context appContext, Context storageContext) {
        final SharedPreferences prefs = prefs(storageContext);
        for (String key : pendingKeys(storageContext)) {
            final long id = prefs.getLong(PREF_DL_KEY_PREFIX + key, -1);
            final Progress p;
            try {
                p = progress(appContext, storageContext, key);
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot query download of " + key, e);
                continue;
            }
            if (p == null) {
                forget(prefs, id, key); // the system forgot it; so do we
                FileUtils.deleteRecursively(stagingDir(storageContext, key));
            } else if (p.status == DownloadManager.STATUS_SUCCESSFUL
                    || p.status == DownloadManager.STATUS_FAILED) {
                complete(appContext, storageContext, id);
            }
        }
        // Migrates pre-fix installs (20 × 62 MB Rasa copies) to shared links.
        // Once per install: installs now link the shared store directly, so
        // duplicates cannot reappear, and the scan (which hashes pre-source
        // models) need not run on every reconcile. Install-time dedup is a
        // separate caller and is not gated by this stamp.
        if (!prefs.getBoolean(PREF_DEDUP_SHARED_DONE, false)) {
            try {
                if (SharedModels.dedupAndWait(storageContext)) {
                    prefs.edit().putBoolean(PREF_DEDUP_SHARED_DONE, true).apply();
                }
            } catch (RuntimeException e) {
                logw("Shared-model dedup on reconcile failed", e);
            }
        }
    }

    /**
     * Gives installed voices the extra files they use: the Arabic vowel-mark
     * model ({@link Tashkeel}) and companion files (Pocket, Phonon, Kitten).
     * Cheap when all are present. Blocking; off the main thread.
     */
    public static void fetchVoiceExtras(Context appContext, Context storageContext) {
        // One at a time: an install's fetch and the service start's could run
        // together, download the same files twice and collide on their .tmp
        // ("Cannot write ...json.tmp"); the second now finds them stamped.
        synchronized (EXTRAS_LOCK) {
            fetchTashkeel(storageContext);
            fetchCompanionFiles(appContext, storageContext);
        }
    }

    private static final Object EXTRAS_LOCK = new Object();

    /**
     * Where a voice's companion file is: one of our voice releases, or Phonon's from its makers.
     */
    static String sharedUrl(String path) {
        return (path.startsWith(PiperCatalog.PHONON_PREFIX) ? PiperCatalog.HUGGING_FACE
                : PiperCatalog.RESPIN_SYSPIN_RELEASES) + path;
    }

    /**
     * A companion file ({@link #sharedUrl}) in the shared store, downloaded unless it is
     * there with the right MD5. Blocking.
     */
    public static File fetchShared(Context storageContext, String path, String md5, long size, String ext)
            throws IOException {
        synchronized (EXTRAS_LOCK) {
            final File sharedDir = PiperVoiceStore.sharedDir(storageContext);
            final File shared = new File(sharedDir, md5 + ext);
            if (intact(storageContext, shared, md5, size)) {
                return shared;
            }
            //noinspection ResultOfMethodCallIgnored
            sharedDir.mkdirs();
            // Streamed: the kanji dictionary alone is over 50 MB.
            final File tmp = new File(sharedDir, md5 + ext + ".tmp");
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    fetchTo(sharedUrl(path), 64L * 1024 * 1024, out);
                    out.getFD().sync(); // hashed once and then trusted: a power cut must not lose it
                }
                if (!md5.equalsIgnoreCase(md5(tmp))) {
                    throw new IOException("Companion file checksum mismatch: " + path);
                }
                if (!tmp.renameTo(shared)) {
                    throw new IOException("Cannot store " + shared);
                }
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete(); // not there any more once stored
            }
            return shared;
        }
    }

    /** A file checked against its MD5: its length and time then, so it is hashed again only once it changes. */
    private static final String PREF_VERIFIED = "piper_verified_";

    /**
     * Whether {@code file} holds these bytes. The size alone accepted a
     * same-size corrupt file forever; hashing every voice's files at each
     * service start read the same shared ones again for every voice.
     */
    private static boolean intact(Context storageContext, File file, String md5, long size) throws IOException {
        if (!file.isFile() || file.length() != size) {
            return false;
        }
        final File real = file.getCanonicalFile(); // a link's target: once for all its voices
        final String key = PREF_VERIFIED + real.getParentFile().getName() + "/" + real.getName();
        final String stamp = md5 + ":" + real.length() + ":" + real.lastModified();
        final SharedPreferences prefs = prefs(storageContext);
        if (stamp.equals(prefs.getString(key, null))) {
            return true;
        }
        if (!md5.equalsIgnoreCase(md5(real))) {
            return false;
        }
        prefs.edit().putString(key, stamp).apply();
        return true;
    }

    /**
     * Each installed voice's companion files (Pocket's decoder, tokenizer,
     * metadata and voice state; Kitten's style pack; the Japanese dictionary), listed with their MD5s
     * in its catalog-pinned config: fetched once into the shared store (any
     * network, MD5-checked) and linked into the voice folder, so a second
     * voice on the same model downloads only its own files. A voice with a
     * file missing does not load (eSpeak speaks); the service start retries.
     */
    public static void fetchCompanionFiles(Context appContext, Context storageContext) {
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (v.config == null || !v.config.hasCompanions()) {
                continue;
            }
            boolean added = false;
            try {
                for (Map.Entry<String, String[]> e : v.config.companionFiles.entrySet()) {
                    final String path = e.getValue()[0];
                    final long size = Long.parseLong(e.getValue()[1]);
                    final String md5 = e.getValue()[2].toLowerCase(Locale.ROOT);
                    final File target = new File(v.dir, e.getKey());
                    if (intact(storageContext, target, md5, size)) {
                        continue;
                    }
                    if (!PiperCatalog.isMd5(md5) || !PiperCatalog.isSafePath(path)
                            || !(path.startsWith(PiperCatalog.POCKET_RELEASE_PREFIX) || path.startsWith(PiperCatalog.KITTEN_RELEASE_PREFIX)
                            || path.startsWith(PiperCatalog.COMMUNITY_RELEASE_PREFIX)
                            || path.startsWith(PiperCatalog.PHONON_PREFIX))
                            || !PiperCatalog.isSafeKey(e.getKey()) || e.getKey().indexOf('.') < 0) {
                        throw new IOException("Bad companion file entry " + e.getKey());
                    }
                    final String ext = e.getKey().substring(e.getKey().lastIndexOf('.'));
                    final File shared = fetchShared(storageContext, path, md5, size, ext);
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    if (!SharedModels.linkOrCopy(shared, target)) {
                        throw new IOException("Cannot link " + target);
                    }
                    added = true;
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Companion files for " + v.key + " not fetched; tried again later", e);
            }
            if (added) {
                broadcastChanged(appContext, v.key, null);
            }
        }
    }

    private static final String PREF_TASHKEEL_STAMP = "tashkeel_stamp_";

    /**
     * The vowel-mark model (~5 MB, any network, MD5-checked) beside each
     * installed voice that uses it; the next request picks it up.
     */
    public static void fetchTashkeel(Context storageContext) {
        final SharedPreferences settings = prefs(storageContext);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (!PiperVoiceConfig.TASHKEEL.contains(v.key)) {
                continue;
            }
            final File target = new File(v.dir, Tashkeel.MODEL_FILE);
            // Verified once at install, then by stamp (size+mtime): hashing
            // the model on every service start bought nothing.
            final String stampKey = PREF_TASHKEEL_STAMP + v.key;
            final String stamp = target.isFile()
                    ? target.length() + ":" + target.lastModified() : null;
            if (stamp != null && stamp.equals(settings.getString(stampKey, null))) {
                continue;
            }
            try {
                if (target.isFile() && Tashkeel.MODEL_MD5.equalsIgnoreCase(md5(target))) {
                    settings.edit().putString(stampKey, stamp).apply();
                    continue;
                }
                final byte[] data = fetch(Tashkeel.MODEL_URL, 16 * 1024 * 1024);
                if (!Tashkeel.MODEL_MD5.equalsIgnoreCase(md5(data))) {
                    throw new IOException("Tashkeel model checksum mismatch");
                }
                FileUtils.write(target, data);
                settings.edit().putString(stampKey,
                        target.length() + ":" + target.lastModified()).apply();
                //noinspection ResultOfMethodCallIgnored
                new File(v.dir, Tashkeel.OLD_MODEL_FILE).delete();
                Log.i(TAG, "Arabic vowel marks for " + v.key + " installed");
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Arabic vowel marks for " + v.key + " not fetched; tried again later", e);
            }
        }
    }

    /**
     * SYSPIN and Rasa voices come in one version: the Standard key now
     * downloads the Compact model (the old Standard was larger and slower;
     * nobody needed the choice). An installed Compact voice takes over that
     * key with no download - same model bytes: its folder is renamed, its
     * config gets the Standard quality (the configs differ in nothing else,
     * so it matches the catalog), and the languages, speed and speaker set
     * for it follow; a Compact model older than the catalog's is then
     * replaced by {@link #checkForUpdates}, as is an old Standard copy with
     * no Compact copy beside it. An old Standard copy beside one goes. Call
     * before natural voices preload; off the main thread (an install from
     * before "source" records is hashed once).
     */
    public static void mergeCompactTwins(Context storageContext) {
        List<PiperCatalog.CatalogVoice> extras = null; // parsed (100 kB) only if a Compact voice is installed
        List<String> pending = null;
        boolean merged = false;
        for (PiperVoiceStore.Installed compact : PiperVoiceStore.list(storageContext)) {
            if (!PiperCatalog.isCompact(compact.config.quality)) {
                continue;
            }
            if (extras == null) {
                extras = PiperCatalog.bundledExtras(storageContext);
                pending = pendingKeys(storageContext);
            }
            if (pending.contains(compact.key)) {
                continue;
            }
            final PiperCatalog.CatalogVoice standard = mergedTwin(compact.key, extras);
            final String[] source = standard == null ? null : installedSource(compact);
            if (source == null || pending.contains(standard.key)) {
                continue;
            }
            try {
                mergeInto(storageContext, compact, standard, source[0]);
                merged = true;
                Log.i(TAG, compact.key + " is now " + standard.key);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Could not move " + compact.key + " to " + standard.key, e);
            }
        }
        if (merged) {
            PiperVoiceStore.invalidate();
            SharedModels.collectSharedGarbage(storageContext);
        }
    }

    /**
     * The Standard catalog entry a Compact voice now belongs to: the Compact
     * key is no longer listed, its Standard twin is (Piper "high" voices keep
     * both). Null otherwise. Pure for JVM tests.
     */
    static PiperCatalog.CatalogVoice mergedTwin(String compactKey, List<PiperCatalog.CatalogVoice> catalog) {
        PiperCatalog.CatalogVoice twin = null;
        for (PiperCatalog.CatalogVoice v : catalog) {
            if (v.key.equals(compactKey)) {
                return null;
            }
            if (!PiperCatalog.isCompact(v.quality) && compactKey.equals(PiperCatalog.compactKey(v.key))) {
                twin = v;
            }
        }
        return twin;
    }

    private static void mergeInto(Context storageContext, PiperVoiceStore.Installed compact,
                                  PiperCatalog.CatalogVoice standard, String modelMd5) throws IOException {
        final PiperEngine engine = PiperEngine.get();
        for (String key : new String[] {compact.key, standard.key}) {
            engine.unload(key);
            engine.deleteCachedPhrases(key);
        }
        final File target = new File(PiperVoiceStore.voicesDir(storageContext), standard.key);
        FileUtils.deleteRecursively(target); // the old, larger Standard copy
        if (target.exists() || !compact.dir.renameTo(target)) {
            throw new IOException("rename failed");
        }
        final File config = new File(target, PiperVoiceStore.CONFIG_FILE);
        final byte[] bytes = FileUtils.readText(config)
                .replace("\"quality\": \"compact\"", "\"quality\": \"" + standard.quality + "\"")
                .getBytes(StandardCharsets.UTF_8);
        FileUtils.write(config, bytes);
        // The catalog's config differs from the patched one at most in layout
        // (Piper "high" configs are indented differently): record its MD5 so
        // checkForUpdates does not download the same voice again.
        final String configMd5 = standard.configMd5 != null ? standard.configMd5 : md5(bytes);
        FileUtils.write(new File(target, PiperVoiceStore.SOURCE_FILE), (modelMd5 + "\n" + configMd5).getBytes(StandardCharsets.UTF_8));

        final SharedPreferences prefs = prefs(storageContext);
        final Map<String, ?> all = prefs.getAll();
        final SharedPreferences.Editor e = prefs.edit();
        for (Map.Entry<String, ?> p : all.entrySet()) {
            if (p.getKey().startsWith(PiperVoiceStore.PREF_VOICE_PREFIX) && compact.key.equals(p.getValue())) {
                e.putString(p.getKey(), standard.key);
            }
        }
        for (String prefix : new String[] {PiperVoiceStore.PREF_SPEAKER_PREFIX, PiperVoiceStore.PREF_VOICE_SPEED_PREFIX}) {
            final Object own = all.get(prefix + compact.key);
            if (own instanceof String && !all.containsKey(prefix + standard.key)) {
                e.putString(prefix + standard.key, (String) own);
            }
            e.remove(prefix + compact.key);
        }
        final List<String> recent = PiperVoiceStore.recent(prefs);
        if (recent.contains(compact.key)) {
            recent.remove(standard.key);
            recent.set(recent.indexOf(compact.key), standard.key);
            e.putString(PiperVoiceStore.PREF_RECENT, String.join(",", recent));
        }
        e.remove(PiperCrashGuard.PREF_SUSPENDED + compact.key).apply();
    }

    private static final String PREF_UPDATE_CHECKED = "piper_update_checked";
    private static final long UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;

    /**
     * Voice-file auto-update: at most daily, re-downloads every installed
     * voice whose catalog files changed (a fixed model, a corrected config).
     * It downloads at once, on any network; complete() swaps the voice
     * in only after its checksum matches, so the old one keeps speaking until
     * then. Blocking (catalog fetch, hashing older installs once): call off
     * the main and speech threads.
     *
     * @return keys whose update started
     */
    public static List<String> checkForUpdates(Context appContext, Context storageContext) {
        final List<String> started = new ArrayList<>();
        final SharedPreferences prefs = prefs(storageContext);
        final long now = System.currentTimeMillis();
        if (now - prefs.getLong(PREF_UPDATE_CHECKED, 0) < UPDATE_CHECK_INTERVAL_MS) {
            return started;
        }
        final List<PiperVoiceStore.Installed> installed = PiperVoiceStore.list(storageContext);
        if (installed.isEmpty()) {
            return started;
        }
        final List<PiperCatalog.CatalogVoice> catalog = PiperCatalog.catalogOrNull(storageContext, "Update check");
        if (catalog == null) {
            return started; // offline: tried again next start
        }
        prefs.edit().putLong(PREF_UPDATE_CHECKED, now).apply();
        final List<String> pending = pendingKeys(storageContext);
        for (PiperVoiceStore.Installed v : installed) {
            final PiperCatalog.CatalogVoice entry = PiperCatalog.byKey(catalog, v.key);
            if (entry == null || entry.modelMd5 == null || entry.configMd5 == null
                    || pending.contains(v.key)) {
                continue; // no longer listed, unpinned, or already downloading
            }
            final String[] source = installedSource(v);
            if (source != null && !(entry.modelMd5.equalsIgnoreCase(source[0])
                    && entry.configMd5.equalsIgnoreCase(source[1]))) {
                downloadAgain(appContext, storageContext, entry, "Update", started);
            }
        }
        return started;
    }

    /** Downloads an installed voice again (replacing it once verified); its key joins {@code started}. */
    private static void downloadAgain(Context appContext, Context storageContext, PiperCatalog.CatalogVoice entry, String why,
                                      List<String> started) {
        try {
            if (start(appContext, storageContext, entry) >= 0) {
                started.add(entry.key);
                Log.i(TAG, why + " of " + entry.key + " started");
            } else {
                Log.i(TAG, why + " of " + entry.key + " installed from shared bytes");
            }
        } catch (IOException | JSONException | UnsupportedVoiceException | RuntimeException e) {
            Log.w(TAG, why + " of " + entry.key + " not started", e);
        }
    }

    /**
     * Whether an installed voice has nothing left to load. One installed from
     * the shared store's optimized copy (a second Rasa voice) has nothing of
     * its own until it loads; reinstalling it wiped its folder at every start,
     * under a load (Galaxy S25: Kannada Chetan read by eSpeak).
     */
    public static boolean isModelLost(Context storageContext, PiperVoiceStore.Installed v) {
        final String md5 = ModelFiles.sourceMd5(v.dir);
        return !ModelFiles.hasModel(v.dir)
                && (md5 == null || !ModelFiles.hasSharedOptimized(PiperVoiceStore.sharedDir(storageContext), md5));
    }

    /**
     * Downloads again any installed voice left with nothing to load: its
     * model is deleted once optimized (ModelFiles.dropOriginal), so an
     * optimized copy that an ONNX Runtime update could not use leaves
     * nothing behind. Called at service start and when a voice failed to
     * load and has lost its model; loads the catalog only when
     * such a voice exists. Blocking: call off the main and speech threads.
     *
     * @return keys whose download started
     */
    public static List<String> restoreMissing(Context appContext, Context storageContext) {
        final List<String> started = new ArrayList<>();
        final List<PiperVoiceStore.Installed> missing = new ArrayList<>();
        final List<String> pending = pendingKeys(storageContext);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (!pending.contains(v.key) && isModelLost(storageContext, v)) {
                missing.add(v);
            }
        }
        if (missing.isEmpty()) {
            return started;
        }
        final List<PiperCatalog.CatalogVoice> catalog = PiperCatalog.catalogOrNull(storageContext, "Restore");
        if (catalog == null) {
            return started; // offline: tried again next start
        }
        for (PiperVoiceStore.Installed v : missing) {
            final PiperCatalog.CatalogVoice entry = PiperCatalog.byKey(catalog, v.key);
            if (entry != null) {
                downloadAgain(appContext, storageContext, entry, "Restore (no model left to load)", started);
            }
        }
        return started;
    }

    /** {model MD5, config MD5} of an installed voice; hashed once for voices from before. */
    static String[] installedSource(PiperVoiceStore.Installed v) {
        final File source = new File(v.dir, PiperVoiceStore.SOURCE_FILE);
        try {
            if (source.isFile()) {
                final String[] lines = FileUtils.readText(source).trim().split("\n");
                if (lines.length == 2) {
                    return lines;
                }
            }
            final File model = v.model();
            final String[] computed = {md5(model), md5(new File(v.dir, PiperVoiceStore.CONFIG_FILE))};
            FileUtils.write(source, (computed[0] + "\n" + computed[1]).getBytes(StandardCharsets.UTF_8));
            return computed;
        } catch (IOException e) {
            Log.w(TAG, "Cannot hash " + v.key, e);
            return null;
        }
    }

    /**
     * A language's first natural voice starts speaking it right away: the
     * user just asked for it. Only the first: with another voice of the
     * language installed, "no voice chosen" means the user chose eSpeak, and a
     * second download must not override that. Returns the language assigned,
     * or null.
     */
    private static String assignIfFirst(Context storageContext, String key) {
        final PiperVoiceStore.Installed installed = PiperVoiceStore.find(storageContext, key);
        if (installed == null) {
            return null;
        }
        final String lang = installed.languageKey();
        final SharedPreferences settings = prefs(storageContext);
        if (PiperVoiceStore.assignedKey(settings, lang) != null) {
            return null;
        }
        for (PiperVoiceStore.Installed other : PiperVoiceStore.list(storageContext)) {
            if (!other.key.equals(key) && lang.equals(other.languageKey())) {
                return null;
            }
        }
        PiperVoiceStore.assign(settings, lang, key);
        return lang;
    }

    /**
     * Part of the download: the new voice's optimized copy is built now
     * (after its extras), not at its first use.
     */
    private static void prepare(Context storageContext, String key) {
        final PiperVoiceStore.Installed v = PiperVoiceStore.find(storageContext, key);
        if (v != null) {
            PiperEngine.get().prepare(v.key, v.model(), v.config);
        }
    }

    /** A voice folder just moved in (download or import): list it, give its language to it if first, tell the app. */
    static void announceInstalled(Context appContext, Context storageContext, String key) {
        PiperVoiceStore.invalidate();
        broadcastChanged(appContext, key, assignIfFirst(storageContext, key));
    }

    public static void broadcastChanged(Context context, String key, String assignedLanguage) {
        final Intent intent = new Intent(ACTION_VOICES_CHANGED).setPackage(context.getPackageName());
        if (key != null) {
            intent.putExtra(EXTRA_KEY, key);
        }
        if (assignedLanguage != null) {
            intent.putExtra(EXTRA_ASSIGNED_LANGUAGE, assignedLanguage);
        }
        context.sendBroadcast(intent);
    }

    /** Drops a download's bookkeeping. */
    private static void forget(SharedPreferences prefs, long id, String key) {
        final SharedPreferences.Editor ed = prefs.edit().remove(PREF_DL_ID_PREFIX + id);
        // Only if the key still points at this download: a re-download of
        // the same key may already have registered its own id.
        if (prefs.getLong(PREF_DL_KEY_PREFIX + key, -1) == id) {
            ed.remove(PREF_DL_KEY_PREFIX + key);
        }
        ed.apply();
    }

    /** Bookkeeping lives with the other settings, in device-protected storage. */
    private static SharedPreferences prefs(Context storageContext) {
        return EspeakApp.prefs(storageContext);
    }

    /** MD5 of a file, streamed (models are 40-200 MB). */
    public static String md5(File file) throws IOException {
        return FileUtils.hash(file, "MD5");
    }

    public static String md5(byte[] data) {
        return FileUtils.hash(data, "MD5");
    }

    private static String copyWithMd5(File from, File to) throws IOException {
        final File tmp = new File(to.getPath() + ".tmp");
        try {
            final String md5;
            try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(tmp)) {
                md5 = FileUtils.hash(in, "MD5", out);
            }
            if (to.exists()) {
                to.delete();
            }
            if (!tmp.renameTo(to)) {
                tmp.delete();
                throw new IOException("Cannot rename " + tmp + " to " + to);
            }
            return md5;
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        }
    }
}



