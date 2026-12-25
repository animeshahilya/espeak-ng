/*
 * Copyright (C) 2012-2015 Reece H. Dunn
 * Copyright (C) 2011 Google Inc.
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
 * This file implements the Java API to eSpeak using the JNI bindings.
 *
 * Minimum Android Version: 8.0 (Oreo)
 * Minimum API Version:     26
 */

package com.animeshahilya.espeakng;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.text.AsciiUtils;
import com.animeshahilya.espeakng.tts.CheckVoiceData;
import com.animeshahilya.espeakng.tts.DownloadVoiceData;
import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperPhonemes;
import com.animeshahilya.espeakng.text.ScriptLanguages;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.Set;

public class SpeechSynthesis {
    private static final String TAG = SpeechSynthesis.class.getSimpleName();

    // Obscure/redundant variants, alternate-script transliteration modes (not a distinct spoken
    // accent - the same category as English's own Shavian-alphabet entry below), and internal
    // test-only voices, filtered from the UI to show genuinely distinct, real languages only.
    // Both original-case and lowercased forms are listed since the native voice name's case isn't
    // guaranteed consistent with the lang file's own filename casing.
    public static final Set<String> REDUNDANT_VOICE_NAMES = new HashSet<String>(Arrays.asList(
            "en-029", "en-GB-x-gbclan", "en-GB-x-gbcwmd", "en-GB-x-rp", "en-Shaw", "en-US-nyc",
            "en-gb-x-gbclan", "en-gb-x-gbcwmd", "en-gb-x-rp", "en-shaw", "en-us-nyc",
            "fa-Latn", "fa-latn", "cmn-Latn-pinyin", "cmn-latn-pinyin",
            "yue-Latn-jyutping", "yue-latn-jyutping", "xex"
    ));

    // Cached voice list to avoid repeated native calls and Locale construction.
    // Immutable snapshot; callers get a defensive copy so nobody can mutate it.
    private static volatile List<Voice> sCachedVoices = null;

    // Last voice selection applied to the native engine (static: the native
    // engine is process-global, so any SpeechSynthesis instance's setVoice()
    // affects what the next instance would see). espeak_SetVoiceByName
    // re-reads the voice file and re-loads its entire dictionary from disk on
    // every call, and TtsService requests the same voice up to 3x per
    // synthesis request (once up front, once after chunk prep, once per
    // chunk) - skip the native round-trip when nothing changed. Guarded by
    // sSynthLock; invalidated by clearVoiceCache() (data extraction, engine
    // re-init, terminate).
    private static volatile String sLastVoiceKey = null;

    // Per-script languages last applied to the native engine
    // (setScriptLanguages); same memo idea as sLastVoiceKey. Guarded by
    // sSynthLock.
    private static Map<String, String> sScriptLanguages = Collections.emptyMap();

    // Process-wide lock protecting native synthesis calls. The underlying C engine
    // maintains process-global state and is not re-entrant. stop() intentionally does
    // not acquire this lock so it can immediately signal native abort without waiting.
    private static final Object sSynthLock = new Object();

    public static final int GENDER_UNSPECIFIED = 0;
    public static final int GENDER_MALE = 1;
    public static final int GENDER_FEMALE = 2;

    public static final int AGE_ANY = 0;
    public static final int AGE_YOUNG = 12;
    public static final int AGE_OLD = 60;

    public static final int CHANNEL_COUNT_MONO = 1;

    static {
        System.loadLibrary("ttsespeak");
        com.animeshahilya.espeakng.util.ProblemReporter.watchNative(); // before the engine can crash

        nativeClassInit();
    }

    private final Context mContext;
    private final SynthReadyCallback mCallback;
    private final String mDatapath;

    private boolean mInitialized = false;
    private int mVoiceCount = 0;
    private static volatile int sSampleRate = 0;
    private int mSampleRate = 0;

    public SpeechSynthesis(Context context, SynthReadyCallback callback) {
        CheckVoiceData.ensureVoiceData(context);
        // First, ensure the data directory exists, otherwise init will crash.
        final File dataPath = CheckVoiceData.getDataPath(context);

        if (!dataPath.exists()) {
            Log.e(TAG, "Missing voice data");
            dataPath.mkdirs();
        }

        mContext = context;
        mCallback = callback;
        mDatapath = dataPath.getParentFile().getPath();

        attemptInit();
    }

    public int getSampleRate() {
        return mSampleRate;
    }

