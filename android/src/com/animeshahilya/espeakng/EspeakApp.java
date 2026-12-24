/*
 * Copyright (C) 2022 Beka Gozalishvili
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

package com.animeshahilya.espeakng;
import java.util.Map;
import com.animeshahilya.espeakng.text.BundledData;
import com.animeshahilya.espeakng.text.NvdaCharacterDescriptions;
import com.animeshahilya.espeakng.text.HinglishReader;
import com.animeshahilya.espeakng.text.IndianText;
import com.animeshahilya.espeakng.text.NvdaEmoji;
import com.animeshahilya.espeakng.tts.ImportedVariants;
import com.animeshahilya.espeakng.text.NvdaSymbolProcessor;
import com.animeshahilya.espeakng.text.TextPreprocessor;
import com.animeshahilya.espeakng.text.UserDictionaryManager;
import com.animeshahilya.espeakng.ui.VoiceSettings;
import com.animeshahilya.espeakng.piper.PiperCrashGuard;
import com.animeshahilya.espeakng.piper.PiperDevice;
import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.util.TolerantPreferences;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.UserManager;
import android.util.Log;

public class EspeakApp extends Application {

    private static final String TAG = EspeakApp.class.getSimpleName();

    /**
     * Written to device-protected storage the first time
     * {@link #migrateLegacyPreferences} runs with the credential-encrypted file
     * readable, so that file is never empty again after the first unlocked
     * start and a stray credential-encrypted file can never be adopted.
     */
    public static final String PREF_PREFERENCES_MIGRATED = "espeak_preferences_migrated";

    /** Now part of the intonation choice; converted (also from an older backup) at start. */
    private static final String OLD_EMPHASIZE_QUESTIONS = "espeak_emphasize_questions";
    /** "off", "count" or "truncate"; now {@link VoiceSettings#PREF_COUNT_REPEATED} (2026-12-23). */
    private static final String OLD_REPEATED_CHARS = "espeak_repeated_chars";

    /**
     * Keys of removed features, deleted at start and never restored from a
     * backup: Reading history (2026-10-21, replaced by Recent speech) kept
     * snippets of what was read aloud; compound splitting (measured no
     * better) and the raw intonation group (untuned) went the same day.
     */
    public static final String[] REMOVED_PREFS = {"espeak_reading_history", "espeak_reading_history_items",
            "espeak_split_compounds", "espeak_intonation_group",
            // the old sleep timer's mute window (now VoiceSettings.PREF_SLEEP_STOP_AT)
            "espeak_sleep_mute_until"};

    @SuppressLint("StaticFieldLeak")
    private static Context storageContext;

    /**
     * Natural-voice events, logged whichever component loaded the voice
     * (the TTS service, the settings screen's test, the download receiver).
     */
    /** Phrase cache counts since install (device-local numbers, no text). */
    static final String PREF_CACHE_HITS = "piper_cache_hits_total";
    static final String PREF_CACHE_CHUNKS = "piper_cache_chunks_total";
    private static long sReportedHits;
    private static long sReportedChunks;

    private static final PiperEngine.Listener PIPER_LOG = new PiperEngine.Listener() {
        private static final String TAG = "PiperVoices";

        @Override
        public void onLoaded(String key, long millis) {
            Log.i(TAG, "Natural voice " + key + " loaded in " + millis + " ms");
        }

        @Override
        public void onLoadFailed(String key, Throwable error) {
            Log.e(TAG, "Natural voice " + key + " failed to load; using eSpeak", error);
            com.animeshahilya.espeakng.util.ProblemReporter.error(error);
        }

        @Override
        public void onPhraseCache(long hits, long misses, long fromStorage, double hitMs, double missMs,
                                  long bytes, int entries) {
            // Numbers only, never text: the cache holds what was spoken.
            long totalHits = hits;
            long totalChunks = hits + misses;
            final Context storage = storageContext;
            if (storage != null) {
                // Across service restarts: add what this process counted since its last report.
                final android.content.SharedPreferences prefs =
                        TolerantPreferences.of(prefs(storage));
                synchronized (this) {
                    totalHits = prefs.getLong(PREF_CACHE_HITS, 0) + hits - sReportedHits;
                    totalChunks = prefs.getLong(PREF_CACHE_CHUNKS, 0) + hits + misses - sReportedChunks;
                    sReportedHits = hits;
                    sReportedChunks = hits + misses;
                    prefs.edit().putLong(PREF_CACHE_HITS, totalHits).putLong(PREF_CACHE_CHUNKS, totalChunks)
                            .apply();
                }
            }
            Log.i(TAG, String.format(java.util.Locale.ROOT,
                    "Phrase cache: %d of %d chunks from cache (%.0f%%; %d read back from storage),"
                            + " first audio %.0f ms vs %.0f ms"
                            + " rendered; %d entries, %.1f MB; since install %d of %d (%.0f%%)",
                    hits, hits + misses, 100.0 * hits / Math.max(1, hits + misses), fromStorage, hitMs, missMs,
                    entries, bytes / 1048576.0, totalHits, totalChunks,
                    100.0 * totalHits / Math.max(1, totalChunks)));
        }

        @Override
        public void onMissingPhonemes(String key, java.util.List<String> phonemes) {
            // Phonemes this fork's rules produce that the voice has no id
            // for; they are skipped. Logged once per voice per process.
            Log.w(TAG, "Natural voice " + key + " has no ids for phonemes " + phonemes);
        }
    };

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    public void onCreate() {
        super.onCreate();
        // Debug only: log (never crash on) main-thread disk/network use and
        // leaked closables. This engine's whole design is "heavy work off the
        // synth and UI threads" (worker extraction, lazy maps, apply() not
        // commit()); a future disk read sneaking onto either thread shows up
        // here first instead of as a user-visible stutter or ANR.
        if (BuildConfig.DEBUG) {
            try {
                android.os.StrictMode.setThreadPolicy(new android.os.StrictMode.ThreadPolicy.Builder()
                        .detectDiskReads()
                        .detectDiskWrites()
                        .detectNetwork()
                        .penaltyLog()
                        .build());
                android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder()
                        .detectLeakedClosableObjects()
                        .penaltyLog()
                        .build());
            } catch (Throwable ignored) {
                // A debug-build aid only: the app runs the same without it.
            }
        }
        // DynamicColors intentionally not applied: wallpaper-derived palettes
        // clash with the fixed brand-blue roles on AppTheme.Base (e.g. a pink
        // action bar against blue chips/fields). Ship one consistent palette.
        final Context appContext = getApplicationContext();
        EspeakApp.storageContext = appContext.createDeviceProtectedStorageContext();
        com.animeshahilya.espeakng.util.ProblemReporter.install(appContext);
        BundledData.init(appContext);
        NvdaSymbolProcessor.setDataSource(name -> BundledData.open("symbols/" + name));
        NvdaCharacterDescriptions.setDataSource(name -> BundledData.open("chardesc/" + name));
        migrateLegacyPreferences(appContext, EspeakApp.storageContext);
        PiperEngine.get().setListener(PIPER_LOG);
        // Phrases survive the speech service restarting (device-protected, not backed up).
        PiperEngine.get().setPhraseCacheDir(new java.io.File(PiperVoiceStore.root(EspeakApp.storageContext),
                "phrase-cache"));
        // Before any voice can load: a voice that crashed the last process
        // twice in a row is suspended instead of crash-looping TalkBack.
        // Tolerant: a wrongly typed setting must not crash every process start.
        final android.content.SharedPreferences settings = TolerantPreferences.of(
                prefs(EspeakApp.storageContext));
        migrateSettings(settings);
        final PiperCrashGuard crashGuard = new PiperCrashGuard(EspeakApp.storageContext, settings);
        crashGuard.checkPreviousExit(appContext);
        PiperEngine.get().setNativeGuard(crashGuard);
        PiperEngine.get().setMaxLoaded(PiperDevice.voicesKeptLoaded(PiperDevice.tier(appContext)));
        // Built now, beside the speech service's own start (engine and voice
        // list, ~45 ms on a Pixel 8): its first request otherwise waited for
        // them behind the natural-voice housekeeping - ~30 ms of a cold
        // start's first words.
        runAsync(() -> warmUpText(settings));
        runAsync(() -> SpeechSynthesis.prewarm(EspeakApp.storageContext));
        if (!appContext.getSystemService(UserManager.class).isUserUnlocked()) {
            // Started at boot, for a direct-boot-aware screen reader. The
            // credential-encrypted file cannot be read yet, so run the
            // migration again when the user unlocks instead of leaving it
            // to the next process restart, which may be days away.
            // ACTION_USER_UNLOCKED is a protected system broadcast only this
            // app's own process acts on: register not-exported on API 33+,
            // same pattern as TtsService's languages-updated receiver. The
            // 3-arg overload requires Tiramisu (minSdk 26), so fall back to
            // the unflagged overload below it (unexported by default there).
            BroadcastReceiver unlockReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    appContext.unregisterReceiver(this);
                    migrateLegacyPreferences(appContext, EspeakApp.storageContext);
                }
            };
            IntentFilter unlockFilter = new IntentFilter(Intent.ACTION_USER_UNLOCKED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(unlockReceiver, unlockFilter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                appContext.registerReceiver(unlockReceiver, unlockFilter);
            }
        }
    }

    /**
     * Adopts the preferences of an install that predates device-protected
     * storage (f7f66429, 2022) and still keeps them in the credential-encrypted
     * file. Runs at process start, before any component reads the settings,
     * and again on unlock when the process started before the user unlocked.
     *
     * Everything in this app reads and writes the device-protected file, and
     * {@link #PREF_PREFERENCES_MIGRATED} lands there the first time the
     * credential-encrypted file is readable, so once the device-protected file
     * holds anything it is the source of truth and there is nothing left to
     * migrate. A credential-encrypted file that shows up after that point can
     * only be a stray write through a plain Context, and
     * moveSharedPreferencesFrom() would copy it over the user's settings: that
     * is how #2536 wiped every setting on each screen reader restart. Such a
     * file is discarded instead, which turns that class of bug into a setting
     * that does not take effect -- visible, and harmless.
     */
    public static void migrateLegacyPreferences(Context appContext, Context storageContext) {
        // AndroidX made getDefaultSharedPreferencesName() private; both
        // frameworks compute it as packageName + "_preferences", so spell it
        // out (the migration must find the exact legacy file).
        final String name = appContext.getPackageName() + "_preferences";
        if (!storageContext.getSharedPreferences(name, Context.MODE_PRIVATE).getAll().isEmpty()) {
            appContext.deleteSharedPreferences(name);
            return;
        }
        if (!appContext.getSystemService(UserManager.class).isUserUnlocked()) {
            // Credential-encrypted storage is not readable before the first
            // unlock; onCreate() retries this on ACTION_USER_UNLOCKED.
            return;
        }
        storageContext.moveSharedPreferencesFrom(appContext, name);
        // The move evicts the cached instance, so fetch the file anew.
        storageContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_PREFERENCES_MIGRATED, true).apply();
    }


    public static Context getStorageContext() {
        return EspeakApp.storageContext;
    }

    /**
     * The app's settings: always the device-protected file, whatever context
     * is passed (a plain one would read a credential-encrypted copy that is
     * discarded at the next start, #2536).
     */
    public static SharedPreferences prefs(Context context) {
        return androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireStorageContext(context));
    }

    /**
     * {@code PackageInfo} for {@code packageName} with no flags, or null when
     * unknown. The int-flags overload is deprecated in API 33 in favour of
     * {@code PackageInfoFlags}; this is the one guarded call site.
     */
    public static android.content.pm.PackageInfo packageInfoOf(Context context, String packageName) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                return context.getPackageManager().getPackageInfo(packageName,
                        android.content.pm.PackageManager.PackageInfoFlags.of(0));
            }
            @SuppressWarnings("deprecation")
            final android.content.pm.PackageInfo info =
                    context.getPackageManager().getPackageInfo(packageName, 0);
            return info;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /**
     * Non-null device-protected storage context, falling back to a plain
     * context when the Application hasn't run onCreate() yet (e.g. a test
     * or a provider started before it). Centralizes the fallback that used
     * to be re-implemented at every call site.
     */
    public static Context requireStorageContext(Context fallback) {
        if (EspeakApp.storageContext != null) {
            return EspeakApp.storageContext;
        }
        if (fallback != null) {
            if (!fallback.isDeviceProtectedStorage()) {
                return fallback.createDeviceProtectedStorageContext();
            }
            return fallback;
        }
        return null;
    }

    private static final java.util.concurrent.ExecutorService BACKGROUND_EXECUTOR =
            java.util.concurrent.Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(1);
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "espeak-bg-" + count.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * Settings of removed or merged features: Emphasize questions became
     * the intonation choice's "clearer questions" (2026-10-21), the
     * intonation group's "Custom group" reads as Natural, Repeated
     * characters became one switch (its "At most 3" only ever shortened
     * emoji), and {@link #REMOVED_PREFS} go. Also after a restore, whose
     * backup may be older than these.
     */
    public static void migrateSettings(android.content.SharedPreferences settings) {
        final android.content.SharedPreferences.Editor editor = settings.edit();
        boolean changed = false;
        final String style = settings.getString(VoiceSettings.PREF_INTONATION_STYLE, null);
        if ("custom".equals(style)) {
            editor.remove(VoiceSettings.PREF_INTONATION_STYLE);
            changed = true;
        }
        if (settings.contains(OLD_EMPHASIZE_QUESTIONS)) {
            if (settings.getBoolean(OLD_EMPHASIZE_QUESTIONS, false)) {
                editor.putString(VoiceSettings.PREF_INTONATION_STYLE,
                        VoiceSettings.withClearerQuestions("custom".equals(style) ? null : style));
            }
            editor.remove(OLD_EMPHASIZE_QUESTIONS);
            changed = true;
        }
        if (settings.contains(OLD_REPEATED_CHARS)) {
            editor.putBoolean(VoiceSettings.PREF_COUNT_REPEATED,
                    !"off".equals(settings.getString(OLD_REPEATED_CHARS, "off")));
            editor.remove(OLD_REPEATED_CHARS);
            changed = true;
        }
        for (String key : REMOVED_PREFS) {
            if (settings.contains(key)) {
                editor.remove(key);
                changed = true;
            }
        }
        if (!settings.getBoolean(NVDA_DEFAULTS_MIGRATED, false)) {
            // 2026-12-11, NVDA's defaults: eSpeak's capital raise "3" (20)
            // becomes NVDA's 30, and settings now hide the extras until
            // "Show advanced options" is on - turned on here for anyone
            // already using one, so nothing they set disappears.
            if ("3".equals(settings.getString(VoiceSettings.PREF_CAPITALS, null))) {
                editor.putString(VoiceSettings.PREF_CAPITALS, Integer.toString(VoiceSettings.DEFAULT_CAPITALS));
            }
            if (!settings.contains(VoiceSettings.PREF_SHOW_ADVANCED) && usesExtras(settings)) {
                editor.putBoolean(VoiceSettings.PREF_SHOW_ADVANCED, true);
            }
            editor.putBoolean(NVDA_DEFAULTS_MIGRATED, true);
            changed = true;
        }
        if (changed) {
            editor.apply();
        }
    }

    public static final String NVDA_DEFAULTS_MIGRATED = "nvda_defaults_migrated";

    /** True when a setting only "Show advanced options" shows is in use. */
    static boolean usesExtras(android.content.SharedPreferences s) {
        for (String key : new String[] {
                VoiceSettings.PREF_SMOOTH_HARMONICS, VoiceSettings.PREF_PUNCTUATION_SOUNDS,
                VoiceSettings.PREF_NAME_QUOTED_SYMBOLS, VoiceSettings.PREF_COUNT_REPEATED,
                VoiceSettings.PREF_PHRASE_PAUSES,
                VoiceSettings.PREF_BETTER_PRONUNCIATION, VoiceSettings.PREF_READ_KANJI, VoiceSettings.PREF_CLEAN_MARKDOWN,
                VoiceSettings.PREF_SIMPLIFY_URLS, VoiceSettings.PREF_EXPAND_ABBREVIATIONS,
                VoiceSettings.PREF_NORMALIZE_TECH_WORDS, VoiceSettings.PREF_SPLIT_CAMEL_CASE,
                VoiceSettings.PREF_READ_MONEY, VoiceSettings.PREF_READ_CODES, VoiceSettings.PREF_READ_DATES,
                VoiceSettings.PREF_READ_DIMENSIONS, VoiceSettings.PREF_READ_TEMPERATURES,
                VoiceSettings.PREF_READ_ROMAN_NUMERALS, VoiceSettings.PREF_READ_PHONE_NUMBERS,
                VoiceSettings.PREF_READ_MATH, VoiceSettings.PREF_READ_FRACTIONS,
                VoiceSettings.PREF_READ_SUB_SUPER, VoiceSettings.PREF_READ_ORDINALS,
                VoiceSettings.PREF_FORCE_RATE, VoiceSettings.PREF_FORCE_PITCH, VoiceSettings.PREF_FORCE_VOLUME,
                VoiceSettings.PREF_ALLOW_OTHER_APPS, VoiceSettings.PREF_DETECT_LATIN_LANGUAGES,
                VoiceSettings.PREF_DETECT_SCRIPT_LANGUAGES, VoiceSettings.PREF_FOLLOW_KEYBOARD_LANGUAGE,
                com.animeshahilya.espeakng.piper.PiperVoiceStore.PREF_NATURAL_ONLY}) {
            try {
                if (s.getBoolean(key, false)) return true;
            } catch (ClassCastException e) {
                return true; // set somehow: keep it in view
            }
        }
        for (Map.Entry<String, ?> e : s.getAll().entrySet()) {
            final String key = e.getKey();
            final Object v = e.getValue();
            final String value = v == null ? "" : v.toString();
            if ((key.equals(VoiceSettings.PREF_AUDIO_OPTIMIZER_LEVEL) && !"off".equals(value))
                    || (key.equals(VoiceSettings.PREF_READING_MODE) && !"normal".equals(value))
                    || (key.equals(VoiceSettings.PREF_PHONETIC_LETTERS) && !"off".equals(value))
                    || (key.equals(VoiceSettings.PREF_DIGIT_GROUPING) && !"off".equals(value))
                    || ((key.startsWith("app_") || key.startsWith("lang_")
                            || key.startsWith(com.animeshahilya.espeakng.text.ScriptLanguages.PREF_PREFIX))
                            && !value.isEmpty())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The text tables every utterance needs (preprocessor patterns, the
     * system language's symbols, the user dictionary; emoji, Hinglish when
     * used). Each builds once; a request that comes first
     * waits for the build in progress rather than repeating it.
     */
    private static void warmUpText(android.content.SharedPreferences settings) {
        try {
            TextPreprocessor.isSingleCharacter("a"); // compiles its patterns
            IndianText.normalizeIndicDigits(""); // and these
            final String systemTag = java.util.Locale.getDefault().toLanguageTag();
            NvdaSymbolProcessor.warmup(systemTag);
            NvdaCharacterDescriptions.warmup(systemTag);
            UserDictionaryManager.getInstance(storageContext);
            NvdaEmoji.warmup(systemTag);
            ImportedVariants.refresh(storageContext); // the voice picker lists them
            if (settings.getBoolean(VoiceSettings.PREF_HINGLISH, false)) {
                HinglishReader.warmup();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Text warm-up failed", t);
        }
    }

    /** Dispatches a task to the shared background worker pool. */
    public static void runAsync(Runnable task) {
        // Unbounded on purpose: tasks include voice optimizing (seconds) and network
        // checks, and a voice reload or download receiver must not queue behind them.
        BACKGROUND_EXECUTOR.execute(task);
    }
}

