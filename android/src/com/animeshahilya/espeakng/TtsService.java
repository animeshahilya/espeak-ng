/*
 * Copyright (C) 2022 Beka Gozalishvili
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
 * This file implements the Android Text-to-Speech engine for eSpeak.
 *
 * Minimum Android Version: 8.0 (Oreo)
 * Minimum API Version:     26
 */

package com.animeshahilya.espeakng;

import com.animeshahilya.espeakng.tts.RequestSettings;
import com.animeshahilya.espeakng.text.AsciiUtils;
import com.animeshahilya.espeakng.tts.RunPlan;
import com.animeshahilya.espeakng.ui.AppCards;
import com.animeshahilya.espeakng.tts.AudioOptimizer;
import com.animeshahilya.espeakng.tts.CheckVoiceData;
import com.animeshahilya.espeakng.tts.DownloadVoiceData;
import com.animeshahilya.espeakng.text.Earcons;
import com.animeshahilya.espeakng.tts.EspeakVoiceEngine;
import com.animeshahilya.espeakng.text.LanguageRuns;
import com.animeshahilya.espeakng.ui.LanguageCards;
import com.animeshahilya.espeakng.ui.LanguageSettings;
import com.animeshahilya.espeakng.text.NvdaSymbolProcessor;
import com.animeshahilya.espeakng.tts.PcmResampler;
import com.animeshahilya.espeakng.piper.PiperCrashGuard;
import com.animeshahilya.espeakng.piper.PiperDownloads;
import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.piper.PiperModel;
import com.animeshahilya.espeakng.tts.PiperVoiceEngine;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.ui.RecentSpeech;
import com.animeshahilya.espeakng.text.ScriptLanguages;
import com.animeshahilya.espeakng.text.TextOffsetMap;
import com.animeshahilya.espeakng.text.TextPreprocessor;
import com.animeshahilya.espeakng.util.TolerantPreferences;
import com.animeshahilya.espeakng.tts.TtsAudioDispatcher;
import com.animeshahilya.espeakng.text.KeyboardLanguage;
import com.animeshahilya.espeakng.text.LatinLanguageDetector;
import com.animeshahilya.espeakng.tts.VoiceEngineRegistry;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.text.Spanned;
import android.text.style.LocaleSpan;
import android.media.AudioFormat;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.util.Log;
import android.util.Pair;

import com.animeshahilya.espeakng.SpeechSynthesis.SynthReadyCallback;

import java.util.MissingResourceException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.lang.Character.UnicodeScript;
import java.util.concurrent.atomic.AtomicBoolean;
import com.animeshahilya.espeakng.EspeakApp;

/**
 * Implements the eSpeak engine as a {@link TextToSpeechService}.
 *
 * @author msclrhd@gmail.com (Reece H. Dunn)
 * @author alanv@google.com (Alan Viverette)
 */
public class TtsService extends TextToSpeechService {
    private static final String TAG = TtsService.class.getSimpleName();
    private Context mStorageContext;
    private static final boolean DEBUG = BuildConfig.DEBUG;

    /**
     * volatile: onStop() reads this from the framework's control thread,
     * deliberately without taking the {@code this} monitor (it has to be
     * able to interrupt a synthesis in progress on the synth thread, not
     * queue up behind it - see stop_requested in eSpeakService.c). That
     * makes it a genuine concurrent reader against initializeTtsEngine(),
     * which now also runs off the main thread (via mLanguagesUpdatedReceiver)
     * instead of only ever during the single-threaded onCreate() it used to.
     */
    private volatile SpeechSynthesis mEngine;
    /**
     * Serializes synthesis requests with each other (the per-request fields
     * below - mCallback, mCurrentDispatcher, mAudioOptimizer, chunk counters -
     * belong to exactly one request at a time), and nothing else. It is
     * deliberately NOT the service monitor: the voices-reload path used to
     * take {@code synchronized(TtsService.this)} around seconds of re-init,
     * which queued TalkBack syntheses behind it. Reload now coordinates
     * through finer-grained locks (see mLanguagesUpdatedReceiver); only its
     * native restart takes this lock, between requests.
     */
    private final Object mSynthLock = new Object();
    private SynthesisCallback mCallback;
    /**
     * Post-synthesis tone shaping for the current request only - null when the setting is off,
     * or freshly constructed per {@link #onSynthesizeText} call otherwise (never reused across
     * requests: it carries per-utterance filter/leveler state that must not leak into the next
     * one). Read from {@link #mSynthCallback}'s onSynthDataReady on the same thread that set it.
     */
    private AudioOptimizer mAudioOptimizer;
    private final AtomicBoolean mCallbackDone = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger mSegmentsRemaining = new java.util.concurrent.atomic.AtomicInteger(1);
    private final AtomicBoolean mIsStopped = new AtomicBoolean(false);

    /** Active audio and word boundary dispatcher for the ongoing synthesis. */
    private volatile TtsAudioDispatcher mCurrentDispatcher;
    /** Transient resampling sink when eSpeak reads a fallback piece inside a 24 kHz / 16 kHz natural request. */
    private volatile PiperEngine.Output mEspeakFallbackOutput;
    private volatile double mEspeakFallbackScale = 1.0;
    private volatile boolean mEspeakFallbackActive = false;

    /** Central registry for pluggable voice synthesis engines (eSpeak NG, Piper, etc.). */
    private final VoiceEngineRegistry mEngineRegistry = VoiceEngineRegistry.getInstance();
    /** TtsService instances alive in this process (see onDestroy). */
    private static final java.util.concurrent.atomic.AtomicInteger sLiveServices =
            new java.util.concurrent.atomic.AtomicInteger();
    private EspeakVoiceEngine mEspeakVoiceEngine;
    private PiperVoiceEngine mPiperVoiceEngine;

    /** Length of the original text passed by the caller for boundary clamping. */
    private int mOriginalTextLength;

    /**
     * Piper neural voices (see PiperEngine). Process-wide, like the native
     * eSpeak engine: the settings screen's previews share its loaded models.
     */
    private final PiperEngine mPiper = PiperEngine.get();

    /**
     * A request whose params carry this (true) records who read each part,
     * for the routing preview (Settings -> Mixed languages -> Try your
     * own text): the plan shown is the one speech used, not a copy of it.
     */
    public static final String PARAM_SHOW_PLAN = "com.animeshahilya.espeakng.SHOW_PLAN";

    /**
     * One part of a recorded plan: its text, the text's language (ISO 639-2) and its natural voice
     * (null = eSpeak). The runs it reads ({@link RunPlan.Segment#runs}, each in the language it is
     * read as) are kept too: neighbouring segments with the same reader are one part, so the text
     * alone cannot show where eSpeak switched by itself inside it.
     */
    public static final class PlanPart {
        public final String text;
        public final String language;
        public final String naturalKey;
        /**
         * Language of the voice that read it (ISO 639-2): the eSpeak voice's,
         * which can differ from {@link #language} (an Arabic voice reading
         * Sorani was invisible here until 2026-10-29), or the natural voice's.
         */
        public final String readerLanguage;
        public final List<LanguageRuns.Run> runs;

        PlanPart(String text, String language, String naturalKey, String readerLanguage,
                 List<LanguageRuns.Run> runs) {
            this.text = text;
            this.language = language;
            this.naturalKey = naturalKey;
            this.readerLanguage = readerLanguage;
            this.runs = runs != null
                    ? Collections.unmodifiableList(new ArrayList<>(runs))
                    : Collections.<LanguageRuns.Run>emptyList();
        }
    }

    private static volatile List<PlanPart> sShownPlan;
    private static final Object SHOWN_PLAN_LOCK = new Object();

    /** The plan the last {@link #PARAM_SHOW_PLAN} request recorded, then forgets it; null if none. */
    public static List<PlanPart> takeShownPlan() {
        synchronized (SHOWN_PLAN_LOCK) {
            final List<PlanPart> plan = sShownPlan;
            sShownPlan = null;
            return plan;
        }
    }

    /**
     * Keeps the units' runs and readers for {@link #takeShownPlan}: one part
     * per language and reader, neighbours with both the same joined. The text
     * stays display-normalized (trimmed runs joined with a space); the runs
     * underneath are what speech used.
     */
    private static void recordPlan(List<SynthUnit> units) {
        final List<PlanPart> plan = new ArrayList<>();
        String pendingText = null;
        String pendingLanguage = null;
        String pendingKey = null;
        String pendingReader = null;
        List<LanguageRuns.Run> pendingRuns = null;
        for (SynthUnit unit : units) {
            if (unit.isEarcon()) {
                continue;
            }
            final List<LanguageRuns.Run> runs = unit.runs != null ? unit.runs
                    : Collections.singletonList(new LanguageRuns.Run(0, unit.text, unit.language));
            for (LanguageRuns.Run run : runs) {
                final String text = run.text.trim();
                if (text.isEmpty()) {
                    continue;
                }
                // Digits moved out for eSpeak are read in its voice's language.
                final String language = ESPEAK_ONLY.equals(run.language) ? unit.language : run.language;
                if (pendingText != null && pendingLanguage.equals(language)
                        && java.util.Objects.equals(pendingKey, unit.modelKey)
                        && java.util.Objects.equals(pendingReader, unit.language)) {
                    pendingText = pendingText + " " + text;
                    pendingRuns.add(run);
                } else {
                    if (pendingText != null) {
                        plan.add(new PlanPart(pendingText, pendingLanguage, pendingKey, pendingReader,
                                pendingRuns));
                    }
                    pendingText = text;
                    pendingLanguage = language;
                    pendingKey = unit.modelKey;
                    pendingReader = unit.language;
                    pendingRuns = new ArrayList<>();
                    pendingRuns.add(run);
                }
            }
        }
        if (pendingText != null) {
            plan.add(new PlanPart(pendingText, pendingLanguage, pendingKey, pendingReader, pendingRuns));
        }
        synchronized (SHOWN_PLAN_LOCK) {
            sShownPlan = plan;
        }
    }

    public SpeechSynthesis getEngine() {
        return mEngine;
    }

    private List<Voice> mAllVoices = new ArrayList<Voice>();
    private final Map<String, Voice> mAvailableVoices = new HashMap<String, Voice>();
    /**
     * Cached framework voice list built by {@link #onGetVoices}. The
     * framework polls voices often; rebuilding ~120 Locale/HashSet/Voice
     * objects per call is wasteful. Invalidated in
     * {@link #rebuildAvailableVoices}, the only mutator of mAvailableVoices.
     * Guarded by the mAvailableVoices monitor.
     */
    private List<android.speech.tts.Voice> mCachedFrameworkVoices = null;
    // Protected (not private) as a test hook: eSpeakTests subclasses read and
    // drive voice selection through these members.
    protected Voice mMatchingVoice = null;

    /**
     * Last voice selection, keyed by the request that produced it. Screen
     * readers issue the same voice+language on every utterance, and without
     * this each request re-ran the full voice scan in getDefaultVoiceFor()
     * (plus its fr/pt/vi second passes). Invalidated wherever the selection
     * can change outside selectVoice(): rebuildAvailableVoices() (voice set
     * changed), onLoadLanguage() and onLoadVoice() (the framework retargets
     * the selection directly). Volatile holder, so a concurrent invalidation
     * degrades to one redundant scan, never a torn read.
     */
    private static final class VoiceSelection {
        final String key;
        final Voice voice;
        final int result;

        VoiceSelection(String key, Voice voice, int result) {
            this.key = key;
            this.voice = voice;
            this.result = result;
        }
    }

    private volatile VoiceSelection mLastSelection = null;

    /**
     * How long one request may wait for a natural voice whose load is
     * already in flight (started at bind, assignment or an earlier run)
     * before falling back to eSpeak for that request. Speaking the first
     * seconds - or a whole first mixed-language utterance - with eSpeak
     * and switching only on the next read is what users report as "the
     * natural voice does not apply"; a bounded wait once per voice load
     * costs less confusion than the wrong voice did.
     */
    private static final long NATURAL_WAIT_MS = 1200;

    /** The same wait under "Natural voices only", where the request also starts the load. */
    private static final long NATURAL_ONLY_WAIT_MS = 5000;

    /** Shared natural-load wait deadline for the request being synthesized. */
    private long mNaturalWaitDeadlineNanos;