    public int getChannelCount() {
        return CHANNEL_COUNT_MONO;
    }

    // Legacy Locale constructors are used deliberately here: engine voice names
    // carry legacy/non-BCP47 codes that Locale.forLanguageTag would canonicalize
    // ("in" -> "id") and Locale.Builder rejects outright - either would silently
    // change voice matching.
    @SuppressWarnings("deprecation")
    private Locale getLocaleFromLanguageName(String name) {
        if (mLocaleFixes.containsKey(name)) {
            return mLocaleFixes.get(name);
        }
        // Manual split: String.split compiles a regex on every call, and this
        // runs once per voice (~120x) on each engine init.
        final int first = name.indexOf('-');
        if (first < 0) {
            return new Locale(name); // language
        }
        final int second = name.indexOf('-', first + 1);
        if (second < 0) {
            return new Locale(name.substring(0, first), name.substring(first + 1)); // language-country
        }
        final int third = name.indexOf('-', second + 1);
        if (third < 0) {
            return new Locale(name.substring(0, first), name.substring(first + 1, second),
                    name.substring(second + 1)); // language-country-variant
        }
        // language-country-x-privateuse: skip the "x", keep the private-use tag.
        // Anything longer (a fifth dash part) is rejected, matching the old
        // split("-") switch which only accepted up to 4 parts.
        final int fourth = name.indexOf('-', third + 1);
        if (fourth >= 0 && name.indexOf('-', fourth + 1) < 0) {
            return new Locale(name.substring(0, first), name.substring(first + 1, second),
                    name.substring(fourth + 1));
        }
        return null;
    }

    /** Case-insensitive redundant-voice check (native name casing is inconsistent). */
    private static boolean isRedundantVoice(String name) {
        if (name == null) {
            return true;
        }
        if (REDUNDANT_VOICE_NAMES.contains(name)) {
            return true;
        }
        return REDUNDANT_VOICE_NAMES.contains(AsciiUtils.toAsciiLowerCase(name));
    }

    /** The voice list if it has been read already, else empty (never blocks on the engine). */
    public static List<Voice> cachedVoices() {
        final List<Voice> cached = sCachedVoices;
        return cached != null ? cached : Collections.<Voice>emptyList();
    }

    public List<Voice> getAvailableVoices() {
        // Return a copy of the cached voices if available.
        List<Voice> cached = sCachedVoices;
        if (cached != null) {
            return new ArrayList<Voice>(cached);
        }

        // Lock order everywhere: sSynthLock, then EXTRACT_LOCK, then the
        // class. (reload() already takes sSynthLock -> class; the extraction
        // lock waits out a data re-extraction (listing mid-rmdir returns a
        // partial set of voices); CheckVoiceData.onCreate holds it while it
        // creates an engine (class lock). Taken the other way round here,
        // startup's prewarm() and that check deadlocked right after an app
        // update (Pixel 8, 2.13 release build: TtsService ANR). sSynthLock
        // outermost also serialises espeak_ListVoices (which frees and
        // rebuilds the native voice list) against synthesis/voice-setting
        // on other threads - the startup race that could free entries a
        // concurrent setVoice was reading.
        synchronized (sSynthLock) {
        synchronized (CheckVoiceData.EXTRACT_LOCK) {
        synchronized (SpeechSynthesis.class) {
            cached = sCachedVoices;
            if (cached != null) {
                return new ArrayList<Voice>(cached);
            }

            final String[] results = nativeGetAvailableVoices();
            final List<Voice> voices = new ArrayList<Voice>();
            if (results != null) {
                mVoiceCount = results.length / 4;
                for (int i = 0; i + 3 < results.length; i += 4) {
                    final String name = results[i];
                    final String identifier = results[i + 1];
                    if (name == null || identifier == null || results[i + 2] == null
                            || results[i + 3] == null) {
                        continue;
                    }
                    final int gender;
                    final int age;
                    try {
                        gender = Integer.parseInt(results[i + 2]);
                        age = Integer.parseInt(results[i + 3]);
                    } catch (NumberFormatException e) {
                        Log.d(TAG, "getAvailableResources: skipping " + name + " => bad number");
                        continue;
                    }

                    if (isRedundantVoice(name)) {
                        continue;
                    }

                    try {
                        final Locale locale;
                        if (identifier.equals("asia/fa-en-us")) {
                            throw new IllegalArgumentException("Voice '" + identifier + "' is a duplicate voice.");
                        } else {
                            locale = getLocaleFromLanguageName(name);
                            if (locale == null) {
                                throw new IllegalArgumentException("Locale not supported.");
                            }
                        }

                        String language = locale.getISO3Language();
                        if (language.equals("")) {
                            throw new IllegalArgumentException("Language '" + locale.getLanguage() + "' not supported.");
                        }

                        String country  = locale.getISO3Country();
                        if (country.equals("") && !locale.getCountry().equals("")) {
                            throw new IllegalArgumentException("Country '" + locale.getCountry() + "' not supported.");
                        }

                        final Voice voice = new Voice(name, identifier, gender, age, locale);
                        voices.add(voice);
                    } catch (MissingResourceException | IllegalArgumentException e) {
                        Log.d(TAG, "getAvailableResources: skipping " + name + " => " + e.getMessage());
                    } catch (Exception e) {
                        Log.w(TAG, "getAvailableResources: unexpected error loading " + name + ": " + e.getMessage());
                    }
                }
            }

            // Cache the filtered voice list as an immutable snapshot - but
            // never an empty one: empty means the voice data isn't extracted
            // yet, and caching it would stick until the next engine reload.
            if (!voices.isEmpty()) {
                sCachedVoices = Collections.unmodifiableList(voices);
            }
            return new ArrayList<Voice>(voices);
        }
        }
        }
    }

