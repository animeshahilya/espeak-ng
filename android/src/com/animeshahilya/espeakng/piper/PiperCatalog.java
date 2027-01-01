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

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.animeshahilya.espeakng.util.FileUtils;

/** The voices on offer: reading, merging and ordering the catalogs, and what a voice's key and quality say about it. */
public final class PiperCatalog {
    private static final String TAG = "PiperCatalog";

    private PiperCatalog() {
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
     * Author-permission / non-commercial / Microsoft-derived voices (Android app only;
     * never synced to the NVDA add-on). Hidden from download lists until
     * {@link #PREF_SHOW_PERSONAL} is turned on.
     */
    public static final String PERSONAL_CATALOG_ASSET = "piper/personal_voices.json";
    /** Whether {@link #PERSONAL_CATALOG_ASSET} voices appear in download lists (default off). */
    public static final String PREF_SHOW_PERSONAL = "piper_show_personal";
    /** Release folders a Kitten voice's style pack may come from. */
    static final String KITTEN_RELEASE_PREFIX = "kitten-v";
    static final String COMMUNITY_RELEASE_PREFIX = "community-v";
    /** Refetch the catalog after a week; a manual refresh is always possible. */
    public static final long CATALOG_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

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
        /** The config itself, where the bundled list holds it; else fetched from configPath. */
        public byte[] config;
        /** What the voice sounds like, in English; null for most. */
        public String description;
        private String sample;
        /** Where modelPath/configPath live: REPO_BASE, or a bundled extra's pinned repo. */
        public String baseUrl = REPO_BASE;
        /** Community voices only: who made it and its license, shown before download. */
        public String source;
        public String license;
        /** True for voices from {@link #PERSONAL_CATALOG_ASSET} and {@link #PHONON_LANGUAGES_ASSET} (off by default, Android only). */
        public boolean personal;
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
            if (config != null) {
                return sample == null ? null : HUGGING_FACE + sample; // its makers' own recording
            }
            if (baseUrl != null && baseUrl.startsWith("https://huggingface.co/rhasspy/piper-voices/")) {
                final int slash = modelPath.lastIndexOf('/');
                final int spk = PiperVoiceConfig.defaultSpeakerFor(key);
                return slash < 0 ? null : PiperDownloads.asciiUrl(SAMPLES_BASE + modelPath.substring(0, slash) + "/speaker_" + spk + ".mp3");
            }
            if (!REPO_BASE.equals(baseUrl)) {
                // Only the bundled list sets another base_url; each of its
                // voices has a recording in EXTRA_SAMPLES (piper-samples only
                // has Piper's own voices).
                return EXTRA_SAMPLES + key + ".mp3";
            }
            final int slash = modelPath.lastIndexOf('/');
            return slash < 0 ? null : PiperDownloads.asciiUrl(SAMPLES_BASE + modelPath.substring(0, slash) + "/speaker_0.mp3");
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
        return parseCatalog(json, bundled, false);
    }

    /** @param personal true for {@link #PERSONAL_CATALOG_ASSET} entries (off by default, Android only) */
    public static List<CatalogVoice> parseCatalog(String json, boolean bundled, boolean personal) throws JSONException {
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
            c.personal = personal;
            if (bundled) {
                c.baseUrl = v.optString("base_url", REPO_BASE);
                c.source = v.optString("source", null);
                c.license = v.optString("license", null);
                c.description = v.optString("description", null);
                c.sample = v.optString("sample", null);
                final String config = v.optString("config", null);
                if (config != null) {
                    c.config = config.getBytes(StandardCharsets.UTF_8);
                    c.configMd5 = PiperDownloads.md5(c.config);
                }
                if (!(c.baseUrl.startsWith("https://huggingface.co/") || c.baseUrl.equals(MODEL_SCOPE)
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
                if (path.endsWith(".onnx") || path.endsWith(".gguf")) {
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
            if (c.modelPath == null || (c.config == null && !isSafePath(c.configPath)) || c.family.isEmpty()
                    || !isSafeKey(c.key) || !isSafePath(c.modelPath) || (c.sample != null && !isSafePath(c.sample))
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
     * {@link PiperDownloads#checkForUpdates}. Pure for JVM tests.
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
    static final String[] ENGINES = {"piper", "tiny_voca", "kitten", "kokoro", "kale", "paradee", "pocket", "phonon", "letters"};

    /** Which of {@link #ENGINES} a voice belongs to: the voice names say it, SYSPIN and Rasa models are vits-*. */
    static String engine(CatalogVoice v) {
        final int dash = v.key.indexOf('-');
        final String name = v.key.substring(dash + 1);
        return name.startsWith("tiny_") || name.startsWith("emma") || name.startsWith("phoebe") ? "tiny_voca"
                : name.startsWith("kitten_") ? "kitten"
                : name.startsWith("kokoro_") ? "kokoro"
                : name.startsWith("kale_") ? "kale"
                : name.startsWith("paradee_") || name.startsWith("glas_") ? "paradee"
                : name.startsWith("pocket_") ? "pocket"
                : name.startsWith("phonon_") ? "phonon"
                : isLetterVoice(v) ? "letters" : "piper";
    }

    /**
     * Kokoro sounds best over a whole book, but starts later than the quick voices; Phonon starts
     * as soon, but gets twice as many letters wrong (5 in 100, Assistant M 2; Whisper, 2026-12-29).
     */
    static boolean isForLongReading(CatalogVoice v) {
        final String engine = engine(v);
        return "kokoro".equals(engine) || "phonon".equals(engine);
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

    /** Whether a language's page opens with its {@link #shortList} (default on). */
    static final String PREF_SHORT_LISTS = "piper_short_lists";
    private static final int SHORT_LIST = 5;

    /**
     * What a language's page shows first: its five best graded voices that keep up on this
     * phone, one of them from the phone's own country where there is one, and the ones
     * downloading ({@code always}). All of {@code ranked} (best first) when that would hide only one or two.
     */
    static List<CatalogVoice> shortList(List<CatalogVoice> ranked, String home,
                                        java.util.function.Predicate<CatalogVoice> slowHere,
                                        java.util.function.Predicate<CatalogVoice> always) {
        final List<CatalogVoice> best = new ArrayList<>(ranked);
        best.removeIf(slowHere);
        final CatalogVoice own = best.stream().filter(v -> home.equals(v.region)).findFirst().orElse(null);
        for (CatalogVoice v : ranked) {
            if (!best.contains(v)) {
                best.add(v); // the slow ones last
            }
        }
        if (own != null && best.indexOf(own) >= SHORT_LIST) {
            best.remove(own);
            best.add(SHORT_LIST - 1, own);
        }
        final List<CatalogVoice> top = best.subList(0, Math.min(SHORT_LIST, best.size()));
        final List<CatalogVoice> out = new ArrayList<>(ranked);
        out.removeIf(v -> !top.contains(v) && !always.test(v));
        return ranked.size() - out.size() < 3 ? new ArrayList<>(ranked) : out;
    }

    private static boolean isKept(CatalogVoice v, Map<String, java.util.Set<String>> kept) {
        final java.util.Set<String> keys = kept.get(v.family);
        return keys != null && keys.contains(v.key);
    }

    /**
     * Whether a voice may fall behind speech on this phone, so the list says
     * so instead of hiding it: SYSPIN/Rasa letter voices (decoders 7-15x
     * heavier than Piper's), Kokoro and Phonon on a phone below flagship speed. Heavy Enhanced
     * voices have their own label (PiperDevice.enhancedFit). Pure for JVM tests.
     */
    public static boolean mayBeSlow(CatalogVoice v, boolean fastCpu) {
        return (isLetterVoice(v) || isForLongReading(v)) && !fastCpu;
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
            out.addAll(parseCatalog(readAsset(context, PERSONAL_CATALOG_ASSET), true, true));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Personal voices unavailable", e);
        }
        try {
            out.addAll(parseCatalog(readAsset(context, POCKET_CATALOG_ASSET), true));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Pocket voices unavailable", e);
        }
        if (Phonon.isAvailable()) {
            try {
                out.addAll(parseCatalog(readAsset(context, PHONON_CATALOG_ASSET), true));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Phonon voices unavailable", e);
            }
            try {
                out.addAll(parseCatalog(readAsset(context, PHONON_LANGUAGES_ASSET), true, true));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Phonon voices of other languages unavailable", e);
            }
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
    /**
     * Gradium Phonon 31M (tools/phonon/catalog.py): model, voices and recordings straight from
     * their makers' repositories, each pinned to a commit.
     */
    public static final String PHONON_CATALOG_ASSET = "piper/phonon_voices.json";
    /** Phonon 40M for 14 more languages: CC BY-NC, so {@link CatalogVoice#personal}. */
    public static final String PHONON_LANGUAGES_ASSET = "piper/phonon_languages.json";
    /** Phonon's files' paths start with this, on {@link #HUGGING_FACE}. */
    static final String PHONON_PREFIX = "gradium/";
    static final String HUGGING_FACE = "https://huggingface.co/";
    /** The models of other languages, which Hugging Face gives only to people who log in. */
    private static final String PHONON_LANGUAGE_PREFIX = PHONON_PREFIX + "phonon-40m-";
    static final String MODEL_SCOPE = "https://modelscope.cn/models/";

    /** Where one of Phonon's files is. */
    static String phononUrl(String path) {
        return (path.startsWith(PHONON_LANGUAGE_PREFIX) ? MODEL_SCOPE : HUGGING_FACE) + path;
    }

    static String readAsset(Context context, String name) throws IOException {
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
            final byte[] data = PiperDownloads.fetch(CATALOG_URL, 8 * 1024 * 1024);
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

    static List<CatalogVoice> catalogOrNull(Context storageContext, String why) {
        try {
            return loadCatalog(storageContext, false);
        } catch (IOException | JSONException e) {
            Log.w(TAG, why + ": catalog unavailable", e);
            return null;
        }
    }

    static CatalogVoice byKey(List<CatalogVoice> catalog, String key) {
        for (CatalogVoice c : catalog) {
            if (c.key.equals(key)) {
                return c;
            }
        }
        return null;
    }
}
