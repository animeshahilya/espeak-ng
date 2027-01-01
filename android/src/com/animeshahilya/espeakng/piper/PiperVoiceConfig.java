/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;
import com.animeshahilya.espeakng.text.Tashkeel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * A Piper voice's {@code .onnx.json}: what the phonemizer and the model need
 * to agree on (phoneme id map, eSpeak voice, sample rate, inference scales).
 * Pure Java plus org.json, so the unit tests exercise it off-device.
 */
public final class PiperVoiceConfig {
    /**
     * English language names from catalogs and configs, for languages the
     * platform has no name for (Chhattisgarhi, "hne", on Android 16).
     */
    private static final Map<String, String> ENGLISH_NAMES = new java.util.concurrent.ConcurrentHashMap<>();

    static void rememberName(String family, String english) {
        if (family != null && english != null && !english.isEmpty() && !english.equals(family)) {
            ENGLISH_NAMES.put(family, english);
        }
    }

    static String englishName(String family) {
        return family != null ? ENGLISH_NAMES.get(family) : null;
    }

    /**
     * Voices trained on hissy recordings (measured 2026-10-03: ~10 dB more
     * treble than the other voices; the two SYSPIN ones also breathe ~250 ms
     * of noise before each first word). Their treble is cut and that lead-in
     * trimmed ({@link PiperAudio.TrebleCut}); each judged better by ear.
     * Their Compact versions share the recordings. Kannada Spoorthi (Rasa)
     * added 2026-10-24 after a user heard "an annoying sound": 6-11 kHz at
     * -16 dB of speech, like Hetal and Priya (Chetan -24, Vikram -25).
     */
    private static final java.util.Set<String> HISSY = new java.util.HashSet<>(Arrays.asList(
            "gu_IN-hetal-medium", "gu_IN-hetal-compact", "en_IN-priya-medium", "en_IN-priya-compact",
            "en_US-ljspeech-high", "en_US-ljspeech-compact", "kn_IN-spoorthi-medium"));

    /**
     * Voices that garble a request with no closing punctuation (a label, a
     * few words): their chunks get a final '.' ({@link PiperPhonemes#chunk}).
     * Whisper large-v3, 2026-10-06, two renders: Rapunzelina's short phrases
     * 71% -> 30% character errors, whole corpus 38.6% -> 29.8%. Per voice,
     * not for all: across the kept voices the average did not move and some
     * got worse (zh huayan's lone words 22% -> 85%). The English catalog
     * voices, 2026-10-07, Parakeet, each lone word its own call, two renders
     * (68 words, 17 screen-reader phrases): lone words right HFC Female
     * 108 -> 121 of 136, Amy 102 -> 115, Rahul 46 -> 56 (his '.' becomes ','
     * in {@link PiperPhonemes#englishChunkEnd}); phrases unchanged. A voice's
     * own config can ask for it with "final_stop": true (Ninada, 2026-12-30:
     * lone words' wrong characters in 100, Odia man 18 -> 8 to 13, Sanskrit
     * woman 12 -> 9, Gujarati man 43 -> 33 to 35).
     */
    private static final java.util.Set<String> FINAL_STOP = new java.util.HashSet<>(Arrays.asList(
            "el_GR-rapunzelina-medium", "en_US-hfc_female-medium", "en_US-amy-medium",
            "en_IN-rahul-medium", "en_IN-rahul-compact"));

    /**
     * Text voices that collapse on a long sentence: past ~110 letters the
     * audio stops growing and the rest is mumbled or dropped. Their long
     * sentences are read in pieces of about {@link PiperPhonemes#SHORT_CHUNK}
     * letters, split between words. 2026-10-07, Parakeet, 14 sentences and a
     * paragraph: Rahul 37.7% -> 5.9% character errors (the paragraph 94% ->
     * 3%), Compact 37.0% -> 6.6%. The other text voices (SYSPIN, Rasa) keep
     * their length on long sentences, Priya included, and are left alone.
     */
    private static final java.util.Set<String> SHORT_CHUNKS = new java.util.HashSet<>(Arrays.asList(
            "en_IN-rahul-medium", "en_IN-rahul-compact"));

