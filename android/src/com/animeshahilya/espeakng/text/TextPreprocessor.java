/*
 * Copyright (C) 2026 eSpeak NG contributors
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

package com.animeshahilya.espeakng.text;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.Voice;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Unified text preprocessing pipeline for speech synthesis.
 * Handles symbol expansion, numerical and currency verbalization,
 * smart codes, emojis, and script normalizations with offset tracking.
 */
public final class TextPreprocessor {

    public static final class Result {
        public final String text;
        public final TextOffsetMap offsetMap;
        public final boolean isSingleCharacterUtterance;

        public Result(String text, TextOffsetMap offsetMap, boolean isSingleCharacterUtterance) {
            this.text = text;
            this.offsetMap = offsetMap;
            this.isSingleCharacterUtterance = isSingleCharacterUtterance;
        }
    }

    private TextPreprocessor() {
    }

    // ==========================================
    // Regular Expressions & Constants
    // ==========================================

    // Not U+200C/U+200D (ZWNJ/ZWJ): eSpeak reads them itself - Malayalam
    // virama+ZWJ is a chillu, Persian/Kurdish ZWNJ a word break, and ZWJ
    // joins emoji sequences that NvdaEmoji names as one.
    private static final Pattern HANG_CONTROLS =
            Pattern.compile("[\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2060-\\u2064\\uFEFF\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");
    private static final Pattern EDGE_BRACKET_RUN =
            Pattern.compile("\\[{2,}|\\]{2,}");

    public static final int MAX_CHUNK_CHARS = 800;
    public static final int MAX_REQUEST_CHARS = 300000;
    public static final int MAX_CHUNKS = MAX_REQUEST_CHARS / MAX_CHUNK_CHARS + 1;
    // Multi-script punctuation marks (Arabic, Urdu, Indic, CJK, Khmer, Tibetan, fullwidth)
    // that require a trailing space to prevent merging with subsequent words.
    private static final Pattern SCRIPT_PUNCTUATION_BOUNDARY = Pattern.compile(
            "([।॥꯫،؛؟۔。、།༎។៕！？，．]+)([^\\s\\p{Pe}\\p{Pf}\"\'”’।॥꯫،؛؟۔。、།༎។៕！？，．])");

    public static boolean isScriptPunctuation(char c) {
        return c == '।' || c == '॥' || c == '꯫' || c == '\u060C' || c == '\u061B' || c == '\u061F'
                || c == '\u06D4' || c == '\u3002' || c == '\u3001' || c == '\u0F0D'
                || c == '\u0F0E' || c == '\u17D4' || c == '\u17D5' || c == '\uFF01'
                || c == '\uFF1F' || c == '\uFF0C' || c == '\uFF0E';
    }