    /** Pitch multiplier for a capital letter read by a natural voice this request. */
    private float mCapitalsPitchBoost = 1f;
    /** Whether a capital letter read by a natural voice beeps first this request. */
    private boolean mCapitalsBeep;

    /** Bound on {@link #mFindVoiceCache}: its keys come from callers. */
    private static final int FIND_VOICE_CACHE_MAX = 256;

    /**
     * {@link #findVoice} results by language/country/variant, guarded by the
     * mAvailableVoices monitor and cleared in rebuildAvailableVoices (the
     * only mutator of that map). Run voices re-scan all ~150 voices per
     * segment otherwise - the main request voice was already memoized
     * ({@link #mLastSelection}), run voices were not.
     */
    private final Map<String, Pair<Voice, Integer>> mFindVoiceCache =
            new HashMap<String, Pair<Voice, Integer>>();

    private String voiceRequestKey(SynthesisRequest request, SharedPreferences prefs) {
        // '' separators: engine voice names never contain it, so two
        // different requests cannot fold into the same key.
        final Locale span = wholeTextLocale(request);
        final String keyboard = keyboardLanguage(request, prefs);
        return String.valueOf(request.getVoiceName()) + ''
                + String.valueOf(request.getLanguage()) + ''
                + String.valueOf(request.getCountry()) + ''
                + String.valueOf(request.getVariant()) + ''
                + (span != null ? span.toLanguageTag() : "") + ''
                + (keyboard != null ? keyboard : "");
    }

    /**
     * The locale of a {@link LocaleSpan} covering all of the request's text
     * (TalkBack's language menu, an app's whole-label locale), or null. A
     * span over only part of it (one French word in a web page) is left to
     * the per-run language switching instead of taking the whole utterance.
     */
    private static Locale wholeTextLocale(SynthesisRequest request) {
        final CharSequence cs = request.getCharSequenceText();
        if (!(cs instanceof Spanned)) {
            return null;
        }
        final Spanned spanned = (Spanned) cs;
        int first = 0;
        int last = spanned.length();
        while (first < last && Character.isWhitespace(spanned.charAt(first))) {
            first++;
        }
        while (last > first && Character.isWhitespace(spanned.charAt(last - 1))) {
            last--;
        }
        if (first == last) {
            return null;
        }
        for (LocaleSpan span : spanned.getSpans(0, spanned.length(), LocaleSpan.class)) {
            if (span != null && span.getLocale() != null
                    && spanned.getSpanStart(span) <= first && spanned.getSpanEnd(span) >= last) {
                return span.getLocale();
            }
        }
        return null;
    }

    /** The active keyboard's language for a single typed character, when the user asked for that. */
    private String keyboardLanguage(SynthesisRequest request, SharedPreferences prefs) {
        if (!VoiceSettings.isFollowKeyboardLanguage(prefs)) {
            return null;
        }
        final String text = getRequestString(request);
        if (text == null || text.isEmpty() || text.codePointCount(0, text.length()) != 1) {
            return null;
        }
        return KeyboardLanguage.read(this);
    }