    /**
     * Voices that rush a lone word or a short label when read faster than
     * normal: input of up to {@link PiperEngine#SHORT_INPUT_WORDS} words is
     * read at no more than normal speed ({@link PiperEngine#shortInputSpeed});
     * sentences keep the reading speed. 2026-10-07, Rahul at the user's
     * 1.27x, Parakeet, 3 renders: lone words right 76 -> 85 of 204, phrases
     * 24 -> 28 of 51; slower than normal (0.87x) gained nothing more.
     */
    private static final java.util.Set<String> NORMAL_SPEED_SHORT_INPUT = new java.util.HashSet<>(
            Arrays.asList("en_IN-rahul-medium", "en_IN-rahul-compact"));

    /** Arabic voices trained on vowelled text: see {@link Tashkeel}. */
    static final java.util.Set<String> TASHKEEL = new java.util.HashSet<>(Arrays.asList(
            "ar_JO-kareem-medium", "ar_JO-clartts-medium"));

    /** Verified clearest speakers for multi-speaker models whose config defaults to 0. */
    private static final Map<String, Integer> DEFAULT_SPEAKER;
    static {
        final Map<String, Integer> m = new HashMap<>();
        m.put("af_ZA-google-medium", 7);
        m.put("ku_TR-berfin_renas-medium", 1);
        m.put("si_LK-google-medium", 1);
        DEFAULT_SPEAKER = Collections.unmodifiableMap(m);
    }

    static int defaultSpeakerFor(String key) {
        final Integer spk = key != null ? DEFAULT_SPEAKER.get(key) : null;
        return spk != null ? spk : 0;
    }

    static final String PAD = "_";
    static final String BOS = "^";
    static final String EOS = "$";