    /**
     * Process start: sets up the native engine and lists the voices on the
     * calling background thread, so the speech service's onCreate finds both
     * done (Pixel 8: ~15 ms off every cold start, on its main thread). Both
     * are process-wide; a service that gets there first waits on the same
     * locks instead of doing them twice.
     */
    public static void prewarm(Context storageContext) {
        try {
            new SpeechSynthesis(storageContext, null).getAvailableVoices();
        } catch (Throwable t) {
            Log.w(TAG, "Engine warm-up failed", t);
        }
    }

    /** Clear cached voice list (call when voice data changes, e.g., after extraction). */
    public static void clearVoiceCache() {
        sCachedVoices = null;
        synchronized (sSynthLock) {
            // Voice data or the native engine was reset, so the previous
            // setVoice() no longer describes native state - next setVoice()
            // must re-apply even if it matches the old selection. The script
            // languages memo goes too: its native state died with the engine,
            // and a surviving memo would skip re-applying them for good.
            sLastVoiceKey = null;
            sScriptLanguages = Collections.emptyMap();
        }
    }

    public void setVoice(Voice voice, VoiceVariant variant) {
        if (voice == null) {
            return;
        }
        // NOTE: espeak_SetVoiceByProperties does not support specifying the
        // voice variant (e.g. klatt), but espeak_SetVoiceByName does.
        final boolean byName = variant != null && variant.variant != null;
        final String key;
        if (byName) {
            key = voice.identifier + "+" + variant.variant;
        } else {
            final int gender = (variant != null) ? variant.gender : GENDER_UNSPECIFIED;
            final int age = (variant != null) ? variant.age : AGE_ANY;
            key = voice.name + "#" + gender + "." + age;
        }
        synchronized (sSynthLock) {
            if (key.equals(sLastVoiceKey)) {
                return;
            }
            final boolean applied;
            if (!byName) {
                applied = nativeSetVoiceByProperties(voice.name,
                        (variant != null) ? variant.gender : GENDER_UNSPECIFIED,
                        (variant != null) ? variant.age : AGE_ANY);
            } else {
                applied = nativeSetVoiceByName(voice.identifier + "+" + variant.variant);
            }
            // Memoize only a voice the engine actually took: JNI failures
            // return false (they do not throw), and believing a failed set
            // was applied left the previous voice speaking silently, with
            // no retry for that voice ever. On failure the next request
            // re-applies.
            if (applied) {
                sLastVoiceKey = key;
            } else {
                Log.w(TAG, "Native voice set failed for " + key + "; will retry");
            }
        }
    }

    public void setPunctuationCharacters(String characters) {
        synchronized (sSynthLock) {
            nativeSetPunctuationCharacters(characters != null ? characters : "");
        }
    }