    private SharedPreferences mPreferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener mOnPreferencesChanged =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                    if (LanguageSettings.PREF_SUPPORTED_LANGUAGES.equals(key)
                            || LanguageSettings.PREF_FAVORITE_VOICES.equals(key)) {
                        // Favorites only reorder the cached framework list, but
                        // the same rebuild produces it, so share the path.
                        rebuildAvailableVoices();
                    } else if (PiperVoiceStore.PREF_ENABLED.equals(key)
                            || (key != null && key.startsWith(PiperVoiceStore.PREF_VOICE_PREFIX))) {
                        // A language only a natural voice speaks comes or goes.
                        rebuildAvailableVoices();
                        naturalVoicesChanged(TolerantPreferences.of(sharedPreferences));
                    }
                }
            };

    /**
     * The natural-voice switch or a language's voice changed. Off frees
     * every loaded model at once (100+ MB each) instead of holding them
     * until the process dies; otherwise the voice now needed starts loading.
     */
    private void naturalVoicesChanged(SharedPreferences prefs) {
        if (!PiperVoiceStore.isEnabled(prefs)) {
            // Re-checked when the unload runs: switched back on meanwhile,
            // the preload that follows must keep its voices.
            mPiper.unloadAllUnless(() -> PiperVoiceStore.isEnabled(prefs));
            return;
        }
        final Voice current;
        synchronized (mAvailableVoices) {
            current = mMatchingVoice;
        }
        EspeakApp.runAsync(() -> preloadNaturalVoice(current));
    }

    /**
     * Reloads the voice list from the native engine when new voice data lands
     * on disk (first-run extraction or a user-imported voice/zip). Without
     * this, a service instance that was already running keeps serving the
     * voice list it enumerated at onCreate() until the process happens to be
     * killed and restarted, so an imported voice never becomes selectable.
     *
     * <p>Concurrency protocol: the heavy work (native reload, voice listing,
     * map rebuild) runs on a background thread. The native reload waits for
     * the request in progress (mSynthLock; a request's prosody is set once,
     * see initializeTtsEngine) and serializes on
     * {@code SpeechSynthesis.sSynthLock}; the voice maps swap atomically
     * under the {@code mAvailableVoices} monitor, and synthesis snapshots its
     * engine reference up front. Previously this took
     * {@code synchronized(TtsService.this)} - the same monitor
     * onSynthesizeText() held for the whole utterance - so a TalkBack request
     * arriving mid-reload queued behind seconds of re-init and spoke late.
     * Guards {@link #mLanguagesUpdatedReceiver}: broadcasts can arrive
     * back-to-back (bulk voice import, restore, reinstall). Without this each
     * broadcast spawns a thread and they re-run the same re-init in turn. A
     * concurrent invalidation degrades to one redundant reload at most: the
     * loser re-checks the flag after the winner finishes.
     */
    private final AtomicBoolean mVoiceReloadRunning = new AtomicBoolean(false);
    /** A broadcast arrived while a reload was running: re-run once after it. */
    private final AtomicBoolean mVoiceReloadPending = new AtomicBoolean(false);

    private void runVoiceReload() {
        try {
            initializeTtsEngine();
        } finally {
            mVoiceReloadRunning.set(false);
            // A broadcast that lost the CAS while we ran set pending rather
            // than being dropped: voice data that landed mid-reload (bulk
            // import, restore) must not snapshot the pre-import state and
            // stay invisible until the next broadcast or process restart.
            if (mVoiceReloadPending.compareAndSet(true, false)
                    && mVoiceReloadRunning.compareAndSet(false, true)) {
                EspeakApp.runAsync(this::runVoiceReload);
            }
        }
    }

    private final BroadcastReceiver mLanguagesUpdatedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null
                    || !DownloadVoiceData.BROADCAST_LANGUAGES_UPDATED.equals(intent.getAction())) {
                return;
            }
            if (!mVoiceReloadRunning.compareAndSet(false, true)) {
                mVoiceReloadPending.set(true); // coalesced into one more reload
                return;
            }
            EspeakApp.runAsync(TtsService.this::runVoiceReload);
        }
    };

    /**
     * A natural voice was downloaded or deleted: forget the cached voice
     * list and, if it now speaks the current language, start loading it so
     * the next utterance can already use it.
     */
    private final BroadcastReceiver mPiperVoicesReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            PiperVoiceStore.invalidate();
            // An updated voice: its new files load on next use (no-op for a new one).
            final String changed = intent.getStringExtra(PiperDownloads.EXTRA_KEY);
            if (changed != null) {
                mPiper.unload(changed);
            }
            final Voice current;
            synchronized (mAvailableVoices) {
                current = mMatchingVoice;
            }
            // Off the main thread: resolving rescans the voice folders and
            // parses their configs.
            EspeakApp.runAsync(() -> preloadNaturalVoice(current));
        }
    };

    /**
     * Starts loading the natural voice that speaks this eSpeak voice's
     * language, if one is chosen. Loading takes a second or two; until it
     * finishes eSpeak keeps speaking, so a screen reader is never silent.
     */
    private void preloadNaturalVoice(Voice voice) {
        if (voice == null || mPreferences == null || mStorageContext == null) {
            return;
        }
        final PiperVoiceStore.Installed natural = PiperVoiceStore.resolve(mStorageContext,
                TolerantPreferences.of(mPreferences), voice);
        if (natural != null) {
            mPiper.preload(natural.key, natural.model(), natural.config);
        }
    }

    /**
     * Then the voices used most recently, as many as the phone keeps loaded:
     * after Android restarts the speech service, a Hindi word in English text
     * is read by the Hindi voice at once instead of by eSpeak while it loads.
     * Only into free places: a voice a request asked for meanwhile stays.
     */
    private void preloadRecentNaturalVoices() {
        final SharedPreferences prefs = TolerantPreferences.of(mPreferences);
        if (!PiperVoiceStore.isEnabled(prefs) || !mPiper.keepsSeveralLoaded()) {
            return;
        }
        int budget = mPiper.maxLoaded() - 1; // the system language's voice took one
        for (String key : PiperVoiceStore.recent(prefs)) {
            if (budget <= 0) {
                break;
            }
            if (mPiper.isLoading(key) || mPiper.getLoaded(key) != null) {
                continue; // the system language's voice, already on its way
            }
            final PiperVoiceStore.Installed v = PiperVoiceStore.find(mStorageContext, key);
            if (v != null && !PiperCrashGuard.isSuspended(prefs, key)) {
                mPiper.preloadIfRoom(v.key, v.model(), v.config);
                budget--;
            }
        }
        // If budget remains, pre-warm assigned natural voices for user's configured
        // script languages (Settings -> Mixed languages) so the first mixed utterance
        // never falls back or hesitates.
        if (budget > 0 && ScriptLanguages.naturalSwitching(prefs)) {
            final Map<String, String> scriptLanguages = ScriptLanguages.chosen(prefs);
            final Map<java.lang.Character.UnicodeScript, String> runLanguages =
                    ScriptLanguages.runLanguages(scriptLanguages);
            for (String lang : runLanguages.values()) {
                if (budget <= 0) {
                    break;
                }
                final PiperVoiceStore.Installed v = PiperVoiceStore.assignedFor(mStorageContext, prefs, lang);
                if (v != null && !PiperCrashGuard.isSuspended(prefs, v.key)
                        && !mPiper.isLoading(v.key) && mPiper.getLoaded(v.key) == null) {
                    mPiper.preloadIfRoom(v.key, v.model(), v.config);
                    budget--;
                }
            }
        }
        // Any other language with a natural voice assigned (Telugu in
        // English text, say): the recent list only covers voices already
        // used, so a first mixed utterance otherwise starts that voice's
        // load at plan time and speaks the run with eSpeak.
        if (budget > 0) {
            final List<String> assigned = new ArrayList<>();
            for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                if (e.getKey().startsWith(PiperVoiceStore.PREF_VOICE_PREFIX)
                        && e.getValue() instanceof String && !((String) e.getValue()).isEmpty()) {
                    assigned.add(e.getKey().substring(PiperVoiceStore.PREF_VOICE_PREFIX.length()));
                }
            }
            Collections.sort(assigned);
            for (String lang : assigned) {
                if (budget <= 0) {
                    break;
                }
                final PiperVoiceStore.Installed v = PiperVoiceStore.assignedFor(mStorageContext, prefs, lang);
                if (v != null && !PiperCrashGuard.isSuspended(prefs, v.key)
                        && !mPiper.isLoading(v.key) && mPiper.getLoaded(v.key) == null) {
                    mPiper.preloadIfRoom(v.key, v.model(), v.config);
                    budget--;
                }
            }
        }
    }

    @Override
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    public void onCreate() {
        super.onCreate();
        sLiveServices.incrementAndGet();
        mStorageContext = EspeakApp.requireStorageContext(getApplicationContext());

        mPreferences = EspeakApp.prefs(mStorageContext);
        mPreferences.registerOnSharedPreferenceChangeListener(mOnPreferencesChanged);
        initializeTtsEngine(); // new SpeechSynthesis() extracts the voice data when needed
        mEspeakVoiceEngine = new EspeakVoiceEngine(this);
        mPiperVoiceEngine = new PiperVoiceEngine(mPiper);
        mEngineRegistry.register(mEspeakVoiceEngine);
        mEngineRegistry.register(mPiperVoiceEngine);
        // Warm the user-dictionary singleton, emoji trie, and hinglish list off
        // the main/synth threads: without this the first synthesis request after
        // each process start pays that cost on the latency-critical path. Failure
        // is non-fatal - the lazy path will retry if a synthesis actually needs it.
        EspeakApp.runAsync(() -> {
            try {
                PiperDownloads.removeRetiredVoices(getApplicationContext(), mStorageContext);
                PiperDownloads.mergeCompactTwins(mStorageContext);
                // Natural voice for the system language first: it takes the
                // longest, and the first utterance is usually in that language.
                final Voice systemVoice = findVoice(Voice.iso3Language(Locale.getDefault()),
                        "", "").first;
                preloadNaturalVoice(systemVoice);
                preloadRecentNaturalVoices();
                // After the preloads: restoring a missing model may fetch the
                // catalog over the network, and only queues the download -
                // waiting for it here delayed the system voice for nothing.
                if (mPreferences != null && PiperVoiceStore.isEnabled(TolerantPreferences.of(mPreferences))) {
                    PiperDownloads.restoreMissing(getApplicationContext(), mStorageContext);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Natural voice warmup failed", t);
            }
            // The text tables every utterance needs warm up from process
            // start (EspeakApp.warmUpText), not here.
            try {
                if (mPreferences != null && PiperVoiceStore.isEnabled(TolerantPreferences.of(mPreferences))) {
                    PiperDownloads.checkForUpdates(getApplicationContext(), mStorageContext);
                    PiperDownloads.fetchVoiceExtras(getApplicationContext(), mStorageContext);
                    PiperDownloads.collectVoiceGarbage(mStorageContext);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Natural voice update check failed", t);
            }
        });
        final IntentFilter filter = new IntentFilter(DownloadVoiceData.BROADCAST_LANGUAGES_UPDATED);
        // The 3-arg registerReceiver(..., flags) overload requires API 33 (Tiramisu);
        // this app's minSdk is 26, so it must fall back to the unflagged overload below
        // that API level. Pre-33 receivers are unexported by default anyway unless the
        // app explicitly requests otherwise, so this is not a behavior regression there.
        final IntentFilter piperFilter = new IntentFilter(PiperDownloads.ACTION_VOICES_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mLanguagesUpdatedReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(mPiperVoicesReceiver, piperFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(mLanguagesUpdatedReceiver, filter);
            registerReceiver(mPiperVoicesReceiver, piperFilter);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        mEngineRegistry.trimAll(level);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        // The natural voices are process-wide: only the last instance frees
        // them, and not if a new one has started by the time the unload runs
        // (a client rebinding; see PiperEngine.unloadAllUnless).
        if (sLiveServices.decrementAndGet() == 0) {
            mPiper.unloadAllUnless(() -> sLiveServices.get() > 0);
        }
        // Break the static-registry -> engine -> service chain: the registry
        // is process-wide, and EspeakVoiceEngine holds this service. Without
        // this, a destroyed service stays reachable until the process dies.
        // Only this instance's own engines: a newer one registered its own.
        mEngineRegistry.unregister(mEspeakVoiceEngine);
        mEngineRegistry.unregister(mPiperVoiceEngine);
        mCurrentDispatcher = null;
        // The native engine stays: it is shared with every other
        // SpeechSynthesis in this process (settings, Test voice, natural
        // voices), and terminating it under them crashed the process. The
        // process ending frees it.
        mEngine = null;
        if (mPreferences != null) {
            mPreferences.unregisterOnSharedPreferenceChangeListener(mOnPreferencesChanged);
        }
        try {
            unregisterReceiver(mLanguagesUpdatedReceiver);
        } catch (IllegalArgumentException ignored) {
            // Not registered (onCreate() never completed) - nothing to undo.
        }
        try {
            unregisterReceiver(mPiperVoicesReceiver);
        } catch (IllegalArgumentException ignored) {
        }
    }

    /**
     * Sets up the native eSpeak engine.
     */
    private void initializeTtsEngine() {
        // Between requests only: a request sets rate, pitch and the rest once,
        // so a native restart between two of its units would read the rest at
        // the defaults. Speech waits no longer for it - the restart holds the
        // native lock anyway; only the restart waits for the utterance.
        final SpeechSynthesis engine;
        synchronized (mSynthLock) {
            if (mEngine != null) {
                mEngine.reload(); // reads the new voice data; never leaves the engine down
            } else {
                // The voice list may already be cached (SpeechSynthesis.prewarm
                // at process start): every change to the voice data clears it.
                mEngine = new SpeechSynthesis(mStorageContext, mSynthCallback);
            }
            engine = mEngine;
        }
        if (engine == null) {
            return; // onDestroy nulled it mid-reload; nothing left to list
        }
        List<Voice> voices = engine.getAvailableVoices();
        synchronized (mAvailableVoices) {
            mMatchingVoice = null;
            mAllVoices = new ArrayList<Voice>(voices);
            if (DEBUG) Log.i(TAG, "initializeTtsEngine(): loaded voices=" + mAllVoices.size());
        }
        rebuildAvailableVoices();
    }

    @Override
    protected String[] onGetLanguage() {
        // This is used to specify the language requested from GetSampleText.
        final Voice voice;
        synchronized (mAvailableVoices) {
            voice = mMatchingVoice;
        }
        if (voice == null || voice.locale == null) {
            return new String[] { "eng", "GBR", "" };
        }
        String language, country, variant;
        try {
            language = voice.locale.getISO3Language();
        } catch (MissingResourceException e) {
            language = "eng";
        }
        try {
            country = voice.locale.getISO3Country();
        } catch (MissingResourceException e) {
            country = "GBR";
        }
        variant = voice.locale.getVariant() != null ? voice.locale.getVariant() : "";
        return new String[] { language, country, variant };
    }

    /**
     * Build a query Locale from raw framework/engine codes (ISO 639-2/T like
     * "eng", ISO 3166 3-letter regions like "USA"). The deprecated constructor
     * is used deliberately: Locale.forLanguageTag would canonicalize legacy
     * codes or drop non-BCP47 parts, and Locale.Builder rejects 3-letter
     * regions - either would silently change voice matching.
     */
    @SuppressWarnings("deprecation")
    private static Locale legacyLocale(String language, String country, String variant) {
        return new Locale(language, country, variant);
    }

    private Pair<Voice, Integer> findVoice(String language, String country, String variant) {
        if (!CheckVoiceData.hasBaseResources(mStorageContext)) {
            return new Pair<>(null, TextToSpeech.LANG_MISSING_DATA);
        }

        // Null/empty codes from the framework must not crash the matcher.
        final String lang = language != null ? language : "";
        final String ctry = country != null ? country : "";
        final String vrnt = variant != null ? variant : "";
        final String cacheKey = lang + '\0' + ctry + '\0' + vrnt;
        synchronized (mAvailableVoices) {
            final Pair<Voice, Integer> cached = mFindVoiceCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        final Locale query = legacyLocale(lang, ctry, vrnt);

        Voice languageVoice = null;
        Voice countryVoice = null;
        Pair<Voice, Integer> result;

        synchronized (mAvailableVoices) {
            // Another thread may have filled the cache (and a rebuild may
            // have cleared it) while the query locale was built.
            final Pair<Voice, Integer> raced = mFindVoiceCache.get(cacheKey);
            if (raced != null) {
                return raced;
            }
            for (Voice voice : mAvailableVoices.values()) {
                switch (voice.match(query)) {
                    case TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE:
                        result = new Pair<>(voice, TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE);
                        cacheFoundVoice(cacheKey, result);
                        return result;
                    case TextToSpeech.LANG_COUNTRY_AVAILABLE:
                        countryVoice = voice;
                    case TextToSpeech.LANG_AVAILABLE:
                        languageVoice = voice;
                        break;
                }
            }
            if (languageVoice == null) {
                result = new Pair<>(null, TextToSpeech.LANG_NOT_SUPPORTED);
            } else if (countryVoice == null) {
                result = new Pair<>(languageVoice, TextToSpeech.LANG_AVAILABLE);
            } else {
                result = new Pair<>(countryVoice, TextToSpeech.LANG_COUNTRY_AVAILABLE);
            }
            cacheFoundVoice(cacheKey, result);
            return result;
        }
    }

    /**
     * Keys come from callers (any app's language/country/variant), so the
     * cache is capped: past {@link #FIND_VOICE_CACHE_MAX} it starts over.
     * Callers hold the mAvailableVoices monitor.
     */
    private void cacheFoundVoice(String key, Pair<Voice, Integer> result) {
        if (mFindVoiceCache.size() >= FIND_VOICE_CACHE_MAX) {
            mFindVoiceCache.clear();
        }
        mFindVoiceCache.put(key, result);
    }

    /**
     * The eSpeak voice for a run no natural voice speaks. eSpeak switches
     * some scripts by itself (Devanagari in an English voice is read as
     * Hindi), so the request's voice keeps those; a run eSpeak would spell
     * letter by letter (Cyrillic, Telugu, Thai) or read with the wrong
     * language's rules (Marathi, Ukrainian, Urdu) gets that language's voice
     * when there is one. Each switch reloads a dictionary.
     */
    private Voice espeakVoiceForRun(String runLanguage, String own, Voice voice,
                                    Map<UnicodeScript, String> chosen) {
        return LanguageRuns.espeakReadsItself(runLanguage, own, chosen)
                ? voice : findVoiceForLanguage(runLanguage, voice);
    }

    private Voice findVoiceForLanguage(String language, Voice fallback) {
        if (language == null || language.isEmpty()) {
            return fallback;
        }
        Pair<Voice, Integer> match = findVoice(language, "", "");
        if (match.first != null) {
            return match.first;
        }
        final String standin = LanguageRuns.standIn(language);
        if (standin != null && !standin.equals(language)) {
            match = findVoice(standin, "", "");
            if (match.first != null) {
                return match.first;
            }
        }
        return fallback;
    }

    private Pair<Voice, Integer> getDefaultVoiceFor(String language, String country, String variant) {
        // findVoice() tolerates null codes; the equals() calls below did not.
        language = language != null ? language : "";
        country = country != null ? country : "";
        final Pair<Voice, Integer> match = findVoice(language, country, variant);
        switch (match.second) {
            case TextToSpeech.LANG_AVAILABLE:
                if (language.equals("fr") || language.equals("fra")) {
                    return new Pair<>(findVoice(language, "FRA", "").first, match.second);
                }
                if (language.equals("pt") || language.equals("por")) {
                    return new Pair<>(findVoice(language, "PRT", "").first, match.second);
                }
                return new Pair<>(findVoice(language, "", "").first, match.second);
            case TextToSpeech.LANG_COUNTRY_AVAILABLE:
                if ((language.equals("vi") || language.equals("vie")) && (country.equals("VN") || country.equals("VNM"))) {
                    return new Pair<>(findVoice(language, country, "hue").first, match.second);
                }
                return new Pair<>(findVoice(language, country, "").first, match.second);
            default:
                return match;
        }
    }

    @Override
    protected int onIsLanguageAvailable(String language, String country, String variant) {
        final int result = findVoice(language, country, variant).second;
        if (result == TextToSpeech.LANG_NOT_SUPPORTED) {
            // When the requested language is filtered out but other voices are
            // available, report the language as available so that screen readers
            // (e.g. Jieshuo) don't skip this engine entirely.
            synchronized (mAvailableVoices) {
                if (!mAvailableVoices.isEmpty()) {
                    return TextToSpeech.LANG_AVAILABLE;
                }
            }
        }
        return result;
    }

    @Override
    protected int onLoadLanguage(String language, String country, String variant) {
        // Retargets the selection outside selectVoice(): drop its memo.
        mLastSelection = null;
        final Pair<Voice, Integer> match = getDefaultVoiceFor(language, country, variant);
        if (match.first != null) {
            synchronized (mAvailableVoices) {
                mMatchingVoice = match.first;
            }
            preloadNaturalVoice(match.first);
            return match.second;
        }
        if (match.second == TextToSpeech.LANG_NOT_SUPPORTED) {
            // Fall back to a previously selected or available voice so that
            // screen readers requesting the system language still get speech.
            synchronized (mAvailableVoices) {
                if (mMatchingVoice != null) {
                    return TextToSpeech.LANG_AVAILABLE;
                }
                final Voice fallback = fallbackVoiceLocked();
                if (fallback != null) {
                    mMatchingVoice = fallback;
                    return TextToSpeech.LANG_AVAILABLE;
                }
            }
        }
        return match.second;
    }

    @SuppressWarnings("deprecation")
    @Override
    protected Set<String> onGetFeaturesForLanguage(String lang, String country, String variant) {
        // eSpeak synthesizes on the device for every language it offers, and never
        // needs a network connection. Clients read this set -- directly, or through
        // the features of the voices built in onGetVoices() -- to decide whether a
        // language can be spoken offline; leaving it empty makes eSpeak look like an
        // engine that cannot answer the question.
        return Collections.singleton(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS);
    }

    @Override
    public String onGetDefaultVoiceNameFor(String language, String country, String variant) {
        final Voice match = getDefaultVoiceFor(language, country, variant).first;
        return (match == null) ? null : match.name;
    }

    @Override
    public List<android.speech.tts.Voice> onGetVoices() {
        // The cache below never hit: every call rebuilt (and invalidated)
        // first, so the framework's frequent polling re-ran the whole
        // Locale/HashSet/Voice construction each time. The set only changes
        // inside rebuildAvailableVoices(), which already invalidates, so a
        // cached list is exactly what a rebuild would produce.
        synchronized (mAvailableVoices) {
            if (mCachedFrameworkVoices != null) {
                return new ArrayList<android.speech.tts.Voice>(mCachedFrameworkVoices);
            }
        }
        rebuildAvailableVoices();
        synchronized (mAvailableVoices) {
            List<android.speech.tts.Voice> voices = new ArrayList<android.speech.tts.Voice>(mAvailableVoices.size());
            for (Voice voice : mAvailableVoices.values()) {
                int quality = android.speech.tts.Voice.QUALITY_NORMAL;
                int latency = android.speech.tts.Voice.LATENCY_VERY_LOW;
                Set<String> features = onGetFeaturesForLanguage(Voice.iso3Language(voice.locale),
                        Voice.iso3Country(voice.locale), voice.locale.getVariant());
                voices.add(new android.speech.tts.Voice(voice.name, voice.locale, quality, latency, false, features));
            }
            // Favorite voices lead (in name order) so clients that present
            // the list top-first surface the user's pins; the rest keep
            // their existing order. Unknown/stale favorites are ignored.
            if (mPreferences != null) {
                final Set<String> favorites = LanguageSettings.getFavoriteVoices(mPreferences);
                if (!favorites.isEmpty()) {
                    final List<android.speech.tts.Voice> pinned = new ArrayList<android.speech.tts.Voice>();
                    final List<android.speech.tts.Voice> rest = new ArrayList<android.speech.tts.Voice>();
                    for (android.speech.tts.Voice v : voices) {
                        (favorites.contains(v.getName()) ? pinned : rest).add(v);
                    }
                    if (!pinned.isEmpty()) {
                        Collections.sort(pinned, (a, b) -> a.getName().compareTo(b.getName()));
                        pinned.addAll(rest);
                        voices = pinned;
                    }
                }
            }
            mCachedFrameworkVoices = Collections.unmodifiableList(voices);
            return new ArrayList<android.speech.tts.Voice>(voices);
        }
    }

    @Override
    public int onIsValidVoiceName(String name) {
        synchronized (mAvailableVoices) {
            Voice voice = mAvailableVoices.get(name);
            return (voice == null) ? TextToSpeech.ERROR : TextToSpeech.SUCCESS;
        }
    }

    @Override
    public int onLoadVoice(String name) {
        // Retargets the selection outside selectVoice(): drop its memo.
        mLastSelection = null;
        final Voice voice;
        synchronized (mAvailableVoices) {
            voice = mAvailableVoices.get(name);
            if (voice == null) {
                return TextToSpeech.ERROR;
            }
            mMatchingVoice = voice;
        }
        preloadNaturalVoice(voice);
        return TextToSpeech.SUCCESS;
    }

    @Override
    protected void onStop() {
        Log.i(TAG, "Received stop request.");
        mIsStopped.set(true);
        // Flush the dispatcher's trailing fade now (it shares the stopped
        // flag) instead of leaving it to finish() at the request's tail.
        final TtsAudioDispatcher dispatcher = mCurrentDispatcher;
        if (dispatcher != null) {
            dispatcher.setStopped(true);
        }
        mEngineRegistry.stopAll();
    }

    @SuppressWarnings("deprecation")
    private String getRequestString(SynthesisRequest request) {
        if (request == null) {
            return null;
        }
        CharSequence cs = request.getCharSequenceText();
        if (cs == null) {
            cs = request.getText();
        }
        return cs != null ? cs.toString() : null;
    }

    /**
     * The voice to speak with when the requested language has none (its
     * language was filtered out of the user's selection): the system-locale
     * voice if there is one, else the first by name. Deterministic - the map
     * is a HashMap, whose iteration order made this fallback arbitrary (and
     * different between runs). Caller holds the {@code mAvailableVoices} monitor.
     */
    private Voice fallbackVoiceLocked() {
        final Locale system = Locale.getDefault();
        Voice best = null;
        for (Voice voice : mAvailableVoices.values()) {
            if (voice.locale != null && system != null
                    && voice.locale.getLanguage().equals(system.getLanguage())
                    && voice.locale.getCountry().equals(system.getCountry())) {
                return voice;
            }
            if (best == null || voice.name.compareTo(best.name) < 0) {
                best = voice;
            }
        }
        return best;
    }

    protected int selectLanguageWithFallback(String language, String country, String variant) {
        final int result = onLoadLanguage(language, country, variant);
        switch (result) {
            case TextToSpeech.LANG_MISSING_DATA:
                return TextToSpeech.ERROR;
            case TextToSpeech.LANG_NOT_SUPPORTED:
                // fall back to a previously selected or available voice instead of failing.
                // This allows screen readers that request the system language (e.g. Jieshuo)
                // to still work when the user has selected only other languages.
                synchronized (mAvailableVoices) {
                    // Prefer reusing the last matching voice if one is already selected.
                    if (mMatchingVoice != null) {
                        return TextToSpeech.SUCCESS;
                    }
                    // Otherwise, any available voice (deterministically chosen).
                    final Voice fallback = fallbackVoiceLocked();
                    if (fallback != null) {
                        mMatchingVoice = fallback;
                        return TextToSpeech.SUCCESS;
                    }
                }
                // No previous voice and no available voices to fall back to.
                return TextToSpeech.ERROR;
        }
        return TextToSpeech.SUCCESS;
    }

    private int selectVoice(SynthesisRequest request) {
        final SharedPreferences prefs = TolerantPreferences.of(mPreferences != null
                ? mPreferences
                : EspeakApp.prefs(mStorageContext));
        final String key = voiceRequestKey(request, prefs);
        final VoiceSelection memo = mLastSelection;
        if (memo != null && memo.key.equals(key)) {
            synchronized (mAvailableVoices) {
                // Re-validate under the monitor: a voice-list rebuild (or
                // onLoadVoice/Language) may have invalidated the memo
                // between our read and taking the lock. Installing it
                // unchecked would resurrect a voice that is no longer in
                // the map, or overwrite the fresh selection with the stale
                // one. Identity on the memo plus identity on the voice:
                // a rebuilt set holds different Voice objects.
                if (memo == mLastSelection && memo.voice != null
                        && mAvailableVoices.get(memo.voice.name) == memo.voice) {
                    mMatchingVoice = memo.voice;
                    return memo.result;
                }
            }
        }
        final int result = selectVoiceUncached(request, prefs);
        final Voice selected;
        synchronized (mAvailableVoices) {
            selected = mMatchingVoice;
        }
        mLastSelection = new VoiceSelection(key, selected, result);
        return result;
    }

    private int selectVoiceUncached(SynthesisRequest request, SharedPreferences prefs) {
        final Locale span = wholeTextLocale(request);
        if (span != null && selectLanguageWithFallback(span.getLanguage(), span.getCountry(),
                span.getVariant()) == TextToSpeech.SUCCESS) {
            return TextToSpeech.SUCCESS;
        }
        final String keyboard = keyboardLanguage(request, prefs);
        if (keyboard != null && selectLanguageWithFallback(keyboard, "", "") == TextToSpeech.SUCCESS) {
            return TextToSpeech.SUCCESS;
        }

        final String name = request.getVoiceName();
        if (name != null && !name.isEmpty()
                && onLoadVoice(name) == TextToSpeech.SUCCESS) {
            return TextToSpeech.SUCCESS;
        }
        // Deliberately fall through when the named voice is unknown rather
        // than returning its error. The framework attaches a voice name to
        // every request -- including the system default one when the client
        // never picked a voice itself -- so a name that has been filtered out
        // of the user's language selection would otherwise fail every
        // request and make selectLanguageWithFallback() below unreachable.
        // The name is a hint; the language cascade decides.
        return selectLanguageWithFallback(request.getLanguage(), request.getCountry(), request.getVariant());
    }

    /**
     * Reports a synthesis failure to the caller.
     *
     * <p>The framework only dispatches an error once {@code done()} follows, and
     * treats a request that returns without calling either as a successful empty
     * utterance, which hides failures from screen readers. So the CAS winner
     * delivers {@code done()} too: errors raised before {@code start()} (no
     * voice, sleep timer, start() itself failing) would otherwise never
     * terminate the client's utterance at all.
     */
    private void reportError(SynthesisCallback callback, int errorCode) {
        final TtsAudioDispatcher dispatcher = mCurrentDispatcher;
        if (dispatcher != null) {
            dispatcher.reportError(errorCode);
        } else if (callback != null && mCallbackDone.compareAndSet(false, true)) {
            callback.error(errorCode);
            callback.done();
        }
    }

    /** Builds the request's audio dispatcher and publishes it for the synth callbacks. */
    private TtsAudioDispatcher newDispatcher(SynthesisCallback callback, AudioOptimizer optimizer,
                                             TextOffsetMap offsetMap, String text, int textOffset) {
        final TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                TtsAudioDispatcher.fromSynthesisCallback(callback),
                optimizer,
                offsetMap,
                text,
                textOffset,
                mOriginalTextLength,
                mIsStopped,
                mCallbackDone,
                () -> mEngineRegistry.stopAll()
        );
        mCurrentDispatcher = dispatcher;
        return dispatcher;
    }

    /**
     * Shared request tail: release any render-ahead piece, note used natural
     * voices and signal completion.
     */
    private void finishUnits(SharedPreferences prefs, List<String> used, NaturalAhead ahead) {
        ahead.discard(); // stopped with the next natural piece still rendering
        PiperVoiceStore.noteUsed(prefs, used);
        finishRequest();
    }

    @Override
    protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
        }
        // One request at a time (see mSynthLock); the reload path never takes it.
        synchronized (mSynthLock) {
            try {
                onSynthesizeTextLocked(request, callback);
            } catch (Throwable t) {
                // Nothing may escape into the framework call: after a
                // successful callback.start() the client waits for done(),
                // so an uncaught throw here hangs the utterance (and every
                // request behind mSynthLock) instead of failing it.
                Log.e(TAG, "Synthesis request failed; reporting an error", t);
                try {
                    reportError(callback, TextToSpeech.ERROR_SERVICE);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void onSynthesizeTextLocked(SynthesisRequest request, SynthesisCallback callback) {
        // Cleared here, not after preprocessing: a stop (screen-reader swipe)
        // arriving while the text is prepared belongs to this request, and
        // clearing the flag later used to erase it - the whole first chunk
        // then rendered before the next item could speak.
        mIsStopped.set(false);
        mCapitalsPitchBoost = 1f;
        mCapitalsBeep = false;
        mNaturalWaitDeadlineNanos = System.nanoTime() + NATURAL_WAIT_MS * 1_000_000L;
        // This request has reported nothing yet, and no earlier request's
        // dispatcher may answer for it: before, an early error (no voice, no
        // text) found the last request's done flag still set and was never
        // sent, and one after an earlier error went to the old callback.
        mCallbackDone.set(false);
        mCurrentDispatcher = null;
        if (selectVoice(request) == TextToSpeech.ERROR) {
            reportError(callback, CheckVoiceData.hasBaseResources(mStorageContext)
                    ? TextToSpeech.ERROR_SERVICE : TextToSpeech.ERROR_NOT_INSTALLED_YET);
            return;
        }

        final Voice voice;
        synchronized (mAvailableVoices) {
            voice = mMatchingVoice;
        }
        if (voice == null) {
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }

        String text = getRequestString(request);
        if (text == null) {
            reportError(callback, TextToSpeech.ERROR_INVALID_REQUEST);
            return;
        }

        // Snapshot: initializeTtsEngine() can swap mEngine on the voices-reload
        // thread while a synthesis is in flight; a null read here used to NPE
        // instead of reporting an error.
        final SpeechSynthesis engine = mEngine;
        if (engine == null) {
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }
        if (engine.getSampleRate() <= 0) {
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }

        // Fast-path empty or whitespace-only utterances: avoid full voice/param setup
        // and JNI overhead for TalkBack spacers, empty lines, and blank elements.
        // A successful empty utterance, never an error, so clients keep working.
        if (VoiceSettings.isBlank(text)) {
            if (callback.start(engine.getSampleRate(), AudioFormat.ENCODING_PCM_16BIT, engine.getChannelCount())
                    != TextToSpeech.SUCCESS) {
                reportError(callback, TextToSpeech.ERROR_SERVICE);
            } else {
                callback.done();
            }
            return;
        }

        mOriginalTextLength = text.length();

        if (DEBUG) {
            Log.i(TAG, "Received synthesis request: {language=\"" + voice.name + "\"}");

            RequestSettings.logSynthesisParams(request.getParams());
        }

        int textOffset = 0;
        if (text.startsWith("<?xml"))
        {
            // eSpeak does not recognise/skip "<?...?>" preprocessing tags,
            // so need to remove these before passing to synthesize. A
            // declaration missing its "?>" is left alone rather than having its
            // first character eaten by a -1 index.
            final int terminator = text.indexOf("?>");
            if (terminator >= 0)
            {
                final int declarationEnd = terminator + 2;
                // Track what was dropped from the front, so that word boundaries can
                // be reported against the text the caller actually passed in. This
                // mirrors what String.trim() strips (anything <= ' ').
                textOffset = declarationEnd;
                while (textOffset < text.length() && text.charAt(textOffset) <= ' ') {
                    textOffset++;
                }
                text = text.substring(declarationEnd).trim();
            }
        }

        // Tolerant: one setting stored with the wrong type must not silence speech.
        final SharedPreferences prefs = TolerantPreferences.of(mPreferences != null
                ? mPreferences
                : EspeakApp.prefs(mStorageContext));
        final VoiceSettings settings = new VoiceSettings(prefs, engine);

        // Speech by app: the calling app's card, if it has one. This app's
        // own requests (previews, Recent speech) have no caller, so they
        // keep the main settings and are never kept as recent speech.
        final String caller = AppCards.callerPackage(this, request.getCallerUid());

        // Sleep timer, once its time has come: reading apps stop, the screen
        // reader never does (it used to mute everything, TalkBack included,
        // leaving a blind user no speech to turn it off with). An error, not
        // silent success: an empty utterance completes at once, so a book
        // reader would race through its pages instead of stopping on one.
        if (caller != null && VoiceSettings.isSleepStopped(prefs) && !AppCards.isScreenReader(this, caller)) {
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }

        settings.setCaller(caller);
        if (caller != null) {
            AppCards.noteCaller(prefs, caller);
            RecentSpeech.record(prefs, text);
        }

        // Languages the user chose for words in other scripts (Settings ->
        // Mixed languages). None chosen leaves eSpeak's own switching.
        final Map<String, String> scriptLanguages = ScriptLanguages.chosen(prefs);
        engine.setScriptLanguages(scriptLanguages);
        // Read here, not only on the natural-voice path: the text steps
        // (emoji names) and the eSpeak path split by language too, and saw
        // whatever the last natural-voice request had set.
        LatinLanguageDetector.setEnabled(VoiceSettings.isDetectLatinLanguages(prefs));

        // Detect SSML before normalizing. Real markup is ASCII, which NFKC
        // leaves untouched, but normalization can turn lookalikes such as a
        // fullwidth "＜ｓｐｅａｋ" into "<speak", and plain text must not
        // switch into SSML parsing because of that.
        final boolean isSsml = text.startsWith("<speak");

        // Accumulated map from the text as of each step back to the text the
        // caller supplied, so word-boundary offsets survive every step below
        // that can change the text's length. See TextOffsetMap.
        TextOffsetMap offsetMap = null;

        final PiperVoiceStore.Installed natural = isSsml ? null
                : PiperVoiceStore.resolve(mStorageContext, prefs, voice);
        final boolean naturalOnly = PiperVoiceStore.naturalOnly(mStorageContext, prefs);
        if (naturalOnly && natural != null) {
            mNaturalWaitDeadlineNanos += (NATURAL_ONLY_WAIT_MS - NATURAL_WAIT_MS) * 1_000_000L;
            mPiper.preload(natural.key, natural.model(), natural.config);
        }
        final String originalText = text;
        TextPreprocessor.Result prep = TextPreprocessor.process(
                text, voice, settings, isSsml, offsetMap, mStorageContext, natural != null);
        text = prep.text;
        offsetMap = prep.offsetMap;
        final boolean isSingleCharacterUtterance = prep.isSingleCharacterUtterance;

        // Who reads each part (RunPlan): natural voices where the user chose
        // one and it is in memory, eSpeak for the rest. SSML stays with
        // eSpeak (Piper has no markup support), and so, by default, do single
        // characters: character navigation is where a screen reader user
        // notices latency most.
        final boolean singleCapital = isSingleCharacterUtterance
                && isSingleUpperLetter(originalText);
        // "Say capital" on a natural voice of another language: the natural
        // path could only prefix the English word, read with that voice's
        // phonemes. eSpeak says "capital" in the voice's own language (as
        // without natural voices), so it reads such a letter.
        final boolean espeakSaysCapital = !naturalOnly && singleCapital && natural != null
                && settings.getCapitals() == 2 && !"eng".equals(natural.languageKey());
        final boolean espeakOnly = isSsml || !PiperVoiceStore.isEnabled(prefs) || voice.isScriptVariant()
                || (!naturalOnly && settings.isAppEspeakOnly())
                || (!naturalOnly && isSingleCharacterUtterance && PiperVoiceStore.espeakForCharacters(prefs))
                || espeakSaysCapital;
        // Language detection also works with eSpeak alone: "Detect the
        // language of each sentence" (Arabic, Cyrillic, Bengali, Devanagari
        // script) and "Recognise European languages" split the text and each
        // part is read by its language's eSpeak voice. Before 2026-10-29 the
        // European one did nothing without natural voices.
        final boolean detectOnly = espeakOnly && !isSsml && !voice.isScriptVariant()
                && !isSingleCharacterUtterance
                && ((VoiceSettings.isDetectScriptLanguages(prefs) && hasDetectableScript(text))
                        || (VoiceSettings.isDetectLatinLanguages(prefs) && hasLatinLetter(text)));
        // Capitals on a natural voice, character navigation: eSpeak's native
        // Capitals parameter (pitch raise / beep / "capital") only exists in
        // its wavegen, which the natural path never runs - a capital read by
        // a natural voice sounded exactly like a lowercase one. Mode >= 3
        // raises pitch there (3 = eSpeak's default raise of 20); here it
        // shifts the natural pitch by as many 1/100 octaves. Mode 1 beeps, mode 2
        // says the word (prefixed below, once the voice is actually loaded;
        // English voices only - other languages went to eSpeak above).
        // Running text (scope = all) keeps eSpeak's per-word treatment only.
        final int capitalsMode = singleCapital && !espeakOnly ? settings.getCapitals() : 0;
        if (capitalsMode >= 3) {
            // eSpeak's own rule (translate.c): 3 means a raise of 20, larger
            // values are the raise itself, in pitch-setting points; on a
            // natural voice a point is the same 1/100 octave step
            // RequestSettings.naturalPitch uses.
            final int raise = capitalsMode == 3 ? 20 : capitalsMode;
            mCapitalsPitchBoost = (float) Math.pow(2.0, raise / 100.0);
        } else if (capitalsMode == 1) {
            mCapitalsBeep = true;
        } else if (capitalsMode == 2 && natural != null) {
            if (mPiper.getLoaded(natural.key) == null && mPiper.isLoading(natural.key)) {
                final long remainingMs =
                        (mNaturalWaitDeadlineNanos - System.nanoTime()) / 1_000_000L;
                if (remainingMs > 0) {
                    mPiper.awaitLoaded(natural.key, remainingMs, mIsStopped::get);
                }
            }
            if (mPiper.getLoaded(natural.key) != null) {
                text = "capital " + text;
                if (offsetMap != null) {
                    offsetMap = offsetMap.prependBoundary(8);
                }
            }
        }
        final List<SynthUnit> units = espeakOnly && !detectOnly ? buildUnits(text, voice, isSsml)
                : planUnits(buildUnits(text, voice, false), voice, detectOnly ? null : natural, prefs, settings,
                        scriptLanguages, detectOnly);
        final Bundle requestParams = request.getParams();
        if (requestParams != null && requestParams.getBoolean(PARAM_SHOW_PLAN)) {
            recordPlan(units);
        }
        engine.Options.setValue((settings.isSmoothHarmonicsEnabled() ? 1 : 0)
                | (settings.isBetterPronunciationEnabled() ? 2 : 0));
        if (natural != null && !espeakOnly) {
            final PiperModel model = mPiper.getLoaded(natural.key);
            // All of it natural: the request's own voice speaks, at its rate.
            // Otherwise the eSpeak path below reads the rest and hands the
            // natural parts to their voices (resampled to eSpeak's rate).
            if (model != null && allNatural(units)) {
                synthesizeNatural(request, callback, engine, settings, prefs, voice, model, units, text,
                        offsetMap, textOffset, isSingleCharacterUtterance);
                return;
            }
            // Not loaded yet: eSpeak speaks this one while it loads.
            if (model == null) {
                mPiper.preload(natural.key, natural.model(), natural.config);
            }
        }

        mCallback = callback;
        mCallbackDone.set(false);
        int sampleRate = engine.getSampleRate();
        if (sampleRate <= 0) {
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }
        int startStatus = mCallback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, engine.getChannelCount());
        if (startStatus != TextToSpeech.SUCCESS) {
            mCallback = null;
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }
        mAudioOptimizer = settings.createAudioOptimizer(sampleRate, RequestSettings.effectiveRate(settings, request), isSingleCharacterUtterance);
        final TtsAudioDispatcher dispatcher =
                newDispatcher(callback, mAudioOptimizer, offsetMap, text, textOffset);
        // Parsed once: getVoiceVariant() re-reads SharedPreferences and
        // re-splits the stored string, and it was previously called at every
        // setVoice() site below (up to 3x per request, more when chunked).
        final VoiceVariant voiceVariant = settings.getVoiceVariant();
        engine.setVoice(voice, voiceVariant);

        final int pitch = RequestSettings.effectivePitch(settings, request);

        // Optional accessibility aid (espeak-ng community issue #1658): widen
        // the pitch rise on questions/exclamations for hard-of-hearing
        // listeners. Boosts PitchRange (inflection magnitude) rather than
        // Pitch (which would shift the whole register) - this amplifies
        // whatever rise the engine's own intonation model already produces
        // for the sentence instead of adding a separate mechanism. Scoped
        // per full utterance, same as Capitals-pitch below: a screen reader
        // normally calls onSynthesizeText once per sentence already, so a
        // mixed multi-sentence request only sees this if it ends in ?/!.
        int pitchRange = settings.getPitchRange();
        final String intonationStyle = settings.getIntonationStyle();
        if (VoiceSettings.INTONATION_FLAT.equals(intonationStyle)) {
            pitchRange = Math.min(15, pitchRange / 3);
            engine.Intonation.setValue(3);
        } else if (VoiceSettings.INTONATION_EXPRESSIVE.equals(intonationStyle)) {
            int maxRange = engine.PitchRange.getMaxValue();
            pitchRange = Math.min(maxRange, pitchRange + Math.max(5, pitchRange / 4));
            engine.Intonation.setValue(1);
        } else {
            engine.Intonation.setValue(0);
        }
        if (!isSsml && settings.isEmphasizeQuestionsEnabled() && TextPreprocessor.endsWithQuestionOrExclamation(text)) {
            int max = engine.PitchRange.getMaxValue();
            pitchRange = Math.min(max, pitchRange + Math.max(1, pitchRange / 5));
        }
        engine.PitchRange.setValue(pitchRange);

        final int targetVolume = RequestSettings.effectiveVolume(settings, request);
        final int rate = RequestSettings.effectiveRate(settings, request);
        RequestSettings.setProsody(engine, prefs, PiperVoiceStore.languageKey(voice.locale), rate, pitch, targetVolume,
                settings.isRateBoostEnabled());

        if (isSsml) {
            engine.Punctuation.setValue(settings.getPunctuationLevel());
            engine.setPunctuationCharacters(settings.getPunctuationCharacters());
        } else {
            // NVDA architecture: the Java layer (NvdaSymbolProcessor, driven
            // by the same preset) owns symbol pronunciation, so the engine
            // must stay silent on punctuation or every symbol would announce
            // twice. Code-reading mode needs no engine override either: the
            // Java pass simply runs at ALL.
            engine.Punctuation.setValue(SpeechSynthesis.PUNCT_NONE);
            engine.setPunctuationCharacters(null);
        }
        // Announcing capitalization: character navigation only by default, or all reading if enabled.
        boolean applyCapitals = isSingleCharacterUtterance || settings.isCapitalsScopeAll();
        engine.Capitals.setValue(applyCapitals ? settings.getCapitals() : 0);
        engine.WordGap.setValue(settings.getWordGap());
        engine.PauseScale.setValue(settings.getPauseScale());

        // No setVoice() for the units: the call at the top of setup already
        // applied this exact voice+variant (SpeechSynthesis memoizes it),
        // and re-applying cost a full native dictionary reload per call.
        final List<String> naturalUsed = new ArrayList<>();
        final PiperEngine.Params naturalParams = RequestSettings.naturalParams(settings, request, prefs);
        if (mCapitalsPitchBoost != 1f) {
            naturalParams.pitch = Math.max(0.5f, Math.min(2.0f,
                    naturalParams.pitch * mCapitalsPitchBoost));
        }
        final NaturalAhead ahead = new NaturalAhead(naturalPhonemizer(engine, voice),
                naturalParams, settings, request, prefs, naturalUsed);

        // One plain unit in the request's own voice takes the direct path; a
        // whole text in another language (all Marathi, all Ukrainian) is one
        // unit too, but in that language's voice. A unit after a dictionary
        // entry's marks (ReadIn, own language) does not start the text.
        if (units.isEmpty()) {
            // Preprocessing emptied the text and planning kept nothing
            // (planUnits now re-adds an empty unit, but never index blindly):
            // a successful empty utterance, like the blank fast path above.
            ahead.discard();
            finishRequest();
            return;
        }
        if (units.size() > 1 || units.get(0).isEarcon() || units.get(0).model != null
                || units.get(0).voice != voice || units.get(0).base != 0) {
            mSegmentsRemaining.set(units.size());
            String lastLanguage = null;
            try {
                for (int ui = 0; ui < units.size(); ui++) {
                    if (mIsStopped.get()) {
                        break;
                    }
                    final SynthUnit unit = units.get(ui);
                    if (!unit.isEarcon()) {
                        RequestSettings.writeSwitchCue(dispatcher, prefs, lastLanguage, unit.language, sampleRate,
                                engine.getChannelCount(), targetVolume);
                        lastLanguage = unit.language;
                    }
                    dispatcher.setChunkContext(unit.base, dispatcher.getRequestFrames());
                    if (unit.isEarcon()) {
                        dispatcher.writeAudio(Earcons.pcm(unit.text.charAt(0),
                                sampleRate, engine.getChannelCount(), targetVolume));
                        segmentFinished();
                        continue;
                    }
                    if (unit.model != null) {
                        final int next = ui + 1;
                        final long framesBefore = dispatcher.getRequestFrames();
                        try {
                            final PiperEngine.Prepared prepared = ahead.take(units, ui);
                            if (prepared != null) {
                                playAt(prepared, dispatcher.asPiperOutput(), sampleRate,
                                        () -> ahead.prepare(units, next));
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "Natural voice " + unit.modelKey + " failed; eSpeak reads it", t);
                        }
                        if (dispatcher.getRequestFrames() > framesBefore || mIsStopped.get()) {
                            // The natural voice spoke (some of) this unit: what
                            // was spoken stands. Falling through would re-read
                            // the whole unit with eSpeak, repeating the chunks
                            // already heard. A run that produced nothing (null
                            // prepare, zero frames) does fall through.
                            segmentFinished();
                            continue;
                        }
                    }
                    // A natural voice speaking next renders while eSpeak speaks.
                    ahead.prepare(units, ui + 1);
                    try {
                        if (!speakUnitWithEspeak(engine, unit, voiceVariant, rate, pitch, targetVolume,
                                settings.isRateBoostEnabled(), prefs)) {
                            // Native refusal: no completion callback will come,
                            // so end the segment here (the frames check before
                            // finishUnits reports it if nothing was spoken).
                            Log.w(TAG, "Native synthesis refused a chunk in " + unit.language);
                            segmentFinished();
                        }
                    } catch (Throwable t) {
                        // One bad chunk (mixed-script edge case) must never kill
                        // the whole request or hang the service — skip and continue.
                        // Logged unconditionally: a dead engine must be visible
                        // in release logs, not only in debug builds.
                        Log.w(TAG, "Chunk synth failed, skipping", t);
                        segmentFinished();
                    }
                }
            } finally {
                // An exception escaping the loop (switch cue, earcon) must
                // not strand a render-ahead piece: its RunOptions would
                // never close. discard() is idempotent; finishUnits calls
                // it again on the normal path.
                ahead.discard();
            }
        } else {
            mSegmentsRemaining.set(1);
            dispatcher.setChunkContext(units.isEmpty() ? 0 : units.get(0).base, 0);
            try {
                if (!mIsStopped.get()) {
                    // Marks left only after the text (an empty match) shift no word.
                    if (!engine.synthesize(com.animeshahilya.espeakng.text.ReadIn.strip(text), isSsml)) {
                        reportError(callback, TextToSpeech.ERROR_SERVICE);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Synth failed", t);
                reportError(callback, TextToSpeech.ERROR_SERVICE);
            }
        }

        // Guaranteed terminal callback: if neither onSynthDataComplete() nor
        // reportError() has signaled completion yet (e.g. native synthesis
        // error, empty string, or early stop), finalize here so the framework
        // is never hung waiting for the request to end.
        //
        // But total silence over real text is a failure, not an empty
        // utterance: a native refusal produces no callback and no audio, and
        // finishUnits alone would report it to the client as success.
        if (!mIsStopped.get() && dispatcher.getRequestFrames() == 0) {
            for (SynthUnit unit : units) {
                if (!unit.isEarcon() && !VoiceSettings.isBlank(unit.text)) {
                    reportError(callback, TextToSpeech.ERROR_SERVICE);
                    break;
                }
            }
        }
        finishUnits(prefs, naturalUsed, ahead);
    }

    /**
     * Zero-hang watchdog: never hand an engine one giant buffer. Anything
     * over the chunk limit is split at clause boundaries, so rapid swipes
     * just queue short bounded units instead of one unbounded synth call.
     * SSML is never chunked: splitting markup across units would corrupt
     * it. Punctuation sounds: each marker becomes a unit of its own, played
     * as a tone between the pieces of speech around it. Text a dictionary
     * entry reads in another language ({@link com.animeshahilya.espeakng.text.ReadIn})
     * is a unit of its own in that language's eSpeak voice, its marks dropped.
     */
    private List<SynthUnit> buildUnits(String text, Voice voice, boolean isSsml) {
        final List<SynthUnit> units = new ArrayList<>();
        if (isSsml) {
            units.add(new SynthUnit(text, voice, 0));
            return units;
        }
        final String own = PiperVoiceStore.languageKey(voice.locale);
        String readIn = null; // a marked span can cross a watchdog chunk
        int base = 0;
        for (String chunk : TextPreprocessor.chunkForWatchdog(text)) {
            int start = 0;
            for (int i = 0; i <= chunk.length(); i++) {
                final char c = i < chunk.length() ? chunk.charAt(i) : 0;
                if (i < chunk.length() && !Earcons.isMarker(c)
                        && !com.animeshahilya.espeakng.text.ReadIn.isMark(c)) {
                    continue;
                }
                if (i > start) {
                    String piece = chunk.substring(start, i);
                    units.add(readIn == null ? new SynthUnit(piece, voice, base)
                            : new SynthUnit(piece, findVoiceForLanguage(readIn, voice), base, readIn));
                    base += piece.codePointCount(0, piece.length());
                }
                start = i + 1;
                if (i == chunk.length()) {
                    break;
                }
                if (Earcons.isMarker(c)) {
                    units.add(new SynthUnit(chunk.substring(i, i + 1), voice, base));
                } else if (com.animeshahilya.espeakng.text.ReadIn.isOpen(c)) {
                    final String language = com.animeshahilya.espeakng.text.ReadIn.languageAt(chunk, i);
                    if (language != null) {
                        // Its own language: nothing to switch.
                        readIn = language.equals(own) ? null : language;
                        i += com.animeshahilya.espeakng.text.ReadIn.OPEN_LENGTH - 1;
                        base += com.animeshahilya.espeakng.text.ReadIn.OPEN_LENGTH - 1;
                        start = i + 1;
                    }
                } else if (com.animeshahilya.espeakng.text.ReadIn.isClose(c)) {
                    readIn = null;
                }
                base++;
            }
        }
        if (units.isEmpty()) {
            units.add(new SynthUnit("", voice, 0));
        }
        return units;
    }

    /**
     * Speaks a request with a Piper voice. Same text pipeline, same units
     * (watchdog chunks, earcons), same callback plumbing as eSpeak -
     * word ranges, audio optimizer and stop all behave the
     * same - only the audio comes from the neural model, phonemized by this
     * fork's own eSpeak rules.
     */
    private void synthesizeNatural(SynthesisRequest request, SynthesisCallback callback,
                                   final SpeechSynthesis engine, VoiceSettings settings,
                                   SharedPreferences prefs, final Voice voice,
                                   PiperModel model, List<SynthUnit> units, String text,
                                   TextOffsetMap offsetMap, int textOffset,
                                   boolean isSingleCharacterUtterance) {
        final int sampleRate = model.config.sampleRate;
        mCallback = callback;
        mCallbackDone.set(false);
        if (callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
            mCallback = null;
            reportError(callback, TextToSpeech.ERROR_SERVICE);
            return;
        }
        mAudioOptimizer = settings.createAudioOptimizer(sampleRate, RequestSettings.effectiveRate(settings, request), isSingleCharacterUtterance);
        final TtsAudioDispatcher dispatcher =
                newDispatcher(callback, mAudioOptimizer, offsetMap, text, textOffset);

        final int targetVolume = RequestSettings.effectiveVolume(settings, request);
        final PiperEngine.Params params = RequestSettings.naturalParams(settings, request, prefs);
        if (mCapitalsPitchBoost != 1f) {
            params.pitch = Math.max(0.5f, Math.min(2.0f, params.pitch * mCapitalsPitchBoost));
        }
        final PiperEngine.Phonemizer phonemizer = naturalPhonemizer(engine, voice);
        final PiperEngine.Output output = dispatcher.asPiperOutput();
        final List<String> used = new ArrayList<>();
        // Blank pieces (spacing between units) have nothing to say.
        final List<SynthUnit> pieces = new ArrayList<>();
        for (SynthUnit unit : units) {
            if (!VoiceSettings.isBlank(unit.text)) {
                pieces.add(unit);
            }
        }

        final NaturalAhead ahead = new NaturalAhead(phonemizer, params, settings, request, prefs, used);
        if (mCapitalsBeep) {
            dispatcher.writeAudio(Earcons.switchCue(Earcons.CUE_TONE, sampleRate, 1, targetVolume));
        }
        try {
            String lastLanguage = null;
            for (int i = 0; i < pieces.size(); i++) {
                if (mIsStopped.get()) {
                    break;
                }
                final SynthUnit piece = pieces.get(i);
                if (!piece.isEarcon()) {
                    RequestSettings.writeSwitchCue(dispatcher, prefs, lastLanguage, piece.language, sampleRate, 1, targetVolume);
                    lastLanguage = piece.language;
                }
                dispatcher.setChunkContext(piece.base, dispatcher.getRequestFrames());
                if (piece.isEarcon()) {
                    final byte[] tone = Earcons.pcm(piece.text.charAt(0), sampleRate, 1, targetVolume);
                    dispatcher.writeAudio(tone);
                    continue;
                }
                final long framesBefore = dispatcher.getRequestFrames();
                PiperEngine.Prepared prepared = null;
                try {
                    prepared = ahead.take(pieces, i);
                    if (prepared != null) {
                        final int next = i + 1;
                        playAt(prepared, output, sampleRate, () -> ahead.prepare(pieces, next));
                    } else {
                        Log.w(TAG, "Natural voice " + piece.modelKey + " could not phonemize; eSpeak reads it");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Natural voice " + piece.modelKey + " failed; eSpeak reads it", t);
                }
                if (!mIsStopped.get() && (prepared == null || dispatcher.getRequestFrames() == framesBefore)) {
                    // Could not phonemize, failed, or produced nothing: eSpeak
                    // reads the piece (resampled if needed) instead of silence.
                    speakWithEspeakFallback(engine, settings, request, prefs, piece,
                            sampleRate, targetVolume, dispatcher);
                }
            }
        } catch (Throwable t) {
            // A model failure mid-request: whatever was spoken stands, the
            // request ends cleanly, and the next one retries.
            Log.e(TAG, "Natural voice synthesis failed", t);
            if (dispatcher.getRequestFrames() == 0) {
                ahead.discard();
                reportError(callback, TextToSpeech.ERROR_SYNTHESIS);
                return;
            }
        }
        if (!mIsStopped.get() && dispatcher.getRequestFrames() == 0 && !pieces.isEmpty()) {
            // Every piece fell through (unphonemizable at a mismatched
            // rate): silence here is a failure, not an empty utterance.
            ahead.discard();
            reportError(callback, TextToSpeech.ERROR_SYNTHESIS);
            return;
        }
        finishUnits(prefs, used, ahead);
    }

    /**
     * Speaks one unit with eSpeak: its voice, then prosody (the rate must be
     * set after the voice - eSpeak works out speed only then, so a voice
     * file's own "speed", Ukrainian 80, would otherwise stick for this and
     * the next voice), with the unit's language card.
     *
     * @return false when the native engine refused the text (no audio follows)
     */
    private boolean speakUnitWithEspeak(SpeechSynthesis engine, SynthUnit unit, VoiceVariant variant,
                                        int rate, int pitch, int volume, boolean rateBoost,
                                        SharedPreferences prefs) {
        engine.setVoice(unit.voice, variant);
        RequestSettings.setProsody(engine, prefs, unit.language, rate, pitch, volume, rateBoost);
        return engine.synthesize(unit.text, false);
    }

    /**
     * Speaks one unit with eSpeak into the current dispatcher, for a natural
     * piece that could not be phonemized, failed, or produced nothing. Resamples
     * eSpeak's 22050 Hz PCM when the natural request runs at another rate (24 kHz
     * or 16 kHz) and suppresses segment-completion so remaining pieces continue.
     */
    private void speakWithEspeakFallback(SpeechSynthesis engine, VoiceSettings settings,
                                         SynthesisRequest request, SharedPreferences prefs,
                                         SynthUnit unit, int requestRate, int targetVolume,
                                         TtsAudioDispatcher dispatcher) {
        final int engineRate = engine.getSampleRate();
        final PcmResampler.Output resampler = engineRate != requestRate
                ? new PcmResampler.Output(dispatcher.asPiperOutput(), engineRate, requestRate) : null;
        mEspeakFallbackScale = engineRate > 0 ? (double) requestRate / engineRate : 1.0;
        mEspeakFallbackOutput = resampler;
        mEspeakFallbackActive = true;
        try {
            if (!speakUnitWithEspeak(engine, unit, settings.getVoiceVariant(),
                    RequestSettings.effectiveRate(settings, request),
                    RequestSettings.effectivePitch(settings, request),
                    targetVolume, settings.isRateBoostEnabled(), prefs)) {
                Log.w(TAG, "Native synthesis refused a natural piece in " + unit.language);
            }
            if (resampler != null) {
                resampler.finish();
            }
        } catch (Throwable t) {
            Log.w(TAG, "eSpeak fallback for a natural piece failed", t);
        } finally {
            mEspeakFallbackActive = false;
            mEspeakFallbackOutput = null;
            mEspeakFallbackScale = 1.0;
        }
    }

    /** {@link PiperEngine#play} into a request at {@code rate}, resampled where the voice's differs. */
    private int playAt(PiperEngine.Prepared prepared, PiperEngine.Output output, int rate,
                       Runnable lastRendered) throws ai.onnxruntime.OrtException {
        if (prepared.model.config.sampleRate == rate) {
            return mPiper.play(prepared, output, lastRendered);
        }
        final PcmResampler.Output converted =
                new PcmResampler.Output(output, prepared.model.config.sampleRate, rate);
        mPiper.play(prepared, converted, lastRendered);
        return converted.finish();
    }

    /**
     * The next natural-voice piece of a request, rendering while the current
     * one plays (see {@link PiperEngine.Prepared}). Holds at most one.
     */
    private final class NaturalAhead {
        private final PiperEngine.Phonemizer phonemizer;
        private final PiperEngine.Params params;
        private final VoiceSettings settings;
        private final SynthesisRequest request;
        private final SharedPreferences prefs;
        private final List<String> used;
        private PiperEngine.Prepared prepared;
        private int preparedIndex = -1;
        /** The request's pitch and volume; each piece scales its own copy by its language card. */
        private final float basePitch;
        private final float baseVolume;

        NaturalAhead(PiperEngine.Phonemizer phonemizer, PiperEngine.Params params,
                     VoiceSettings settings, SynthesisRequest request, SharedPreferences prefs,
                     List<String> used) {
            this.phonemizer = phonemizer;
            this.params = params;
            this.basePitch = params.pitch;
            this.baseVolume = params.volume;
            this.settings = settings;
            this.request = request;
            this.prefs = prefs;
            this.used = used;
        }

        /** Starts the first natural piece at or after {@code from}, unless one is waiting. */
        void prepare(List<SynthUnit> units, int from) {
            if (prepared != null || mIsStopped.get()) {
                return;
            }
            for (int i = from; i < units.size(); i++) {
                final SynthUnit unit = units.get(i);
                if (unit.model != null) {
                    try {
                        prepared = start(unit);
                        preparedIndex = i;
                    } catch (ai.onnxruntime.OrtException e) {
                        // take() starts it again in its turn, and reports a failure then.
                        Log.w(TAG, "Natural voice " + unit.modelKey + " not prepared ahead", e);
                    }
                    return;
                }
                if (!unit.isEarcon()) {
                    return; // eSpeak speaks next: it starts at once
                }
            }
        }

        /** The piece at {@code index}: the one prepared ahead, or started now. */
        PiperEngine.Prepared take(List<SynthUnit> units, int index) throws ai.onnxruntime.OrtException {
            if (prepared != null && preparedIndex == index) {
                final PiperEngine.Prepared p = prepared;
                prepared = null;
                return p;
            }
            discard();
            return start(units.get(index));
        }

        private PiperEngine.Prepared start(SynthUnit unit) throws ai.onnxruntime.OrtException {
            RequestSettings.forVoice(params, settings, request, prefs, unit.modelKey);
            params.speed *= LanguageCards.factor(prefs, unit.language, LanguageCards.SPEED);
            params.pitch = Math.max(0.5f, Math.min(2.0f,
                    basePitch * LanguageCards.factor(prefs, unit.language, LanguageCards.PITCH)));
            params.volume = baseVolume * LanguageCards.factor(prefs, unit.language, LanguageCards.VOLUME);
            if (!used.contains(unit.modelKey)) {
                used.add(unit.modelKey);
            }
            return mPiper.prepare(unit.model, unit.text, phonemizer, SpeechSynthesis::sonicStream,
                    params);
        }

        void discard() {
            if (prepared != null) {
                mPiper.discard(prepared);
                prepared = null;
            }
        }
    }

    /**
     * The config's eSpeak voice first (what the model was trained on); if
     * this fork lacks it, the eSpeak voice of the same language.
     */
    private static PiperEngine.Phonemizer naturalPhonemizer(final SpeechSynthesis engine, final Voice voice) {
        return (espeakVoice, unitText, ties) -> {
            String raw = engine.phonemizeForPiper(espeakVoice, unitText, ties);
            if (raw == null && voice.name != null && !voice.name.equals(espeakVoice)
                    && !espeakVoice.startsWith("/")) { // a Japanese voice reads with its dictionary only
                raw = engine.phonemizeForPiper(voice.name, unitText, ties);
            }
            return raw;
        };
    }

    /** No natural voice is ever chosen for it ("no linguistic content"): eSpeak reads such runs. */
    private static final String ESPEAK_ONLY = "zxx";

    /**
     * {@link LanguageRuns#split}, plus digits taken out of runs whose natural
     * voice reads letters and has no number words for its language (ICU
     * spells out Hindi, Gujarati, Tamil, Nepali and English, not Kannada,
     * Telugu, Bengali, Marathi...): those voices skipped them, so "ಸಮಯ 10:30" lost its time.
     * eSpeak reads them in the request's language instead.
     */
    private List<LanguageRuns.Run> naturalRuns(String text, String own,
                                               Map<UnicodeScript, String> runLanguages,
                                               String numbers, SharedPreferences prefs) {
        final String sensitivity = ScriptLanguages.switchingSensitivity(prefs);
        // A SYSPIN/Rasa voice reads only its own script's letters: words in
        // another script must not be folded into it, or they go unspoken.
        final PiperVoiceStore.Installed ownNatural = PiperVoiceStore.assignedFor(mStorageContext, prefs, own);
        // Each foreign language's card can set its own sensitivity.
        final List<LanguageRuns.Run> runs = LanguageRuns.split(text, own, runLanguages, numbers, language -> {
            final String card = LanguageCards.switchAt(prefs, language);
            return card.isEmpty() ? sensitivity : card;
        }, ownNatural != null && !ownNatural.config.usesEspeak(), VoiceSettings.isDetectScriptLanguages(prefs));
        List<LanguageRuns.Run> out = null;
        for (int i = 0; i < runs.size(); i++) {
            final LanguageRuns.Run run = runs.get(i);
            final PiperVoiceStore.Installed natural =
                    PiperVoiceStore.assignedFor(mStorageContext, prefs, run.language);
            if (!RequestSettings.needsDigitHelp(natural) || !AsciiUtils.hasDigit(run.text)) {
                if (out != null) {
                    out.add(run);
                }
                continue;
            }
            if (out == null) {
                out = new ArrayList<>(runs.subList(0, i));
            }
            out.addAll(LanguageRuns.splitDigits(run, ESPEAK_ONLY));
        }
        return out != null ? out : runs;
    }

    /**
     * The units with each part given its reader ({@link RunPlan}): a run in
     * another language (Hindi inside English) goes to that language's
     * natural voice when one is chosen and loaded, and so does one in the
     * request's own language; the rest stays with eSpeak in the voice that
     * reads its language (eSpeak switches by alphabet itself, but not into
     * every language: {@link LanguageRuns#espeakReadsItself}). The first use
     * of a voice starts loading it and eSpeak reads that run meanwhile.
     * Natural-voice switching off: only the digits a letter-reading voice
     * cannot read leave it.
     */
    private List<SynthUnit> planUnits(List<SynthUnit> units, final Voice voice,
                                      final PiperVoiceStore.Installed ownNatural, final SharedPreferences prefs,
                                      VoiceSettings settings, Map<String, String> scriptLanguages,
                                      final boolean espeakOnly) {
        final boolean naturalSwitching = ScriptLanguages.naturalSwitching(prefs) && !espeakOnly;
        final Map<UnicodeScript, String> runLanguages = naturalSwitching || espeakOnly
                ? ScriptLanguages.runLanguages(scriptLanguages) : null;
        final String own = PiperVoiceStore.languageKey(voice.locale);
        final String numbers = naturalSwitching ? RequestSettings.numbersRunLanguage(settings, own) : null;
        final boolean digitHelp = RequestSettings.needsDigitHelp(ownNatural);
        final Map<String, PiperVoiceStore.Installed> chosen = new HashMap<>();
        // The language a dictionary entry asked for in the unit being planned:
        // its own voice reads it, whatever the language's card says for text
        // inside other text, and eSpeak in that language even where eSpeak
        // would read it by itself (French words in English).
        final String[] readIn = {null};
        final Voice[] unitVoice = {null};
        // One deadline per request (set in onSynthesizeTextLocked and shared
        // with the capitals wait above): the total wait is NATURAL_WAIT_MS,
        // not per call site.
        final long waitDeadlineNanos = mNaturalWaitDeadlineNanos;
        // A one-voice phone still loading this language's own natural voice
        // must not evict it for another language's.
        final boolean mayPreload = mPiper.keepsSeveralLoaded() || ownNatural == null;
        final boolean naturalOnly = ownNatural != null && PiperVoiceStore.naturalOnly(mStorageContext, prefs);
        final RunPlan.Readers<Voice> readers = new RunPlan.Readers<Voice>() {
            @Override
            public String naturalFor(String language) {
                if (espeakOnly) {
                    return null;
                }
                final PiperVoiceStore.Installed v = language.equals(own) ? ownNatural
                        : PiperVoiceStore.assignedFor(mStorageContext, prefs, language);
                if (v == null) {
                    return null;
                }
                chosen.put(v.key, v);
                return v.key;
            }

            @Override
            public boolean isLoaded(String key) {
                if (mPiper.getLoaded(key) != null) {
                    return true;
                }
                if (naturalOnly && mayPreload) {
                    preload(key);
                }
                // A voice whose load is already in flight (bind, assignment,
                // an earlier run) gets a bounded chance to finish before
                // this run falls back to eSpeak: the first mixed utterance
                // otherwise speaks its second language with eSpeak and only
                // the second identical read gets the natural voice. One
                // deadline for the whole planning pass, so several loading
                // voices cannot stack their waits.
                final long remainingMs =
                        (waitDeadlineNanos - System.nanoTime()) / 1_000_000L;
                return remainingMs > 0
                        && mPiper.awaitLoaded(key, remainingMs, mIsStopped::get) != null;
            }

            @Override
            public void preload(String key) {
                final PiperVoiceStore.Installed v = chosen.get(key);
                mPiper.preload(v.key, v.model(), v.config);
            }

            @Override
            public Voice espeakVoiceFor(String language) {
                return language.equals(readIn[0]) ? unitVoice[0]
                        : espeakVoiceForRun(language, own, voice, runLanguages);
            }

            @Override
            public String whenMixed(String language) {
                if (espeakOnly || language.equals(readIn[0])) {
                    return RunPlan.MIXED_DEFAULT;
                }
                final boolean ownReadsOthers = ownNatural == null || ownNatural.config.usesEspeak();
                String mixed = LanguageCards.whenMixed(prefs, language);
                if (naturalOnly) {
                    mixed = RunPlan.withoutEspeak(mixed, mayPreload && naturalFor(language) != null, ownReadsOthers);
                }
                if (mixed.isEmpty() || RunPlan.MIXED_ESPEAK.equals(mixed)) {
                    return mixed;
                }
                if (RunPlan.MIXED_SURROUNDING.equals(mixed)) {
                    // A letter-reading voice (SYSPIN/Rasa) cannot read another
                    // script: its words would go unspoken.
                    return ownReadsOthers
                            ? mixed : RunPlan.MIXED_DEFAULT;
                }
                final PiperVoiceStore.Installed v = PiperCrashGuard.isSuspended(prefs, mixed) ? null
                        : PiperVoiceStore.find(mStorageContext, mixed);
                if (v == null) {
                    return RunPlan.MIXED_DEFAULT; // deleted or suspended since it was chosen
                }
                chosen.put(v.key, v);
                return v.key;
            }
        };
        final boolean espeakLetters = !naturalOnly && PiperVoiceStore.espeakForCharacters(prefs);
        final List<SynthUnit> out = new ArrayList<>();
        for (SynthUnit unit : units) {
            if (unit.isEarcon()) {
                out.add(unit);
                continue;
            }
            readIn[0] = unit.readIn;
            unitVoice[0] = unit.voice;
            final LanguageRuns.Run whole = new LanguageRuns.Run(0, unit.text, own);
            final List<LanguageRuns.Run> runs = unit.readIn != null
                    ? Collections.singletonList(new LanguageRuns.Run(0, unit.text, unit.readIn))
                    : espeakOnly ? LanguageRuns.detectedRuns(unit.text, own, runLanguages,
                            VoiceSettings.isDetectScriptLanguages(prefs))
                    : naturalSwitching
                    ? naturalRuns(unit.text, own, runLanguages, numbers, prefs)
                    : digitHelp ? LanguageRuns.splitDigits(whole, ESPEAK_ONLY)
                    : Collections.singletonList(whole);
            final List<RunPlan.Segment<Voice>> segments =
                    RunPlan.plan(runs, own, readers, espeakLetters, mayPreload);
            if (segments.isEmpty()) {
                // Preprocessing can empty a unit (emoji ignored, dictionary
                // rule replacing everything); LanguageRuns.split("") is
                // empty, so planning produced nothing. Keep the empty unit:
                // the sink below indexes units.get(0).
                out.add(new SynthUnit(unit.text, voice, unit.base, null, null, own, unit.runs));
            }
            for (RunPlan.Segment<Voice> seg : segments) {
                out.add(seg.isNatural()
                        ? new SynthUnit(seg.text, voice, unit.base + seg.start,
                                mPiper.getLoaded(seg.naturalKey), seg.naturalKey,
                                chosen.get(seg.naturalKey).languageKey(), seg.runs)
                        : new SynthUnit(seg.text, seg.espeakVoice, unit.base + seg.start, null, null,
                                PiperVoiceStore.languageKey(seg.espeakVoice.locale), seg.runs));
            }
        }
        return out;
    }

    /** Whether {@code text} has a letter of a script {@link LanguageRuns#isDetectable} covers. */
    private static boolean hasDetectableScript(String text) {
        for (int i = 0; i < text.length(); ) {
            final int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c >= 0x0400 && Character.isLetter(c) && LanguageRuns.isDetectable(UnicodeScript.of(c))) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code text} is one uppercase letter (spaces aside), as typed. */
    private static boolean isSingleUpperLetter(String text) {
        if (text == null) {
            return false;
        }
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && text.charAt(end - 1) <= ' ') {
            end--;
        }
        if (start >= end) {
            return false;
        }
        final int cp = text.codePointAt(start);
        return start + Character.charCount(cp) == end && Character.isUpperCase(cp);
    }

    private static boolean hasLatinLetter(String text) {
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if ((c | 0x20) >= 'a' && (c | 0x20) <= 'z') {
                return true;
            }
        }
        return false;
    }

    /** True when natural voices read every unit (earcons aside). */
    private static boolean allNatural(List<SynthUnit> units) {
        for (SynthUnit unit : units) {
            if (!unit.isEarcon() && unit.model == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * One watchdog chunk: its text, the voice speaking it, and its code-point
     * base within the full request (for word-boundary re-basing). A single
     * list of these replaces three parallel lists (text/voice/base) whose
     * index alignment was load-bearing but invisible.
     */
    private static final class SynthUnit {
        final String text;
        final Voice voice;
        final int base;
        /** Natural voice for this unit, or null for eSpeak. */
        final PiperModel model;
        final String modelKey;
        /** Language of its reader (eSpeak voice or natural voice): its card's settings apply. */
        final String language;
        /** Language a dictionary entry reads it in ({@link com.animeshahilya.espeakng.text.ReadIn}), or null. */
        final String readIn;
        /**
         * Its language runs (RunPlan.Segment.runs), for the routing preview:
         * eSpeak's English voice reads Hindi words in Hindi. Null: all in {@link #language}.
         */
        final List<LanguageRuns.Run> runs;

        SynthUnit(String text, Voice voice, int base) {
            this(text, voice, base, null);
        }

        SynthUnit(String text, Voice voice, int base, String readIn) {
            this(text, voice, base, null, null, PiperVoiceStore.languageKey(voice.locale), null, readIn);
        }

        SynthUnit(String text, Voice voice, int base, PiperModel model, String modelKey, String language,
                  List<LanguageRuns.Run> runs) {
            this(text, voice, base, model, modelKey, language, runs, null);
        }

        private SynthUnit(String text, Voice voice, int base, PiperModel model, String modelKey, String language,
                          List<LanguageRuns.Run> runs, String readIn) {
            this.readIn = readIn;
            this.text = text;
            this.voice = voice;
            this.base = base;
            this.model = model;
            this.modelKey = modelKey;
            this.language = language;
            this.runs = runs;
        }

        boolean isEarcon() {
            return text != null && text.length() == 1 && Earcons.isMarker(text.charAt(0));
        }
    }

    /** Signals done() exactly once per request, whichever path gets there first. */
    private void finishRequest() {
        final TtsAudioDispatcher dispatcher = mCurrentDispatcher;
        if (dispatcher != null) {
            dispatcher.finish();
            // Drop the stale dispatcher so a late native callback or a
            // subsequent error path cannot reuse a done dispatcher. Identity
            // check: a new request may already have installed its own.
            if (mCurrentDispatcher == dispatcher) {
                mCurrentDispatcher = null;
            }
        } else if (mCallback != null && mCallbackDone.compareAndSet(false, true)) {
            mCallback.done();
        }
    }

    /** One chunk ended (synthesized or skipped); finish once all have, or on stop. */
    private void segmentFinished() {
        if (mSegmentsRemaining.decrementAndGet() <= 0 || mIsStopped.get()) {
            finishRequest();
        }
    }

    // Protected (not private) as a test hook: eSpeakTests subclasses call
    // this to refresh the voice list without a full engine re-init.
    protected void rebuildAvailableVoices() {
        synchronized (mAvailableVoices) {
            // Invalidate the framework voice list BEFORE the (user-preference)
            // filter runs: mAvailableVoices must not keep serving the previous
            // selection if filterVoices() were to throw, and the field's
            // documented invariant is that a rebuild always produces a fresh
            // list. The voice-selection memo goes with it: it keys a voice
            // object from the previous set.
            mCachedFrameworkVoices = null;
            mLastSelection = null;
            mFindVoiceCache.clear();
            mAvailableVoices.clear();
            List<Voice> voices = mAllVoices;
            if (mPreferences != null) {
                voices = LanguageSettings.filterVoices(mAllVoices, mPreferences);
            }
            for (Voice voice : voices) {
                mAvailableVoices.put(voice.name, voice);
            }
            addNaturalOnlyVoices();
            if (DEBUG && mPreferences != null) {
                Set<String> selected = LanguageSettings.getSelectedLanguages(mPreferences);
                Log.i(TAG, "Rebuilt voices: selected=" + (selected == null ? "ALL" : selected.size()) +
                        ", exposed=" + mAvailableVoices.size());
            }
            if (mMatchingVoice != null && !mAvailableVoices.containsKey(mMatchingVoice.name)) {
                mMatchingVoice = null;
            }
        }
    }

    /** Languages only a natural voice speaks, as voices of their own (PiperVoiceStore). */
    private void addNaturalOnlyVoices() {
        if (mPreferences == null) {
            return;
        }
        for (Voice v : PiperVoiceStore.naturalOnlyVoices(mPreferences, mAllVoices)) {
            if (!mAvailableVoices.containsKey(v.name)) {
                mAvailableVoices.put(v.name, v);
            }
        }
    }

    /**
     * Pipes synthesizer output from native eSpeak to the active audio dispatcher.
     */
    private final SpeechSynthesis.SynthReadyCallback mSynthCallback = new SynthReadyCallback() {
        @Override
        public void onSynthDataReady(byte[] audioData) {
            if ((audioData == null) || (audioData.length == 0)) {
                onSynthDataComplete();
                return;
            }

            final PiperEngine.Output fallback = mEspeakFallbackOutput;
            if (fallback != null) {
                fallback.audio(audioData);
                return;
            }
            final TtsAudioDispatcher dispatcher = mCurrentDispatcher;
            if (dispatcher != null) {
                dispatcher.writeAudio(audioData);
            }
        }

        @Override
        public void onSynthDataComplete() {
            if (mEspeakFallbackActive) {
                return;
            }
            segmentFinished();
        }

        @Override
        public void onSynthWordBoundary(int textPosition, int textLength, int markerInFrames) {
            final TtsAudioDispatcher dispatcher = mCurrentDispatcher;
            if (dispatcher != null) {
                final int scaledMarker = mEspeakFallbackOutput != null
                        ? (int) Math.round(markerInFrames * mEspeakFallbackScale) : markerInFrames;
                dispatcher.dispatchWordBoundary(textPosition, textLength, scaledMarker);
            }
        }
    };
}