    /** Catalog key, e.g. "hi_IN-priyamvada-medium". */
    public final String key;
    public final int sampleRate;
    public final String quality;
    public final String dataset;
    public final String espeakVoice;
    /** What its "phoneme_type" makes it: the one place kinds differ. */
    public final VoiceKind kind;
    /** Language as Piper names it: family "hi", code "hi_IN". */
    public final String languageFamily;
    public final String languageCode;
    public final String languageNameNative;
    public final String languageNameEnglish;
    public final float noiseScale;
    public final float lengthScale;
    public final float noiseW;
    public final int numSpeakers;
    public final int defaultSpeakerId;
    /** Speaker names by id from speaker_id_map ("p239"); null where unnamed. */
    public final String[] speakerNames;
    /** Audio samples per model frame: phoneme durations come in frames. */
    public final int hopLength;
    public final Map<String, int[]> phonemeIdMap;
    /** Multi-code-point "phonemes" merged before the id lookup, longest first. */
    public final List<String[]> vowelClusters;
    public final int maxClusterLength;
    /**
     * Trained with piper 1.0-1.2 (or the config does not say): on rhasspy's
     * 2023 eSpeak NG rather than a current upstream one.
     */
    public final boolean oldEspeak;
    /** Trained on hissy recordings: see {@link #HISSY}. */
    public final boolean hissy;
    /** Unpunctuated sentences end with '.': see {@link #FINAL_STOP}. */
    public final boolean finalStop;
    /** Long sentences read in short pieces: see {@link #SHORT_CHUNKS}. */
    public final boolean shortChunks;
    /**
     * False when the config says "lead_in": false: a 22050 Hz letter voice
     * that says lone words better without the SYSPIN lead-in (Sorani Vekol:
     * 22.4/18.6% -> 14.3/15.0% CER, two rounds). See PiperEngine.needsLeadIn.
     */
    public final boolean leadIn;
    /** Short input at no more than normal speed: see {@link #NORMAL_SPEED_SHORT_INPUT}. */
    public final boolean normalSpeedShortInput;
    /** Arabic text gets vowel marks first: see {@link #TASHKEEL}. */
    public final boolean tashkeel;
    /** Today's IPA -> the spelling the voice was trained on (PiperPhonemes.trainedSpellings). */
    public final PiperPhonemes.Spelling[] trainedSpellings;
    /** Pocket TTS: Kyutai's name for this voice ("alba"); null for other voices. */
    public final String pocketVoice;
    /**
     * eSpeak IPA rewritten to the phonemes the voice was trained on before
     * matching ({from, to}, longest first; "replace" in its "tiny_voca" or
     * "kitten" block): tiny-urdu-tts learned short a as "a", r as "r";
     * Kitten voices other than Hindi read misaki's folds of tied eSpeak IPA
     * ("a^ɪ" -> "I"), so their list also asks for ties ({@link #wantsTies}).
     * A letter voice's "text_fold" lands here too: letters typed from another
     * keyboard -> the ones it was trained on (Sorani ك ي ة -> ک ی ە).
     */
    public final List<String[]> ipaReplace;
    /**
     * tiny-voca fine-tunes for another language ("tiny_voca" in the config):
     * the stand-ins for sounds it has no token for (null: {@link TinyVoca}'s
     * American ones), and whether it reads stress.
     */
    public final Map<Character, String> tinyVocaFallback;
    public final boolean tinyVocaStress;
    /** Tone languages: eSpeak's tone mark -> the voice's tone number ({@link TinyTonal}), else null. */
    final Map<Character, Integer> tinyVocaTones;
    /**
     * Voices whose sounds the app works out itself instead of taking eSpeak's IPA ("reader" in the
     * "tiny_voca" block): Korean "hangul", Chinese "pinyin" and Kazakh (jni hangulPinyin.c, read by
     * {@link TinyTonal#readIds}); Japanese and Hebrew by a model of their own ({@link JaYomi},
     * {@link HebrewReader}). Null for others.
     */
    final String tinyVocaReader;
    /** Where words are stressed, when eSpeak's rules do not know it ("word_stress" in the block), else null. */
    final WordStress wordStress;
    /** Not a tone language: what goes with a sound is its stress. */
    static final String KAZAKH = "kazakh";
    /** On-demand Japanese reading and pitch-accent frontend (simulacra-inc/chibi-yomi). */
    static final String JA_YOMI = "ja_yomi";
    /** Hebrew: letters to sounds by a companion model ({@link HebrewReader}). */
    static final String RENIKUD = "renikud";
    private static final java.util.List<String> READERS = java.util.Arrays.asList("hangul", "pinyin", KAZAKH, JA_YOMI, RENIKUD);
    /**
     * Tiny Vanya's per-token pitch, log F0 ("pitch_offset" in the "tiny_voca"
     * block): its v0.4 graphs take the voice's pitch there, not in pitch_shift.
     */
    public final float tinyVocaPitchOffset;
    /** The RL10x Indic model's front end ("indic" in the "tiny_voca" block), else null ({@link TinyIndic}). */
    final TinyIndic.Frontend tinyIndic;
    /**
     * Pocket, Phonon and Kitten: the files that go beside model.onnx, by name in
     * the voice folder ("decoder.onnx", "tokenizer.json"...), each {path,
     * size, md5} ({@link PiperDownloads#sharedUrl}). Fetched into the
     * shared store by PiperDownloads.fetchVoiceExtras.
     */
    public final Map<String, String[]> companionFiles;
    /** Ids that say nothing ({@link VoiceKind#nonSpeechIds}). */
    final java.util.Set<Long> nonSpeechIds;
    /** A tiny-voca voice's phonemes, longest first: sorted once, not for every chunk. */
    final List<String> tinyVocaKeys;
    /** Same keys bucketed by first char (longest first per bucket) for O(1) lookup. */
    final Map<Character, String[]> tinyVocaKeysByFirst;
    /** {@link #ipaReplace} bucketed by first char (longest first per bucket) for O(1) lookup. */
    final Map<Character, String[][]> ipaReplaceByFirst;
    /** The companion Japanese voices read kanji with (japanese.c). */
    static final String JAPANESE = "japanese.dic";

