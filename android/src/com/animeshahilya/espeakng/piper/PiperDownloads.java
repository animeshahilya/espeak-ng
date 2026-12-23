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
import com.animeshahilya.espeakng.tts.PiperDownloadReceiver;
import com.animeshahilya.espeakng.text.Tashkeel;
import com.animeshahilya.espeakng.Voice;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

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
import java.util.HashMap;
import java.util.Iterator;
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
    private static final String TAG = "PiperDownloads";

    /** Log that also survives JVM unit tests (android.jar stubs throw). */
    private static void logw(String message, Throwable e) {
        try {
            Log.w(TAG, message, e);
        } catch (RuntimeException stub) {
            // android.jar stub on the JVM: ignore, the return value carries the outcome.
        }
    }

    /** Pinned to the repository's main branch: new voices appear without an app update. */
    static final String REPO_BASE = "https://huggingface.co/rhasspy/piper-voices/resolve/main/";
    static final String CATALOG_URL = REPO_BASE + "voices.json";
    static final String SAMPLES_BASE = "https://rhasspy.github.io/piper-samples/samples/";
    /** SYSPIN + AI4Bharat Rasa character voices, md5-pinned in the extra list. */
    public static final String RESPIN_SYSPIN_RELEASES =
            "https://github.com/animeshahilya/sherpa-onnx-respin-syspin/releases/download/";
    /** One <key>.mp3 per bundled extra voice (that repo's build_samples.py). */
    public static final String EXTRA_SAMPLES = RESPIN_SYSPIN_RELEASES + "samples-v1/";
    /**
     * Community voices for languages Piper's own catalog lacks (Tamil,
     * Sinhala), in voices.json's format plus base_url, source and license.
     * Bundled, and each base_url pinned to a commit, so the checksums here
     * always match; only this list may point somewhere other than REPO_BASE.
     */
    public static final String EXTRA_CATALOG_ASSET = "piper/extra_voices.json";
    /** Release folders a Kitten voice's style pack may come from. */
    static final String KITTEN_RELEASE_PREFIX = "kitten-v";
    static final String COMMUNITY_RELEASE_PREFIX = "community-v";
    /** Refetch the catalog after a week; a manual refresh is always possible. */
    public static final long CATALOG_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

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
                // Phrase-cache totals since install: counters, not choices.
                || key.equals("piper_cache_hits_total") || key.equals("piper_cache_chunks_total")
                // Last auto-update check time: a clock time on this phone.
                || key.equals(PREF_UPDATE_CHECKED)
                // A running sleep timer's stop time: a clock time on this phone.
                || key.equals(VoiceSettings.PREF_SLEEP_STOP_AT));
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

    /** One entry of voices.json. */
    public static final class CatalogVoice {
        public String key;
        public String name;
        public String family;
        public String code;
        public String region;
        public String nameNative;
        public String nameEnglish;
        public String country;
        public String quality;
        public int numSpeakers;
        public String modelPath;
        public long modelSize;
        public String modelMd5;
        public String configPath;
        public long configSize;
        public String configMd5;
        /** Where modelPath/configPath live: REPO_BASE, or a bundled extra's pinned repo. */
        public String baseUrl = REPO_BASE;
        /** Community voices only: who made it and its license, shown before download. */
        public String source;
        public String license;
        /**
         * Files fetched beside model and config (Pocket's, Kitten's companions), name
         * -> {size, md5}: part of the download where the phone lacks them.
         */
        public final Map<String, String[]> extraFiles = new java.util.LinkedHashMap<>();

        /**
         * What downloading this voice adds to the phone: its config, plus the
         * model and companion files the shared store does not already hold.
         * A second Rasa or Pocket voice downloads almost nothing; its row
         * used to say the whole model.
         */
        public long downloadBytes(Map<String, Long> shared) {
            long bytes = configSize;
            if (!isShared(shared, modelMd5, ".onnx", modelSize) && !hasOptimized(shared, modelMd5)) {
                bytes += modelSize;
            }
            for (Map.Entry<String, String[]> e : extraFiles.entrySet()) {
                final long size = Long.parseLong(e.getValue()[0]);
                final String name = e.getKey();
                final int dot = name.lastIndexOf('.');
                if (!isShared(shared, e.getValue()[1], dot >= 0 ? name.substring(dot) : "", size)) {
                    bytes += size;
                }
            }
            return bytes;
        }

        private static boolean isShared(Map<String, Long> shared, String md5, String ext, long size) {
            final Long length = md5 == null ? null : shared.get(md5.toLowerCase(Locale.ROOT) + ext);
            return length != null && length == size;
        }

        /** An optimized copy of the model, from this runtime or an older one (adopted on load). */
        private static boolean hasOptimized(Map<String, Long> shared, String md5) {
            if (md5 == null) {
                return false;
            }
            final String prefix = md5.toLowerCase(Locale.ROOT) + ".";
            for (String name : shared.keySet()) {
                if (name.startsWith(prefix) && (name.endsWith(PiperModel.ENCODER_SUFFIX)
                        || name.endsWith(PiperModel.OPTIMIZED_SUFFIX))) {
                    return true;
                }
            }
            return false;
        }

        public String displayName() {
            return PiperVoiceConfig.titleCase(name);
        }

        public String sampleUrl() {
            if (baseUrl != null && baseUrl.startsWith("https://huggingface.co/rhasspy/piper-voices/")) {
                final int slash = modelPath.lastIndexOf('/');
                final int spk = PiperVoiceConfig.defaultSpeakerFor(key);
                return slash < 0 ? null : asciiUrl(SAMPLES_BASE + modelPath.substring(0, slash) + "/speaker_" + spk + ".mp3");
            }
            if (!REPO_BASE.equals(baseUrl)) {
                // Only the bundled list sets another base_url; each of its
                // voices has a recording in EXTRA_SAMPLES (piper-samples only
                // has Piper's own voices).
                return EXTRA_SAMPLES + key + ".mp3";
            }
            final int slash = modelPath.lastIndexOf('/');
            return slash < 0 ? null : asciiUrl(SAMPLES_BASE + modelPath.substring(0, slash) + "/speaker_0.mp3");
        }

        public String languageKey() {
            return PiperVoiceStore.languageKey(family);
        }
    }

    /** Parses voices.json; skips malformed entries rather than failing the list. */
    public static List<CatalogVoice> parseCatalog(String json) throws JSONException {
        return parseCatalog(json, false);
    }

    /** @param bundled the app's own extra list: the only one trusted with base_url */
    public static List<CatalogVoice> parseCatalog(String json, boolean bundled) throws JSONException {
        final JSONObject root = new JSONObject(json);
        final List<CatalogVoice> out = new ArrayList<>();
        final Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            final String key = keys.next();
            final JSONObject v = root.optJSONObject(key);
            if (v == null) {
                continue;
            }
            final CatalogVoice c = new CatalogVoice();
            c.key = v.optString("key", key);
            c.name = v.optString("name", key);
            c.quality = v.optString("quality", "");
            if (!isOffered(c.quality)) {
                continue;
            }
            c.numSpeakers = v.optInt("num_speakers", 1);
            if (bundled) {
                c.baseUrl = v.optString("base_url", REPO_BASE);
                c.source = v.optString("source", null);
                c.license = v.optString("license", null);
                if (!(c.baseUrl.startsWith("https://huggingface.co/")
                        || c.baseUrl.equals(RESPIN_SYSPIN_RELEASES)) || !c.baseUrl.endsWith("/")) {
                    continue;
                }
            }
            final JSONObject lang = v.optJSONObject("language");
            if (lang == null) {
                continue;
            }
            c.family = lang.optString("family", "");
            c.code = lang.optString("code", "");
            c.region = lang.optString("region", "");
            c.nameNative = lang.optString("name_native", c.family);
            c.nameEnglish = lang.optString("name_english", c.family);
            PiperVoiceConfig.rememberName(c.family, c.nameEnglish);
            c.country = lang.optString("country_english", c.region);
            final JSONObject files = v.optJSONObject("files");
            if (files == null) {
                continue;
            }
            final Iterator<String> paths = files.keys();
            while (paths.hasNext()) {
                final String path = paths.next();
                final JSONObject f = files.optJSONObject(path);
                if (f == null) {
                    continue;
                }
                if (path.endsWith(".onnx")) {
                    c.modelPath = path;
                    c.modelSize = f.optLong("size_bytes", 0);
                    c.modelMd5 = f.optString("md5_digest", null);
                } else if (path.endsWith(".onnx.json")) {
                    c.configPath = path;
                    c.configSize = f.optLong("size_bytes", 0);
                    c.configMd5 = f.optString("md5_digest", null);
                }
            }
            final JSONObject extra = v.optJSONObject("extra_files");
            if (extra != null) {
                final Iterator<String> names = extra.keys();
                while (names.hasNext()) {
                    final String name = names.next();
                    final JSONObject f = extra.optJSONObject(name);
                    if (f != null && isMd5(f.optString("md5_digest", null))) {
                        c.extraFiles.put(name, new String[] {String.valueOf(Math.max(0, f.optLong("size_bytes", 0))),
                                f.optString("md5_digest")});
                    }
                }
            }
            if (c.modelPath == null || c.configPath == null || c.family.isEmpty()
                    || !isSafeKey(c.key) || !isSafePath(c.modelPath) || !isSafePath(c.configPath)
                    || !isMd5(c.modelMd5) || !isMd5(c.configMd5)) {
                continue;
            }
            out.add(c);
        }
        sort(out);
        return out;
    }

    private static void sort(List<CatalogVoice> out) {
        Collections.sort(out, (a, b) -> {
            int d = a.code.compareTo(b.code);
            if (d != 0) return d;
            d = a.name.compareTo(b.name);
            if (d != 0) return d;
            return qualityRank(a.quality) - qualityRank(b.quality);
        });
    }

    /** One voice's versions: Standard, then Enhanced, then Light (low, x_low). */
    private static int qualityRank(String quality) {
        return isEnhanced(quality) ? 1 : "low".equals(quality) ? 2 : "x_low".equals(quality) ? 3 : 0;
    }

    /** Piper's catalog plus the bundled extras, every voice, the best-graded first. */
    private static List<CatalogVoice> withExtras(Context context, List<CatalogVoice> catalog) {
        final List<CatalogVoice> out = mergeExtras(catalog, bundledExtras(context));
        sort(out);
        return keptFirst(out, keptVoices(context));
    }

    /**
     * A bundled entry replaces Piper's entry of the same key: the kept Piper
     * voices are bundled as INT8-weight copies (a quarter of the space, same
     * sound and speed), and installed voices move to them through
     * {@link #checkForUpdates}. Pure for JVM tests.
     */
    public static List<CatalogVoice> mergeExtras(List<CatalogVoice> catalog, List<CatalogVoice> extras) {
        final java.util.Map<String, CatalogVoice> byKey = new java.util.LinkedHashMap<>();
        for (CatalogVoice v : catalog) {
            byKey.put(v.key, v);
        }
        for (CatalogVoice v : extras) {
            byKey.put(v.key, v);
        }
        return new ArrayList<>(byKey.values());
    }

    /**
     * The voices kept per language: the two Whisper large-v3 understood best
     * (scratch/voice-eval, 2026-10-05). Languages it could not test keep all.
     */
    public static final String KEPT_ASSET = "piper/kept_voices.json";

    public static Map<String, java.util.Set<String>> keptVoices(Context context) {
        try {
            return parseKept(readAsset(context, KEPT_ASSET));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Kept voice list unavailable", e);
            return Collections.emptyMap();
        }
    }

    public static Map<String, java.util.Set<String>> parseKept(String json) throws JSONException {
        final JSONObject root = new JSONObject(json);
        final Map<String, java.util.Set<String>> out = new java.util.HashMap<>();
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            final String family = it.next();
            final org.json.JSONArray keys = root.getJSONArray(family);
            // Best graded first: recommended() takes the order as the ranking.
            final java.util.Set<String> set = new java.util.LinkedHashSet<>();
            for (int i = 0; i < keys.length(); i++) {
                set.add(keys.getString(i));
            }
            out.put(family, set);
        }
        return out;
    }

    /**
     * Languages that list only their kept voices. Urdu (user, 2026-11-26: "for
     * Urdu just keep the tiny voca"): tiny-urdu-tts 7.0% vs Fasih 12.9% and
     * Fasih v2 21.6% (IndicConformer, lone words 15.8 vs 25.0 / 73.7%), and
     * Fasih v2 needs kernels the slim runtime lacks. Installed Fasih/Aegis
     * copies keep working: their bundled entries stay, so updates leave them be.
     */
    static final java.util.Set<String> ONLY_KEPT = java.util.Collections.singleton("ur");

    /**
     * Every voice stays listed (user, 2026-11-16: "no voice should be hidden"),
     * except in {@link #ONLY_KEPT} languages; within a language, the ones its
     * ASR grading kept come first, best graded on top, the rest in their usual order. Pure for JVM tests.
     */
    public static List<CatalogVoice> keptFirst(List<CatalogVoice> voices, Map<String, java.util.Set<String>> kept) {
        final List<CatalogVoice> out = new ArrayList<>(voices);
        out.removeIf(v -> ONLY_KEPT.contains(v.family) && kept.containsKey(v.family) && !isKept(v, kept));
        final List<String> families = new ArrayList<>();
        for (CatalogVoice v : voices) {
            if (!families.contains(v.family)) {
                families.add(v.family);
            }
        }
        // Stable: languages keep their order, and so do voices within each group.
        Collections.sort(out, (a, b) -> {
            final int d = families.indexOf(a.family) - families.indexOf(b.family);
            return d != 0 ? d : Integer.compare(rank(a, kept), rank(b, kept));
        });
        return out;
    }

    private static int rank(CatalogVoice v, Map<String, java.util.Set<String>> kept) {
        final java.util.Set<String> keys = kept.get(v.family);
        final int i = keys == null ? -1 : new ArrayList<>(keys).indexOf(v.key);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    /** "piper_engine_" + one of {@link #ENGINES}: whether its voices are offered for download (default on). */
    public static final String PREF_ENGINE = "piper_engine_";
    /** The kinds of natural voice, as {@link #engine} names them; res/values/arrays.xml lists the same. */
    static final String[] ENGINES = {"piper", "tiny_voca", "kitten", "paradee", "pocket", "letters"};

    /** Which of {@link #ENGINES} a voice belongs to: the voice names say it, SYSPIN and Rasa models are vits-*. */
    static String engine(CatalogVoice v) {
        final int dash = v.key.indexOf('-');
        final String name = v.key.substring(dash + 1);
        return name.startsWith("tiny_") || name.startsWith("emma") ? "tiny_voca"
                : name.startsWith("kitten_") ? "kitten"
                : name.startsWith("paradee_") ? "paradee"
                : name.startsWith("pocket_") ? "pocket"
                : isLetterVoice(v) ? "letters" : "piper";
    }

    /**
     * The one voice a language's list marks "recommended": the best graded of
     * its kept voices (kept_voices.json order, scratch/voice-eval) that does
     * not fall behind speech on this phone. Null when the language was never
     * graded or every graded voice is slow here. Pure for JVM tests.
     */
    public static String recommended(List<CatalogVoice> voices, java.util.Set<String> ranked,
                                     java.util.function.Predicate<CatalogVoice> slowHere) {
        if (ranked == null) {
            return null;
        }
        for (String key : ranked) {
            for (CatalogVoice v : voices) {
                if (key.equals(v.key) && !slowHere.test(v)) {
                    return key;
                }
            }
        }
        return null;
    }

    private static boolean isKept(CatalogVoice v, Map<String, java.util.Set<String>> kept) {
        final java.util.Set<String> keys = kept.get(v.family);
        return keys != null && keys.contains(v.key);
    }

    /**
     * Whether a voice may fall behind speech on this phone, so the list says
     * so instead of hiding it: SYSPIN/Rasa letter voices (decoders 7-15x
     * heavier than Piper's) on a phone below flagship speed. Heavy Enhanced
     * voices have their own label (PiperDevice.enhancedFit). Pure for JVM tests.
     */
    public static boolean mayBeSlow(CatalogVoice v, boolean fastCpu) {
        return isLetterVoice(v) && !fastCpu;
    }

    /** A SYSPIN or Rasa voice (letters in, not eSpeak phonemes): hosted as vits-*. */
    static boolean isLetterVoice(CatalogVoice v) {
        return v.modelPath != null && v.modelPath.contains("/vits-");
    }

    /** The app's own list (assets): needs no network, so also for Compact lookups. */
    public static List<CatalogVoice> bundledExtras(Context context) {
        final List<CatalogVoice> out = new ArrayList<>();
        try {
            out.addAll(parseCatalog(readAsset(context, EXTRA_CATALOG_ASSET), true));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Extra voices unavailable", e);
        }
        try {
            out.addAll(parseCatalog(readAsset(context, POCKET_CATALOG_ASSET), true));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Pocket voices unavailable", e);
        }
        return out;
    }

    /**
     * Kyutai Pocket TTS English 18M voices (pocket-v2, sherpa-onnx-respin-syspin
     * build_pocket.py): every phone, on the CPU. One shared model and decoder, a
     * ~2 MB voice state each.
     */
    public static final String POCKET_CATALOG_ASSET = "piper/pocket_voices.json";
    static final String POCKET_RELEASE_PREFIX = "pocket-v";

    private static String readAsset(Context context, String name) throws IOException {
        try (InputStream in = context.getAssets().open(name)) {
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            final byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
            }
            return buf.toString("UTF-8");
        }
    }

    /** "Priyamvada" from "hi_IN-priyamvada-medium" (catalog keys are lang-name-quality). */
    public static String nameFromKey(String key) {
        final String[] parts = key.split("-");
        return PiperVoiceConfig.titleCase(parts.length >= 3 ? parts[1] : key);
    }

    /**
     * Two tiers are offered: Piper's "medium" as Standard and "high" as
     * Enhanced. "low"/"x_low" sound clearly worse, every catalog language
     * has a medium or high voice, and medium already runs 6-12x faster than
     * real time on a phone - there is no speed left to trade quality for.
     */
    public static boolean isOffered(String quality) {
        return "medium".equals(quality) || isEnhanced(quality) || isCompact(quality) || isLight(quality);
    }

    /** Piper's "low" and "x_low": smaller and faster, plainer sound; listed as Light. */
    public static boolean isLight(String quality) {
        return "low".equals(quality) || "x_low".equals(quality);
    }

    /**
     * This project's own tier for heavy voices (SYSPIN, Rasa, Piper "high"):
     * the same voice with its decoder in INT8 (sherpa-onnx-respin-syspin's
     * build_compact.py). About twice as fast on a CPU, smaller, slightly noisier.
     */
    public static boolean isCompact(String quality) {
        return "compact".equals(quality);
    }

    /** "hi_IN-kavya-medium" -> "hi_IN-kavya-compact": a voice's Compact version, by key. */
    public static String compactKey(String key) {
        final int dash = key.lastIndexOf('-');
        return dash > 0 ? key.substring(0, dash) + "-compact" : key + "-compact";
    }

    public static boolean isEnhanced(String quality) {
        return "high".equals(quality);
    }

    /**
     * A checksum is required (every download is verified against it) and
     * names the shared copy's file, so it must be exactly 32 hex digits.
     */
    public static boolean isMd5(String md5) {
        return md5 != null && md5.matches("[0-9a-fA-F]{32}");
    }

    public static boolean isSafeKey(String key) {
        return key != null && key.matches("[A-Za-z0-9_.\\-]{1,128}") && !key.contains("..");
    }

    public static boolean isSafePath(String path) {
        // "=": NavGurukul's Indian English file is named "...dataset=spicor-...".
        return path != null && path.matches("[A-Za-z0-9_./=\\-]{1,256}") && !path.contains("..");
    }

    private static File catalogFile(Context storageContext) {
        return new File(PiperVoiceStore.root(storageContext), "voices.json");
    }

    /**
     * Parsed catalog memo, keyed by the cache file's mtime+length. The
     * catalog JSON is megabytes and withExtras re-reads both bundled assets;
     * service-start callers (update checks) paid that on every load. A copy
     * is handed out - callers may sort or group their own list.
     */
    private static volatile List<CatalogVoice> sCatalogMemo;
    private static volatile long sCatalogMemoModified;
    private static volatile long sCatalogMemoLength = -1;

    private static List<CatalogVoice> catalogMemo(File cache) {
        if (sCatalogMemo != null && sCatalogMemoModified == cache.lastModified()
                && sCatalogMemoLength == cache.length()) {
            return new ArrayList<>(sCatalogMemo);
        }
        return null;
    }

    private static List<CatalogVoice> memoizeCatalog(File cache, List<CatalogVoice> parsed) {
        sCatalogMemo = parsed;
        sCatalogMemoModified = cache.lastModified();
        sCatalogMemoLength = cache.length();
        return new ArrayList<>(parsed);
    }

    /**
     * The catalog: the cached copy when fresh, otherwise downloaded (falling
     * back to a stale cache when offline). Blocking - call off the main thread.
     */
    public static List<CatalogVoice> loadCatalog(Context storageContext, boolean refresh)
            throws IOException, JSONException {
        final File cache = catalogFile(storageContext);
        final boolean fresh = cache.isFile()
                && System.currentTimeMillis() - cache.lastModified() < CATALOG_MAX_AGE_MS;
        if (!refresh && fresh) {
            final List<CatalogVoice> memo = catalogMemo(cache);
            if (memo != null) {
                return memo;
            }
            try {
                return memoizeCatalog(cache,
                        withExtras(storageContext, parseCatalog(FileUtils.readText(cache))));
            } catch (JSONException e) {
                Log.w(TAG, "Cached catalog unreadable; refetching", e);
            }
        }
        try {
            final byte[] data = fetch(CATALOG_URL, 8 * 1024 * 1024);
            final List<CatalogVoice> parsed = parseCatalog(new String(data, StandardCharsets.UTF_8));
            FileUtils.write(cache, data);
            return memoizeCatalog(cache, withExtras(storageContext, parsed));
        } catch (IOException e) {
            if (cache.isFile()) {
                final List<CatalogVoice> memo = catalogMemo(cache);
                if (memo != null) {
                    return memo;
                }
                Log.w(TAG, "Catalog fetch failed; using cached copy", e);
                return memoizeCatalog(cache,
                        withExtras(storageContext, parseCatalog(FileUtils.readText(cache))));
            }
            final List<CatalogVoice> extras = keptFirst(bundledExtras(storageContext),
                    keptVoices(storageContext));
            if (!extras.isEmpty()) {
                Log.w(TAG, "Catalog fetch failed; falling back to bundled extras", e);
                return extras;
            }
            throw e;
        }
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
                logw("Link unavailable, copying " + to, e);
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
            logw("linkOrCopy failed for " + to, e);
            return false;
        }
    }

    /** Shared copy of this catalog entry's model, when present and intact. */
    public static File verifiedSharedModel(Context storageContext, CatalogVoice voice) {
        if (voice.modelMd5 == null || voice.modelMd5.isEmpty()) {
            return null;
        }
        final File shared = PiperVoiceStore.sharedModelFile(storageContext, voice.modelMd5);
        try {
            if (shared.isFile() && shared.length() == voice.modelSize
                    && voice.modelMd5.equalsIgnoreCase(md5(shared))) {
                return shared;
            }
        } catch (IOException e) {
            logw("Cannot hash shared model for " + voice.key, e);
        }
        return null;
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
    static boolean tryInstallShared(Context appContext, Context storageContext, CatalogVoice voice,
            byte[] configBytes) {
        final File shared = verifiedSharedModel(storageContext, voice);
        if (shared == null && (voice.modelMd5 == null
                || !ModelFiles.hasSharedOptimized(PiperVoiceStore.sharedDir(storageContext), voice.modelMd5))) {
            return false;
        }
        try {
            final File staging = stagingDir(storageContext, voice.key);
            FileUtils.deleteRecursively(staging);
            if (!staging.mkdirs()) {
                return false;
            }
            FileUtils.write(new File(staging, PiperVoiceStore.CONFIG_FILE), configBytes);
            FileUtils.write(new File(staging, "expected"),
                    (voice.modelMd5 + "\n" + voice.modelSize).getBytes(StandardCharsets.UTF_8));
            FileUtils.write(new File(staging, SOURCE_FILE),
                    (voice.modelMd5 + "\n" + md5(configBytes)).getBytes(StandardCharsets.UTF_8));
            if (shared != null && !linkOrCopy(shared, new File(staging, PiperVoiceStore.MODEL_FILE))) {
                FileUtils.deleteRecursively(staging);
                return false;
            }
            final File dest = new File(PiperVoiceStore.voicesDir(storageContext), voice.key);
            try {
                moveIntoPlace(staging, dest);
            } catch (IOException e) {
                FileUtils.deleteRecursively(staging);
                logw("Shared install of " + voice.key + " failed", e);
                return false;
            }
            PiperVoiceStore.invalidate();
            final String assigned = assignIfFirst(storageContext, voice.key);
            broadcastChanged(appContext, voice.key, assigned);
            EspeakApp.runAsync(() -> {
                fetchVoiceExtras(appContext, storageContext);
                prepare(storageContext, voice.key);
            });
            return true;
        } catch (IOException | RuntimeException e) {
            logw("Shared install of " + voice.key + " failed", e);
            FileUtils.deleteRecursively(stagingDir(storageContext, voice.key));
            return false;
        }
    }

    /** How long a caller off the loader thread waits for its dedup. */
    private static final long DEDUP_WAIT_MS = 30_000;

    /** Queues a dedup on the loader thread; {@code done} (if any) counts down after it. */
    private static void dedupOnLoader(Context storageContext, long[] saved,
                                      java.util.concurrent.CountDownLatch done) {
        PiperEngine.get().runOnLoader(() -> {
            try {
                final long bytes = dedupSharedModels(storageContext);
                if (saved != null) {
                    saved[0] = bytes;
                }
            } catch (RuntimeException e) {
                logw("Shared-model dedup failed", e);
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
                final String[] source = installedSource(v);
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
                            logw("Cannot publish shared model", ex);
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
            logw("Shared-model dedup failed", ex);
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
                final String[] source = installedSource(v);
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
                    if (isMd5(f[2])) {
                        referenced.add(f[2].toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        final String runtime = PiperModel.loadedRuntimeVersion();
        collectSharedGarbage(PiperVoiceStore.sharedDir(storageContext), referenced, runtime);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            collectVoiceGarbage(v.dir, runtime);
        }
    }

    /**
     * Voices of the engines removed with the Snapdragon build (2026-12-01):
     * Gradium Phonon (NPU only) and Supertone Supertonic (a beta that needed the
     * NPU to keep up). Their folders hold a config no runtime reads any more,
     * which {@link PiperVoiceStore#list} already skips.
     */
    static boolean isRetiredKey(String key) {
        return key.contains("-phonon_") || key.contains("-supertonic_");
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

    /**
     * Once after the update that removed QNN, then cheap: deletes Phonon and
     * Supertonic voices (a language one of them spoke moves to the best other
     * installed voice of that language - kept_voices order - or to eSpeak),
     * Phonon's compiled model folder and every voice's NPU files. Shared
     * files only they used go with {@link PiperVoiceStore#delete}'s
     * collection. Off the main thread.
     */
    /** Set once the retired-voice cleanup below has run to completion. */
    private static final String PREF_RETIRED_CLEANED = "piper_retired_cleaned_v1";
    /** Set once reconcile's shared-model dedup has run to completion. */
    private static final String PREF_DEDUP_SHARED_DONE = "piper_dedup_shared_v1";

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
            final Map<String, java.util.Set<String>> kept = keptVoices(appContext);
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

    /**
     * Starts downloading a voice. Blocking for the config fetch (a few KB);
     * the model itself downloads in the background.
     *
     * <p>When the model bytes are already on disk in the shared store (a
     * second Rasa voice once the first downloaded), the voice is installed
     * at once and {@code -1} is returned instead of a DownloadManager id.
     *
     * @return the DownloadManager id, or -1 when installed from shared bytes
     */
    public static long start(Context appContext, Context storageContext, CatalogVoice voice)
            throws IOException, JSONException, UnsupportedVoiceException {
        return start(appContext, storageContext, voice, false);
    }

    /**
     * @param update a newer version of an installed voice: downloads like any
     *               other (mobile data too, no charging wait) and replaces the
     *               old files only once verified
     */
    public static long start(Context appContext, Context storageContext, CatalogVoice voice, boolean update)
            throws IOException, JSONException, UnsupportedVoiceException {
        final byte[] configBytes = fetch(voice.baseUrl + voice.configPath, 1024 * 1024);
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

            final File staging = stagingDir(storageContext, voice.key);
            if (!staging.isDirectory() && !staging.mkdirs()) {
                throw new IOException("Cannot create " + staging);
            }
            FileUtils.write(new File(staging, PiperVoiceStore.CONFIG_FILE), configBytes);
            // Remember what the model must match, for install time.
            FileUtils.write(new File(staging, "expected"), (voice.modelMd5 + "\n" + voice.modelSize)
                    .getBytes(StandardCharsets.UTF_8));
            // Kept with the voice: which catalog version it is (checkForUpdates).
            FileUtils.write(new File(staging, SOURCE_FILE), (voice.modelMd5 + "\n" + md5(configBytes))
                    .getBytes(StandardCharsets.UTF_8));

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
            final String[] expected = FileUtils.readText(new File(staging, "expected"))
                    .trim().split("\\r?\\n");
            final File model = new File(staging, PiperVoiceStore.MODEL_FILE);
            final String md5 = copyWithMd5(target, model);
            // The catalog only lists voices with an MD5, so a missing one is
            // damage: refuse it rather than install unchecked bytes.
            final String expectedMd5 = expected.length > 0 ? expected[0].trim() : "";
            if (!isMd5(expectedMd5) || !expectedMd5.equalsIgnoreCase(md5)) {
                throw new IOException("Model checksum mismatch for " + key);
            }
            //noinspection ResultOfMethodCallIgnored
            new File(staging, "expected").delete();
            final File dest = new File(PiperVoiceStore.voicesDir(storageContext), key);
            moveIntoPlace(staging, dest);
            announceInstalled(appContext, storageContext, key);
            // Files that go with some voices: companions (Pocket, Kitten), Arabic vowel marks.
            EspeakApp.runAsync(() -> {
                fetchVoiceExtras(appContext, storageContext);
                prepare(storageContext, key);
            });
            // Feed the shared store so the next voice with this file skips its
            // download, and fold any older duplicate copies into links.
            // Queued, not awaited: complete() holds the class lock, and the
            // loader may be busy with loads for a long time.
            dedupOnLoader(storageContext, null, null);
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
                if (dedupSharedModels(storageContext) >= 0) {
                    prefs.edit().putBoolean(PREF_DEDUP_SHARED_DONE, true).apply();
                }
            } catch (RuntimeException e) {
                logw("Shared-model dedup on reconcile failed", e);
            }
        }
    }

    /**
     * Gives installed voices the extra files they use: the Arabic vowel-mark
     * model ({@link Tashkeel}) and companion files (Pocket, Kitten).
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
     * Each installed voice's companion files (Pocket's decoder, tokenizer,
     * metadata and voice state; Kitten's style pack; the Japanese dictionary), listed with their MD5s
     * in its catalog-pinned config: fetched once into the shared store (any
     * network, MD5-checked) and linked into the voice folder, so a second
     * voice on the same model downloads only its own files. A voice with a
     * file missing does not load (eSpeak speaks); the service start retries.
     */
    public static void fetchCompanionFiles(Context appContext, Context storageContext) {
        final File sharedDir = PiperVoiceStore.sharedDir(storageContext);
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
                    // Size alone accepted a same-size corrupt file forever
                    // (nothing re-checked it, and the phrase-cache key does
                    // not cover companion bytes). Verify the MD5 the config
                    // pins, refetch on mismatch.
                    if (target.isFile() && target.length() == size
                            && md5.equalsIgnoreCase(md5(target))) {
                        continue;
                    }
                    if (!isMd5(md5) || !isSafePath(path)
                            || !(path.startsWith(POCKET_RELEASE_PREFIX) || path.startsWith(KITTEN_RELEASE_PREFIX)
                            || path.startsWith(COMMUNITY_RELEASE_PREFIX))
                            || !isSafeKey(e.getKey()) || e.getKey().indexOf('.') < 0) {
                        throw new IOException("Bad companion file entry " + e.getKey());
                    }
                    final String ext = e.getKey().substring(e.getKey().lastIndexOf('.'));
                    final File shared = new File(sharedDir, md5 + ext);
                    if (!shared.isFile() || shared.length() != size
                            || !md5.equalsIgnoreCase(md5(shared))) {
                        final byte[] data = fetch(RESPIN_SYSPIN_RELEASES + path, 64 * 1024 * 1024);
                        if (!md5.equalsIgnoreCase(md5(data))) {
                            throw new IOException("Companion file checksum mismatch: " + path);
                        }
                        //noinspection ResultOfMethodCallIgnored
                        sharedDir.mkdirs();
                        final File tmp = new File(sharedDir, md5 + ext + ".tmp");
                        FileUtils.write(tmp, data);
                        if (!tmp.renameTo(shared)) {
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                            throw new IOException("Cannot store " + shared);
                        }
                    }
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    if (!linkOrCopy(shared, target)) {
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
            final String stampKey = "tashkeel_stamp_" + v.key;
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
        List<CatalogVoice> extras = null; // parsed (100 kB) only if a Compact voice is installed
        List<String> pending = null;
        boolean merged = false;
        for (PiperVoiceStore.Installed compact : PiperVoiceStore.list(storageContext)) {
            if (!isCompact(compact.config.quality)) {
                continue;
            }
            if (extras == null) {
                extras = bundledExtras(storageContext);
                pending = pendingKeys(storageContext);
            }
            if (pending.contains(compact.key)) {
                continue;
            }
            final CatalogVoice standard = mergedTwin(compact.key, extras);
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
            collectSharedGarbage(storageContext, null);
        }
    }

    /**
     * The Standard catalog entry a Compact voice now belongs to: the Compact
     * key is no longer listed, its Standard twin is (Piper "high" voices keep
     * both). Null otherwise. Pure for JVM tests.
     */
    static CatalogVoice mergedTwin(String compactKey, List<CatalogVoice> catalog) {
        CatalogVoice twin = null;
        for (CatalogVoice v : catalog) {
            if (v.key.equals(compactKey)) {
                return null;
            }
            if (!isCompact(v.quality) && compactKey.equals(compactKey(v.key))) {
                twin = v;
            }
        }
        return twin;
    }

    private static void mergeInto(Context storageContext, PiperVoiceStore.Installed compact,
                                  CatalogVoice standard, String modelMd5) throws IOException {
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
        FileUtils.write(new File(target, SOURCE_FILE), (modelMd5 + "\n" + configMd5).getBytes(StandardCharsets.UTF_8));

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

    /** Model and config MD5s an installed voice came from (one per line). */
    public static final String SOURCE_FILE = "source";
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
        final List<CatalogVoice> catalog = catalogOrNull(storageContext, "Update check");
        if (catalog == null) {
            return started; // offline: tried again next start
        }
        prefs.edit().putLong(PREF_UPDATE_CHECKED, now).apply();
        final List<String> pending = pendingKeys(storageContext);
        for (PiperVoiceStore.Installed v : installed) {
            final CatalogVoice entry = byKey(catalog, v.key);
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

    private static List<CatalogVoice> catalogOrNull(Context storageContext, String why) {
        try {
            return loadCatalog(storageContext, false);
        } catch (IOException | JSONException e) {
            Log.w(TAG, why + ": catalog unavailable", e);
            return null;
        }
    }

    private static CatalogVoice byKey(List<CatalogVoice> catalog, String key) {
        for (CatalogVoice c : catalog) {
            if (c.key.equals(key)) {
                return c;
            }
        }
        return null;
    }

    /** Downloads an installed voice again (replacing it once verified); its key joins {@code started}. */
    private static void downloadAgain(Context appContext, Context storageContext, CatalogVoice entry, String why,
                                      List<String> started) {
        try {
            if (start(appContext, storageContext, entry, true) >= 0) {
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
     * Downloads again any installed voice left with nothing to load: its
     * model is deleted once optimized (ModelFiles.dropOriginal), so an
     * optimized copy that an ONNX Runtime update could not use leaves
     * nothing behind. Called at service start; loads the catalog only when
     * such a voice exists. Blocking: call off the main and speech threads.
     *
     * @return keys whose download started
     */
    public static List<String> restoreMissing(Context appContext, Context storageContext) {
        final List<String> started = new ArrayList<>();
        final List<PiperVoiceStore.Installed> missing = new ArrayList<>();
        final List<String> pending = pendingKeys(storageContext);
        final File shared = PiperVoiceStore.sharedDir(storageContext);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            // A voice installed from the shared store's optimized copy (a second
            // Rasa voice) has nothing of its own until it loads; reinstalling it
            // wiped its folder at every start, under a load (Galaxy S25: Kannada
            // Chetan read by eSpeak).
            final String md5 = ModelFiles.sourceMd5(v.dir);
            if (!ModelFiles.hasModel(v.dir) && !pending.contains(v.key)
                    && (md5 == null || !ModelFiles.hasSharedOptimized(shared, md5))) {
                missing.add(v);
            }
        }
        if (missing.isEmpty()) {
            return started;
        }
        final List<CatalogVoice> catalog = catalogOrNull(storageContext, "Restore");
        if (catalog == null) {
            return started; // offline: tried again next start
        }
        for (PiperVoiceStore.Installed v : missing) {
            final CatalogVoice entry = byKey(catalog, v.key);
            if (entry != null) {
                downloadAgain(appContext, storageContext, entry, "Restore (no model left to load)", started);
            }
        }
        return started;
    }

    /** {model MD5, config MD5} of an installed voice; hashed once for voices from before. */
    private static String[] installedSource(PiperVoiceStore.Installed v) {
        final File source = new File(v.dir, SOURCE_FILE);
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