    public static boolean containsScriptPunctuation(String text) {
        if (text == null) return false;
        for (int i = 0, n = text.length(); i < n; i++) {
            if (isScriptPunctuation(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    public static String preprocessScriptPunctuation(String text) {
        if (!containsScriptPunctuation(text)) return text;
        return SCRIPT_PUNCTUATION_BOUNDARY.matcher(text).replaceAll("$1 $2");
    }

    private static final Pattern PATTERN_URL = Pattern.compile(
            "\\b(?:https?://|www\\.)[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/[^\\s]*)?",
            Pattern.CASE_INSENSITIVE);

    static final Pattern SPACE_RUNS = Pattern.compile(" {2,}");

    // ==========================================
    // Core Pipeline Execution
    // ==========================================

    /**
     * @param naturalVoice a natural voice reads this language: acronyms,
     *        app names and long digit runs are written out for it whatever
     *        the setting, as these voices misread them (eSpeak keeps NVDA's
     *        reading unless the user turns the normalizer on)
     */
    public static Result process(
            String text,
            Voice voice,
            VoiceSettings settings,
            boolean isSsml,
            TextOffsetMap initialOffsetMap,
            Context storageContext,
            boolean naturalVoice) {
        if (text == null || text.isEmpty()) {
            return new Result(text != null ? text : "", initialOffsetMap, false);
        }
        return new Pipeline(text, voice, settings, isSsml, initialOffsetMap, naturalVoice).run(storageContext);
    }

    /** One text on its way through the steps, in the order {@link #run} gives; {@link #track} keeps its offsets. */
    private static final class Pipeline {
        private final VoiceSettings settings;
        private final boolean isSsml;
        private final boolean naturalVoice;
        private final String lang;
        /** Numbers follow the voice language's card (Speech by language), else the main setting. */
        private final String numbersKey;
        private final String numbers;
        private final boolean indianNumbers;
        private final boolean readsEnglishText;
        /** Read once: getReadingMode() re-reads SharedPreferences. */
        private final String readingMode;
        private final boolean normalReading;

        private String text;
        private TextOffsetMap map;

        Pipeline(String text, Voice voice, VoiceSettings settings, boolean isSsml, TextOffsetMap map,
                 boolean naturalVoice) {
            this.text = text;
            this.map = map;
            this.settings = settings;
            this.isSsml = isSsml;
            this.naturalVoice = naturalVoice;
            lang = LanguageTags.languageTag(voice);
            numbersKey = voice == null ? null : Voice.iso3Language(voice.locale);
            numbers = settings.getNumbersLanguage(numbersKey);
            indianNumbers = indianNumbers(settings, lang);
            readsEnglishText = LanguageTags.readsEnglishText(lang);
            readingMode = settings.getReadingMode();
            normalReading = !isSsml && VoiceSettings.READING_NORMAL.equals(readingMode);
        }

        /** Takes a step's text and composes its offsets when it changed anything. */
        private void track(String after) {
            map = chainOffset(map, text, after);
            text = after;
        }

        Result run(Context storageContext) {
            clean();
            if (isSsml) {
                return new Result(text, map, false);
            }
            // Resolved once: getInstance() is static synchronized, and a
            // single character needs the same instance.
            final UserDictionaryManager dictionary = settings.isUserDictionaryEnabled() && storageContext != null
                    ? UserDictionaryManager.getInstance(storageContext) : null;
            if (dictionary != null) {
                track(dictionary.applyRules(text, lang));
            }
            if (isSingleCharacter(text)) {
                nameCharacter(dictionary);
                return new Result(text, map, true);
            }
            rewriteWords();
            if (normalReading && readsEnglishText) {
                readEnglishNumbers();
            }
            if (readsEnglishText && (VoiceSettings.READING_CODE.equals(readingMode)
                    || (normalReading && settings.isSplitCamelCaseEnabled()))) {
                track(splitCamelCase(text));
            }
            chooseNumbersLanguage();
            spellLetters();
            nameSymbols();
            addPauses();
            nameEmojis();
            return new Result(text, map, false);
        }

        /** What must never reach an engine, and Unicode look-alikes. The only step SSML gets. */
        private void clean() {
            if (!isSsml) {
                track(text.replace("\u0001", ""));
                track(stripUnpairedSurrogates(text));
                track(text.replace("[[", "[ ["));
            }
            if (settings.isUnicodeNormalizationEnabled()) {
                final UnicodeNormalization.Result normalized = UnicodeNormalization.normalize(text);
                if (normalized != null) {
                    text = normalized.text;
                    map = TextOffsetMap.fromBoundaryMap(normalized.boundaryMap()).composeWith(map);
                }
            }
            track(sanitizeForWatchdog(text, isSsml));
            if (isSsml) {
                return;
            }
            if (containsScriptPunctuation(text)) {
                track(preprocessScriptPunctuation(text));
            }
            // Not for eSpeak in other languages: it gets the text NVDA would send.
            if (naturalVoice || LanguageTags.isIndianLanguage(lang)) {
                track(IndianText.separateIndicSentences(text));
            }
        }

        /** Character navigation: the character's own name, never the steps for running text. */
        private void nameCharacter(UserDictionaryManager dictionary) {
            final String before = text;
            if (dictionary != null) {
                track(dictionary.applyCharacterRule(text, lang));
            }
            if (text.equals(before)) {
                if (!VoiceSettings.PHONETIC_OFF.equals(settings.getPhoneticLetters())) {
                    track(Spelling.expandNatoSpelling(text, lang));
                }
                // Any voice: it only names Devanagari signs.
                if (settings.isSpokenDiacriticsEnabled()) {
                    track(Spelling.expandDevanagariDiacritic(text, lang));
                }
                // NVDA processSpeechSymbol: character navigation always names
                // the character, independent of the symbol level. No-op for
                // letters and whitespace (the lookup trims first).
                track(NvdaSymbolProcessor.processSingleSymbol(text, lang));
            }
            if (EmojiText.containsPotentialEmoji(text)) {
                // A lone emoji has no words around it: the voice's language,
                // or English if that is the choice.
                track(settings.isEmojiIgnoreEnabled() ? EmojiText.filterEmojis(text)
                        : EmojiText.clarifyEmojiAnnouncements(EmojiText.skinTones(text, settings), VoiceSettings.EMOJI_ENGLISH.equals(
                                settings.getEmojiLanguage(numbersKey)) ? "en" : lang));
            }
            // A lone digit keeps the two number settings the full path applies.
            if (containsDigit(text)) {
                if (VoiceSettings.NUMBERS_ENGLISH.equals(numbers)
                        && VoiceSettings.READING_NORMAL.equals(readingMode)
                        && !LanguageTags.isEnglish(lang) && !LanguageTags.isLatinScript(lang)) {
                    track(NumberReading.englishNumbers(text, true));
                }
                if (indianNumbers) {
                    track(IndianText.normalizeIndicDigits(text));
                }
            }
        }

        /** Links, markup and words written so that a voice says them properly, and the extras every language has. */
        private void rewriteWords() {
            if (settings.isSimplifyUrlsEnabled()) {
                track(simplifyUrls(text));
            }
            if (!normalReading) {
                return;
            }
            if (settings.isCleanMarkdownEnabled()) {
                track(MarkdownText.cleanMarkdown(text));
            }
            if (naturalVoice || settings.isNormalizeTechWordsEnabled()) {
                // Korean and Japanese name "-" by default: "You-Tube" was read "You dash Tube".
                track(isHyphenNamed(settings, readingMode, lang)
                        ? TechWordsNormalizer.processWithoutHyphens(text) : TechWordsNormalizer.process(text));
            }
            // Natural voices read "9876543210" as "nine billion ...".
            if (naturalVoice) {
                track(NumberReading.spellLongNumbers(text));
                switch (AsciiUtils.baseLanguage(lang)) {
                    case "zh":
                    case "zho":
                    case "cmn":
                    case "yue":
                        track(NumberReading.readChineseSigns(text));
                        break;
                    default:
                        break;
                }
            }
            // Hinglish words become Devanagari, which eSpeak's own script
            // detection then reads with Hindi pronunciation. Before the code
            // pass, so Hindi code words ("pin" -> पिन) still mark a code.
            if (settings.isHinglishEnabled() && readsEnglishText) {
                track(HinglishReader.process(text));
            }
            // Codes run first so a code is never read as money.
            if (settings.isReadCodesEnabled()) {
                track(NumberReading.readCodes(text));
            }
            if (settings.isReadDatesEnabled()) {
                track(NumberReading.readDates(text));
            }
            if (settings.isReadDimensionsEnabled()) {
                track(NumberReading.readDimensions(text));
            }
            if (settings.isReadTemperaturesEnabled()) {
                track(NumberReading.readTemperatures(text));
            }
            if (settings.isReadPhoneNumbersEnabled()) {
                track(NumberReading.readPhoneNumbers(text));
            }
        }

        /** The opt-in extras for voices that read English. Money keeps its digits for the Indian pass after them. */
        private void readEnglishNumbers() {
            if (settings.isExpandAbbreviationsEnabled()) {
                track(Abbreviations.process(text));
            }
            if (settings.isReadMoneyEnabled()) {
                track(NumberReading.readMoney(text, !indianNumbers));
            }
            if (settings.isReadRomanNumeralsEnabled()) {
                track(NumberReading.readRomanNumerals(text));
            }
            if (settings.isReadMathEnabled()) {
                track(NumberReading.readMath(text));
            }
            if (settings.isReadFractionsEnabled()) {
                track(NumberReading.readFractions(text));
            }
            if (settings.isReadSubSuperEnabled()) {
                track(NumberReading.readSubSuper(text));
            }
            if (settings.isReadOrdinalsEnabled()) {
                track(NumberReading.readOrdinals(text));
            }
        }

        private void chooseNumbersLanguage() {
            // Opt-in (Mixed languages -> Numbers and times): non-Latin-script
            // voices read English words in English but numbers in their own
            // language; written out as English words, numbers inside English
            // text follow the English, or all of them are English.
            final boolean all = VoiceSettings.NUMBERS_ENGLISH.equals(numbers);
            if (normalReading && !LanguageTags.isEnglish(lang) && !LanguageTags.isLatinScript(lang)
                    && (all || VoiceSettings.NUMBERS_AROUND.equals(numbers))) {
                track(NumberReading.englishNumbers(text, all));
            }
            // Indian voices by default; every other voice reads these exactly as
            // NVDA's eSpeak does ("5k", "2 l", "12,34,567" untouched) unless the
            // user picks "All voices".
            if (indianNumbers) {
                track(IndianText.preprocessIndianText(text, lang));
            }
        }

        private void spellLetters() {
            // Phonetic letters "Always" reads every letter as Alfa, Bravo and so
            // on; it replaces spelling (which it already implies) but not code mode.
            if (VoiceSettings.PHONETIC_ALWAYS.equals(settings.getPhoneticLetters())
                    && !VoiceSettings.READING_CODE.equals(readingMode)) {
                track(Spelling.expandPhoneticMode(text, lang));
            } else if (VoiceSettings.READING_SPELLING.equals(readingMode)) {
                track(Spelling.expandSpellingMode(text));
            }
        }

        /**
         * NVDA architecture: one symbol pass owns announcement, levels and
         * repeat collapsing. It runs before emoji condensing so the ", "
         * separators the condensing inserts are never mistaken for content
         * punctuation.
         */
        private void nameSymbols() {
            // Opt-in, first: a lone symbol in quotes ("press '_' to") is named,
            // whatever the level, so the quotes never hold silence.
            if (normalReading && settings.isNameQuotedSymbolsEnabled()) {
                track(nameQuotedSymbols(text, lang));
            }
            // Opt-in: brackets and quotes the level would name become sounds
            // (markers TtsService turns into tones); the pass below then
            // leaves the markers alone, as they are not symbols it knows.
            if (settings.isPunctuationSoundsEnabled()) {
                track(Earcons.mark(text, symbolLevel(settings, readingMode), customSymbols(settings, readingMode), lang));
            }
            track(processNvdaSymbols(text, settings, readingMode, lang, settings.isCountRepeatedEnabled()));
        }

        /** After the symbol pass, so the commas added here are pauses, never announced as "comma". */
        private void addPauses() {
            // Digit grouping (digits/pairs/triplets with space or pause).
            final String grouping = settings.getDigitGroupingMode();
            if (grouping != null && !VoiceSettings.DIGIT_GROUP_OFF.equals(grouping)) {
                track(formatDigitGrouping(text, grouping, settings.getDigitGroupThreshold()));
            }
            if (normalReading && settings.isPhrasePausesEnabled() && PhrasePauses.supports(lang)) {
                track(PhrasePauses.process(text, lang));
            }
        }

        private void nameEmojis() {
            if (!EmojiText.containsPotentialEmoji(text)) {
                return;
            }
            if (settings.isCountRepeatedEnabled()) {
                track(EmojiText.condenseRepeatedEmojis(text)); // keeps at least one copy of each
            }
            track(settings.isEmojiIgnoreEnabled() ? EmojiText.filterEmojis(text) : EmojiText.nameEmoji(text, lang, numbersKey, settings));
        }
    }

    /**
     * Maps the punctuation preset onto an NVDA symbol level. Code-reading
     * mode forces ALL; a custom character list announces exactly those
     * characters (NVDA has no custom mode - its users edit symbols
     * individually, which is what the list approximates here).
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> HYPHEN_NAMED_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile int sHyphenCacheVersion = -1;

    private static boolean isHyphenNamed(VoiceSettings settings, String readingMode, String lang) {
        final String custom = customSymbols(settings, readingMode);
        if (custom != null) {
            return !"a-b".equals(NvdaSymbolProcessor.processCustom("a-b", custom, false, lang));
        }
        final int version = NvdaSymbolProcessor.dataVersion();
        if (version != sHyphenCacheVersion) {
            HYPHEN_NAMED_CACHE.clear();
            sHyphenCacheVersion = version;
        }
        final int level = symbolLevel(settings, readingMode);
        final String key = (lang != null ? lang : "") + '\u0001' + level;
        Boolean cached = HYPHEN_NAMED_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        final boolean named = !"a-b".equals(NvdaSymbolProcessor.processText("a-b", level, false, lang));
        if (HYPHEN_NAMED_CACHE.size() < 256) {
            HYPHEN_NAMED_CACHE.put(key, named);
        }
        return named;
    }

    private static String processNvdaSymbols(String text, VoiceSettings settings, String readingMode,
            String lang, boolean collapse) {
        final String custom = customSymbols(settings, readingMode);
        if (custom != null) {
            return NvdaSymbolProcessor.processCustom(text, custom, collapse, lang);
        }
        return NvdaSymbolProcessor.processText(text, symbolLevel(settings, readingMode), collapse,
                lang);
    }

    private static final String QUOTES = "'\"‘’“”«»‹›";
    /** One symbol between quotes, not inside a word (espeak-ng issue #150). */
    private static final Pattern QUOTED_SYMBOL = Pattern.compile("(?<![\\p{L}\\p{N}])[" + QUOTES
            + "]([\\p{P}\\p{S}])[" + QUOTES + "](?![\\p{L}\\p{N}])");

    /**
     * "press '_' to" -> "press 'line' to": the symbol's name in the
     * voice's language (NVDA's table, as for character navigation); a symbol
     * with no name is left alone.
     */
    static String nameQuotedSymbols(String text, String lang) {
        return AsciiUtils.replaceMatches(QUOTED_SYMBOL, text, m -> {
            final String symbol = m.group(1);
            final String name = NvdaSymbolProcessor.processSingleSymbol(symbol, lang).trim();
            if (name.isEmpty() || name.equals(symbol)) {
                return null;
            }
            final String all = m.group();
            return all.charAt(0) + name + all.charAt(all.length() - 1);
        });
    }

    /** The NVDA symbol level the preset (or code mode) selects. */
    private static int symbolLevel(VoiceSettings settings, String readingMode) {
        if (VoiceSettings.READING_CODE.equals(readingMode)) {
            return NvdaSymbolProcessor.LEVEL_ALL;
        }
        final int preset = settings.getPunctuationLevel();
        final String chars = settings.getPunctuationCharacters();
        if (preset == SpeechSynthesis.PUNCT_ALL) {
            return NvdaSymbolProcessor.LEVEL_ALL;
        }
        if (preset == SpeechSynthesis.PUNCT_NONE || chars == null || chars.isEmpty()) {
            return NvdaSymbolProcessor.LEVEL_NONE;
        }
        if (chars.equals(VoiceSettings.PUNCTUATION_CHARS_SOME)) {
            return NvdaSymbolProcessor.LEVEL_SOME;
        }
        return NvdaSymbolProcessor.LEVEL_MOST;
    }

    /** The custom character list in force, or null when a level applies. */
    private static String customSymbols(VoiceSettings settings, String readingMode) {
        if (VoiceSettings.READING_CODE.equals(readingMode)) {
            return null;
        }
        final int preset = settings.getPunctuationLevel();
        final String chars = settings.getPunctuationCharacters();
        if (preset == SpeechSynthesis.PUNCT_ALL || preset == SpeechSynthesis.PUNCT_NONE
                || chars == null || chars.isEmpty()
                || chars.equals(VoiceSettings.PUNCTUATION_CHARS_SOME)
                || chars.equals(VoiceSettings.PUNCTUATION_CHARS_MOST)) {
            return null;
        }
        return chars;
    }

    public static TextOffsetMap chainOffset(TextOffsetMap previous, String before, String after) {
        if (before == after || before.equals(after)) {
            return previous;
        }
        return TextOffsetMap.diff(before, after).composeWith(previous);
    }

    // ==========================================
    // Fast-path Predicates & Char Scanners
    // ==========================================

    /**
     * True if {@code text} contains exactly one Unicode code point after
     * trimming leading/trailing chars {@code <= ' '} (matching {@code String.trim()} semantics),
     * or one Indian akshara ({@link IndianText#isSingleIndicCluster}): what a screen reader
     * types or moves over as one character in those scripts.
     * Correctly handles supplementary code points (surrogate pairs) such as emoji or astral symbols.
     */
    public static boolean isSingleCharacter(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int len = text.length();
        if (len == 1) {
            return text.charAt(0) > ' ';
        }
        int start = 0;
        int end = len;
        while (start < end && text.charAt(start) <= ' ') start++;
        while (end > start && text.charAt(end - 1) <= ' ') end--;
        int trimmedLen = end - start;
        if (trimmedLen <= 0) {
            return false;
        }
        if (trimmedLen == 1) {
            return true;
        }
        if (trimmedLen == 2 && Character.isHighSurrogate(text.charAt(start))
                && Character.isLowSurrogate(text.charAt(start + 1))) {
            return true;
        }
        return text.codePointCount(start, end) == 1 || IndianText.isSingleIndicCluster(text, start, end);
    }

    private static boolean containsHangControls(String text) {
        final int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x20) {
                if (c != '\t' && c != '\n' && c != '\r') return true;
            } else if (c >= 0x7F) {
                if (c == 0x7F || c == 0x200B || c == 0x200E || c == 0x200F || (c >= 0x202A && c <= 0x202E)
                        || (c >= 0x2060 && c <= 0x2064) || c == 0xFEFF) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Indian number reading for this voice: Indian voices by default, or every voice. */
    private static boolean indianNumbers(VoiceSettings settings, String lang) {
        final String voices = settings.getIndianNumberingVoices();
        return VoiceSettings.INDIAN_NUMBERING_ALL.equals(voices)
                || (VoiceSettings.INDIAN_NUMBERING_INDIAN.equals(voices) && LanguageTags.isIndianLanguage(lang));
    }

    private static boolean containsDigit(String text) {
        for (int i = 0; i < text.length(); ) {
            final int cp = text.codePointAt(i);
            if (Character.isDigit(cp)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    // ==========================================
    // Text Transformation Methods
    // ==========================================

    public static String sanitizeForWatchdog(String text, boolean isSsml) {
        if (text == null || text.isEmpty()) return text;
        if (containsHangControls(text)) {
            text = HANG_CONTROLS.matcher(text).replaceAll("");
        }
        if (!isSsml && (text.contains("[[") || text.contains("]]"))) {
            text = EDGE_BRACKET_RUN.matcher(text).replaceAll(" ");
        }
        return text;
    }

    public static String stripUnpairedSurrogates(String text) {
        if (text == null) return null;
        StringBuilder sb = null;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c >= 0xD800 && c <= 0xDFFF) {
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
                        // Valid surrogate pair: keep both and advance past the low surrogate
                        if (sb != null) {
                            sb.append(c);
                            sb.append(text.charAt(i + 1));
                        }
                        i++;
                        continue;
                    }
                    // Unpaired high surrogate: drop it
                    if (sb == null) {
                        sb = new StringBuilder(length);
                        sb.append(text, 0, i);
                    }
                    continue;
                } else {
                    // Stray low surrogate without preceding high surrogate: drop it
                    if (sb == null) {
                        sb = new StringBuilder(length);
                        sb.append(text, 0, i);
                    }
                    continue;
                }
            }
            if (sb != null) {
                sb.append(c);
            }
        }
        return sb != null ? sb.toString() : text;
    }

    public static String simplifyUrls(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return AsciiUtils.replaceMatches(PATTERN_URL, text, m -> formatSimplifiedUrl(m.group(0)));
    }

    private static String formatSimplifiedUrl(String url) {
        String trailing = "";
        int end = url.length();
        while (end > 0) {
            char c = url.charAt(end - 1);
            if (c == '.' || c == ',' || c == ';' || c == '!' || c == '?' || c == '"' || c == '\'' || c == '>') {
                end--;
            } else if (c == ')' || c == ']' || c == '}') {
                // If closing bracket is unmatched within the URL, it belongs to enclosing text
                char open = (c == ')') ? '(' : (c == ']' ? '[' : '{');
                int opens = 0;
                int closes = 0;
                for (int k = 0; k < end; k++) {
                    if (url.charAt(k) == open) opens++;
                    else if (url.charAt(k) == c) closes++;
                }
                if (closes > opens) {
                    end--;
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        if (end < url.length()) {
            trailing = url.substring(end);
            url = url.substring(0, end);
        }

        String s = url;
        if (s.regionMatches(true, 0, "https://", 0, 8)) {
            s = s.substring(8);
        } else if (s.regionMatches(true, 0, "http://", 0, 7)) {
            s = s.substring(7);
        }
        if (s.regionMatches(true, 0, "www.", 0, 4)) {
            s = s.substring(4);
        }
        int qIdx = s.indexOf('?');
        boolean hasLongParams = false;
        String query = "";
        if (qIdx != -1) {
            query = s.substring(qIdx);
            s = s.substring(0, qIdx);
            if (query.length() > 10) {
                hasLongParams = true;
            }
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (hasLongParams) {
            s = s + " with parameters";
        } else if (!query.isEmpty()) {
            s = s + query;
        }
        s = IndianText.SLASH_RUN.matcher(s).replaceAll(" slash ");
        if (!trailing.isEmpty()) {
            return " link " + s.trim() + " " + trailing;
        }
        return " link " + s.trim() + " ";
    }

    // ==========================================
    // CamelCase / PascalCase Splitting
    // ==========================================

    private static final Pattern CAMEL_CASE_LOWER_UPPER = Pattern.compile("(?<=[\\p{Ll}\\d])(?=[\\p{Lu}])");
    // Android's ICU regex rejects unbounded look-behind ({2,}, *, +), unlike
    // desktop JDK: "(?<=[Lu]{2,})" throws PatternSyntaxException on device and
    // kills TextPreprocessor class init (all synthesis). Exactly-two is
    // equivalent here: preceded by 2+ uppercase iff the last two are uppercase.
    private static final Pattern CAMEL_CASE_UPPER_RUN = Pattern.compile("(?<=[\\p{Lu}][\\p{Lu}])(?=[\\p{Lu}][\\p{Ll}])");

    public static boolean containsCamelCase(String text) {
        if (text == null || text.length() < 2) return false;
        for (int i = 0, n = text.length() - 1; i < n; i++) {
            char c1 = text.charAt(i);
            char c2 = text.charAt(i + 1);
            if (((c1 >= 'a' && c1 <= 'z') || (c1 >= '0' && c1 <= '9')) && (c2 >= 'A' && c2 <= 'Z')) return true;
            if (i + 2 < text.length() && c1 >= 'A' && c1 <= 'Z' && c2 >= 'A' && c2 <= 'Z') {
                char c3 = text.charAt(i + 2);
                if (c3 >= 'a' && c3 <= 'z') return true;
            }
        }
        return false;
    }

    public static String splitCamelCase(String text) {
        if (!containsCamelCase(text)) return text;
        String s = CAMEL_CASE_LOWER_UPPER.matcher(text).replaceAll(" ");
        s = CAMEL_CASE_UPPER_RUN.matcher(s).replaceAll(" ");
        return s;
    }

    public static String formatDigitGrouping(String text, String mode, int threshold) {
        if (text == null || text.isEmpty() || mode == null
                || VoiceSettings.DIGIT_GROUP_OFF.equals(mode)) {
            return text;
        }
        final boolean withPause = VoiceSettings.isDigitGroupingWithPause(mode);
        final String delimiter = withPause ? ", " : " ";

        if (VoiceSettings.DIGIT_GROUP_SINGLE.equals(mode)
                || VoiceSettings.DIGIT_GROUP_SINGLE_PAUSE.equals(mode)) {
            return separateDigits(text, delimiter);
        }
        final int groupSize = (VoiceSettings.DIGIT_GROUP_DOUBLE.equals(mode)
                || VoiceSettings.DIGIT_GROUP_DOUBLE_PAUSE.equals(mode)) ? 2 : 3;
        final int len = text.length();
        StringBuilder out = new StringBuilder(len + 16);
        int i = 0;
        while (i < len) {
            int cp = text.codePointAt(i);
            if (Character.isDigit(cp)) {
                int runStart = i;
                int digitCount = 0;
                while (i < len) {
                    int c = text.codePointAt(i);
                    if (Character.isDigit(c)) {
                        digitCount++;
                        i += Character.charCount(c);
                    } else if (isGroupingComma(text, i)) {
                        i++;
                    } else {
                        break;
                    }
                }
                int runEnd = i;
                final int effectiveThreshold = (groupSize == 2) ? 4 : Math.max(groupSize, threshold);
                boolean regroup = digitCount >= effectiveThreshold;
                if (!regroup) {
                    out.append(text, runStart, runEnd);
                } else {
                    int firstGroupLen = digitCount % groupSize;
                    if (firstGroupLen == 0) {
                        firstGroupLen = groupSize;
                    }
                    int currentGroupCount = 0;
                    int targetGroupSize = firstGroupLen;
                    boolean firstGroupDone = false;
                    for (int j = runStart; j < runEnd; ) {
                        int c = text.codePointAt(j);
                        int charCount = Character.charCount(c);
                        if (Character.isDigit(c)) {
                            if (firstGroupDone && currentGroupCount == 0) {
                                out.append(delimiter);
                            }
                            out.appendCodePoint(c);
                            currentGroupCount++;
                            if (currentGroupCount == targetGroupSize) {
                                firstGroupDone = true;
                                currentGroupCount = 0;
                                targetGroupSize = groupSize;
                            }
                        }
                        j += charCount;
                    }
                }
            } else {
                out.appendCodePoint(cp);
                i += Character.charCount(cp);
            }
        }
        return out.toString();
    }

    /**
     * A thousands separator, not a decimal comma: followed by exactly three
     * digits (1,234,567), or two then another comma (Indian 12,34,567).
     * German "3,14" keeps its comma.
     */
    private static boolean isGroupingComma(String text, int i) {
        if (text.charAt(i) != ',') return false;
        int j = i + 1;
        int digits = 0;
        while (j < text.length() && Character.isDigit(text.charAt(j))) {
            j++;
            digits++;
        }
        return digits == 3 || (digits == 2 && j < text.length() && text.charAt(j) == ',');
    }

    public static String separateDigits(String text, String delimiter) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final int len = text.length();
        StringBuilder out = new StringBuilder(len * 2);
        boolean prevWasDigit = false;
        for (int i = 0; i < len; ) {
            final int c = text.codePointAt(i);
            final int charCount = Character.charCount(c);
            final boolean isDigit = Character.isDigit(c);
            if (isDigit) {
                if (prevWasDigit) {
                    out.append(delimiter);
                }
                out.appendCodePoint(c);
                prevWasDigit = true;
            } else if (prevWasDigit && isGroupingComma(text, i)) {
                prevWasDigit = true; // dropped: the digits are read one by one anyway
            } else {
                // A decimal point or comma stays attached ("3.1 4" is read
                // "three point one four"; "3. 1 4" would lose the point).
                out.appendCodePoint(c);
                prevWasDigit = false;
            }
            i += charCount;
        }
        return out.toString();
    }

    public static boolean endsWithQuestionOrExclamation(String text) {
        if (text == null) return false;
        int end = text.length();
        while (end > 0) {
            char c = text.charAt(end - 1);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == ')' || c == ']'
                    || c == '}' || c == '”' || c == '’' || c == '»' || c == '›'
                    || c == '』' || c == '」' || c == '）' || c == '】') {
                end--;
                continue;
            }
            break;
        }
        if (end == 0) return false;
        char last = text.charAt(end - 1);
        return last == '?' || last == '!' || last == '？' || last == '！'
                || last == '؟' || last == '\u037E' || last == '‽' || last == '⸘';
    }

    public static List<String> chunkForWatchdog(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            chunks.add("");
            return chunks;
        }
        int cap = MAX_REQUEST_CHARS;
        if (text.length() > cap && Character.isLowSurrogate(text.charAt(cap))) {
            cap--;
        }
        String capped = text.length() > cap ? text.substring(0, cap) : text;
        if (capped.length() <= MAX_CHUNK_CHARS) {
            chunks.add(capped);
            return chunks;
        }

        final int len = capped.length();
        int start = 0;
        while (start < len && chunks.size() < MAX_CHUNKS) {
            if (len - start <= MAX_CHUNK_CHARS) {
                chunks.add(capped.substring(start));
                break;
            }

            int targetEnd = start + MAX_CHUNK_CHARS;
            int cutPoint = -1;

            for (int i = targetEnd - 1; i > start; i--) {
                char c = capped.charAt(i);
                if (isPunctOrNewline(c)) {
                    if (c == '.' && i > start && Character.isDigit(capped.charAt(i - 1))
                            && i + 1 < len && Character.isDigit(capped.charAt(i + 1))) {
                        continue;
                    }
                    if (c == '.' && isAbbreviationOrInitial(capped, start, i)) {
                        continue;
                    }

                    int p = i + 1;
                    while (p < len && isPunctOrNewline(capped.charAt(p))) {
                        p++;
                    }
                    while (p < len && (capped.charAt(p) == ' ' || capped.charAt(p) == '\t')) {
                        p++;
                    }
                    if (p <= targetEnd + 16) {
                        cutPoint = p;
                        break;
                    }
                }
            }

            if (cutPoint <= start) {
                for (int i = targetEnd - 1; i > start; i--) {
                    if (capped.charAt(i) <= ' ') {
                        int p = i + 1;
                        while (p < len && capped.charAt(p) <= ' ') {
                            p++;
                        }
                        if (p <= targetEnd) {
                            cutPoint = p;
                            break;
                        }
                    }
                }
            }

            if (cutPoint <= start) {
                cutPoint = targetEnd;
                // Never between the halves of a surrogate pair (emoji,
                // supplementary CJK): each chunk would get a lone half.
                if (Character.isLowSurrogate(capped.charAt(cutPoint))) {
                    cutPoint--;
                }
                // Nor inside a ReadIn open sequence (open + three language
                // letters): split there, the first chunk ends with a lone
                // open mark (no language) and the next starts with orphan
                // letters, so the word loses its read-in language.
                for (int k = cutPoint - 1; k >= cutPoint - 3 && k > start; k--) {
                    if (ReadIn.isOpen(capped.charAt(k))) {
                        cutPoint = k;
                        break;
                    }
                }
            }

            chunks.add(capped.substring(start, cutPoint));
            start = cutPoint;
        }
        return chunks;
    }

    private static boolean isAbbreviationOrInitial(String s, int start, int dotIndex) {
        int wordStart = dotIndex - 1;
        while (wordStart >= start && Character.isLetter(s.charAt(wordStart))) {
            wordStart--;
        }
        wordStart++;
        int wordLen = dotIndex - wordStart;
        if (wordLen == 1) {
            return true;
        }
        if (wordLen >= 2 && wordLen <= 4) {
            String word = AsciiUtils.toAsciiLowerCase(s, wordStart, dotIndex);
            if ("dr".equals(word) || "mr".equals(word) || "mrs".equals(word) || "ms".equals(word)
                    || "prof".equals(word) || "sr".equals(word) || "jr".equals(word) || "vs".equals(word)
                    || "eg".equals(word) || "ie".equals(word) || "etc".equals(word) || "rs".equals(word)
                    || "re".equals(word) || "al".equals(word) || "no".equals(word) || "st".equals(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPunctOrNewline(char c) {
        // Commas (Arabic, CJK) never end a chunk: a cut there breaks the sentence's tune.
        return c == '.' || c == '!' || c == '?' || c == ';' || c == '\n'
                || (isScriptPunctuation(c) && c != '،' && c != '、' && c != '，');
    }
}