    private PiperVoiceConfig(Builder b) {
        key = b.key;
        sampleRate = b.sampleRate;
        quality = b.quality;
        dataset = b.dataset;
        espeakVoice = b.espeakVoice;
        kind = VoiceKind.of(b.phonemeType, b.tinyIndic != null);
        languageFamily = b.languageFamily;
        languageCode = b.languageCode;
        languageNameNative = b.languageNameNative;
        languageNameEnglish = b.languageNameEnglish;
        noiseScale = b.noiseScale;
        lengthScale = b.lengthScale;
        noiseW = b.noiseW;
        numSpeakers = b.numSpeakers;
        defaultSpeakerId = b.defaultSpeakerId;
        speakerNames = b.speakerNames;
        hopLength = b.hopLength;
        phonemeIdMap = Collections.unmodifiableMap(b.phonemeIdMap);
        vowelClusters = Collections.unmodifiableList(b.vowelClusters);
        int max = 0;
        for (String[] c : b.vowelClusters) {
            max = Math.max(max, c.length);
        }
        maxClusterLength = max;
        oldEspeak = b.oldEspeak;
        hissy = HISSY.contains(key);
        finalStop = b.finalStop || FINAL_STOP.contains(key);
        shortChunks = SHORT_CHUNKS.contains(key);
        normalSpeedShortInput = NORMAL_SPEED_SHORT_INPUT.contains(key);
        tashkeel = TASHKEEL.contains(key);
        trainedSpellings = PiperPhonemes.trainedSpellings(kind.usesEspeak() ? espeakVoice : null,
                oldEspeak);
        companionFiles = Collections.unmodifiableMap(b.companionFiles);
        pocketVoice = b.pocketVoice;
        ipaReplace = Collections.unmodifiableList(b.ipaReplace);
        tinyVocaFallback = b.tinyVocaFallback == null ? null : Collections.unmodifiableMap(b.tinyVocaFallback);
        tinyVocaStress = b.tinyVocaStress;
        tinyVocaTones = b.tinyVocaTones == null ? null : Collections.unmodifiableMap(b.tinyVocaTones);
        tinyVocaReader = b.tinyVocaReader;
        wordStress = b.wordStress;
        tinyVocaPitchOffset = b.tinyVocaPitchOffset;
        tinyIndic = b.tinyIndic;
        leadIn = b.leadIn;
        nonSpeechIds = kind.nonSpeechIds(phonemeIdMap);
        tinyVocaKeys = kind == VoiceKind.TINY_VOCA ? TinyVoca.keys(phonemeIdMap) : Collections.emptyList();
        tinyVocaKeysByFirst = kind == VoiceKind.TINY_VOCA ? TinyVoca.keysByFirst(tinyVocaKeys) : Collections.emptyMap();
        ipaReplaceByFirst = TinyVoca.replaceByFirst(this.ipaReplace);
    }

