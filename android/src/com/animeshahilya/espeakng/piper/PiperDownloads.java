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
import java.net.URL;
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
    /**
     * Supertonic 3 voices (build_supertonic_catalog.py): every style in every
     * language, all on one shared model. A beta: listed once the user turns on
     * {@link #PREF_SUPERTONIC_BETA}, on every phone; without the NPU
     * ({@link #npuHere}) they are marked as possibly slow.
     */
    public static final String SUPERTONIC_CATALOG_ASSET = "piper/supertonic_voices.json";
    /**
     * Opt-in, off by default (user's call, 2026-10-13: it sometimes makes a
     * jarring sound and misreads, fine as a beta, not for everyone). Off
     * hides Supertonic from the download list; voices already downloaded
     * keep working and can be deleted as usual.
     */
    public static final String PREF_SUPERTONIC_BETA = "piper_supertonic_beta";
    /** Release folders a Supertonic voice's companion files may come from. */
    static final String SUPERTONIC_RELEASE_PREFIX = "supertonic-v";
    /** Release folders a Kitten voice's style pack may come from. */
    static final String KITTEN_RELEASE_PREFIX = "kitten-v";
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
         * Files fetched beside model and config (Supertonic's companions), name
         * -> {size, md5}: part of the download where the phone lacks them.
         */
        public final Map<String, String[]> extraFiles = new java.util.LinkedHashMap<>();

        /**
         * What downloading this voice adds to the phone: its config, plus the
         * model and companion files the shared store does not already hold.
         * A second Rasa or Supertonic voice downloads almost nothing; its row
         * used to say the whole model (and a first Supertonic voice only the
         * model, 66 of its 110 MB).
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
            if (!REPO_BASE.equals(baseUrl)) {
                // Only the bundled list sets another base_url; each of its
                // voices has a recording in EXTRA_SAMPLES (piper-samples only
                // has Piper's own voices).
                return EXTRA_SAMPLES + key + ".mp3";
            }
            final int slash = modelPath.lastIndexOf('/');
            return slash < 0 ? null : SAMPLES_BASE + modelPath.substring(0, slash) + "/speaker_0.mp3";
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
                // A Phonon voice's own file is its voice data (.bin), not ONNX.
                if (path.endsWith(".onnx") || path.endsWith(".bin")) {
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
     * ASR grading kept come first, the rest in their usual order. Pure for JVM tests.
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
            return d != 0 ? d : Boolean.compare(!isKept(a, kept), !isKept(b, kept));
        });
        return out;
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
     * so instead of hiding it: Supertonic without the NPU (Pixel 8 CPU
     * 1.0-1.5x real time), and SYSPIN/Rasa letter voices (decoders 7-15x
     * heavier than Piper's) without the NPU on a phone below flagship speed.
     * Heavy Enhanced voices have their own label (PiperDevice.enhancedFit).
     * Pure for JVM tests.
     */
    public static boolean mayBeSlow(CatalogVoice v, boolean npu, boolean fastCpu) {
        if (isSupertonic(v)) {
            return !npu;
        }
        return isLetterVoice(v) && !npu && !fastCpu;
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
        if (supertonicOffered(context)) {
            try {
                out.addAll(parseCatalog(readAsset(context, SUPERTONIC_CATALOG_ASSET), true));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Supertonic voices unavailable", e);
            }
        }
        if (phononOffered()) {
            try {
                out.addAll(parseCatalog(readAsset(context, PHONON_CATALOG_ASSET), true));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Phonon voices unavailable", e);
            }
        }
        if (POCKET_OFFERED) {
            try {
                out.addAll(parseCatalog(readAsset(context, POCKET_CATALOG_ASSET), true));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Pocket voices unavailable", e);
            }
        }
        return out;
    }

    /**
     * Kyutai Pocket TTS English 18M voices (pocket-v1, sherpa-onnx-respin-syspin
     * build_pocket.py): every phone, on the CPU. One shared model and decoder, a
     * ~2 MB voice state each.
     */
    public static final String POCKET_CATALOG_ASSET = "piper/pocket_voices.json";
    static final String POCKET_RELEASE_PREFIX = "pocket-v";
    /** Off until release pocket-v1 is published and the voices are device-tested (work paused 2026-11-26). */
    static final boolean POCKET_OFFERED = false;

    /** Gradium Phonon 31M English voices (phonon-v1, build_phonon_catalog.py): Snapdragon NPU only. */
    public static final String PHONON_CATALOG_ASSET = "piper/phonon_voices.json";
    static final String PHONON_RELEASE_PREFIX = "phonon-v";

    /** A Phonon catalog entry (its key names it). */
    static boolean isPhonon(CatalogVoice v) {
        return v.key != null && v.key.contains("-phonon_");
    }

    /**
     * Phonon voices run only on the NPU (~30x real time on an 8 Elite; ~3x
     * on a Pixel 8's CPU, too slow for a screen reader): the Snapdragon build
     * with its runtime, on a chip it is compiled for.
     */
    public static boolean phononOffered() {
        return BuildConfig.SNAPDRAGON && NpuFiles.target() != null && Phonon.available();
    }

    /** A Supertonic catalog entry (its key names it). */
    static boolean isSupertonic(CatalogVoice v) {
        return v.key != null && v.key.contains("-supertonic_");
    }

    /**
     * Supertonic voices are listed on every phone once the beta switch is on;
     * without the NPU they are marked as possibly slow ({@link #mayBeSlow}).
     */
    public static boolean supertonicOffered(Context context) {
        return com.animeshahilya.espeakng.EspeakApp.prefs(
                com.animeshahilya.espeakng.EspeakApp.requireStorageContext(context))
                .getBoolean(PREF_SUPERTONIC_BETA, false);
    }

    /**
     * The hosted voices run on this phone's NPU: the Snapdragon build on a chip
     * the graphs are compiled for (NpuFiles.TARGETS).
     */
    public static boolean npuHere() {
        return com.animeshahilya.espeakng.BuildConfig.SNAPDRAGON && NpuFiles.target() != null;
    }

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
     * The catalog: the cached copy when fresh, otherwise downloaded (falling
     * back to a stale cache when offline). Blocking - call off the main thread.
     */
    public static List<CatalogVoice> loadCatalog(Context storageContext, boolean refresh)
            throws IOException, JSONException {
        final File cache = catalogFile(storageContext);
        final boolean fresh = cache.isFile()
                && System.currentTimeMillis() - cache.lastModified() < CATALOG_MAX_AGE_MS;
        if (!refresh && fresh) {
            try {
                return withExtras(storageContext, parseCatalog(FileUtils.readText(cache)));
            } catch (JSONException e) {
                Log.w(TAG, "Cached catalog unreadable; refetching", e);
            }
        }
        try {
            final byte[] data = fetch(CATALOG_URL, 8 * 1024 * 1024);
            final List<CatalogVoice> parsed = parseCatalog(new String(data, StandardCharsets.UTF_8));
            FileUtils.write(cache, data);
            return withExtras(storageContext, parsed);
        } catch (IOException e) {
            if (cache.isFile()) {
                Log.w(TAG, "Catalog fetch failed; using cached copy", e);
                return withExtras(storageContext, parseCatalog(FileUtils.readText(cache)));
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
     * Streams a download into {@code target} (through a .tmp file), keeping it
     * only when its MD5 is {@code md5}: for files too big to hold in memory
     * (a compiled NPU graph is up to 140 MB).
     */
    static void fetchFile(String urlString, long maxBytes, String md5, File target) throws IOException {
        final File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        final java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("MD5");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        try (OutputStream out = new java.security.DigestOutputStream(
                new java.io.BufferedOutputStream(new FileOutputStream(tmp)), digest)) {
            fetchTo(urlString, maxBytes, out);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        if (!md5.equalsIgnoreCase(FileUtils.hex(digest.digest())) || !tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Checksum mismatch or cannot store " + target.getName());
        }
    }

    private static void fetchTo(String urlString, long maxBytes, OutputStream out) throws IOException {
        String currentUrl = urlString;
        for (int redirects = 0; redirects < 5; redirects++) {
            final HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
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
                        final URL next = new URL(new URL(currentUrl), location);
                        // The catalog pins every model's MD5: never let a
                        // redirect move it off TLS.
                        if (!"https".equalsIgnoreCase(next.getProtocol())) {
                            throw new IOException("Insecure redirect to " + next);
                        }
                        currentUrl = next.toExternalForm();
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
            FileUtils.deleteRecursively(dest);
            //noinspection ResultOfMethodCallIgnored
            dest.getParentFile().mkdirs();
            if (!staging.renameTo(dest)) {
                FileUtils.deleteRecursively(staging);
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

    /**
     * Replaces duplicate on-disk model copies with links to one shared
     * file per MD5, then garbage-collects shared files no voice references.
     * This migrates existing installs (20 × 62 MB Rasa copies) and keeps
     * future ones deduplicated. Idempotent; blocking (hashes models).
     *
     * @return bytes of duplicate copies replaced by links
     */
    static long dedupSharedModels(Context storageContext) {
        long saved = 0;
        try {
            final List<PiperVoiceStore.Installed> installed = PiperVoiceStore.list(storageContext);
            final java.util.Map<String, List<PiperVoiceStore.Installed>> byMd5 = new java.util.HashMap<>();
            final java.util.Map<String, String> md5Of = new java.util.HashMap<>();
            for (PiperVoiceStore.Installed v : installed) {
                final String[] source = installedSource(v);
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
            collectSharedGarbage(storageContext, md5Of);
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
                if (source != null && source[0] != null && !source[0].isEmpty()
                        && !"null".equals(source[0])) {
                    referenced.add(source[0].toLowerCase(Locale.ROOT));
                }
            }
        }
        // Supertonic voices' companion files (vocoder, text encoder...) live in the store too.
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
        boolean phonon = false;
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            collectVoiceGarbage(v.dir, runtime);
            phonon |= v.config != null && v.config.isPhonon();
        }
        // Phonon's compiled NPU model (83 MB on an 8 Elite) and its assembled
        // bundle stayed after the last Phonon voice was deleted; the next
        // Phonon install fetches the model again, as the first one did.
        if (!phonon) {
            FileUtils.deleteRecursively(PhononBundle.dir(PiperVoiceStore.voicesDir(storageContext)));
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
     * here (optimized copies, compiled NPU graphs - ~33 MB a voice) once this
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
     * wrote ({@code <md5>.<version>.enc.ort}, {@code ...st-flow96.ctx.onnx})
     * goes once this runtime's copy of it exists. The Snapdragon build keeps
     * originals, so a runtime update re-optimizes instead of adopting the old
     * copy, and the old one stayed (Galaxy S25 Ultra: 1.29 and 1.31 copies
     * beside 1.30's).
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
                //noinspection ResultOfMethodCallIgnored
                f.delete();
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
                Uri.parse(voice.baseUrl + voice.modelPath))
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
            FileUtils.deleteRecursively(dest);
            //noinspection ResultOfMethodCallIgnored
            dest.getParentFile().mkdirs();
            if (!staging.renameTo(dest)) {
                throw new IOException("Cannot move " + staging + " to " + dest);
            }
            announceInstalled(appContext, storageContext, key);
            // Files that go with some voices: NPU decoders (Snapdragon build), Arabic vowel marks.
            EspeakApp.runAsync(() -> {
                fetchVoiceExtras(appContext, storageContext);
                prepare(storageContext, key);
            });
            // Feed the shared store so the next voice with this file skips its
            // download, and fold any older duplicate copies into links.
            try {
                dedupSharedModels(storageContext);
            } catch (RuntimeException e) {
                logw("Shared-model dedup after install failed", e);
            }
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
        try {
            dedupSharedModels(storageContext);
        } catch (RuntimeException e) {
            logw("Shared-model dedup on reconcile failed", e);
        }
    }

    /**
     * Gives installed voices the extra files they use: the Arabic vowel-mark
     * model ({@link Tashkeel}) and, on the Snapdragon build, NPU decoders.
     * Cheap when all are present. Blocking; off the main thread.
     */
    public static void fetchVoiceExtras(Context appContext, Context storageContext) {
        // One at a time: an install's fetch and the service start's could run
        // together, download the same files twice and collide on their .tmp
        // ("Cannot write ...json.tmp"); the second now finds them stamped.
        synchronized (EXTRAS_LOCK) {
            fetchTashkeel(storageContext);
            // Supertonic's companion files (a few MB) before the NPU files
            // (~184 MB): without its style a new voice cannot load even on the
            // CPU, and it waited out the whole NPU download (Galaxy S25, 36 s).
            fetchSupertonicFiles(appContext, storageContext);
            fetchNpuDecoders(appContext, storageContext);
        }
    }

    private static final Object EXTRAS_LOCK = new Object();

    /**
     * Each installed Supertonic voice's companion files (duration predictor,
     * text encoder, vocoder, tokenizer table, tts.json, its style), listed
     * with their MD5s in its catalog-pinned config: fetched once into the
     * shared store (any network, MD5-checked) and linked into the voice
     * folder, so the second and every later Supertonic voice downloads only
     * its ~290 KB style. A voice with a file missing does not load (eSpeak
     * speaks); the service start retries.
     */
    public static void fetchSupertonicFiles(Context appContext, Context storageContext) {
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
                    if (target.isFile() && target.length() == size) {
                        continue;
                    }
                    if (!isMd5(md5) || !isSafePath(path) || !(path.startsWith(SUPERTONIC_RELEASE_PREFIX) || path.startsWith(PHONON_RELEASE_PREFIX)
                            || path.startsWith(POCKET_RELEASE_PREFIX) || path.startsWith(KITTEN_RELEASE_PREFIX))
                            || !isSafeKey(e.getKey()) || e.getKey().indexOf('.') < 0) {
                        throw new IOException("Bad Supertonic file entry " + e.getKey());
                    }
                    final String ext = e.getKey().substring(e.getKey().lastIndexOf('.'));
                    final File shared = new File(sharedDir, md5 + ext);
                    if (!shared.isFile() || shared.length() != size) {
                        final byte[] data = fetch(RESPIN_SYSPIN_RELEASES + path, 64 * 1024 * 1024);
                        if (!md5.equalsIgnoreCase(md5(data))) {
                            throw new IOException("Supertonic file checksum mismatch: " + path);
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
                Log.w(TAG, "Supertonic files for " + v.key + " not fetched; tried again later", e);
            }
            if (added) {
                broadcastChanged(appContext, v.key, null);
            }
        }
    }

    /**
     * The vowel-mark model (~10 MB, any network, MD5-checked) beside each
     * installed voice that uses it; the next request picks it up.
     */
    public static void fetchTashkeel(Context storageContext) {
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (!PiperVoiceConfig.TASHKEEL.contains(v.key)) {
                continue;
            }
            final File target = new File(v.dir, Tashkeel.MODEL_FILE);
            try {
                if (target.isFile() && Tashkeel.MODEL_MD5.equalsIgnoreCase(md5(target))) {
                    continue;
                }
                final byte[] data = fetch(Tashkeel.MODEL_URL, 16 * 1024 * 1024);
                if (!Tashkeel.MODEL_MD5.equalsIgnoreCase(md5(data))) {
                    throw new IOException("Tashkeel model checksum mismatch");
                }
                FileUtils.write(target, data);
                Log.i(TAG, "Arabic vowel marks for " + v.key + " installed");
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Arabic vowel marks for " + v.key + " not fetched; tried again later", e);
            }
        }
    }

    /** voice key -> its INT8 NPU decoder (Snapdragon build), from sherpa-onnx-respin-syspin. */
    public static final String NPU_DECODERS_ASSET = "piper/npu_decoders.json";

    /**
     * Snapdragon build: gives every installed voice that has one its INT8 NPU
     * decoder (~15 MB, any network), checksum-verified, then reloads the voice
     * so PiperModel picks it up. Cheap when all are present: run it at every
     * service start and after an install. Blocking; off the main thread.
     */
    public static void fetchNpuDecoders(Context appContext, Context storageContext) {
        final JSONObject compiled = NpuFiles.hasNpuRuntime() ? compiledForThisChip(appContext) : null;
        if (compiled == null) {
            return;
        }
        // One reload per voice that got files, after both lists: each list
        // reloading on its own loaded a new SYSPIN/Rasa voice twice.
        final java.util.Set<String> changed = new java.util.LinkedHashSet<>();
        fetchNpuList(appContext, storageContext, NPU_DECODERS_ASSET, false, compiled, changed);
        fetchNpuList(appContext, storageContext, NPU_FILES_ASSET, true, compiled, changed);
        changed.addAll(fetchSupertonicNpu(storageContext, compiled));
        changed.addAll(fetchPhononNpu(storageContext, compiled));
        for (String key : changed) {
            Log.i(TAG, "NPU files for " + key + " installed");
            broadcastChanged(appContext, key, null);
        }
    }

    /**
     * Hosted NPU files for the rest of each voice (build_npu_enc.py, release
     * npu-v2): the encoder's three parts and, for voices with no INT8 decoder,
     * a fixed-window decoder. The phone only compiles them.
     */
    public static final String NPU_FILES_ASSET = "piper/npu_files.json";
    /** npu_files.json entry -> the file it becomes in the voice folder. */
    private static final String[][] NPU_FILE_NAMES = {
            {"enc", PiperModel.NPU_ENC_FILE}, {"mid", PiperModel.NPU_MID_FILE},
            {"flow", PiperModel.NPU_FLOW_FILE}, {"dec", PiperModel.NPU_DECODER16_FILE}};

    /**
     * Fetches the files a bundled list names for each installed voice: in
     * npu_decoders.json one decoder per voice ({@code sets} false), in
     * npu_files.json a set per voice. MD5-checked, stamped, skipped when the
     * stamp already matches; a voice that got a file is reloaded.
     */
    private static void fetchNpuList(Context appContext, Context storageContext, String asset, boolean sets,
                                     JSONObject compiled, java.util.Set<String> changedKeys) {
        final JSONObject list;
        try (InputStream in = appContext.getAssets().open(asset)) {
            list = new JSONObject(FileUtils.read(in));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "NPU list " + asset + " unavailable", e);
            return;
        }
        final String base = list.optString("base_url", "");
        final JSONObject voices = list.optJSONObject("voices");
        if (voices == null || !RESPIN_SYSPIN_RELEASES.equals(base)) {
            return;
        }
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            final JSONObject entry = voices.optJSONObject(v.key);
            if (entry == null) {
                continue;
            }
            boolean changed = false;
            try {
                if (!sets) {
                    changed = fetchCompiled(compiled, entry, new File(v.dir, PiperModel.NPU_DECODER_FILE));
                } else {
                    for (String[] f : NPU_FILE_NAMES) {
                        final JSONObject file = entry.optJSONObject(f[0]);
                        if (file == null) {
                            continue;
                        }
                        // The middle part runs on the CPU: the phone makes its own copy.
                        final File target = new File(v.dir, f[1]);
                        changed |= "mid".equals(f[0]) ? fetchNpuFile(base, file, target)
                                : fetchCompiled(compiled, file, target);
                    }
                }
            } catch (IOException | JSONException | RuntimeException e) {
                Log.w(TAG, "NPU files for " + v.key + " not fetched; tried again later", e);
            }
            if (changed) {
                changedKeys.add(v.key);
            }
        }
    }

    /**
     * NPU graphs compiled on the PC per Snapdragon (sherpa-onnx-respin-syspin
     * build_npu_ctx.py / build_supertonic_ctx.py), one release per chip:
     * {"targets": {"SM8750": {"release", "graphs": {source md5: [files]},
     * "supertonic": {"source_md5", "files"}}}}. A graph's files are named as
     * the phone used to name what it compiled itself, so NpuFiles finds them.
     */
    public static final String NPU_CTX_ASSET = "piper/npu_ctx.json";

    /** This chip's entry in {@link #NPU_CTX_ASSET}, or null (no compiled graphs: the CPU speaks). */
    private static JSONObject compiledForThisChip(Context appContext) {
        try (InputStream in = appContext.getAssets().open(NPU_CTX_ASSET)) {
            final JSONObject list = new JSONObject(FileUtils.read(in));
            final JSONObject targets = list.optJSONObject("targets");
            return targets == null || NpuFiles.target() == null ? null : targets.optJSONObject(NpuFiles.target());
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Compiled NPU list unavailable", e);
            return null;
        }
    }

    /**
     * A hosted NPU part ({@code src}: the source graph's md5 and size) as
     * graphs compiled for this chip, into the voice folder under the names
     * NpuFiles looks for; the source itself is not downloaded. Skipped when
     * its stamp matches and the compiled graph is here. False when nothing
     * is compiled for it (that part stays on the CPU).
     */
    private static boolean fetchCompiled(JSONObject compiled, JSONObject src, File hosted)
            throws IOException, JSONException {
        final String md5 = src.optString("md5_digest", "").toLowerCase(Locale.ROOT);
        final JSONObject graphs = compiled.optJSONObject("graphs");
        final org.json.JSONArray files = graphs == null ? null : graphs.optJSONArray(md5);
        if (files == null || !isMd5(md5)) {
            return false;
        }
        final File stamp = new File(hosted.getParentFile(), hosted.getName() + ".md5");
        if (stamp.isFile() && md5.equals(FileUtils.readText(stamp).trim().toLowerCase(Locale.ROOT))
                && NpuFiles.compiledAvailable(hosted)) {
            return false;
        }
        NpuFiles.forgetCompiled(hosted);
        //noinspection ResultOfMethodCallIgnored
        hosted.delete(); // a source from before: the compiled graph takes its place
        NpuFiles.recordHostedSize(hosted, src.getLong("size_bytes"));
        // Named for this app's runtime version: another version's names would never be found.
        final String expected = NpuFiles.compiledOf(hosted).getName();
        final String stem = expected.substring(0, expected.length() - ".onnx".length());
        boolean found = false;
        for (int i = 0; i < files.length(); i++) {
            final String name = files.getJSONObject(i).getString("name");
            if (!isSafeKey(name) || !name.startsWith(stem)) {
                NpuFiles.forgetCompiled(hosted);
                throw new IOException("compiled " + name + " is not " + expected);
            }
            found |= name.equals(expected);
        }
        if (!found) {
            NpuFiles.forgetCompiled(hosted);
            throw new IOException("no " + expected + " in the compiled list");
        }
        final String release = compiled.getString("release");
        for (JSONObject f : wrappersLast(files)) {
            fetchFile(RESPIN_SYSPIN_RELEASES + release + "/" + md5 + "-" + f.getString("name"),
                    f.getLong("size_bytes"), f.getString("md5_digest"),
                    new File(hosted.getParentFile(), f.getString("name")));
        }
        FileUtils.write(stamp, md5.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /**
     * Compiled files with each graph's weights (_qnn.bin) before the wrapper
     * (.onnx) naming them: a voice loading meanwhile finds a wrapper only with
     * its weights. The list order put the wrapper first, and a load in that
     * gap failed and kept the voice off the NPU (Galaxy S25, Kannada Chetan).
     */
    static List<JSONObject> wrappersLast(org.json.JSONArray files) throws JSONException {
        final List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < files.length(); i++) {
            out.add(files.getJSONObject(i));
        }
        out.sort(java.util.Comparator.comparing(f -> f.optString("name").endsWith(".onnx")));
        return out;
    }

    /**
     * Supertonic's compiled buckets (flow and vocoder, each sharing one weights
     * file) into the shared store, when a Supertonic voice is installed;
     * returns the voices to reload.
     */
    private static List<String> fetchSupertonicNpu(Context storageContext, JSONObject compiled) {
        final List<String> reload = new ArrayList<>();
        final JSONObject st = compiled.optJSONObject("supertonic");
        if (st == null) {
            return reload;
        }
        final String md5 = st.optString("source_md5", "").toLowerCase(Locale.ROOT);
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (v.config != null && v.config.isSupertonic() && md5.equals(ModelFiles.sourceMd5(v.dir))) {
                reload.add(v.key);
            }
        }
        if (reload.isEmpty()) {
            return reload;
        }
        final File shared = PiperVoiceStore.sharedDir(storageContext);
        final String prefix = md5 + "." + PiperModel.env().getVersion() + ".st-";
        boolean fetched = false;
        try {
            for (JSONObject f : wrappersLast(st.getJSONArray("files"))) {
                final String name = f.getString("name");
                if (!isSafeKey(name) || !name.startsWith(prefix)) {
                    throw new IOException("compiled " + name + " is not for " + prefix);
                }
                // Stamped, not sized: a wrapper and the weights file it names
                // must come from one build (two builds' files can match in size
                // and still name different graphs).
                final File target = new File(shared, name);
                final File stamp = new File(shared, name + ".md5");
                final String fileMd5 = f.getString("md5_digest");
                if (target.isFile() && stamp.isFile() && fileMd5.equalsIgnoreCase(FileUtils.readText(stamp).trim())) {
                    continue;
                }
                //noinspection ResultOfMethodCallIgnored
                shared.mkdirs();
                fetchFile(RESPIN_SYSPIN_RELEASES + compiled.getString("release") + "/" + name,
                        f.getLong("size_bytes"), fileMd5, target);
                FileUtils.write(stamp, fileMd5.getBytes(StandardCharsets.UTF_8));
                fetched = true;
            }
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "Supertonic NPU files not fetched; tried again later", e);
            return new ArrayList<>();
        }
        return fetched ? reload : new ArrayList<>();
    }

    /**
     * Phonon's model compiled for this chip (one ~84 MB file, from Gradium's
     * bundle) into {@code piper/phonon/} when a Phonon voice is installed;
     * the folder goes when none is. Returns the voices to reload.
     */
    private static List<String> fetchPhononNpu(Context storageContext, JSONObject compiled) {
        final List<String> reload = new ArrayList<>();
        for (PiperVoiceStore.Installed v : PiperVoiceStore.list(storageContext)) {
            if (v.config != null && v.config.isPhonon()) {
                reload.add(v.key);
            }
        }
        final File dir = PhononBundle.dir(PiperVoiceStore.voicesDir(storageContext));
        if (reload.isEmpty()) {
            FileUtils.deleteRecursively(dir);
            return reload;
        }
        final JSONObject phonon = compiled.optJSONObject("phonon");
        boolean fetched = false;
        try {
            final org.json.JSONArray files = phonon == null ? new org.json.JSONArray() : phonon.getJSONArray("files");
            for (int i = 0; i < files.length(); i++) {
                final JSONObject f = files.getJSONObject(i);
                final String name = f.getString("name");
                final String fileMd5 = f.getString("md5_digest");
                if (!isSafeKey(name) || !name.startsWith("phonon-")) {
                    throw new IOException("bad Phonon file " + name);
                }
                final File target = new File(dir, name);
                final File stamp = new File(dir, name + ".md5");
                if (target.isFile() && stamp.isFile() && fileMd5.equalsIgnoreCase(FileUtils.readText(stamp).trim())) {
                    continue;
                }
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                fetchFile(RESPIN_SYSPIN_RELEASES + compiled.getString("release") + "/" + name,
                        f.getLong("size_bytes"), fileMd5, target);
                FileUtils.write(stamp, fileMd5.getBytes(StandardCharsets.UTF_8));
                fetched = true;
            }
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "Phonon NPU model not fetched; tried again later", e);
            return new ArrayList<>();
        }
        return fetched ? reload : new ArrayList<>();
    }

    /** One hosted file into {@code target} unless its MD5 stamp already matches; true when written. */
    private static boolean fetchNpuFile(String base, JSONObject f, File target) throws IOException, JSONException {
        final String path = f.optString("path", "");
        if (!isSafePath(path)) {
            return false;
        }
        final String md5 = f.optString("md5_digest", "");
        final File stamp = new File(target.getParentFile(), target.getName() + ".md5");
        // Once compiled the file itself is deleted (NpuFiles.hostedSize); it
        // is fetched again only when this runtime has nothing compiled from it.
        if (stamp.isFile() && md5.equalsIgnoreCase(FileUtils.readText(stamp).trim())
                && (target.isFile() || NpuFiles.compiledAvailable(target))) {
            return false;
        }
        final byte[] data = fetch(base + path, 64 * 1024 * 1024);
        if (!md5.equalsIgnoreCase(md5(data))) {
            throw new IOException("NPU file checksum mismatch: " + path);
        }
        FileUtils.write(target, data);
        FileUtils.write(stamp, md5.getBytes(StandardCharsets.UTF_8));
        NpuFiles.forgetCompiled(target);
        return true;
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
        ModelFiles.forgetOptimized(target);

        final SharedPreferences prefs = settingsPrefs(storageContext);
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
            // wiped its folder at every start, NPU files too, under a load
            // (Galaxy S25: Kannada Chetan read by eSpeak, then kept on the CPU).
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
        final SharedPreferences settings = settingsPrefs(storageContext);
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
     * Part of the download: the new voice's optimized copy and NPU graph are
     * built now (after its extras, which include the INT8 NPU decoder), not
     * at its first use.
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
        prefs.edit().remove(PREF_DL_ID_PREFIX + id).remove(PREF_DL_KEY_PREFIX + key).apply();
    }

    /** Bookkeeping lives with the other settings, in device-protected storage. */
    private static SharedPreferences prefs(Context storageContext) {
        return settingsPrefs(storageContext);
    }

    private static SharedPreferences settingsPrefs(Context storageContext) {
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