    /**
     * The languages words in other scripts switch to (native script name ->
     * eSpeak voice name, see {@link ScriptLanguages}); scripts left out get
     * eSpeak's own choice. Applied only when it changed.
     */
    public void setScriptLanguages(Map<String, String> languages) {
        if (!mInitialized) {
            return;
        }
        if (languages == null) {
            languages = Collections.emptyMap();
        }
        synchronized (sSynthLock) {
            if (languages.equals(sScriptLanguages)) {
                return;
            }
            nativeSetScriptLanguage(null, null);
            // Memoize only what the engine accepted, so a failed entry is
            // retried on the next request instead of being believed applied.
            final Map<String, String> applied = new HashMap<>();
            for (Map.Entry<String, String> e : languages.entrySet()) {
                if (nativeSetScriptLanguage(e.getKey(), e.getValue())) {
                    applied.put(e.getKey(), e.getValue());
                } else {
                    Log.w(TAG, "No voice " + e.getValue() + " for script " + e.getKey());
                }
            }
            sScriptLanguages = applied;
        }
    }

    /** Don't announce any punctuation characters. */
    public static final int PUNCT_NONE = 0;

    /** Announce every punctuation character. */
    public static final int PUNCT_ALL = 1;

    /** Announce some of the punctuation characters. */
    public static final int PUNCT_SOME = 2;

    public enum UnitType {
        Percentage,
        WordsPerMinute,
        /** One of the PUNCT_* constants. */
        Punctuation,
    }

    public class Parameter {
        private final int id;
        private final int min;
        private final int max;
        private final UnitType unitType;

        private Parameter(int id, int min, int max, UnitType unitType) {
            this.id = id;
            this.min = min;
            this.max = max;
            this.unitType = unitType;
        }

        public int getMinValue() {
            return min;
        }

        public int getMaxValue() {
            return max;
        }

        public int getDefaultValue() {
            synchronized (sSynthLock) {
                return nativeGetParameter(id, 0);
            }
        }

        public int getValue() {
            synchronized (sSynthLock) {
                return nativeGetParameter(id, 1);
            }
        }

        /**
         * Under sSynthLock like every other native entry point: setting
         * espeakOPTIONS with the better-pronunciation bit reloads every
         * loaded dictionary in native code, and doing that from a
         * background thread (the natural-voice test button) while the
         * synthesis thread is inside a dictionary lookup freed the tables
         * under it. The lock is reentrant for the synth thread's own sets.
         */
        public void setValue(int value) {
            synchronized (sSynthLock) {
                nativeSetParameter(id, value);
            }
        }

        public UnitType getUnitType() {
            return unitType;
        }
    }

    /** Speech rate. */
    public final Parameter Rate = new Parameter(1, 80, 450, UnitType.WordsPerMinute);

    /** Audio volume. */
    public final Parameter Volume = new Parameter(2, 0, 200, UnitType.Percentage);

    /** Base pitch. */
    public final Parameter Pitch = new Parameter(3, 0, 100, UnitType.Percentage);

    /** Pitch range (monotone = 0). */
    public final Parameter PitchRange = new Parameter(4, 0, 100, UnitType.Percentage);

    /** Which punctuation characters to announce. */
    public final Parameter Punctuation = new Parameter(5, 0, 2, UnitType.Punctuation);

    /**
     * Capital letters indicator: 0=none, 1=sound icon, 2=spell out ("capital"),
     * 3 or higher=raise the word's pitch by that many Hz. The engine has no
     * fixed ceiling on the Hz amount; 60 is a generous but sane UI limit -
     * well past where a raise stops reading as emphasis and starts sounding
     * like a glitch.
     */
    public final Parameter Capitals = new Parameter(6, 0, 60, UnitType.Percentage);

    /** Word gap (pause between words in 10mS units, 0=normal). */
    public final Parameter WordGap = new Parameter(7, 0, 50, UnitType.Percentage);

    /** Intonation style (0=default, 1-7=intonation groups, e.g. 3=less intonation / flat). */
    public final Parameter Intonation = new Parameter(9, 0, 7, UnitType.Percentage);

    /**
     * Reading pace: percent multiplier on clause/sentence/paragraph pause
     * lengths, independent of speaking rate (espeakRATE already scales
     * pauses down as a side effect of speed, but only as speed rises past
     * fast thresholds - this lets pauses be tightened at any rate,
     * including normal speed). 100=normal length pauses, 50=half. The UI
     * only offers reduction (down to 50%); the engine itself accepts up to
     * 400 for flexibility, clamped in espeak's SetParameter.
     */
    public final Parameter PauseScale = new Parameter(11, 50, 100, UnitType.Percentage);