    /**
     * Whether this app can phonemize for the voice. Newer Piper voices for
     * Chinese, Japanese, Thai and Hebrew bring their own phonemizers
     * (pinyin, OpenJTalk, ...) that have nothing to do with eSpeak; those
     * are refused before the model is downloaded. Lithuanian's builds on
     * eSpeak and is ported ({@link LithuanianPhonemes}).
     */
    public boolean isSupported() {
        // Sample rates are bounded: an imported config's 999983 Hz would
        // make the resampler allocate ~10^6x32-bound coefficients on the
        // synth thread. Real voices sit in 8000-48000.
        if (sampleRate < 8000 || sampleRate > 48000) {
            return false;
        }
        // Plain eSpeak/text voices: toIds() drops a missing BOS/EOS silently
        // and warm-up then skips its test run, so a malformed config loaded
        // and garbled instead of being refused.
        final boolean ends = has(PAD) && has(BOS) && has(EOS);
        return switch (kind) {
            case PIPER, LITHUANIAN -> ends && espeakVoice != null;
            // Ninada was trained with neither end mark, only blanks
            case TEXT -> has(PAD) && has(BOS) == has(EOS);
            // TinyVoca.ids()/TinyIndic.ids() dereference these without a
            // null check (a missing token NPE'd the synth thread); refuse
            // the voice at parse instead. "<sp>"/"." always, "<unk>" only
            // for the Indic front end.
            // Japanese without its dictionary would skip every kanji.
            case TINY_VOCA, TINY_INDIC -> ends && has("<sp>") && has(".") && espeakVoice != null
                    && (kind == VoiceKind.TINY_VOCA || has("<unk>"))
                    && (!"ja".equals(espeakVoice) || hasDictionary()
                            || (JA_YOMI.equals(tinyVocaReader) && companionFiles.keySet().containsAll(JaYomi.FILES)))
                    && (tinyVocaReader == null || READERS.contains(tinyVocaReader))
                    && (!RENIKUD.equals(tinyVocaReader) || companionFiles.keySet().containsAll(HebrewReader.FILES))
                    && (wordStress == null || companionFiles.containsKey(WordStress.MODEL));
            // Kitten.ids(): every map lookup is null-checked there.
            case KITTEN -> has(PAD) && espeakVoice != null && companionFiles.containsKey(Kitten.STYLE);
            case PARADEE -> has(PAD) && espeakVoice != null;
            case POCKET -> pocketVoice != null && companionFiles.keySet().containsAll(Pocket.FILES);
            case PHONON -> Phonon.isAvailable() && companionFiles.keySet().containsAll(Phonon.FILES);
            case UNKNOWN -> false;
        };
    }

    private boolean has(String phoneme) {
        return phonemeIdMap.containsKey(phoneme);
    }

    /** Kitten voices with a replace list: eSpeak writes "^" inside multi-letter phonemes for them. */
    public boolean wantsTies() {
        return kind == VoiceKind.KITTEN && !ipaReplace.isEmpty();
    }

    /** Files beside the model the voice needs: text-in voices, Kitten's style, Japanese's dictionary. */
    public boolean hasCompanions() {
        return !companionFiles.isEmpty();
    }

    /** All of them are in {@code voiceDir}: a new voice is there, and announced, before they are downloaded. */
    boolean companionsIn(File voiceDir) {
        for (String name : companionFiles.keySet()) {
            if (!new File(voiceDir, name).isFile()) {
                return false;
            }
        }
        return true;
    }

    boolean hasDictionary() {
        return companionFiles.containsKey(JAPANESE);
    }

    /** What reads text for the voice in {@code voiceDir}: an eSpeak voice, a dictionary's path or one of the readers. */
    String reader(File voiceDir) {
        return tinyVocaReader != null ? tinyVocaReader : hasDictionary() ? new File(voiceDir, JAPANESE).getPath() : espeakVoice;
    }

    /** Whether that is an eSpeak voice, which another of the language can stand in for. */
    public static boolean isEspeakVoice(String reader) {
        return !reader.startsWith("/") && !READERS.contains(reader);
    }

    /**
     * "Priyamvada", from the catalog key "hi_IN-priyamvada-medium" - the
     * name the catalog lists it by. Community configs can carry a generic
     * dataset ("data"), so the dataset is only the fallback.
     */
    public String displayName() {
        final String[] parts = key.split("-");
        if (parts.length >= 3 && !parts[1].isEmpty()) {
            return titleCase(parts[1]);
        }
        return titleCase(dataset != null && !dataset.isEmpty() ? dataset : key);
    }

