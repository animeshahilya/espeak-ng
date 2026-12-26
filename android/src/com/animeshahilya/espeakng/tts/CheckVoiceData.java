/*
 * Copyright (C) 2022 Beka Gozalishvili
 * Copyright (C) 2012-2013 Reece H. Dunn
 * Copyright (C) 2009 The Android Open Source Project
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

/*
 * This Activity is used by Android to get the list of languages to display
 * to the user when selecting the text-to-speech language. This is by locale,
 * not voice name.
 */

package com.animeshahilya.espeakng.tts;
import com.animeshahilya.espeakng.BuildConfig;
import com.animeshahilya.espeakng.R;

import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.util.FileUtils;
import com.animeshahilya.espeakng.ui.LanguageSettings;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.TtsService;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.animeshahilya.espeakng.Voice;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.tts.TextToSpeech.Engine;
import android.util.Log;

import com.animeshahilya.espeakng.SpeechSynthesis.SynthReadyCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class CheckVoiceData extends Activity {
    private static final String TAG = "eSpeakTTS";

    /** Resources required for eSpeak to run correctly. */
    private static final String[] BASE_RESOURCES = {
        "version",
        "intonations",
        "phondata",
        "phonindex",
        "phontab",
        // No *_dict: compiled dictionaries are read from the APK's
        // espeak-dicts/ assets (SpeechSynthesis.nativeCreate), not extracted.
    };

    public static File getDataPath(Context context) {
        Context storage = EspeakApp.requireStorageContext(context);
        if (storage == null) {
            storage = context;
        }
        return new File(storage.getDir("voices", MODE_PRIVATE), "espeak-ng-data");
    }

    /**
     * Memo of the last {@link #hasBaseResources} scan: six {@code File.exists()}
     * stats that findVoice() can hit up to 4x per synthesis request (and
     * getDefaultVoiceFor up to 4 findVoice calls). The data tree only changes
     * inside {@link #extractVoiceData}, which clears this before rmdir().
     * Nullable Boolean: null = not yet computed this process.
     */
    private static volatile Boolean sHasBaseResources = null;

    public static boolean hasBaseResources(Context context) {
        final Boolean cached = sHasBaseResources;
        if (cached != null) {
            return cached;
        }
        // Compute-and-store under EXTRACT_LOCK: an unlocked scan racing a
        // re-extraction could memoize stats from the half-deleted tree.
        synchronized (EXTRACT_LOCK) {
            if (sHasBaseResources != null) {
                return sHasBaseResources;
            }
            final File dataPath = getDataPath(context);
            for (String resource : BASE_RESOURCES) {
                final File resourceFile = new File(dataPath, resource);
                if (!resourceFile.exists()) {
                    // Expected on first run before extraction; info, not an error.
                    Log.i(TAG, "Missing base resource: " + resourceFile.getPath());
                    sHasBaseResources = false;
                    return false;
                }
            }
            sHasBaseResources = true;
            return true;
        }
    }

    /**
     * Memo of {@link #canUpgradeResources}: it opens the raw version resource
     * and reads the installed version file on every call, and every
     * {@code new SpeechSynthesis} (service create, settings open, previews)
     * pays it. The installed tree only changes inside extractVoiceData,
     * which clears this beside {@link #sHasBaseResources}. A failed read is
     * not memoized, so a transient failure retries next time.
     */
    private static volatile Boolean sCanUpgradeResources = null;

    public static boolean canUpgradeResources(Context context) {
        final Boolean cached = sCanUpgradeResources;
        if (cached != null) {
            return cached;
        }
        // As hasBaseResources: compute-and-store under EXTRACT_LOCK so a
        // mid-extraction reader cannot memoize against a torn tree.
        synchronized (EXTRACT_LOCK) {
            if (sCanUpgradeResources != null) {
                return sCanUpgradeResources;
            }
            try (java.io.InputStream stream = context.getResources().openRawResource(R.raw.espeakdata_version)) {
                final String version = FileUtils.read(stream);
                final String installedVersion = FileUtils.read(new File(getDataPath(context), "version"));
                final boolean upgrade = !version.trim().equals(installedVersion.trim());
                sCanUpgradeResources = upgrade;
                return upgrade;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /**
     * Extracts or refreshes voice data when missing or stale. Unifies the
     * check-then-extract sequence every entry point used to repeat.
     *
     * @return true when usable voice data is present afterwards.
     */
    public static boolean ensureVoiceData(Context context) {
        if (!hasBaseResources(context) || canUpgradeResources(context)) {
            return extractVoiceData(context);
        }
        return true;
    }

    /**
     * Guards extraction against concurrent callers. TtsService.onCreate(),
     * TtsSettingsActivity.onCreate() and DownloadVoiceData's executor can
     * each independently decide extraction is needed and call this around
     * the same time (e.g. the TTS framework binds the service while the
     * user has the reinstall screen open); without a lock they would race
     * rmdir() against each other's writes into the same directory.
     *
     * Readers of the tree take it too (SpeechSynthesis.getAvailableVoices()):
     * a voice listing taken mid-rmdir returned 8 of 137 voices. Never call
     * into the engine while holding it: the engine's lock comes first (the
     * order is in getAvailableVoices()).
     */
    public static final Object EXTRACT_LOCK = new Object();

    public static boolean extractVoiceData(Context context) {
        // The engine's lock first: clearVoiceCache() needs it, and taking it
        // only there could deadlock with a voice listing on another thread.
        return SpeechSynthesis.whileEngineIdle(() -> extractLocked(context));
    }

    private static boolean extractLocked(Context context) {
        synchronized (EXTRACT_LOCK) {
            // A concurrent caller may have already extracted a fresh, valid
            // tree while this thread was waiting on the lock - skip the
            // redundant rmdir()+re-extract (and the UI hiccup it causes)
            // rather than doing the same ~1s of work twice.
            if (hasBaseResources(context) && !canUpgradeResources(context)) {
                return true;
            }

            final File dataPath = getDataPath(context);
            // Invalidate the hasBaseResources() memo before the tree
            // disappears, so concurrent readers don't trust stale stats.
            sHasBaseResources = null;
            sCanUpgradeResources = null;
            SpeechSynthesis.clearVoiceCache();
            FileUtils.deleteRecursively(dataPath);

            try (java.io.InputStream dataStream = context.getResources().openRawResource(R.raw.espeakdata)) {
                FileUtils.extractZip(dataStream, dataPath.getParentFile());

                final String version;
                try (java.io.InputStream versionStream = context.getResources().openRawResource(R.raw.espeakdata_version)) {
                    version = FileUtils.read(versionStream);
                }
                FileUtils.write(new File(getDataPath(context), "version"), version);
                // The tree was deleted above: put the user's imported variants back.
                ImportedVariants.restore(context, getDataPath(context));

                // A crash or full disk mid-extract used to leave a half-written
                // data dir behind: only report success when the base resources
                // (now including the freshly stamped version) actually landed,
                // so the next launch retries instead of serving broken voices.
                // Note the version must be written *before* this check - it is
                // itself one of the base resources. Re-scan rather than trust
                // the memo: a reader may have cached "missing" mid-extraction.
                sHasBaseResources = null;
                sCanUpgradeResources = null;
                if (!hasBaseResources(context)) {
                    Log.e(TAG, "Voice data extraction incomplete, will retry");
                    return false;
                }
                SpeechSynthesis.clearVoiceCache();
                return true;
            } catch (Exception e) {
                Log.e(TAG, "Failed to extract voice data", e);
                return false;
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Context storageContext = EspeakApp.requireStorageContext(this);
        final SharedPreferences prefs = EspeakApp.prefs(storageContext);
        ArrayList<String> availableLanguages = new ArrayList<String>();
        ArrayList<String> unavailableLanguages = new ArrayList<String>();

        // Not under EXTRACT_LOCK: each step takes the locks it needs, and
        // getAvailableVoices() waits out an extraction. Holding it here while
        // that takes the engine's lock froze the app when Android asked for
        // the languages while prewarm() listed the voices (Galaxy S25 Ultra,
        // right after an update).
        final boolean haveBaseResources = hasBaseResources(storageContext);
        if (!haveBaseResources || canUpgradeResources(storageContext)) {
            if (!haveBaseResources) {
                unavailableLanguages.add(Locale.ENGLISH.toString());
            }
            returnResults(Engine.CHECK_VOICE_DATA_FAIL, availableLanguages, unavailableLanguages);
            return;
        }

        final SpeechSynthesis engine = new SpeechSynthesis(storageContext, mSynthReadyCallback);
        final List<Voice> all = engine.getAvailableVoices();
        final List<Voice> voices = new ArrayList<>(LanguageSettings.filterVoices(all, prefs));
        // The system's language list comes from here, not onGetVoices().
        voices.addAll(PiperVoiceStore.naturalOnlyVoices(prefs, all));
        if (BuildConfig.DEBUG) {
            Set<String> selected = LanguageSettings.getSelectedLanguages(prefs);
            Log.i(TAG, "CheckVoiceData: selected=" + (selected == null ? "ALL" : selected.size()) + ", exposing=" + voices.size());
        }

        for (Voice voice : voices) {
            availableLanguages.add(voice.toString());
        }

        returnResults(Engine.CHECK_VOICE_DATA_PASS, availableLanguages, unavailableLanguages);
    }

    private void returnResults(int result, ArrayList<String> availableLanguages, ArrayList<String> unavailableLanguages) {
        final Intent returnData = new Intent();
        returnData.putStringArrayListExtra(Engine.EXTRA_AVAILABLE_VOICES, availableLanguages);
        returnData.putStringArrayListExtra(Engine.EXTRA_UNAVAILABLE_VOICES, unavailableLanguages);
        setResult(result, returnData);
        finish();
    }

    private final SynthReadyCallback mSynthReadyCallback = new SynthReadyCallback() {
        @Override
        public void onSynthDataReady(byte[] audioData) {
            // Do nothing.
        }

        @Override
        public void onSynthDataComplete() {
            // Do nothing.
        }

        @Override
        public void onSynthWordBoundary(int textPosition, int textLength, int markerInFrames) {
            // Do nothing.
        }
    };
}