    /**
     * Engine options (espeakOPTIONS, fork): bit 0 = smoother harmonics, bit 1 =
     * better pronunciation ("-better" dictionaries; changing it reloads the
     * loaded dictionaries). 0 = upstream's sound and NVDA's reading.
     */
    public final Parameter Options = new Parameter(8, 0, 3, UnitType.Percentage);

    /**
     * @return false when the native call refused the text (no audio will
     * follow): callers must not mistake that for a successful utterance.
     */
    public boolean synthesize(String text, boolean isSsml) {
        if (text == null) {
            return false;
        }
        synchronized (sSynthLock) {
            return nativeSynthesize(text, isSsml);
        }
    }

    public void stop() {
        nativeStop();
    }

    /**
     * Phonemizes text for a Piper voice with this engine's own dictionaries
     * and rules (piperPhonemizer.c): clause records, see
     * {@link PiperPhonemes#parseRecords}. Null when the eSpeak voice is
     * unknown or the engine isn't initialized.
     *
     * <p>Runs under the synthesis lock (the engine is process-global and not
     * re-entrant) and switches the native voice, so the setVoice() memo is
     * dropped: the next eSpeak utterance re-applies its voice.
     *
     * @param espeakVoice its name, or the path of a Japanese voice's dictionary (japanese.c)
     */
    public String phonemizeForPiper(String espeakVoice, String text) {
        return phonemizeForPiper(espeakVoice, text, false);
    }

    /**
     * As {@link #phonemizeForPiper(String, String)}; {@code ties} writes "^"
     * inside multi-letter phonemes ("t^s", "a^ɪ"), as {@code espeak-ng --tie=^}
     * (Kitten voices: {@link com.animeshahilya.espeakng.piper.PiperVoiceConfig#wantsTies}).
     */
    public String phonemizeForPiper(String espeakVoice, String text, boolean ties) {
        if (espeakVoice == null || text == null || !mInitialized) {
            return null;
        }
        synchronized (sSynthLock) {
            sLastVoiceKey = null;
            try {
                return nativePhonemizeForPiper(espeakVoice, text, ties ? '^' : 0);
            } finally {
                sLastVoiceKey = null;
            }
        }
    }

    /**
     * Speed and pitch change of 16-bit mono PCM with libsonic, one stream per
     * chunk fed in pieces (no eSpeak state; one thread at a time). Null on failure.
     */
    public static PiperEngine.TimeStretcher.Stream sonicStream(int sampleRate, float speed, float pitch) {
        final long handle = nativeSonicOpen(sampleRate, speed, pitch);
        if (handle == 0) {
            return null;
        }
        return new PiperEngine.TimeStretcher.Stream() {
            private long mHandle = handle;

            @Override
            public synchronized short[] write(short[] samples, boolean last) {
                if (mHandle == 0) {
                    return null;
                }
                final short[] out = nativeSonicWrite(mHandle, samples, last);
                if (last) {
                    close();
                }
                return out;
            }

            @Override
            public synchronized void close() {
                if (mHandle != 0) {
                    nativeSonicClose(mHandle);
                    mHandle = 0;
                }
            }
        };
    }

    /**
     * Restarts the native engine so it reads its data afresh (after voice
     * data was extracted again). The engine is one per process and other
     * instances (settings, Test voice, the natural voices' phonemizer) may be
     * using it, so it is never left terminated: shut down and set up again
     * in one step, under the lock every synthesis and phonemization holds.
     * A plain terminate let a phonemization on another instance run on the
     * freed engine (SIGSEGV in TranslateClauseWithTerminator, which killed
     * the TTS process).
     */
    public void reload() {
        synchronized (sSynthLock) {
            synchronized (SpeechSynthesis.class) {
                nativeTerminate();
                sSampleRate = 0;
                mInitialized = false;
                clearVoiceCache();
                attemptInit();
            }
        }
    }

    private void nativeSynthCallback(byte[] audioData) {
        if (mCallback == null)
            return;

        if (audioData == null) {
            mCallback.onSynthDataComplete();
        } else {
            mCallback.onSynthDataReady(audioData);
        }
    }

    @SuppressWarnings("unused") // called from eSpeakService.c
    private void nativeSynthWordCallback(int textPosition, int textLength, int markerInFrames) {
        if (mCallback == null)
            return;

        mCallback.onSynthWordBoundary(textPosition, textLength, markerInFrames);
    }