    /** "Libritts R" from "libritts_r": the one name style for voices everywhere. */
    /**
     * Words of voice names not simply capitalized: acronyms, German place
     * names, and "f"/"m" ("tiny_voca_f"). The add-on has the same list
     * (naturalPanel.py, _NAME_WORDS); a test compares them.
     */
    static final java.util.Map<String, String> NAME_WORDS = new java.util.HashMap<>();
    static {
        for (String w : new String[] {"MMS", "TTS", "KSS", "NST", "DFKI", "UPC", "BU", "MC", "HFC", "ISSAI",
                "VAIS1000", "CV30FD02", "MLS", "UPMC", "VCTK", "RDH"}) {
            NAME_WORDS.put(w.toLowerCase(java.util.Locale.ROOT), w);
        }
        NAME_WORDS.put("ljspeech", "LJSpeech");
        NAME_WORDS.put("clartts", "ClArTTS");
        NAME_WORDS.put("graubuenden", "Graub\u00fcnden");
        NAME_WORDS.put("zuerich", "Z\u00fcrich");
        NAME_WORDS.put("female", "Woman");
        NAME_WORDS.put("male", "Man");
        NAME_WORDS.put("gwryw", "Man"); // Welsh: "gwryw gogleddol", a man from the north
        NAME_WORDS.put("gogleddol", "North Wales");
    }

    /** "f", "m2", "f07" after a name: a woman's voice, the second man's, the seventh woman's. */
    private static final java.util.regex.Pattern SPEAKER_WORD = java.util.regex.Pattern.compile("([fm])0*([1-9]\\d*)?");

    public static String titleCase(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(name.length());
        final String[] words = name.split("[_-]", -1);
        for (int i = 0; i < words.length; i++) {
            final String word = words[i];
            if (i > 0) {
                sb.append(' '); // one per separator, as written
            }
            final String known = NAME_WORDS.get(word);
            final java.util.regex.Matcher speaker = SPEAKER_WORD.matcher(word);
            if (known != null) {
                sb.append(known); // "mms" -> "MMS", not "Mms"
            } else if (i > 0 && speaker.matches()) {
                sb.append("f".equals(speaker.group(1)) ? "Woman" : "Man");
                if (speaker.group(2) != null) {
                    sb.append(' ').append(speaker.group(2));
                }
            } else if (!word.isEmpty()) {
                sb.append(Character.toUpperCase(word.charAt(0))).append(word, 1, word.length());
            }
        }
        return sb.toString();
    }

