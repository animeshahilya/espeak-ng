/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.ui.SettingsFragment;

import com.animeshahilya.espeakng.ui.SettingsBuilder;

import com.animeshahilya.espeakng.ui.SettingsDialogs;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.util.TolerantPreferences;
import com.animeshahilya.espeakng.Voice;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.ByteArrayOutputStream;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The "Natural voices" settings page: which voice speaks each language,
 * downloading voices from the Piper catalog, and managing downloaded ones.
 *
 * <p>Everything is a plain list or dialog built from Material components, so
 * TalkBack reads each voice as one row ("Priyamvada, India, Standard, 63 MB,
 * downloaded") and each choice as a standard single-choice list.
 */
public final class PiperSettings {
    private static final String TAG = "PiperSettings";
    public static final String KEY_SCREEN = "sub_natural_voices";
    private static final String KEY_LANGUAGES = "category_piper_languages";
    private static final String KEY_SCREEN_READER_CATEGORY = "category_piper_screen_reader";
    private static final String KEY_DOWNLOAD = "action_piper_download";
    private static final String KEY_MANAGE = "action_piper_manage";
    private static final String KEY_ENGINES = "piper_engines";
    private static final String KEY_IMPORT = "action_piper_import";
    private static final long PROGRESS_POLL_MS = 1500;
    private static final Handler POLL_HANDLER = new Handler(Looper.getMainLooper());
    /** The visible screen's progress poll; null while the screen is paused. */
    private static volatile Runnable sPoll;

    /** The settings are on screen: they say themselves which voice became ready. */
    public static boolean isShowing() {
        return sPoll != null;
    }
    /**
     * Download progress by voice key, read by the poll off the main thread:
     * a DownloadManager query is a binder call that reads the provider's
     * database (29-53 ms on a Pixel 8, every 1.5 s during a download).
     */
    private static final Map<String, PiperDownloads.Progress> PROGRESS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void readProgress(Context context) {
        final Context storage = storage(context);
        final List<String> keys = PiperDownloads.pendingKeys(storage);
        PROGRESS.keySet().retainAll(keys);
        for (String key : keys) {
            final PiperDownloads.Progress p = PiperDownloads.progress(context.getApplicationContext(), storage, key);
            if (p != null) {
                PROGRESS.put(key, p);
            } else {
                PROGRESS.remove(key);
            }
        }
    }

    /** A download just started from a page: tick its progress (the poll stops when idle). */
    private static void startPolling() {
        if (sPoll != null) {
            POLL_HANDLER.post(sPoll);
        }
    }

    private PiperSettings() {
    }

    /** Shows or hides everything that only matters while natural voices are on. */
    private static void applyNaturalVisibility(PreferenceScreen screen, boolean on) {
        for (String key : new String[] {KEY_LANGUAGES, KEY_DOWNLOAD, KEY_IMPORT, KEY_ENGINES,
                PiperCatalog.PREF_SHORT_LISTS, PiperCatalog.PREF_SHOW_PERSONAL,
                KEY_SCREEN_READER_CATEGORY}) {
            final Preference p = screen.findPreference(key);
            if (p != null) {
                p.setVisible(on);
            }
        }
    }

    /** Wires the page. Called from SettingsBuilder.buildPreferences (not on Wear). */
    public static void configure(final Context context, final PreferenceScreen screen,
                                 final PreferenceFragmentCompat fragment, final SharedPreferences prefs) {
        final Preference download = screen.findPreference(KEY_DOWNLOAD);
        final Preference manage = screen.findPreference(KEY_MANAGE);
        if (download == null || manage == null) {
            return;
        }
        if (fragment instanceof SettingsFragment) {
            final SettingsFragment f = (SettingsFragment) fragment;
            download.setOnPreferenceClickListener(p -> {
                openDownloads(f, prefs);
                return true;
            });
            manage.setOnPreferenceClickListener(p -> {
                openManage(f, prefs);
                return true;
            });
        }
        final com.animeshahilya.espeakng.ui.preference.SwitchSetPreference engines =
                screen.findPreference(KEY_ENGINES);
        if (engines != null) {
            final String[] keys = new String[PiperCatalog.ENGINES.length];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = PiperCatalog.PREF_ENGINE + PiperCatalog.ENGINES[i];
            }
            engines.setDefaultOn(keys);
        }
        final Preference importVoice = screen.findPreference(KEY_IMPORT);
        if (importVoice != null) {
            importVoice.setOnPreferenceClickListener(p -> {
                com.animeshahilya.espeakng.ui.SettingsBuilder.pickVoiceFiles(context,
                        com.animeshahilya.espeakng.TtsSettingsActivity.REQUEST_CODE_IMPORT_NATURAL_VOICE);
                return true;
            });
        }
        // The main page's row says when natural voices are off, so someone
        // who wants pure eSpeak can see it is without opening the page.
        final Preference row = screen.findPreference(KEY_SCREEN);
        final Preference enabled = screen.findPreference(PiperVoiceStore.PREF_ENABLED);
        if (row != null && enabled != null) {
            showEnabled(context, row, PiperVoiceStore.isEnabled(prefs));
            enabled.setOnPreferenceChangeListener((p, value) -> {
                showEnabled(context, row, Boolean.TRUE.equals(value));
                return true;
            });
        }
        // Rows that only matter while natural voices are on are hidden while
        // off (the showWhile rule): disabled rows are still TalkBack stops
        // that read "disabled" and do nothing. Downloaded voices stays, so
        // space can be freed while off.
        applyNaturalVisibility(screen, PiperVoiceStore.isEnabled(prefs));
        if (enabled != null) {
            final Preference.OnPreferenceChangeListener existing = enabled.getOnPreferenceChangeListener();
            enabled.setOnPreferenceChangeListener((p, value) -> {
                final boolean on = Boolean.TRUE.equals(value);
                applyNaturalVisibility(screen, on);
                if (existing != null) {
                    existing.onPreferenceChange(p, value);
                }
                if (fragment instanceof com.animeshahilya.espeakng.ui.SettingsFragment
                        && fragment.isAdded()) {
                    ((com.animeshahilya.espeakng.ui.SettingsFragment) fragment).announce(
                            context.getString(on ? R.string.setting_piper_enabled_summary_on
                                    : R.string.setting_piper_enabled_summary_off));
                }
                return true;
            });
        }
        refresh(context, screen, prefs);
        if (row instanceof PreferenceScreen) {
            // Back from a voice page: a voice may have been given a language there.
            PAGES.put((PreferenceScreen) row, new Runnable[] {() -> refresh(context, screen, prefs), null});
        }

        // Live while the screen is visible: voices finishing their download
        // appear (and are announced) without leaving the page, and download
        // progress ticks along in the Download row's summary.
        final Handler handler = POLL_HANDLER;
        final Runnable poll = new Runnable() {
            @Override
            public void run() {
                handler.removeCallbacks(this);
                final Runnable self = this;
                EspeakApp.runAsync(() -> {
                    readProgress(context);
                    handler.post(() -> {
                        if (sPoll != self) {
                            return; // paused meanwhile
                        }
                        final boolean running = updateProgress(context, screen);
                        tick(fragment);
                        if (running) {
                            handler.postDelayed(self, PROGRESS_POLL_MS);
                        }
                    });
                });
            }
        };
        final BroadcastReceiver changed = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                // An external change (install/download/delete finished):
                // drop the cached voice list here, where the event is known.
                // Plain refresh() (open/resume/back) keeps the cache - every
                // install and delete path already invalidates on its own.
                PiperVoiceStore.invalidate();
                refresh(context, screen, prefs, () -> {
                    if (fragment != null && fragment.isAdded()) {
                        final PreferenceScreen shown = fragment.getPreferenceScreen(); // the page showing
                        final Preference row = !PAGES.containsKey(shown) || !(fragment instanceof SettingsFragment)
                                ? null : ((SettingsFragment) fragment).rowInFocus();
                        onShown(shown);
                        if (row != null) {
                            refocusIfShown((SettingsFragment) fragment, shown,
                                    KEY_PROGRESS.equals(row.getKey()) ? "piper_row_test" : row.getKey());
                        }
                    }
                });
                final String key = intent.getStringExtra(PiperDownloads.EXTRA_KEY);
                final PiperVoiceStore.Installed voice = key == null ? null
                        : PiperVoiceStore.find(storage(context), key);
                if (voice != null && fragment instanceof SettingsFragment
                        && fragment.isAdded()) {
                    final String lang = intent.getStringExtra(PiperDownloads.EXTRA_ASSIGNED_LANGUAGE);
                    ((SettingsFragment) fragment).announce(lang != null
                            ? context.getString(R.string.piper_voice_ready_assigned,
                                    voice.config.displayName(), languageName(voice.config.languageFamily))
                            : context.getString(R.string.piper_voice_ready, voice.config.displayName()));
                }
            }
        };
        if (fragment == null) {
            return;
        }
        fragment.getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override
            public void onResume(@NonNull LifecycleOwner owner) {
                ContextCompat.registerReceiver(context, changed,
                        new IntentFilter(PiperDownloads.ACTION_VOICES_CHANGED),
                        ContextCompat.RECEIVER_NOT_EXPORTED);
                // A completion broadcast can be missed if the process died
                // mid-download; finish those installs now.
                EspeakApp.runAsync(() -> {
                    PiperDownloads.reconcile(context.getApplicationContext(), storage(context));
                    handler.post(() -> refresh(context, screen, prefs));
                });
                sPoll = poll;
                handler.post(poll);
            }

            @Override
            public void onPause(@NonNull LifecycleOwner owner) {
                handler.removeCallbacks(poll);
                sPoll = null;
                stopSample();
                try {
                    context.unregisterReceiver(changed);
                } catch (IllegalArgumentException ignored) {
                    // Not registered.
                }
            }

            @Override
            public void onDestroy(@NonNull LifecycleOwner owner) {
                // PAGES values hold their own screen (and this fragment), so the
                // weak keys never clear: drop this fragment's pages or every
                // recreation (rotation, theme) leaks the activity.
                PAGES.keySet().removeIf(s -> s.getPreferenceManager() == fragment.getPreferenceManager());
            }
        });
    }

    /** A toast from any thread (downloads, deletes and installs finish off the main thread). */
    public static void toast(Context app, CharSequence text) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }

    private static Context storage(Context context) {
        return EspeakApp.requireStorageContext(context.getApplicationContext());
    }

    /** Rebuilds the per-language rows and the Downloaded-voices summary. */
    static void refresh(Context context, PreferenceScreen screen, SharedPreferences prefs) {
        refresh(context, screen, prefs, null);
    }

    /**
     * Disk scan (folder rescan, a config parse per voice, storage totals)
     * off the main thread - StrictMode fires for it on the UI thread - with
     * the row rebuild back on it. {@code after} runs on the main thread once
     * the rows are rebuilt, preserving the old synchronous ordering for
     * callers that refresh-then-act. Overlapping refreshes are idempotent
     * (every apply starts with removeAll), so last writer wins consistently.
     */
    static void refresh(Context context, PreferenceScreen screen, SharedPreferences prefs,
                        Runnable after) {
        final Context app = context.getApplicationContext();
        EspeakApp.runAsync(() -> {
            // No invalidate() here: refresh runs on every open/resume/back,
            // and invalidating would re-list every voice folder each time.
            // Install/delete/download paths invalidate themselves, and the
            // voices-changed broadcast above invalidates before refreshing.
            final List<PiperVoiceStore.Installed> installed =
                    installedByName(app);
            final long bytes = PiperVoiceStore.diskBytes(storage(app));
            new Handler(Looper.getMainLooper()).post(() -> {
                applyRefresh(context, screen, prefs, installed, bytes);
                if (after != null) {
                    after.run();
                }
            });
        });
    }

    private static void applyRefresh(Context context, PreferenceScreen screen, SharedPreferences prefs,
                                     List<PiperVoiceStore.Installed> installed, long bytes) {
        final PreferenceCategory languages = screen.findPreference(KEY_LANGUAGES);
        if (languages == null) {
            return;
        }

        // Group by language, in the order of the voices' own language names.
        final Map<String, List<PiperVoiceStore.Installed>> byLanguage =
                groupBy(installed, PiperVoiceStore.Installed::languageKey);

        languages.removeAll();
        if (byLanguage.isEmpty()) {
            final Preference empty = new Preference(context);
            empty.setKey("piper_languages_empty");
            empty.setSummary(R.string.piper_languages_empty);
            empty.setSelectable(false);
            empty.setIconSpaceReserved(false);
            languages.addPreference(empty);
        }
        for (Map.Entry<String, List<PiperVoiceStore.Installed>> e : byLanguage.entrySet()) {
            final String lang = e.getKey();
            final List<PiperVoiceStore.Installed> voices = e.getValue();
            final CharSequence[] entries = new CharSequence[voices.size() + 1];
            final CharSequence[] values = new CharSequence[voices.size() + 1];
            entries[0] = context.getString(R.string.piper_language_espeak);
            values[0] = "";
            for (int i = 0; i < voices.size(); i++) {
                final PiperVoiceStore.Installed v = voices.get(i);
                entries[i + 1] = voiceLabel(context, v.config);
                values[i + 1] = v.key;
            }
            final ListPreference row = new ListPreference(context);
            row.setKey(PiperVoiceStore.PREF_VOICE_PREFIX + lang);
            row.setTitle(languageName(voices.get(0).config.languageFamily));
            row.setDialogTitle(row.getTitle());
            row.setEntries(entries);
            row.setEntryValues(values);
            row.setDefaultValue("");
            row.setIconSpaceReserved(false);
            row.setSummaryProvider(p -> {
                final ListPreference list = (ListPreference) p;
                final CharSequence entry = list.getEntry();
                if (entry == null || "".equals(list.getValue())) {
                    return context.getString(R.string.piper_language_summary_espeak);
                }
                if (PiperCrashGuard.isSuspended(prefs, list.getValue())) {
                    final PiperVoiceStore.Installed v =
                            PiperVoiceStore.find(storage(context), list.getValue());
                    return context.getString(R.string.piper_voice_suspended,
                            v != null ? v.config.displayName() : entry);
                }
                return entry;
            });
            row.setOnPreferenceChangeListener((p, value) -> {
                // Once stored: the phone's own language may have come from or gone to eSpeak.
                new Handler(Looper.getMainLooper()).post(() -> applyNaturalOnly(context, screen, prefs));
                final PiperVoiceStore.Installed chosen =
                        PiperVoiceStore.find(storage(context), String.valueOf(value));
                if (chosen != null) {
                    // Chosen again after a suspension: the user wants to retry it.
                    if (PiperCrashGuard.isSuspended(prefs, chosen.key)) {
                        PiperCrashGuard.clear(prefs, chosen.key);
                        // Re-choosing the same voice leaves the value, and so
                        // the summary, unchanged: rebuild so it stops saying so.
                        new Handler(Looper.getMainLooper()).post(() -> refresh(context, screen, prefs));
                    }
                    // Load now, so the very next utterance already uses it.
                    PiperEngine.get().preload(chosen.key, chosen.model(), chosen.config);
                }
                return true;
            });
            languages.addPreference(row);
            // A stored key for a deleted voice would show no selection.
            final String assigned = PiperVoiceStore.assignedKey(prefs, lang);
            if (assigned != null && PiperVoiceStore.find(storage(context), assigned) == null) {
                row.setValue("");
            }
        }

        // Still empty when the page was built, so hidden as an empty category while advanced options are off.
        languages.setVisible(PiperVoiceStore.isEnabled(prefs));
        applyNaturalOnly(context, screen, prefs);
        final Preference manage = screen.findPreference(KEY_MANAGE);
        if (manage != null) {
            manage.setSummary(installed.isEmpty()
                    ? context.getString(R.string.piper_manage_summary_none)
                    : context.getResources().getQuantityString(R.plurals.piper_manage_summary,
                            installed.size(), installed.size(), Formatter.formatShortFileSize(context, bytes)));
        }
        updateProgress(context, screen);
    }

    /**
     * "Natural voices only" is locked, and off, while eSpeak reads the
     * phone's own language; its summary says which. On, eSpeak's single
     * letters row has nothing left to do.
     */
    private static void applyNaturalOnly(Context context, PreferenceScreen screen, SharedPreferences prefs) {
        final androidx.preference.TwoStatePreference only = screen.findPreference(PiperVoiceStore.PREF_NATURAL_ONLY);
        final Preference letters = screen.findPreference(PiperVoiceStore.PREF_ESPEAK_FOR_CHARACTERS);
        if (only == null || letters == null) {
            return;
        }
        final boolean allowed = PiperVoiceStore.hasDefaultNatural(storage(context),
                com.animeshahilya.espeakng.util.TolerantPreferences.of(prefs));
        only.setEnabled(allowed);
        only.setSummary(allowed ? context.getString(R.string.setting_piper_natural_only_summary)
                : context.getString(R.string.setting_piper_natural_only_locked,
                        languageName(Locale.getDefault().getLanguage())));
        if (!allowed && PiperVoiceStore.isEnabled(prefs) && only.isChecked()) {
            only.setChecked(false);
        }
        letters.setVisible(!only.isChecked());
        only.setOnPreferenceChangeListener((p, value) -> {
            letters.setVisible(!Boolean.TRUE.equals(value));
            return true;
        });
    }

    /** @return true while any download is running (keep polling). */
    private static boolean updateProgress(Context context, PreferenceScreen screen) {
        final Preference download = screen.findPreference(KEY_DOWNLOAD);
        if (download == null) {
            return false;
        }
        for (String key : PiperDownloads.pendingKeys(storage(context))) {
            final PiperDownloads.Progress p = PROGRESS.get(key);
            if (p != null && p.status != DownloadManager.STATUS_SUCCESSFUL
                    && p.status != DownloadManager.STATUS_FAILED) {
                download.setSummary(context.getString(R.string.piper_downloading_summary,
                        PiperCatalog.nameFromKey(key), p.percent()));
                return true;
            }
        }
        download.setSummary(R.string.setting_piper_download_summary);
        return false;
    }

    private static void showEnabled(Context context, Preference row, boolean enabled) {
        row.setSummary(enabled ? R.string.screen_natural_voices_summary
                : R.string.screen_natural_voices_off);
    }

    /** "Hindi" in the phone's language, from Piper's "hi". */
    public static String languageName(String family) {
        if (family == null) {
            return "";
        }
        final Locale locale = Locale.forLanguageTag(family);
        final String name = locale.getDisplayLanguage();
        if (name == null || name.isEmpty() || name.equals(family)) {
            final String known = PiperVoiceConfig.englishName(family);
            return known != null ? known : family;
        }
        return name;
    }

    /**
     * Language codes as a list shows them: the phone's own language first, the rest by name. A
     * Collator, as plain character order puts "Árabe" and "Éwé" after Z.
     */
    static Comparator<String> languageOrder() {
        final String own = PiperVoiceStore.languageKey(Locale.getDefault());
        return Comparator.comparing((String code) -> !PiperVoiceStore.languageKey(code).equals(own))
                .thenComparing(PiperSettings::languageName, Collator.getInstance());
    }

    /** The downloaded voices, by language and then by name. */
    private static List<PiperVoiceStore.Installed> installedByName(Context context) {
        final List<PiperVoiceStore.Installed> out = new ArrayList<>(PiperVoiceStore.list(storage(context)));
        out.sort(Comparator.comparing((PiperVoiceStore.Installed v) -> v.config.languageFamily, languageOrder())
                .thenComparing(v -> voiceLabel(context, v.config), Collator.getInstance()));
        return out;
    }

    /** "Enhanced", "Light" or "Imported"; null for the ordinary quality nearly every voice has. */
    private static String qualityLabel(Context context, String quality) {
        final int label = PiperCatalog.isEnhanced(quality) ? R.string.piper_quality_enhanced
                : VoiceImport.QUALITY.equals(quality) ? R.string.piper_quality_imported
                : PiperCatalog.isLight(quality) ? R.string.piper_quality_light : 0;
        return label == 0 ? null : context.getString(label);
    }

    /** The parts that say something, with commas between: rows leave out what every voice shares. */
    private static String joined(String... parts) {
        final StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part != null && !part.isEmpty()) {
                out.append(out.length() > 0 ? ", " : "").append(part);
            }
        }
        return out.toString();
    }

    /**
     * "Recommended, 17 MB" or "Enhanced, 110 MB, may pause on this phone".
     * Whether this phone suits the voice: Enhanced by PiperDevice, SYSPIN/Rasa
     * by whether the CPU is a flagship's. Every voice is listed; a slow one is
     * only marked. One voice per language is recommended ({@link #recommendedKey}).
     */
    private static String catalogLabel(Context context, PiperCatalog.CatalogVoice v, long bytes) {
        final boolean enhancedSlow = PiperCatalog.isEnhanced(v.quality) && enhancedSlow(context, v);
        final boolean recommended = !enhancedSlow && v.key.equals(recommendedKey(context, v.family));
        return joined(recommended ? context.getString(R.string.piper_quality_recommended) : null,
                qualityLabel(context, v.quality),
                PiperCatalog.isForLongReading(v) ? context.getString(R.string.piper_quality_long_reading) : null,
                Formatter.formatShortFileSize(context, bytes),
                enhancedSlow || (!recommended && mayBeSlow(context, v))
                        ? context.getString(R.string.piper_quality_may_pause) : null);
    }

    private static boolean enhancedSlow(Context context, PiperCatalog.CatalogVoice v) {
        return PiperDevice.enhancedFit(PiperDevice.tier(context), PiperDevice.performanceClass(),
                v.modelSize) == PiperDevice.Fit.SLOW;
    }

    /** Judged by the phone's class, until a voice on the same model has been timed here. */
    private static boolean mayBeSlow(Context context, PiperCatalog.CatalogVoice v) {
        final double measured = PiperCatalog.isForLongReading(v)
                ? PiperVoiceStore.measuredSpeed(storage(context), v.modelMd5) : 0;
        if (measured > 0) {
            return measured < PiperEngine.KEEPS_UP;
        }
        final boolean fastCpu = PiperDevice.performanceClass() >= android.os.Build.VERSION_CODES.TIRAMISU;
        return PiperCatalog.mayBeSlow(v, fastCpu);
    }

    /** The kept list, read once: the recommendation is asked for every row. */
    private static Map<String, java.util.Set<String>> sKept;

    /**
     * Whether the lists offer a voice: its engine is on (Voice engines), or it
     * is on the phone already - turning an engine off only tidies the lists.
     */
    private static boolean isOffered(Context context, PiperCatalog.CatalogVoice v) {
        if (PiperVoiceStore.find(storage(context), v.key) != null
                || PiperDownloads.pendingKeys(storage(context)).contains(v.key)) {
            return true;
        }
        return (!v.personal || isPersonalOn()) && isEngineOn(v);
    }

    private static boolean isPersonalOn() {
        return com.animeshahilya.espeakng.util.TolerantPreferences.of(
                com.animeshahilya.espeakng.TtsSettingsActivity.getPrefs())
                .getBoolean(PiperCatalog.PREF_SHOW_PERSONAL, false);
    }

    private static boolean isEngineOn(PiperCatalog.CatalogVoice v) {
        return isOn(PiperCatalog.PREF_ENGINE + PiperCatalog.engine(v));
    }

    private static boolean isOn(String key) {
        return com.animeshahilya.espeakng.util.TolerantPreferences.of(
                com.animeshahilya.espeakng.TtsSettingsActivity.getPrefs()).getBoolean(key, true);
    }

    private static boolean slowHere(Context context, PiperCatalog.CatalogVoice v) {
        return (PiperCatalog.isEnhanced(v.quality) && enhancedSlow(context, v)) || mayBeSlow(context, v);
    }

    /**
     * The voice its language recommends on this phone: the best graded one
     * that does not fall behind speech here (PiperCatalog.recommended).
     */
    private static String recommendedKey(Context context, String family) {
        if (sCatalog == null || family == null) {
            return null;
        }
        if (sKept == null) {
            sKept = PiperCatalog.keptVoices(storage(context));
        }
        final List<PiperCatalog.CatalogVoice> voices = new ArrayList<>();
        for (PiperCatalog.CatalogVoice v : sCatalog) {
            if (family.equals(v.family) && !v.personal && isEngineOn(v)) {
                voices.add(v);
            }
        }
        return PiperCatalog.recommended(voices, sKept.get(family), v -> slowHere(context, v));
    }

    /** "Priyamvada", "Zürich, Switzerland" or "Amy, Enhanced" for an installed voice. */
    private static String voiceLabel(Context context, PiperVoiceConfig config) {
        final String code = config.languageCode;
        final int us = code == null ? -1 : code.indexOf('_');
        final String region = us < 0 ? null : code.substring(us + 1);
        final String country = tellsMore(config.languageFamily, region) ? countryName(region) : null;
        return joined(config.displayName(), country, qualityLabel(context, config.quality));
    }

    /** Whether the country adds to the language's name: not "Japan" for Japanese, but "Switzerland" for German. */
    private static boolean tellsMore(String family, String region) {
        return region != null && ("en".equals(family) || !region.equals(android.icu.util.ULocale
                .addLikelySubtags(new android.icu.util.ULocale(String.valueOf(family))).getCountry()));
    }

    // ---- Pages: Download -> language -> voice; Downloaded voices -> voice ----
    //
    // Pages on the settings screen's own stack, not chained dialogs: each opens
    // one level below the last, so Back returns exactly one step (a dialog
    // chain closed itself on every tap, and Back or Cancel then dropped the
    // user several levels up). Dialogs remain only to confirm or pick a value.

    private static final String KEY_HIDDEN_VOICES = "piper_row_hidden_voices";
    private static final String KEY_MORE_VOICES = "piper_row_more_voices";
    private static final String KEY_PROGRESS = "piper_page_progress";
    private static final String KEY_DOWNLOAD_ROW = "piper_row_download";

    /** Last download milestone announced per voice (25/50/75%), so progress ticks announce once each. */
    private static final Map<String, Integer> MILESTONES = new HashMap<>();

    /** Announces a download crossing 25/50/75%; the percent text itself updates silently in place. */
    private static void announceMilestone(SettingsFragment f, Context context, String key) {
        final PiperDownloads.Progress p = PROGRESS.get(key);
        if (p == null || f == null || !f.isAdded()) {
            return;
        }
        final int pct = p.percent();
        final int milestone = pct / 25 * 25;
        synchronized (MILESTONES) {
            final int last = MILESTONES.getOrDefault(key, 0);
            if (milestone <= last || milestone >= 100) {
                return;
            }
            MILESTONES.put(key, milestone);
        }
        f.announce(context.getString(R.string.piper_download_percent, milestone));
    }

    /** {build, tick} per page: rebuilt when shown again, ticked while downloading. */
    private static final Map<PreferenceScreen, Runnable[]> PAGES = new WeakHashMap<>();
    /** The catalog the Download page loaded; null until then. */
    private static List<PiperCatalog.CatalogVoice> sCatalog;
    /** The recorded sample playing, so leaving or a second sample stops it. */
    private static MediaPlayer sSample;

    /** A page shown again (Back from the page below it): rebuild what changed. */
    public static void onShown(PreferenceScreen screen) {
        final Runnable[] page = PAGES.get(screen);
        if (page != null) {
            page[0].run();
        }
    }

    /** Rebuilds a page and lands focus back on {@code key}'s row (or the first row). */
    private static void rebuildAndRefocus(SettingsFragment f, PreferenceScreen s, String key) {
        onShown(s);
        refocusIfShown(f, s, key);
    }

    /**
     * A rebuilt page has new rows, so the one TalkBack was on is gone: land on
     * {@code key}'s (or the first), unless the user has left the page.
     */
    private static void refocusIfShown(SettingsFragment f, PreferenceScreen s, String key) {
        if (f != null && f.isAdded() && f.getPreferenceScreen() == s) {
            f.refocusKey(key);
        }
    }

    /** Progress on the page showing, in place (rebuilding would move TalkBack focus). */
    private static void tick(PreferenceFragmentCompat fragment) {
        final Runnable[] page = fragment != null ? PAGES.get(fragment.getPreferenceScreen()) : null;
        if (page != null && page[1] != null) {
            page[1].run();
        }
    }

    private static PreferenceScreen newPage(SettingsFragment f, CharSequence title,
                                            java.util.function.Consumer<PreferenceScreen> build,
                                            java.util.function.Consumer<PreferenceScreen> tick) {
        final PreferenceScreen screen = f.getPreferenceManager().createPreferenceScreen(f.requireContext());
        screen.setTitle(title);
        PAGES.put(screen, new Runnable[] {() -> {
            if (f.isAdded()) {
                build.accept(screen);
            }
        }, tick == null ? null : () -> tick.accept(screen)});
        return screen;
    }

    private static void open(SettingsFragment f, PreferenceScreen screen, String openerKey) {
        stopSample();
        onShown(screen);
        f.pushScreen(screen, openerKey);
    }

    /** Groups by {@code keyOf}, in first-seen key order. */
    private static <T> Map<String, List<T>> groupBy(List<T> items,
                                                     java.util.function.Function<T, String> keyOf) {
        final Map<String, List<T>> grouped = new LinkedHashMap<>();
        for (T item : items) {
            grouped.computeIfAbsent(keyOf.apply(item), k -> new ArrayList<>()).add(item);
        }
        return grouped;
    }

    /** A plain row; null {@code click} makes it text only. */
    private static Preference row(Context context, String key, CharSequence title, CharSequence summary,
                                  Runnable click) {
        final Preference p = new Preference(context);
        p.setKey(key);
        p.setPersistent(false);
        p.setTitle(title);
        p.setSummary(summary);
        p.setIconSpaceReserved(false);
        p.setSingleLineTitle(false);
        if (click == null) {
            p.setSelectable(false);
        } else {
            p.setOnPreferenceClickListener(x -> {
                click.run();
                return true;
            });
        }
        return p;
    }

    private static void openDownloads(final SettingsFragment f,
                                      final SharedPreferences prefs) {
        final Context context = f.requireContext();
        final PreferenceScreen screen = newPage(f, context.getString(R.string.setting_piper_download),
                s -> {
                    if (sCatalog == null) {
                        loadCatalog(f, s, prefs, false);
                    } else {
                        buildLanguages(f, s, prefs);
                    }
                }, null);
        open(f, screen, KEY_DOWNLOAD);
    }

    /** Loads the catalog into the Download page: a loading row, then the languages. */
    private static void loadCatalog(final SettingsFragment f,
                                    final PreferenceScreen screen, final SharedPreferences prefs,
                                    final boolean refresh) {
        final Context context = f.requireContext();
        screen.removeAll();
        screen.addPreference(row(context, null, context.getString(R.string.piper_loading_catalog), null, null));
        EspeakApp.runAsync(() -> {
            List<PiperCatalog.CatalogVoice> catalog = null;
            try {
                catalog = PiperCatalog.loadCatalog(storage(context), refresh);
            } catch (Exception e) {
                Log.w(TAG, "Catalog load failed", e);
            }
            final List<PiperCatalog.CatalogVoice> result = catalog;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (!f.isAdded()) {
                    return;
                }
                if (result == null || result.isEmpty()) {
                    screen.removeAll();
                    screen.addPreference(row(context, null, context.getString(R.string.piper_catalog_failed),
                            context.getString(R.string.piper_tap_to_retry),
                            () -> loadCatalog(f, screen, prefs, true)));
                    refocusIfShown(f, screen, null);
                    return;
                }
                sCatalog = result;
                buildLanguages(f, screen, prefs);
                refocusIfShown(f, screen, null);
            });
        });
    }

    private static void buildLanguages(final SettingsFragment f,
                                       final PreferenceScreen screen, final SharedPreferences prefs) {
        final Context context = f.requireContext();
        final Context storage = storage(context);
        final Map<String, List<PiperCatalog.CatalogVoice>> byLanguage =
                groupBy(sCatalog, PiperCatalog.CatalogVoice::languageKey);
        final List<String> keys = new ArrayList<>(byLanguage.keySet());
        keys.sort(Comparator.comparing(key -> byLanguage.get(key).get(0).family, languageOrder()));
        screen.removeAll();
        for (String key : keys) {
            final List<PiperCatalog.CatalogVoice> voices = byLanguage.get(key);
            final PiperCatalog.CatalogVoice first = voices.get(0);
            final String name = languageName(first.family);
            final String title = name.equalsIgnoreCase(first.nameNative) ? name
                    : context.getString(R.string.piper_language_row, name, first.nameNative);
            int have = 0;
            int offered = 0;
            for (PiperCatalog.CatalogVoice v : voices) {
                if (isOffered(context, v)) {
                    offered++;
                }
                if (PiperVoiceStore.find(storage, v.key) != null) {
                    have++;
                }
            }
            // Every language stays listed: one whose engines are all off says so.
            String summary = offered == 0 ? context.getString(R.string.piper_engine_all_off)
                    : context.getResources().getQuantityString(R.plurals.piper_voice_count, offered, offered);
            if (have > 0) {
                summary = context.getString(R.string.piper_language_have, summary, have);
            }
            screen.addPreference(row(context, "piper_lang_" + key, title, summary,
                    () -> openLanguage(f, prefs, voices, "piper_lang_" + key)));
        }
        screen.addPreference(row(context, null, context.getString(R.string.piper_refresh),
                context.getString(R.string.piper_refresh_summary), () -> loadCatalog(f, screen, prefs, true)));
    }

    private static void openLanguage(final SettingsFragment f,
                                     final SharedPreferences prefs,
                                     final List<PiperCatalog.CatalogVoice> voices,
                                     final String openerKey) {
        final Context context = f.requireContext();
        final boolean[] showAll = {false};
        final boolean[] showMore = {false};
        final String home = Locale.getDefault().getCountry();
        open(f, newPage(f, context.getString(R.string.piper_choose_voice, languageName(voices.get(0).family)),
                s -> {
                    s.removeAll();
                    final List<PiperCatalog.CatalogVoice> visiblePool = new ArrayList<>(voices);
                    if (!isPersonalOn()) {
                        visiblePool.removeIf(v -> v.personal
                                && PiperVoiceStore.find(storage(context), v.key) == null
                                && !PiperDownloads.pendingKeys(storage(context)).contains(v.key));
                    }
                    final List<PiperCatalog.CatalogVoice> shown = new ArrayList<>(visiblePool);
                    if (!showAll[0]) {
                        shown.removeIf(v -> !isOffered(context, v));
                    }
                    final List<String> downloading = PiperDownloads.pendingKeys(storage(context));
                    final List<PiperCatalog.CatalogVoice> best = !isOn(PiperCatalog.PREF_SHORT_LISTS) ? shown
                            : PiperCatalog.shortList(shown, home, v -> slowHere(context, v), v -> downloading.contains(v.key));
                    final List<PiperCatalog.CatalogVoice> rest = new ArrayList<>(shown);
                    if (best.size() < shown.size()) {
                        // The best few stay on top, as they were before "Show more".
                        for (PiperCatalog.CatalogVoice v : best) {
                            s.addPreference(row(context, v.key, v.displayName(),
                                    voiceSummary(context, v, true), () -> openVoice(f, prefs, v)));
                        }
                        rest.removeAll(best);
                        if (!showMore[0]) {
                            s.addPreference(row(context, KEY_MORE_VOICES, context.getResources().getQuantityString(
                                    R.plurals.piper_engine_hidden, rest.size(), rest.size()), null, () -> {
                                showMore[0] = true;
                                onShown(s);
                                // The first voice that was not there before: the row after the best few.
                                final Preference next = s.getPreference(best.size());
                                refocusIfShown(f, s, next instanceof PreferenceCategory
                                        ? ((PreferenceCategory) next).getPreference(0).getKey() : next.getKey());
                            }));
                            return;
                        }
                    }
                    // Keep personal/non-commercial voices neatly separated at the bottom.
                    final List<PiperCatalog.CatalogVoice> regular = new ArrayList<>();
                    final List<PiperCatalog.CatalogVoice> personal = new ArrayList<>();
                    for (PiperCatalog.CatalogVoice v : rest) {
                        (v.personal ? personal : regular).add(v);
                    }
                    // Grouped by country under headings, the phone's country
                    // first: English alone has over 80 voices.
                    final Map<String, List<PiperCatalog.CatalogVoice>> byRegion =
                            groupBy(regular, v -> v.region != null ? v.region : "");
                    final List<String> regions = new ArrayList<>(byRegion.keySet());
                    regions.sort(Comparator.comparing((String r) -> !r.equals(home))
                            .thenComparing(r -> regionName(context, byRegion.get(r).get(0)), Collator.getInstance()));
                    final boolean grouped = regions.size() > 1 || !personal.isEmpty();
                    for (String region : regions) {
                        final List<PiperCatalog.CatalogVoice> list = byRegion.get(region);
                        androidx.preference.PreferenceGroup group = s;
                        if (grouped) {
                            final PreferenceCategory heading =
                                    new com.animeshahilya.espeakng.ui.preference.AccessiblePreferenceCategory(context);
                            heading.setTitle(regionName(context, list.get(0)));
                            heading.setIconSpaceReserved(false);
                            s.addPreference(heading);
                            group = heading;
                        }
                        for (PiperCatalog.CatalogVoice v : list) {
                            group.addPreference(row(context, v.key, v.displayName(),
                                    voiceSummary(context, v, !grouped), () -> openVoice(f, prefs, v)));
                        }
                    }
                    if (!personal.isEmpty()) {
                        final PreferenceCategory heading =
                                new com.animeshahilya.espeakng.ui.preference.AccessiblePreferenceCategory(context);
                        heading.setTitle(context.getString(R.string.piper_personal_heading));
                        heading.setIconSpaceReserved(false);
                        s.addPreference(heading);
                        for (PiperCatalog.CatalogVoice v : personal) {
                            heading.addPreference(row(context, v.key, v.displayName(),
                                    voiceSummary(context, v, true), () -> openVoice(f, prefs, v)));
                        }
                    }
                    final int hidden = visiblePool.size() - shown.size();
                    if (hidden > 0) {
                        s.addPreference(row(context, KEY_HIDDEN_VOICES, context.getResources().getQuantityString(
                                R.plurals.piper_engine_hidden, hidden, hidden),
                                context.getString(R.string.piper_engine_hidden_summary), () -> {
                            showAll[0] = true;
                            String first = null;
                            for (PiperCatalog.CatalogVoice v : visiblePool) {
                                if (first == null && !shown.contains(v)) {
                                    first = v.key;
                                }
                            }
                            rebuildAndRefocus(f, s, first);
                        }));
                    }
                },
                s -> {
                    for (PiperCatalog.CatalogVoice v : voices) {
                        final Preference p = s.findPreference(v.key);
                        if (p != null) {
                            p.setSummary(voiceSummary(context, v, p.getParent() == s));
                        }
                    }
                }), openerKey);
    }

    /** "India" in the phone's language, from the voice's region code; "Characters" for those of no country. */
    private static String regionName(Context context, PiperCatalog.CatalogVoice v) {
        if (v.region.isEmpty()) { // story characters, or Standard Arabic, which is no one country's
            return "en".equals(v.family) ? context.getString(R.string.piper_characters) : null;
        }
        final String name = countryName(v.region);
        return name == null || name.equals(v.region) ? v.country : name;
    }

    /**
     * "India" from "IN"; null for an empty or malformed code. Region codes come
     * from the remote catalog and imported configs, and Locale.Builder throws on
     * a bad one - which took the whole page down with it.
     */
    static String countryName(String region) {
        if (region == null || region.isEmpty()) {
            return null;
        }
        try {
            final String name = new Locale.Builder().setRegion(region).build().getDisplayCountry();
            return name.isEmpty() ? null : name;
        } catch (java.util.IllformedLocaleException e) {
            return null;
        }
    }

    /** "110 MB" or "110 MB, shared with 9 other voices" for a downloaded voice. */
    private static String sizeText(Context context, PiperVoiceStore.Installed v) {
        final String size = Formatter.formatShortFileSize(context, v.sizeBytes());
        final int others = PiperVoiceStore.sharedWith(storage(context), v);
        return others == 0 ? size
                : context.getResources().getQuantityString(R.plurals.piper_size_shared, others, size, others);
    }

    private static Map<String, Long> sSharedFiles;
    private static long sSharedFilesAt;

    /**
     * What downloading {@code v} would take now ({@link PiperCatalog.CatalogVoice#downloadBytes}):
     * the shared store is listed once for a whole list of rows, not per row.
     */
    private static long downloadBytes(Context context, PiperCatalog.CatalogVoice v) {
        final long now = android.os.SystemClock.elapsedRealtime();
        if (sSharedFiles == null || now - sSharedFilesAt > 2000) {
            sSharedFiles = SharedModels.sharedFiles(storage(context));
            sSharedFilesAt = now;
        }
        return v.downloadBytes(sSharedFiles);
    }

    /** "Recommended, 63 MB, 2 speakers, downloaded" for a catalog voice; no country under its heading. */
    private static String voiceSummary(Context context, PiperCatalog.CatalogVoice v, boolean country) {
        final Context storage = storage(context);
        final PiperVoiceStore.Installed installed = PiperVoiceStore.find(storage, v.key);
        String s = joined(v.description, v.personal ? context.getString(R.string.piper_personal_tag) : null,
                country && tellsMore(v.family, v.region) ? regionName(context, v) : null,
                catalogLabel(context, v, installed != null ? installed.sizeBytes() : downloadBytes(context, v)));
        if (v.numSpeakers > 1) {
            s += ", " + context.getResources().getQuantityString(
                    R.plurals.piper_speakers, v.numSpeakers, v.numSpeakers);
        }
        if (installed != null) {
            return context.getString(R.string.piper_catalog_voice_installed, s);
        }
        final String progress = progressText(context, v.key);
        return progress != null ? s + ", " + progress : s;
    }

    /** "Downloading, 45%" while this voice downloads, else null. */
    private static String progressText(Context context, String key) {
        if (!PiperDownloads.pendingKeys(storage(context)).contains(key)) {
            return null;
        }
        final PiperDownloads.Progress p = PROGRESS.get(key);
        return p == null || p.percent() <= 0 ? context.getString(R.string.piper_download_waiting)
                : context.getString(R.string.piper_download_percent, p.percent());
    }

    /** A catalog voice: about, sample, download (or its installed actions). */
    private static void openVoice(final SettingsFragment f,
                                  final SharedPreferences prefs, final PiperCatalog.CatalogVoice v) {
        final Context context = f.requireContext();
        final Context storage = storage(context);
        open(f, newPage(f, v.displayName(), s -> {
            s.removeAll();
            final PiperVoiceStore.Installed installed = PiperVoiceStore.find(storage, v.key);
            if (installed != null) {
                addInstalledRows(f, s, prefs, installed);
                return;
            }
            s.addPreference(row(context, null, joined(languageName(v.family),
                    tellsMore(v.family, v.region) ? regionName(context, v) : null), aboutText(context, v), null));
            addSampleRow(context, s, v);
            if (PiperDownloads.pendingKeys(storage).contains(v.key)) {
                s.addPreference(row(context, KEY_PROGRESS, progressText(context, v.key),
                        context.getString(R.string.piper_action_cancel_download), () -> EspeakApp.runAsync(() -> {
                            PiperDownloads.cancel(context.getApplicationContext(), storage, v.key);
                            new Handler(Looper.getMainLooper()).post(() -> {
                                rebuildAndRefocus(f, s, KEY_DOWNLOAD_ROW);
                                f.announce(context.getString(R.string.piper_download_cancelled));
                            });
                        })));
                return;
            }
            s.addPreference(row(context, KEY_DOWNLOAD_ROW, context.getString(R.string.piper_download_row,
                    Formatter.formatShortFileSize(context, downloadBytes(context, v))),
                    context.getString(R.string.piper_download_row_summary),
                    () -> startDownload(context, v, () -> rebuildAndRefocus(f, s, KEY_PROGRESS))));
        }, s -> {
            final Preference p = s.findPreference(KEY_PROGRESS);
            if (p == null) {
                return;
            }
            final String progress = progressText(context, v.key);
            if (progress != null) {
                p.setTitle(progress);
                announceMilestone(f, context, v.key);
            } else {
                MILESTONES.remove(v.key);
                rebuildAndRefocus(f, s, "piper_row_test"); // finished or failed: show what the voice is now
            }
        }), v.key);
    }

    /** From this size a voice's page advises Wi-Fi; many voices are only a few MB. */
    private static final long WIFI_BYTES = 20_000_000;

    /** Quality and size; who made a community voice and its license. */
    private static String aboutText(Context context, PiperCatalog.CatalogVoice v) {
        final long bytes = downloadBytes(context, v);
        String text = joined(v.description, catalogLabel(context, v, bytes));
        if (bytes >= WIFI_BYTES) {
            text += "\n" + context.getString(R.string.piper_voice_wifi);
        }
        if (v.numSpeakers > 1) {
            text += "\n" + context.getResources().getQuantityString(
                    R.plurals.piper_speakers_sentence, v.numSpeakers, v.numSpeakers);
        }
        if (v.source != null) {
            text += "\n" + context.getString(R.string.piper_voice_source, v.source,
                    v.license != null ? v.license : "?");
        }
        return text;
    }

    private static void addSampleRow(Context context, PreferenceScreen s, PiperCatalog.CatalogVoice v) {
        if (v.sampleUrl() != null) {
            s.addPreference(row(context, null, context.getString(R.string.piper_play_sample),
                    context.getString(R.string.piper_play_sample_summary),
                    () -> playSample(context, v)));
        }
    }

    private static void openManage(final SettingsFragment f,
                                   final SharedPreferences prefs) {
        final Context context = f.requireContext();
        open(f, newPage(f, context.getString(R.string.piper_manage_title), s -> {
            s.removeAll();
            final List<PiperVoiceStore.Installed> installed = installedByName(context);
            if (installed.isEmpty()) {
                s.addPreference(row(context, null, context.getString(R.string.piper_manage_empty),
                        context.getString(R.string.setting_piper_download),
                        () -> openDownloads(f, prefs)));
                return;
            }
            for (PiperVoiceStore.Installed v : installed) {
                s.addPreference(row(context, v.key, voiceLabel(context, v.config),
                        context.getString(R.string.piper_manage_row, languageName(v.config.languageFamily),
                                sizeText(context, v),
                                speaksText(context, prefs, v)),
                        () -> openInstalled(f, prefs, v.key)));
            }
            final List<PiperVoiceStore.Installed> unused = PiperVoiceStore.unused(installed, prefs);
            if (!unused.isEmpty()) {
                s.addPreference(row(context, "piper_row_delete_unused", context.getString(R.string.piper_delete_unused),
                        context.getResources().getQuantityString(R.plurals.piper_delete_unused_summary,
                                unused.size(), unused.size()), () -> confirmDeleteUnused(f, s, prefs)));
            }
        }, null), KEY_MANAGE);
    }

    /** Names the voices no language, preset or other setting uses, and deletes them after a yes. */
    private static void confirmDeleteUnused(final SettingsFragment f, final PreferenceScreen s,
                                            final SharedPreferences prefs) {
        final Context context = f.requireContext();
        final Context app = context.getApplicationContext();
        final List<PiperVoiceStore.Installed> unused =
                PiperVoiceStore.unused(installedByName(context), prefs);
        final StringBuilder names = new StringBuilder();
        for (PiperVoiceStore.Installed v : unused) {
            names.append('\n').append(joined(voiceLabel(context, v.config), languageName(v.config.languageFamily)));
        }
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.piper_delete_unused_title)
                .setMessage(context.getString(R.string.piper_delete_unused_message) + "\n" + names)
                .setPositiveButton(R.string.piper_action_delete, (d, w) -> EspeakApp.runAsync(() -> {
                    int deleted = 0;
                    for (PiperVoiceStore.Installed v : unused) {
                        // Asked again: Tasker or the tile may have chosen one while the question was open.
                        if (!PiperVoiceStore.unused(Collections.singletonList(v), prefs).isEmpty()
                                && PiperVoiceStore.delete(storage(app), prefs, v.key)) {
                            deleted++;
                        }
                    }
                    PiperDownloads.broadcastChanged(app, null, null);
                    final int n = deleted;
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (f.isAdded()) {
                            rebuildAndRefocus(f, s, null);
                            f.announce(context.getResources().getQuantityString(
                                    R.plurals.piper_deleted_unused, n, n));
                        }
                    });
                }))
                .setNegativeButton(android.R.string.cancel, null));
    }

    /** The page of a voice just imported, or Downloaded voices for several; Back returns to the import row. */
    public static void openImported(android.app.Activity activity, List<String> keys) {
        final androidx.fragment.app.Fragment current = activity instanceof androidx.fragment.app.FragmentActivity
                ? ((androidx.fragment.app.FragmentActivity) activity).getSupportFragmentManager()
                        .findFragmentById(android.R.id.content) : null;
        if (!(current instanceof SettingsFragment) || !current.isAdded()) {
            return;
        }
        final SettingsFragment f = (SettingsFragment) current;
        final SharedPreferences prefs = EspeakApp.prefs(storage(activity));
        if (keys.size() == 1) {
            openInstalled(f, prefs, keys.get(0), KEY_IMPORT);
        } else {
            openManage(f, prefs);
        }
    }

    private static void openInstalled(final SettingsFragment f, final SharedPreferences prefs, final String key) {
        openInstalled(f, prefs, key, key);
    }

    private static void openInstalled(final SettingsFragment f,
                                      final SharedPreferences prefs, final String key, final String openerKey) {
        final Context context = f.requireContext();
        final PiperVoiceStore.Installed voice = PiperVoiceStore.find(storage(context), key);
        if (voice == null) {
            return;
        }
        open(f, newPage(f, voice.config.displayName(), s -> {
            s.removeAll();
            final PiperVoiceStore.Installed now = PiperVoiceStore.find(storage(context), key);
            if (now != null) {
                addInstalledRows(f, s, prefs, now);
            }
        }, null), openerKey);
    }

    /** "Speaks Hindi" or "Not speaking any language" for an installed voice. */
    private static String speaksText(Context context, SharedPreferences prefs, PiperVoiceStore.Installed v) {
        return v.key.equals(PiperVoiceStore.assignedKey(prefs, v.languageKey()))
                ? context.getString(R.string.piper_speaks, languageName(v.config.languageFamily))
                : context.getString(R.string.piper_speaks_none);
    }

    /** Test, use, speed, speaker and delete for an installed voice. */
    private static void addInstalledRows(final SettingsFragment f,
                                         final PreferenceScreen s, final SharedPreferences prefs,
                                         final PiperVoiceStore.Installed voice) {
        final Context context = f.requireContext();
        final String language = languageName(voice.config.languageFamily);
        s.addPreference(row(context, null, voiceLabel(context, voice.config),
                context.getString(R.string.piper_manage_row, language,
                        sizeText(context, voice),
                        speaksText(context, prefs, voice)), null));
        // Keyed rows: after a picker dismisses and this page rebuilds, focus
        // returns to the row that opened it instead of the title.
        s.addPreference(row(context, "piper_row_test", context.getString(R.string.piper_action_test),
                context.getString(R.string.piper_action_test_summary), () -> testVoice(context, voice, true)));
        if (!voice.key.equals(PiperVoiceStore.assignedKey(prefs, voice.languageKey()))) {
            s.addPreference(row(context, "piper_row_use", context.getString(R.string.piper_use_for, language),
                    context.getString(R.string.piper_use_for_summary), () -> {
                        PiperVoiceStore.assign(prefs, voice.languageKey(), voice.key);
                        PiperEngine.get().preload(voice.key, voice.model(), voice.config);
                        f.announce(context.getString(R.string.piper_speaks, language));
                        rebuildAndRefocus(f, s, "piper_row_test");
                    }));
        }
        s.addPreference(row(context, "piper_row_speed", context.getString(R.string.setting_piper_speed),
                speedLabel(context, prefs, voice.key),
                () -> chooseSpeed(context, prefs, voice, () -> rebuildAndRefocus(f, s, "piper_row_speed"))));
        if (voice.config.numSpeakers > 1) {
            s.addPreference(row(context, "piper_row_speaker", context.getString(R.string.piper_speaker_title),
                    speakerLabel(context, voice.config, PiperVoiceStore.speakerId(prefs, voice.key)),
                    () -> chooseSpeaker(context, prefs, voice, () -> rebuildAndRefocus(f, s, "piper_row_speaker"))));
        }
        s.addPreference(row(context, "piper_row_delete", context.getString(R.string.piper_action_delete),
                null, () -> confirmDelete(f, prefs, voice)));
    }

    private static boolean isSamplePlaying() {
        try {
            return sSample != null && sSample.isPlaying();
        } catch (IllegalStateException e) {
            return false; // it just failed: its error listener has not run yet
        }
    }

    /** Streams the voice's recorded sample. Tapping again while playing stops playback. */
    private static void playSample(Context context, PiperCatalog.CatalogVoice v) {
        final boolean playing = isSamplePlaying();
        stopSample();
        final String url = v.sampleUrl();
        if (playing || url == null) {
            return;
        }
        // It streams, so there is a wait to explain.
        toast(context.getApplicationContext(), context.getString(R.string.piper_test_loading, v.displayName()));
        final MediaPlayer mp = new MediaPlayer();
        sSample = mp;
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(url);
            mp.setOnPreparedListener(MediaPlayer::start);
            mp.setOnCompletionListener(m -> stopSample());
            mp.setOnErrorListener((m, what, extra) -> {
                stopSample();
                Toast.makeText(context, R.string.piper_sample_failed, Toast.LENGTH_SHORT).show();
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Sample playback failed", e);
            stopSample();
            Toast.makeText(context, R.string.piper_sample_failed, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Ends the sample. Its player is released on another thread: release() waits for the
     * connection it streams over, and a slow one froze the screen (reported from a phone).
     */
    private static void stopSample() {
        final MediaPlayer mp = sSample;
        if (mp == null) {
            return;
        }
        sSample = null;
        // Nothing it still has to say may reach the next sample.
        mp.setOnPreparedListener(null);
        mp.setOnCompletionListener(null);
        mp.setOnErrorListener(null);
        EspeakApp.runAsync(mp::release);
    }

    /** @param then run on the main thread once the download is under way (or installed) */
    private static void startDownload(final Context context, final PiperCatalog.CatalogVoice v,
                                      final Runnable then) {
        final Context app = context.getApplicationContext();
        EspeakApp.runAsync(() -> {
            int message;
            boolean installed = false;
            try {
                installed = PiperDownloads.start(app, storage(context), v) < 0;
                message = 0;
            } catch (PiperDownloads.UnsupportedVoiceException e) {
                message = R.string.piper_download_unsupported;
            } catch (Exception e) {
                Log.w(TAG, "Download start failed", e);
                message = R.string.piper_download_start_failed;
            }
            if (message != 0) {
                // Nothing is downloading: drop the staging and any swap record.
                PiperDownloads.cancel(app, storage(context), v.key);
            }
            if (message == 0 && installed) {
                toast(app, app.getString(R.string.piper_download_installed, v.displayName()));
            } else {
                toast(app, message == 0
                        ? app.getString(R.string.piper_download_started, v.displayName())
                        : app.getString(message));
            }
            new Handler(Looper.getMainLooper()).post(() -> {
                startPolling();
                if (then != null) {
                    then.run();
                }
            });
        });
    }

    /**
     * "Speaker 3 (P239)", or the voice's default speaker when none was chosen.
     * Names that are only ids (Common Voice speakers are 128-digit hashes)
     * are left out: TalkBack would read every digit.
     */
    private static String speakerLabel(Context context, PiperVoiceConfig config, int id) {
        final int speaker = id >= 0 && id < config.numSpeakers ? id : config.defaultSpeakerId;
        final String name = speaker < config.speakerNames.length ? config.speakerNames[speaker] : null;
        return isReadableName(name, speaker)
                ? context.getString(R.string.piper_speaker_named, speaker + 1,
                        PiperVoiceConfig.titleCase(name))
                : context.getString(R.string.piper_speaker_number, speaker + 1);
    }

    static boolean isReadableName(String name, int id) {
        return name != null && !name.equals(String.valueOf(id)) && name.length() <= 32
                && !name.matches("[0-9a-fA-F]{12,}");
    }

    /**
     * Multi-speaker voices (VCTK, LibriTTS, Arctic...) hold up to hundreds of
     * voices in one download; this picks one, with a search field so finding
     * speaker 87 by ear is not a hundred-stop swipe. Choosing plays it at once.
     */
    private static void chooseSpeaker(final Context context, final SharedPreferences prefs,
                                      final PiperVoiceStore.Installed voice, final Runnable done) {
        final PiperVoiceConfig config = voice.config;
        final String[] labels = new String[config.numSpeakers];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = speakerLabel(context, config, i);
        }
        final int stored = PiperVoiceStore.speakerId(prefs, voice.key);
        final int[] chosen = {stored >= 0 && stored < labels.length ? stored : config.defaultSpeakerId};

        final android.widget.LinearLayout content = SettingsDialogs.column(context);
        final android.widget.EditText search = SettingsDialogs.labeledInput(context, content,
                context.getString(R.string.piper_speaker_search_hint), null, null,
                android.text.InputType.TYPE_CLASS_TEXT);
        final android.widget.ListView list = new android.widget.ListView(context);
        list.setChoiceMode(android.widget.ListView.CHOICE_MODE_SINGLE);
        list.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        list.setMinimumHeight((int) (120 * context.getResources().getDisplayMetrics().density));
        content.addView(list);
        final android.widget.TextView noMatch = new android.widget.TextView(context);
        noMatch.setText(R.string.piper_speaker_no_match);
        noMatch.setVisibility(android.view.View.GONE);
        content.addView(noMatch);

        final List<Integer> shown = new ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                context, android.R.layout.simple_list_item_single_choice);
        list.setAdapter(adapter);
        final Runnable refilter = () -> {
            final String q = search.getText() != null
                    ? search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT) : "";
            shown.clear();
            adapter.clear();
            for (int i = 0; i < labels.length; i++) {
                if (q.isEmpty() || labels[i].toLowerCase(java.util.Locale.ROOT).contains(q)) {
                    shown.add(i);
                    adapter.add(labels[i]);
                }
            }
            adapter.notifyDataSetChanged();
            final int pos = shown.indexOf(chosen[0]);
            if (pos >= 0) {
                list.setItemChecked(pos, true);
            }
            noMatch.setVisibility(shown.isEmpty() ? android.view.View.VISIBLE : android.view.View.GONE);
            list.setVisibility(shown.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                refilter.run();
            }

            @Override public void afterTextChanged(android.text.Editable s) {
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shown.size()) {
                return;
            }
            chosen[0] = shown.get(position);
            prefs.edit().putString(PiperVoiceStore.PREF_SPEAKER_PREFIX + voice.key,
                    String.valueOf(chosen[0])).apply();
            testVoice(context, voice, false);
        });
        refilter.run();

        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.piper_choose_speaker, config.displayName()))
                .setView(content)
                // Choices apply on tap and play at once: the button closes, it does not confirm.
                .setPositiveButton(R.string.dialog_close, null)
                .setOnDismissListener(d -> done.run())
                .create());
    }

    private static String speedLabel(Context context, SharedPreferences prefs, String key) {
        final String own = prefs.getString(PiperVoiceStore.PREF_VOICE_SPEED_PREFIX + key, "");
        if (own.isEmpty()) {
            return context.getString(R.string.piper_speed_shared);
        }
        final String[] values = context.getResources().getStringArray(R.array.piper_speed_values);
        final String[] entries = context.getResources().getStringArray(R.array.piper_speed_entries);
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(own)) {
                return entries[i];
            }
        }
        return own + "%";
    }

    /** This voice's own speed over the shared natural-voice speed; choosing plays it. */
    private static void chooseSpeed(final Context context, final SharedPreferences prefs,
                                    final PiperVoiceStore.Installed voice, final Runnable done) {
        final String[] values = context.getResources().getStringArray(R.array.piper_speed_values);
        final String[] entries = context.getResources().getStringArray(R.array.piper_speed_entries);
        final CharSequence[] rows = new CharSequence[values.length + 1];
        rows[0] = context.getString(R.string.piper_speed_shared);
        System.arraycopy(entries, 0, rows, 1, entries.length);
        final String pref = PiperVoiceStore.PREF_VOICE_SPEED_PREFIX + voice.key;
        final int current = Arrays.asList(values).indexOf(prefs.getString(pref, "")) + 1;
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.piper_choose_speed, voice.config.displayName()))
                .setSingleChoiceItems(rows, current, (d, which) -> {
                    if (which == 0) {
                        prefs.edit().remove(pref).apply();
                    } else {
                        prefs.edit().putString(pref, values[which - 1]).apply();
                    }
                    testVoice(context, voice, false);
                })
                // Choices apply on tap and play at once: the button closes, it does not confirm.
                .setPositiveButton(R.string.dialog_close, null)
                .setOnDismissListener(d -> done.run())
                );
    }

    /** Deletes after a confirm, then goes back one page: this voice's page is gone. */
    private static void confirmDelete(final SettingsFragment f,
                                      final SharedPreferences prefs, final PiperVoiceStore.Installed voice) {
        final Context context = f.requireContext();
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.piper_delete_title)
                .setMessage(context.getString(R.string.piper_delete_confirm, voice.config.displayName()))
                .setPositiveButton(R.string.piper_action_delete, (d, w) -> EspeakApp.runAsync(() -> {
                    PiperVoiceStore.delete(storage(context), prefs, voice.key);
                    PiperDownloads.broadcastChanged(context.getApplicationContext(), null, null);
                    final String msg = context.getString(R.string.piper_deleted, voice.config.displayName());
                    toast(context.getApplicationContext(), msg);
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (f.isAdded()) {
                            f.popToParent();
                        }
                    });
                }))
                .setNegativeButton(android.R.string.cancel, null)
                );
    }

    /**
     * Speaks the sample sentence with this voice directly (loaded here if
     * needed), whether or not it is the voice chosen for its language - so a
     * voice can be heard before it is picked.
     *
     * @param toggle true for the Test row: tapping again while playing only
     *               stops. The speaker and speed pickers pass false, so a new
     *               choice replaces the sample instead of silencing it.
     */
    private static void testVoice(final Context context, final PiperVoiceStore.Installed voice,
                                  final boolean toggle) {
        final Context app = context.getApplicationContext();
        synchronized (PiperSettings.class) {
            if (sTestTrack != null && sTestTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                stopPlayback();
                if (toggle) {
                    return;
                }
            }
        }
        if (PiperEngine.get().getLoaded(voice.key) == null) {
            Toast.makeText(app, app.getString(R.string.piper_test_loading, voice.config.displayName()),
                    Toast.LENGTH_SHORT).show();
        }
        EspeakApp.runAsync(() -> {
            try {
                final PiperModel model = PiperEngine.get().loadNow(voice.key, voice.model(), voice.config);
                final SpeechSynthesis espeak = new SpeechSynthesis(storage(context), null);
                final SharedPreferences prefs = TolerantPreferences.of(
                        EspeakApp.prefs(storage(context)));
                espeak.Options.setValue(
                        (prefs.getBoolean(com.animeshahilya.espeakng.ui.VoiceSettings.PREF_SMOOTH_HARMONICS, false) ? 1 : 0)
                        | (prefs.getBoolean(com.animeshahilya.espeakng.ui.VoiceSettings.PREF_BETTER_PRONUNCIATION, false) ? 2 : 0));
                final String text = SpeechSynthesis.getSampleText(app,
                        new Locale.Builder().setLanguage(voice.config.languageFamily).build());
                final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
                // As it will speak: this voice's speaker and speed, the style.
                final PiperEngine.Params params = new PiperEngine.Params();
                params.speakerId = PiperVoiceStore.speakerId(prefs, voice.key);
                params.speed = PiperVoiceStore.speedFactor(prefs, voice.key);
                final float[] style = PiperVoiceStore.styleScales(prefs);
                params.noiseScale = style[0];
                params.noiseW = style[1];
                params.tone = VoiceTone.of(app, prefs, voice.config, params.speakerId);
                PiperEngine.get().synthesize(model, text, espeak::phonemizeForPiper,
                        SpeechSynthesis::sonicStream, params,
                        new PiperEngine.Output() {
                            @Override
                            public void word(int position, int length, int frame) {
                            }

                            @Override
                            public boolean audio(byte[] data) {
                                pcm.write(data, 0, data.length);
                                return true;
                            }
                        });
                play(pcm.toByteArray(), model.config.sampleRate);
            } catch (Throwable t) {
                Log.w(TAG, "Voice test failed", t);
                toast(app, app.getString(R.string.piper_test_failed, voice.config.displayName()));
            } finally {
                // Testing works with natural voices off; it must not leave a
                // model (100+ MB) in memory that nothing will speak with.
                if (!PiperVoiceStore.isEnabled(EspeakApp.prefs(
                        storage(context)))) {
                    PiperEngine.get().unload(voice.key);
                }
            }
        });
    }

    /**
     * The voice test playing now. Held: an AudioTrack nothing references can
     * be collected mid-sample and cut off (its finalizer releases it), and a
     * second test must stop the first instead of talking over it.
     */
    private static AudioTrack sTestTrack;

    /**
     * Stops any currently playing sample track and releases audio resources.
     */
    public static synchronized void stopPlayback() {
        if (sTestTrack != null) {
            try {
                if (sTestTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    sTestTrack.stop();
                }
                sTestTrack.release();
            } catch (Exception ignored) {
                // Already released.
            }
            sTestTrack = null;
        }
    }

    private static synchronized void play(byte[] pcm, int sampleRate) {
        if (pcm == null || pcm.length == 0 || sampleRate <= 0) {
            return;
        }
        stopPlayback();
        try {
            final AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length)
                    .build();
            // A static track reports STATE_NO_STATIC_DATA until its write:
            // only a track that never initialized is unusable.
            if (track.getState() == AudioTrack.STATE_UNINITIALIZED) {
                track.release();
                return;
            }
            track.write(pcm, 0, pcm.length);
            track.setNotificationMarkerPosition(pcm.length / 2);
            track.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener() {
                @Override
                public void onMarkerReached(AudioTrack t) {
                    synchronized (PiperSettings.class) {
                        try {
                            t.release();
                        } catch (Exception ignored) {
                            // Already released.
                        }
                        if (sTestTrack == t) {
                            sTestTrack = null;
                        }
                    }
                }

                @Override
                public void onPeriodicNotification(AudioTrack t) {
                }
            }, new Handler(Looper.getMainLooper()));
            sTestTrack = track;
            track.play();
        } catch (Exception e) {
            Log.w("PiperSettings", "Sample playback failed", e);
        }
    }
}