    private void attemptInit() {
        if (mInitialized) {
            return;
        }

        if (!CheckVoiceData.hasBaseResources(mContext)) {
            Log.e(TAG, "Missing base resources");
            return;
        }

        // sSampleRate is a static field shared by every SpeechSynthesis
        // instance (e.g. TtsService's long-lived engine and a short-lived
        // one CheckVoiceData/DownloadVoiceData construct to probe voices),
        // so this must lock on the class, not `this` - locking per-instance
        // let two instances both see sSampleRate == 0 and both reach
        // nativeCreate() concurrently, racing on the native library's own
        // one-time espeak_Initialize().
        synchronized (SpeechSynthesis.class) {
            if (sSampleRate > 0) {
                mSampleRate = sSampleRate;
                mInitialized = true;
                return;
            }

            mSampleRate = nativeCreate(mDatapath, mContext.getAssets());
            if (mSampleRate <= 0) {
                Log.e(TAG, "Failed to initialize speech synthesis library");
                mSampleRate = 0;
                return;
            }

            sSampleRate = mSampleRate;
            Log.i(TAG, "Initialized synthesis library with sample rate = " + getSampleRate());

            mInitialized = true;
        }
    }

    // The rebuilt target keeps a raw variant passthrough, so the legacy
    // constructor is kept (see getLocaleFromLanguageName).
    @SuppressLint("AppBundleLocaleChanges")
    public static String getSampleText(Context context, Locale locale) {
        final String language = getIanaLanguageCode(locale.getLanguage());
        final String country = getIanaCountryCode(locale.getCountry());
        // No variant: resources never depend on it, and the builder rejects
        // eSpeak's short ones ("rp") with IllformedLocaleException.
        Locale target;
        try {
            target = new Locale.Builder().setLanguage(language)
                    .setRegion(country != null ? country : "").build();
        } catch (java.util.IllformedLocaleException e) {
            target = Locale.forLanguageTag(language);
        }

        // Don't mutate the shared Configuration (deprecated config.locale path
        // also raced with concurrent callers); resolve resources against a copy.
        final Configuration config = new Configuration(context.getResources().getConfiguration());
        config.setLocale(target);
        final Context localized = context.createConfigurationContext(config);
        // The placeholder is replaced as text: String.format would throw on
        // any other "%" a translation contains ("100%").
        final String name = target.getDisplayName(target);
        return localized.getResources().getString(R.string.sample_text)
                .replace("%1$s", name).replace("%s", name);
    }

    private static native boolean nativeClassInit();

    /** Writes the next native crash to a file (jni/crashNote.c); for ProblemReporter only. */
    public static native boolean nativeNoteCrashes(String path);

    /** An asset the build stored zstd-compressed (see BundledData), unpacked; null if missing. */
    public static byte[] unpackAsset(android.content.res.AssetManager assets, String path) {
        return nativeUnpackAsset(assets, path);
    }

    /** Opens Barq's model (Arabic vowel marks, {@link com.animeshahilya.espeakng.text.Tashkeel}); 0 if it cannot. */
    public static long openBarq(String modelPath) {
        return nativeBarqOpen(modelPath);
    }

    /** UTF-8 text with vowel marks added, or null. Safe on any thread. */
    public static byte[] markWithBarq(long barq, byte[] text) {
        return nativeBarqMark(barq, text);
    }

    public static void closeBarq(long barq) {
        nativeBarqClose(barq);
    }

    private static native long nativeBarqOpen(String modelPath);

    private static native byte[] nativeBarqMark(long barq, byte[] text);

    private static native void nativeBarqClose(long barq);

    private static native byte[] nativeUnpackAsset(android.content.res.AssetManager assets, String path);

    /** {@code assets}: the compiled dictionaries come from its espeak-dicts/, not the data path. */
    private native int nativeCreate(String path, android.content.res.AssetManager assets);

    private native String[] nativeGetAvailableVoices();

    private native boolean nativeSetVoiceByName(String name);

    private native boolean nativeSetVoiceByProperties(String language, int gender, int age);

    private native boolean nativeSetParameter(int parameter, int value);

    private native int nativeGetParameter(int parameter, int current);

    private native boolean nativeSetPunctuationCharacters(String characters);

    private native boolean nativeSetScriptLanguage(String script, String language);

    private native boolean nativeSynthesize(String text, boolean isSsml);

    private native boolean nativeStop();

    private native void nativeTerminate();

    private native String nativePhonemizeForPiper(String espeakVoice, String text, int tie);