    /** piper 1.3 moved from rhasspy's 2023 eSpeak NG to upstream's. */
    static boolean isOldPiper(String version) {
        if (version == null || version.isEmpty()) {
            return true;
        }
        final java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d+)\\.(\\d+)").matcher(version);
        if (!m.find()) {
            return true;
        }
        final int major = Integer.parseInt(m.group(1));
        return major < 1 || (major == 1 && Integer.parseInt(m.group(2)) < 3);
    }

    public static PiperVoiceConfig parse(String key, String json) throws JSONException {
        final JSONObject root = new JSONObject(json);
        final Builder b = new Builder();
        b.key = key;

        final JSONObject audio = root.optJSONObject("audio");
        b.sampleRate = audio != null ? audio.optInt("sample_rate", 22050) : 22050;
        b.quality = audio != null ? audio.optString("quality", "") : "";
        b.dataset = root.optString("dataset", "");

        final JSONObject espeak = root.optJSONObject("espeak");
        b.espeakVoice = espeak != null ? espeak.optString("voice", null) : null;
        if ("en-gb".equals(b.espeakVoice)) {
            b.espeakVoice = "en"; // British English's name in eSpeak, which refuses "en-gb": no phonemes, no speech
        }
        b.phonemeType = root.optString("phoneme_type", VoiceKind.PIPER.phonemeType);
        b.oldEspeak = isOldPiper(root.optString("piper_version", ""));

        final JSONObject language = root.optJSONObject("language");
        if (language != null) {
            b.languageFamily = language.optString("family", null);
            b.languageCode = language.optString("code", null);
            b.languageNameNative = language.optString("name_native", null);
            b.languageNameEnglish = language.optString("name_english", null);
            rememberName(b.languageFamily, b.languageNameEnglish);
        }
        // Region from the catalog key ("ta_IN-...") when the config gives
        // only a language ("ta"), as community voices do.
        final java.util.regex.Matcher keyLang = java.util.regex.Pattern
                .compile("^([a-z]{2,3}_[A-Z]{2})-").matcher(key);
        if ((b.languageCode == null || b.languageCode.indexOf('_') < 0) && keyLang.find()) {
            b.languageCode = keyLang.group(1);
        }
        if (b.languageFamily == null && b.espeakVoice != null) {
            // Voices trained before Piper recorded "language": the eSpeak
            // voice is the only language hint ("en-us" -> "en").
            final int dash = b.espeakVoice.indexOf('-');
            b.languageFamily = dash > 0 ? b.espeakVoice.substring(0, dash) : b.espeakVoice;
        }

        final JSONObject inference = root.optJSONObject("inference");
        b.noiseScale = inference != null ? (float) inference.optDouble("noise_scale", 0.667) : 0.667f;
        b.lengthScale = inference != null ? (float) inference.optDouble("length_scale", 1.0) : 1.0f;
        b.noiseW = inference != null ? (float) inference.optDouble("noise_w", 0.8) : 0.8f;
        // Untrusted (imported) numbers are clamped where they are read: a
        // num_speakers of 2e9 allocated a multi-GB speakerNames array at
        // parse time, and the store's catch covers Exception, not the
        // OutOfMemoryError that followed - every later request re-died.
        b.noiseScale = Math.max(0f, Math.min(10f, b.noiseScale));
        b.lengthScale = Math.max(0.1f, Math.min(10f, b.lengthScale));
        b.noiseW = Math.max(0f, Math.min(10f, b.noiseW));

        b.numSpeakers = Math.max(1, Math.min(64, root.optInt("num_speakers", 1)));
        final int configSpeaker = root.optInt("default_speaker_id", 0);
        // Not clamped to numSpeakers: single-voice fine-tunes of multi-voice
        // models legitimately keep a default speaker id past their count.
        b.defaultSpeakerId = configSpeaker != 0 ? configSpeaker : defaultSpeakerFor(key);
        b.speakerNames = new String[Math.max(1, b.numSpeakers)];
        final JSONObject speakers = root.optJSONObject("speaker_id_map");
        if (speakers != null) {
            final Iterator<String> names = speakers.keys();
            while (names.hasNext()) {
                final String name = names.next();
                final int id = speakers.optInt(name, -1);
                if (id >= 0 && id < b.speakerNames.length) {
                    b.speakerNames[id] = name;
                }
            }
        }
        b.hopLength = Math.max(16, Math.min(4096, root.optInt("hop_length", 256)));

        final JSONObject idMap = root.optJSONObject("phoneme_id_map");
        if (idMap != null) {
            final Iterator<String> keys = idMap.keys();
            while (keys.hasNext()) {
                final String phoneme = keys.next();
                final JSONArray ids = idMap.optJSONArray(phoneme);
                if (ids == null) {
                    continue;
                }
                final int[] values = new int[ids.length()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = ids.getInt(i);
                }
                b.phonemeIdMap.put(phoneme, values);
            }
        }

        final JSONArray clusters = root.optJSONArray("vowel_clusters");
        if (clusters != null) {
            for (int i = 0; i < clusters.length(); i++) {
                final JSONArray cluster = clusters.optJSONArray(i);
                if (cluster == null || cluster.length() < 2) {
                    continue;
                }
                final String[] parts = new String[cluster.length()];
                for (int j = 0; j < parts.length; j++) {
                    parts[j] = cluster.getString(j);
                }
                b.vowelClusters.add(parts);
            }
            // Longest first, so a greedy scan prefers the longest match.
            Collections.sort(b.vowelClusters, (x, y) -> y.length - x.length);
        }
        final JSONObject pocket = root.optJSONObject("pocket");
        if (pocket != null) {
            b.pocketVoice = pocket.optString("voice", null);
            putFiles(b, pocket.optJSONObject("files"));
        }
        final JSONObject phonon = root.optJSONObject("phonon");
        if (phonon != null) {
            putFiles(b, phonon.optJSONObject("files"));
        }
        final JSONObject kitten = root.optJSONObject("kitten");
        if (kitten != null) {
            putFiles(b, kitten.optJSONObject("files"));
            putReplace(b, kitten.optJSONObject("replace"));
        }
        final JSONObject paradee = root.optJSONObject("paradee");
        if (paradee != null) {
            putReplace(b, paradee.optJSONObject("replace"));
        }
        final JSONObject tv = root.optJSONObject("tiny_voca");
        if (tv != null) {
            b.tinyVocaStress = tv.optBoolean("stress", true);
            b.tinyVocaPitchOffset = (float) tv.optDouble("pitch_offset", 0);
            b.tinyVocaReader = tv.optString("reader", null);
            final JSONObject wordStress = tv.optJSONObject("word_stress");
            b.wordStress = wordStress == null ? null : new WordStress(wordStress);
            b.tinyIndic = TinyIndic.parse(tv.optJSONObject("indic"));
            putFiles(b, tv.optJSONObject("files"));
            putReplace(b, tv.optJSONObject("replace"));
            final JSONObject tones = tv.optJSONObject("tones");
            if (tones != null) {
                b.tinyVocaTones = new HashMap<>();
                final Iterator<String> marks = tones.keys();
                while (marks.hasNext()) {
                    final String k = marks.next();
                    if (k.length() == 1) {
                        b.tinyVocaTones.put(k.charAt(0), tones.optInt(k, 1));
                    }
                }
            }
            final JSONObject fallback = tv.optJSONObject("fallback");
            if (fallback != null) {
                b.tinyVocaFallback = new HashMap<>();
                final Iterator<String> from = fallback.keys();
                while (from.hasNext()) {
                    final String k = from.next();
                    if (k.length() == 1) {
                        b.tinyVocaFallback.put(k.charAt(0), fallback.optString(k, ""));
                    }
                }
            }
        }
        putReplace(b, root.optJSONObject("text_fold"));
        b.leadIn = root.optBoolean("lead_in", true);
        b.finalStop = root.optBoolean("final_stop");
        return new PiperVoiceConfig(b);
    }

    private static void putReplace(Builder b, JSONObject replace) {
        if (replace == null) {
            return;
        }
        final Iterator<String> from = replace.keys();
        while (from.hasNext()) {
            final String k = from.next();
            if (!k.isEmpty()) {
                b.ipaReplace.add(new String[] {k, replace.optString(k, "")});
            }
        }
        Collections.sort(b.ipaReplace, (x, y) -> y[0].length() - x[0].length());
    }

    /** A config's companion files: name in the voice folder -> {path, size, md5}. */
    private static void putFiles(Builder b, JSONObject files) {
        if (files == null) {
            return;
        }
        final Iterator<String> names = files.keys();
        while (names.hasNext()) {
            final String name = names.next();
            final JSONObject f = files.optJSONObject(name);
            if (f != null && name.matches("[a-z_]+\\.(onnx|json|bin|dic)")) {
                b.companionFiles.put(name, new String[] {f.optString("path", ""),
                        String.valueOf(f.optLong("size_bytes", 0)), f.optString("md5_digest", "")});
            }
        }
    }

    private static final class Builder {
        String key;
        int sampleRate;
        String quality;
        String dataset;
        String espeakVoice;
        String phonemeType;
        boolean oldEspeak;
        String languageFamily;
        String languageCode;
        String languageNameNative;
        String languageNameEnglish;
        float noiseScale;
        float lengthScale;
        float noiseW;
        int numSpeakers;
        int defaultSpeakerId;
        String[] speakerNames;
        int hopLength;
        final Map<String, int[]> phonemeIdMap = new HashMap<>();
        final List<String[]> vowelClusters = new ArrayList<>();
        final Map<String, String[]> companionFiles = new HashMap<>();
        String pocketVoice;
        final List<String[]> ipaReplace = new ArrayList<>();
        Map<Character, String> tinyVocaFallback;
        boolean tinyVocaStress = true;
        Map<Character, Integer> tinyVocaTones;
        String tinyVocaReader;
        WordStress wordStress;
        float tinyVocaPitchOffset;
        TinyIndic.Frontend tinyIndic;
        boolean leadIn = true;
        boolean finalStop;
    }
}