    /** Japanese text as kana for eSpeak, in pieces with their places (japanese.h); null on failure. No eSpeak state. */
    public static String japaneseKana(String dictionary, String text) {
        final byte[] pieces = nativeJapaneseKana(dictionary, text);
        return pieces != null ? new String(pieces, java.nio.charset.StandardCharsets.UTF_8) : null;
    }

    private static native byte[] nativeJapaneseKana(String dictionary, String text);

    private static native long nativeSonicOpen(int sampleRate, float speed, float pitch);

    private static native short[] nativeSonicWrite(long handle, short[] samples, boolean last);

    private static native void nativeSonicClose(long handle);

    public interface SynthReadyCallback {
        void onSynthDataReady(byte[] audioData);

        void onSynthDataComplete();

        /**
         * Reports the start of a spoken word.
         *
         * @param textPosition 1-based index of the word in the synthesized text,
         *                     counted in Unicode code points (not UTF-16 units).
         * @param textLength Word length in code points. eSpeak packs this into a
         *                   single byte, so words longer than 255 report a
         *                   truncated length.
         * @param markerInFrames Absolute frame offset of the word within the audio
         *                       generated for this request.
         */
        void onSynthWordBoundary(int textPosition, int textLength, int markerInFrames);
    }

    public static String getIanaLanguageCode(String code) {
        return getIanaLocaleCode(code, mJavaToIanaLanguageCode);
    }

    public static String getIanaCountryCode(String code) {
        return getIanaLocaleCode(code, mJavaToIanaCountryCode);
    }

    private static String getIanaLocaleCode(String code, final Map<String, String> javaToIana) {
        final String iana = javaToIana.get(code);
        if (iana != null) {
            return iana;
        }
        return code;
    }

    private static final Map<String, String> mJavaToIanaLanguageCode = new HashMap<String, String>();
    private static final Map<String, String> mJavaToIanaCountryCode = new HashMap<String, String>();
    private static final HashMap<String, Locale> mLocaleFixes = new HashMap<String, Locale>();
    static {
        mJavaToIanaLanguageCode.put("afr", "af");
        mJavaToIanaLanguageCode.put("amh", "am");
        mJavaToIanaLanguageCode.put("ara", "ar");
        mJavaToIanaLanguageCode.put("arg", "an");
        mJavaToIanaLanguageCode.put("asm", "as");
        mJavaToIanaLanguageCode.put("aze", "az");
        mJavaToIanaLanguageCode.put("bul", "bg");
        mJavaToIanaLanguageCode.put("ben", "bn");
        mJavaToIanaLanguageCode.put("bos", "bs");
        mJavaToIanaLanguageCode.put("cat", "ca");
        mJavaToIanaLanguageCode.put("ces", "cs");
        mJavaToIanaLanguageCode.put("cym", "cy");
        mJavaToIanaLanguageCode.put("dan", "da");
        mJavaToIanaLanguageCode.put("deu", "de");
        mJavaToIanaLanguageCode.put("ell", "el");
        mJavaToIanaLanguageCode.put("eng", "en");
        mJavaToIanaLanguageCode.put("epo", "eo");
        mJavaToIanaLanguageCode.put("spa", "es");
        mJavaToIanaLanguageCode.put("est", "et");
        mJavaToIanaLanguageCode.put("eus", "eu");
        mJavaToIanaLanguageCode.put("fas", "fa");
        mJavaToIanaLanguageCode.put("fin", "fi");
        mJavaToIanaLanguageCode.put("fra", "fr");
        mJavaToIanaLanguageCode.put("gle", "ga");
        mJavaToIanaLanguageCode.put("gla", "gd");
        mJavaToIanaLanguageCode.put("grn", "gn");
        mJavaToIanaLanguageCode.put("guj", "gu");
        mJavaToIanaLanguageCode.put("hin", "hi");
        mJavaToIanaLanguageCode.put("hrv", "hr");
        mJavaToIanaLanguageCode.put("hun", "hu");
        mJavaToIanaLanguageCode.put("hye", "hy");
        mJavaToIanaLanguageCode.put("ina", "ia");
        mJavaToIanaLanguageCode.put("ind", "in"); // NOTE: The deprecated 'in' code is used by Java/Android.
        mJavaToIanaLanguageCode.put("isl", "is");
        mJavaToIanaLanguageCode.put("ita", "it");
        mJavaToIanaLanguageCode.put("jpn", "ja");
        mJavaToIanaLanguageCode.put("kat", "ka");
        mJavaToIanaLanguageCode.put("kal", "kl");
        mJavaToIanaLanguageCode.put("kan", "kn");
        mJavaToIanaLanguageCode.put("kir", "ky");
        mJavaToIanaLanguageCode.put("kor", "ko");
        mJavaToIanaLanguageCode.put("kur", "ku");
        mJavaToIanaLanguageCode.put("lat", "la");
        mJavaToIanaLanguageCode.put("lit", "lt");
        mJavaToIanaLanguageCode.put("lav", "lv");
        mJavaToIanaLanguageCode.put("mkd", "mk");
        mJavaToIanaLanguageCode.put("mal", "ml");
        mJavaToIanaLanguageCode.put("mar", "mr");
        mJavaToIanaLanguageCode.put("mlt", "mt");
        mJavaToIanaLanguageCode.put("mri", "mi");
        mJavaToIanaLanguageCode.put("msa", "ms");
        mJavaToIanaLanguageCode.put("mya", "my");
        mJavaToIanaLanguageCode.put("nep", "ne");
        mJavaToIanaLanguageCode.put("nld", "nl");
        mJavaToIanaLanguageCode.put("nob", "nb");
        mJavaToIanaLanguageCode.put("nor", "no");
        mJavaToIanaLanguageCode.put("ori", "or");
        mJavaToIanaLanguageCode.put("orm", "om");
        mJavaToIanaLanguageCode.put("pan", "pa");
        mJavaToIanaLanguageCode.put("pol", "pl");
        mJavaToIanaLanguageCode.put("por", "pt");
        mJavaToIanaLanguageCode.put("ron", "ro");
        mJavaToIanaLanguageCode.put("rus", "ru");
        mJavaToIanaLanguageCode.put("sin", "si");
        mJavaToIanaLanguageCode.put("slk", "sk");
        mJavaToIanaLanguageCode.put("slv", "sl");
        mJavaToIanaLanguageCode.put("snd", "sd");
        mJavaToIanaLanguageCode.put("sqi", "sq");
        mJavaToIanaLanguageCode.put("srp", "sr");
        mJavaToIanaLanguageCode.put("swe", "sv");
        mJavaToIanaLanguageCode.put("swa", "sw");
        mJavaToIanaLanguageCode.put("tam", "ta");
        mJavaToIanaLanguageCode.put("tel", "te");
        mJavaToIanaLanguageCode.put("tgk", "tg");
        mJavaToIanaLanguageCode.put("tat", "tt");
        mJavaToIanaLanguageCode.put("tsn", "tn");
        mJavaToIanaLanguageCode.put("tur", "tr");
        mJavaToIanaLanguageCode.put("urd", "ur");
        mJavaToIanaLanguageCode.put("vie", "vi");
        mJavaToIanaLanguageCode.put("zho", "zh");

        mJavaToIanaCountryCode.put("ARM", "AM");
        mJavaToIanaCountryCode.put("AUS", "AU");
        mJavaToIanaCountryCode.put("BEL", "BE");
        mJavaToIanaCountryCode.put("BRA", "BR");
        mJavaToIanaCountryCode.put("CAN", "CA");
        mJavaToIanaCountryCode.put("CHE", "CH");
        mJavaToIanaCountryCode.put("FRA", "FR");
        mJavaToIanaCountryCode.put("GBR", "GB");
        mJavaToIanaCountryCode.put("HKG", "HK");
        mJavaToIanaCountryCode.put("IND", "IN");
        mJavaToIanaCountryCode.put("JAM", "JM");
        mJavaToIanaCountryCode.put("MEX", "MX");
        mJavaToIanaCountryCode.put("PRT", "PT");
        mJavaToIanaCountryCode.put("SGP", "SG");
        mJavaToIanaCountryCode.put("USA", "US");
        mJavaToIanaCountryCode.put("VNM", "VN");

        // Fix up BCP47 locales not handled correctly by Android. These are fixed
        // valid-BCP47 tags, so forLanguageTag builds exactly the same Locale
        // objects the constructors did (keep any new entries BCP47-valid).
        mLocaleFixes.put("cmn", Locale.forLanguageTag("zh"));
        mLocaleFixes.put("en-029", Locale.forLanguageTag("en-JM"));
        mLocaleFixes.put("es-419", Locale.forLanguageTag("es-MX"));
        mLocaleFixes.put("hy-arevmda", Locale.forLanguageTag("hy-AM-arevmda")); // hy-arevmda crashes on Android 5.0
        mLocaleFixes.put("yue", Locale.forLanguageTag("zh-HK"));
    }
}


