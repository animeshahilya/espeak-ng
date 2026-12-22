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
import com.animeshahilya.espeakng.TtsService;
import com.animeshahilya.espeakng.Voice;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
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

    /**
     * A colon typed for the visarga (ः), common where keyboards lack it:
     * eSpeak reads ':' as punctuation, so "पुन:" came out as "pun" and a
     * pause. Only where the colon cannot be punctuation: inside a word
     * (दु:ख, नि:शुल्क) or closing a common visarga word (अत:, पुन:). A
     * colon after any other word ("नाम: राम") stays a pause.
     */
    private static final Pattern VISARGA_COLON = Pattern.compile(
            "(?<=[\\u0900-\\u0963]):(?=[\\u0915-\\u0939\\u0958-\\u095F])"
            + "|(?<![\\u0900-\\u097F])(अत|पुन|प्रात|प्राय|नम|स्वत|क्रमश|मुख्यत|सामान्यत|विशेषत|अंतत"
            + "|अन्तत|वस्तुत|संभवत|सम्भवत|पूर्णत|मूलत|अंशत|प्रथमत|फलत|तत):");
    // Multi-script punctuation marks (Arabic, Urdu, Indic, CJK, Khmer, Tibetan, fullwidth)
    // that require a trailing space to prevent merging with subsequent words.
    private static final Pattern SCRIPT_PUNCTUATION_BOUNDARY = Pattern.compile(
            "([।॥،؛؟۔。、།༎។៕！？，．]+)([^\\s\\p{Pe}\\p{Pf}\"\'”’।॥،؛؟۔。、།༎។៕！？，．])");

    public static boolean isScriptPunctuation(char c) {
        return c == '।' || c == '॥' || c == '\u060C' || c == '\u061B' || c == '\u061F'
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

    /** The Indian scripts' letters and signs, U+0900-U+0DFF. */
    private static final String INDIC = "[\\u0900-\\u0963\\u0970-\\u0DFF]";
    /** A word of an Indian script, its closing . ! or ?, and the next word with no space between. */
    private static final Pattern INDIC_SENTENCE_JOIN = Pattern.compile(
            "(" + INDIC + "+)([.!?]+)(?=" + INDIC + "+(\\.?))");
    /** Verbs of one syllable that end sentences in Devanagari. */
    private static final Set<String> SHORT_ENDINGS = new java.util.HashSet<>(
            java.util.Arrays.asList("है", "हैं", "हूँ", "हूं", "हो", "था", "थी", "थे", "थीं", "दो", "लो"));

    /**
     * Puts the space back after a sentence's end in Indian scripts
     * ("వెళ్ళాను.తర్వాత"): eSpeak ends a sentence only before a space, so
     * the two were read as one without a pause (Telugu tester, 2026-12-22).
     * These scripts have no capitals to tell a new sentence by. Initials and
     * abbreviations ("ఎన్.టి.ఆర్", "डॉ.राम") have one syllable and stay.
     */
    static String separateIndicSentences(String text) {
        final Matcher m = INDIC_SENTENCE_JOIN.matcher(text);
        StringBuilder out = null;
        int copied = 0;
        while (m.find()) {
            final boolean stop = m.group(2).equals(".");
            if (stop && (!m.group(3).isEmpty() && syllables(m.group(1)) < 3
                    || syllables(m.group(1)) < 2 && !SHORT_ENDINGS.contains(m.group(1)))) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length() + 8);
            }
            out.append(text, copied, m.end()).append(' ');
            copied = m.end();
        }
        return out == null ? text : out.append(text, copied, text.length()).toString();
    }

    /** Letters that carry a vowel: a consonant with a virama after it does not. */
    private static int syllables(String word) {
        int n = 0;
        for (int i = 0; i < word.length(); i++) {
            if (Character.isLetter(word.charAt(i))
                    && (i + 1 == word.length() || !isVirama(word.charAt(i + 1)))) {
                n++;
            }
        }
        return n;
    }

    private static boolean isVirama(char c) {
        return c == '\u0DCA' || (c >= '\u0900' && c <= '\u0D7F' && (c & 0x7F) == 0x4D);
    }

    private static final Pattern BANKING_SLASH_TXN =
            Pattern.compile("(?i)\\b(UPI|TXN|REF|IMPS|NEFT|RTGS)/([A-Za-z0-9/]+)");
    /** A scale word right after an amount: "rupees" goes after it ("₹5 लाख"). */
    private static final String AMOUNT_UNITS = "k|l|lacs?|lakhs?|cr|crores?|thousand|hazar|million|billion"
            + "|लाख|करो(?:\\x{95C}|ड\\x{93C}?)|कोटी|ह(?:\\x{95B}|ज\\x{93C}?)ार|अरब";
    private static final Pattern CURRENCY_PREFIX =
            Pattern.compile("(?i)(?:₹\\s*|\\b(?:Rs\\.?|Re\\.?|INR)\\s*)([0-9]+(?:,[0-9]+)*(?:\\.[0-9]+)?)(?:\\s*("
                    + AMOUNT_UNITS + "))?(?![\\p{L}\\p{M}\\p{N}_])(?:\\s*(?:/-|/=|--))?");
    private static final Pattern INDIAN_NUMBER_COMMAS =
            Pattern.compile("\\b(\\d{1,2}(?:,\\d{2})+,\\d{3})(\\.\\d+)?\\b");
    private static final Pattern SHORTHAND_THOUSAND =
            Pattern.compile("(?i)\\b(\\d+(?:\\.\\d+)?)\\s*k\\b");
    // Capital L only: a bare lowercase "l" is litres ("2 l of water").
    private static final Pattern SHORTHAND_LAKH =
            Pattern.compile("\\b(\\d+(?:\\.\\d+)?)\\s*(?:L|(?i:lacs?|lakhs?))\\b");
    private static final Pattern SHORTHAND_CRORE =
            Pattern.compile("(?i)\\b(\\d+(?:\\.\\d+)?)\\s*(?:cr|crore|crores)\\b");
    private static final Pattern SLASH_RUN =
            Pattern.compile("/+");

    private static final Pattern PATTERN_URL = Pattern.compile(
            "\\b(?:https?://|www\\.)[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/[^\\s]*)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SPACE_RUNS = Pattern.compile(" {2,}");

    // ICAO spellings, matching NVDA's characterDescriptions.dic ("Alfa",
    // "Juliett", "Xray" - the Consultative Committee's spellings, chosen for
    // cross-accent clarity, not the common misspellings).
    private static final String[] NATO_PHONETICS = {
            "Alfa", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf",
            "Hotel", "India", "Juliett", "Kilo", "Lima", "Mike", "November",
            "Oscar", "Papa", "Quebec", "Romeo", "Sierra", "Tango", "Uniform",
            "Victor", "Whiskey", "Xray", "Yankee", "Zulu"
    };

    // ==========================================
    // Core Pipeline Execution
    // ==========================================

    public static Result process(
            String text,
            Voice voice,
            VoiceSettings settings,
            boolean isSsml,
            TextOffsetMap initialOffsetMap,
            Context storageContext) {
        return process(text, voice, settings, isSsml, initialOffsetMap, storageContext, false);
    }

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

        final Edits edits = new Edits(initialOffsetMap);
        final String lang = languageTag(voice);
        // Numbers follow the voice language's card (Speech by language), else the main setting.
        final String numbersKey = voice == null ? null : com.animeshahilya.espeakng.Voice.iso3Language(voice.locale);
        final boolean english = isEnglish(lang);
        final boolean readsEnglishText = readsEnglishText(lang);

        if (!isSsml) {
            if (text.indexOf('\u0001') != -1) {
                text = edits.track(text, text.replace("\u0001", ""));
            }
            text = edits.track(text, stripUnpairedSurrogates(text));
            if (text.contains("[[")) {
                text = edits.track(text, text.replace("[[", "[ ["));
            }
        }

        if (settings.isUnicodeNormalizationEnabled()) {
            UnicodeNormalization.Result normalization = UnicodeNormalization.normalize(text);
            if (normalization != null) {
                text = normalization.text;
                edits.map = TextOffsetMap.fromBoundaryMap(normalization.boundaryMap())
                        .composeWith(edits.map);
            }
        }

        text = edits.track(text, sanitizeForWatchdog(text, isSsml));

        if (!isSsml && containsScriptPunctuation(text)) {
            text = edits.track(text, preprocessScriptPunctuation(text));
        }
        // Not for eSpeak in other languages: it gets the text NVDA would send.
        if (!isSsml && (naturalVoice || isIndianLanguage(lang))) {
            text = edits.track(text, separateIndicSentences(text));
        }

        UserDictionaryManager dictManager = null;
        if (!isSsml && settings.isUserDictionaryEnabled() && storageContext != null) {
            // Resolved once: getInstance() is static synchronized, and the
            // single-character path below needs the same instance.
            dictManager = UserDictionaryManager.getInstance(storageContext);
            text = edits.track(text, dictManager.applyRules(text, lang));
        }

        final boolean isSingleCharacterUtterance = !isSsml && isSingleCharacter(text);

        if (isSingleCharacterUtterance) {
            boolean characterRuleApplied = false;
            if (dictManager != null) {
                String before = text;
                text = edits.track(text, dictManager.applyCharacterRule(text, lang));
                characterRuleApplied = !text.equals(before);
            }
            if (!characterRuleApplied) {
                if (!VoiceSettings.PHONETIC_OFF.equals(settings.getPhoneticLetters())) {
                    text = edits.track(text, expandNatoSpelling(text, lang));
                }
                // Any voice: it only names Devanagari signs.
                if (settings.isSpokenDiacriticsEnabled()) {
                    text = edits.track(text, expandDevanagariDiacritic(text, lang));
                }
                // NVDA processSpeechSymbol: character navigation always names
                // the character, independent of the symbol level. No-op for
                // letters and whitespace (the lookup trims first).
                text = edits.track(text, NvdaSymbolProcessor.processSingleSymbol(text, lang));
            }
            if (containsPotentialEmoji(text)) {
                // A lone emoji has no words around it: the voice's language,
                // or English if that is the choice.
                text = edits.track(text, settings.isEmojiIgnoreEnabled() ? filterEmojis(text)
                        : clarifyEmojiAnnouncements(skinTones(text, settings), VoiceSettings.EMOJI_ENGLISH.equals(
                                settings.getEmojiLanguage(numbersKey)) ? "en" : lang));
            }
            // A lone digit keeps the two number settings the full path applies.
            if (containsDigit(text)) {
                if (VoiceSettings.NUMBERS_ENGLISH.equals(settings.getNumbersLanguage(numbersKey))
                        && VoiceSettings.READING_NORMAL.equals(settings.getReadingMode())
                        && !english && !isLatinScript(lang)) {
                    text = edits.track(text, NumberReading.englishNumbers(text, true));
                }
                if (indianNumbers(settings, lang)) {
                    text = edits.track(text, normalizeIndicDigits(text));
                }
            }
            return new Result(text, edits.map, true);
        }

        if (!isSsml && settings.isSimplifyUrlsEnabled()) {
            text = edits.track(text, simplifyUrls(text));
        }

        // Read once: getReadingMode() re-reads SharedPreferences, and the
        // value is consulted by the number extras, the spelling/phonetic
        // branches below and the NVDA pass (code mode selects level ALL there).
        final String readingMode = settings.getReadingMode();
        final boolean normalReading = !isSsml && VoiceSettings.READING_NORMAL.equals(readingMode);
        final boolean indianNumbers = indianNumbers(settings, lang);

        // Universal tech word, app name & acronym normalization: ensures natural
        // voices (Piper, SYSPIN, Rasa, Kokoro, eSpeak) pronounce terms like ChatGPT,
        // GPay, Gmail, WhatsApp, YouTube, UPI, OTP, WiFi, PayTM, PhonePe properly.
        if (normalReading && settings.isCleanMarkdownEnabled()) {
            text = edits.track(text, cleanMarkdown(text));
        }
        if (normalReading && (naturalVoice || settings.isNormalizeTechWordsEnabled())) {
            text = edits.track(text, TechWordsNormalizer.process(text));
        }
        // Natural voices read "9876543210" as "nine billion ...".
        if (normalReading && naturalVoice) {
            text = edits.track(text, NumberReading.spellLongNumbers(text));
        }

        // Beta extra: Hinglish words become Devanagari, which eSpeak's own
        // script detection then reads with Hindi pronunciation. Before the
        // code pass, so Hindi code words ("pin" -> पिन) still mark a code.
        if (normalReading && settings.isHinglishEnabled()
                && readsEnglishText) {
            text = edits.track(text, HinglishReader.process(text));
        }

        // Opt-in extras, off by default. Codes run first so a code is never
        // read as money; money keeps its digits for the Indian pass below.
        if (normalReading && settings.isReadCodesEnabled()) {
            text = edits.track(text, NumberReading.readCodes(text));
        }
        if (normalReading && settings.isReadDatesEnabled()) {
            text = edits.track(text, NumberReading.readDates(text));
        }
        if (normalReading && settings.isReadDimensionsEnabled()) {
            text = edits.track(text, NumberReading.readDimensions(text));
        }
        if (normalReading && settings.isReadTemperaturesEnabled()) {
            text = edits.track(text, NumberReading.readTemperatures(text));
        }
        if (normalReading && settings.isReadPhoneNumbersEnabled()) {
            text = edits.track(text, NumberReading.readPhoneNumbers(text));
        }
        if (normalReading && settings.isExpandAbbreviationsEnabled()
                && readsEnglishText) {
            text = edits.track(text, Abbreviations.process(text));
        }
        if (normalReading && settings.isReadMoneyEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readMoney(text, !indianNumbers));
        }
        if (normalReading && settings.isReadRomanNumeralsEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readRomanNumerals(text));
        }
        if (normalReading && settings.isReadMathEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readMath(text));
        }
        if (normalReading && settings.isReadFractionsEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readFractions(text));
        }
        if (normalReading && settings.isReadSubSuperEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readSubSuper(text));
        }
        if (normalReading && settings.isReadOrdinalsEnabled()
                && readsEnglishText) {
            text = edits.track(text, NumberReading.readOrdinals(text));
        }
        if (!isSsml && readsEnglishText
                && (VoiceSettings.READING_CODE.equals(readingMode)
                        || (normalReading && settings.isSplitCamelCaseEnabled()))) {
            text = edits.track(text, splitCamelCase(text));
        }

        // Opt-in (Mixed languages -> Numbers and times): non-Latin-script
        // voices read English words in English but numbers in their own
        // language; written out as English words, numbers inside English
        // text follow the English, or all of them are English.
        final String numbers = settings.getNumbersLanguage(numbersKey);
        if (normalReading && !english && !isLatinScript(lang)
                && (VoiceSettings.NUMBERS_AROUND.equals(numbers)
                        || VoiceSettings.NUMBERS_ENGLISH.equals(numbers))) {
            text = edits.track(text, NumberReading.englishNumbers(text,
                    VoiceSettings.NUMBERS_ENGLISH.equals(numbers)));
        }

        // Indian voices by default; every other voice reads these exactly as
        // NVDA's eSpeak does ("5k", "2 l", "12,34,567" untouched) unless the
        // user picks "All voices".
        if (!isSsml && indianNumbers) {
            text = edits.track(text, preprocessIndianText(text, lang));
        }

        // Phonetic letters "Always" reads every letter as Alfa, Bravo and so
        // on; it replaces spelling (which it already implies) but not code mode.
        if (!isSsml
                && VoiceSettings.PHONETIC_ALWAYS.equals(settings.getPhoneticLetters())
                && !VoiceSettings.READING_CODE.equals(readingMode)) {
            text = edits.track(text, expandPhoneticMode(text, lang));
        } else if (!isSsml && VoiceSettings.READING_SPELLING.equals(readingMode)) {
            text = edits.track(text, expandSpellingMode(text));
        }

        // NVDA architecture: one symbol pass owns announcement, levels and
        // repeat collapsing. It runs before emoji condensing so the ", "
        // separators the condensing inserts are never mistaken for content
        // punctuation. Single-character utterances returned early above.
        // Opt-in first: a lone symbol in quotes ("press '_' to") is named,
        // whatever the level, so the quotes never hold silence.
        if (normalReading && settings.isNameQuotedSymbolsEnabled()) {
            text = edits.track(text, nameQuotedSymbols(text, lang));
        }
        String repeatedCharsMode = null;
        if (!isSsml) {
            // Opt-in: brackets and quotes the level would name become sounds
            // (markers TtsService turns into tones); the pass below then
            // leaves the markers alone, as they are not symbols it knows.
            if (settings.isPunctuationSoundsEnabled()) {
                text = edits.track(text, Earcons.mark(text, symbolLevel(settings, readingMode),
                        customSymbols(settings, readingMode), lang));
            }
            // Read once here: the emoji condensing below needs the same mode.
            repeatedCharsMode = settings.getRepeatedCharactersMode();
            text = edits.track(text, processNvdaSymbols(text, settings, readingMode, lang,
                    repeatedCharsMode));
        }

        // Digit grouping (digits/pairs/triplets with space or pause).
        // Runs after the symbol pass so commas inserted for pauses are never
        // announced as "comma", but act as clause pauses in the TTS engine.
        final String digitGrouping = settings.getDigitGroupingMode();
        final boolean useGrouping = !isSsml
                && digitGrouping != null
                && !VoiceSettings.DIGIT_GROUP_OFF.equals(digitGrouping);
        if (useGrouping) {
            text = edits.track(text,
                    formatDigitGrouping(text, digitGrouping, settings.getDigitGroupThreshold()));
        }

        // After the symbol pass, so the commas it adds are pauses, never
        // announced as "comma".
        if (normalReading && settings.isPhrasePausesEnabled()
                && PhrasePauses.supports(lang)) {
            text = edits.track(text, PhrasePauses.process(text, lang));
        }

        // One emoji probe serves both steps: condensing repeated emoji keeps
        // at least one copy of every cluster, so presence cannot change.
        final boolean hasEmoji = !isSsml && containsPotentialEmoji(text);
        if (hasEmoji && repeatedCharsMode != null
                && !VoiceSettings.REPEATED_CHARS_OFF.equals(repeatedCharsMode)) {
            text = edits.track(text, condenseRepeatedEmojis(text, repeatedCharsMode));
        }

        if (hasEmoji) {
            text = edits.track(text, settings.isEmojiIgnoreEnabled() ? filterEmojis(text)
                    : nameEmoji(text, lang, numbersKey, settings));
        }

        return new Result(text, edits.map, false);
    }

    /**
     * Maps the punctuation preset onto an NVDA symbol level. Code-reading
     * mode forces ALL; a custom character list announces exactly those
     * characters (NVDA has no custom mode - its users edit symbols
     * individually, which is what the list approximates here).
     */
    private static String processNvdaSymbols(String text, VoiceSettings settings, String readingMode,
            String lang, String repeatedCharsMode) {
        final boolean collapse =
                !VoiceSettings.REPEATED_CHARS_OFF.equals(repeatedCharsMode);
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

    /** The offset map of every length-changing step, composed as the steps run. */
    private static final class Edits {
        TextOffsetMap map;

        Edits(TextOffsetMap map) {
            this.map = map;
        }

        /** Records the step from {@code before} to {@code after}; returns {@code after}. */
        String track(String before, String after) {
            map = chainOffset(map, before, after);
            return after;
        }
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
     * or one Indian akshara ({@link #isSingleIndicCluster}): what a screen reader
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
        return text.codePointCount(start, end) == 1 || isSingleIndicCluster(text, start, end);
    }

    /**
     * One akshara of an Indian (Brahmic) script, U+0900-U+0DFF: a letter
     * with its vowel signs, nukta and other marks, and consonants joined to
     * it by a virama (कि, ड़, क्, क्ष, श्र, கி). TalkBack sends these as one
     * character when typing, deleting and moving by character; counted as
     * several code points they skipped the character path and reached the
     * natural voices, which garble a lone syllable. Other scripts still
     * count code points, as NVDA does.
     */
    static boolean isSingleIndicCluster(CharSequence text, int start, int end) {
        int cp = Character.codePointAt(text, start);
        if (!isBrahmic(cp) || !Character.isLetter(cp)) {
            return false;
        }
        boolean afterVirama = false;
        for (int i = start + Character.charCount(cp); i < end; i += Character.charCount(cp)) {
            cp = Character.codePointAt(text, i);
            final int type = Character.getType(cp);
            final boolean mark = type == Character.NON_SPACING_MARK
                    || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
            if (cp == 0x200C || cp == 0x200D) {
                continue; // (non-)joiners keep a half form or conjunct together
            }
            if (mark && isBrahmic(cp)) {
                afterVirama = isVirama(cp);
            } else if (afterVirama && isBrahmic(cp) && Character.isLetter(cp)) {
                afterVirama = false;
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean isBrahmic(int cp) {
        return cp >= 0x0900 && cp <= 0x0DFF;
    }

    private static boolean isVirama(int cp) {
        switch (cp) {
            case 0x094D: case 0x09CD: case 0x0A4D: case 0x0ACD: case 0x0B4D:
            case 0x0BCD: case 0x0C4D: case 0x0CCD: case 0x0D4D: case 0x0DCA:
                return true;
            default:
                return false;
        }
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

    public static boolean containsPotentialEmoji(String text) {
        final int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) >= 0x2600) {
                return true;
            }
        }
        return false;
    }

    // Language helpers every utterance needs: here, not in NumberReading, so its
    // ~30 regexes (all opt-in features) are compiled only when one is used.
    private static final java.util.Map<String, Boolean> LATIN_SCRIPT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether the language is written in Latin script. Such a voice reads
     * Latin words as its own language, so its numbers already match; any
     * other voice switches to English for Latin words but not for numbers.
     */
    public static boolean isLatinScript(String languageTag) {
        if (languageTag == null || languageTag.isEmpty()) return true;
        Boolean cached = LATIN_SCRIPT_CACHE.get(languageTag);
        if (cached != null) return cached;
        String script = android.icu.util.ULocale.addLikelySubtags(
                android.icu.util.ULocale.forLanguageTag(languageTag)).getScript();
        boolean isLatin = script.isEmpty() || "Latn".equals(script);
        LATIN_SCRIPT_CACHE.put(languageTag, isLatin);
        return isLatin;
    }

    public static boolean isEnglish(String languageTag) {
        if (languageTag == null || languageTag.isEmpty()) return false;
        int len = languageTag.length();
        int start = 0;
        while (start < len && languageTag.charAt(start) <= ' ') {
            start++;
        }
        if (start + 2 <= len) {
            char c0 = languageTag.charAt(start);
            char c1 = languageTag.charAt(start + 1);
            if ((c0 == 'e' || c0 == 'E') && (c1 == 'n' || c1 == 'N')) {
                int end = start + 2;
                return end == len || languageTag.charAt(end) == '-' || languageTag.charAt(end) == '_' || languageTag.charAt(end) <= ' ';
            }
        }
        return false;
    }

    /** Indian number reading for this voice: Indian voices by default, or every voice. */
    private static boolean indianNumbers(VoiceSettings settings, String lang) {
        final String voices = settings.getIndianNumberingVoices();
        return VoiceSettings.INDIAN_NUMBERING_ALL.equals(voices)
                || (VoiceSettings.INDIAN_NUMBERING_INDIAN.equals(voices) && isIndianLanguage(lang));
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

    /**
     * The voices the fork's Indian-language work targets: eSpeak's Indo-Aryan
     * and Dravidian voices (lang/inc, lang/dra) plus Indian English. Every
     * other voice must read text exactly as NVDA's eSpeak does.
     */
    public static boolean isIndianLanguage(String languageTag) {
        if (languageTag == null || languageTag.isEmpty()) return false;
        if (languageTag.regionMatches(true, 0, "en-in", 0, 5)
                && (languageTag.length() == 5 || languageTag.charAt(5) == '-' || languageTag.charAt(5) == '_')) {
            return true;
        }
        final String base = AsciiUtils.baseLanguage(languageTag);
        switch (base) {
            case "as": case "asm":
            case "bn": case "ben":
            case "gu": case "guj":
            case "hi": case "hin":
            case "mr": case "mar":
            case "ml": case "mal":
            case "ne": case "nep":
            case "or": case "ori":
            case "pa": case "pan":
            case "sd": case "snd":
            case "si": case "sin":
            case "ur": case "urd":
            case "kn": case "kan":
            case "ta": case "tam":
            case "te": case "tel":
            case "sa": case "san":
            case "ks": case "kas":
            case "kok": case "bpy":
            case "bho": case "mai": case "hne": case "mag":
                return true;
            default:
                return false;
        }
    }

    /**
     * English voices, and non-Latin voices, which read Latin words in English:
     * the English-text extras (Hinglish, abbreviations, money) apply to both.
     * A Latin-script voice such as French would read their English output
     * as French, so it is left out.
     */
    public static boolean readsEnglishText(String languageTag) {
        return isEnglish(languageTag) || !isLatinScript(languageTag);
    }

    /** Lower-case language subtag of a tag ("mr" for "mr-IN"); "" for null. */
    private static String baseLanguage(String languageTag) {
        return AsciiUtils.baseLanguage(languageTag);
    }

    public static boolean isDevanagariNumberLang(String languageTag) {
        final String base = baseLanguage(languageTag);
        return base.equals("hi") || base.equals("hin") || base.equals("mr") || base.equals("mar")
                || base.equals("ne") || base.equals("nep") || base.equals("sa") || base.equals("san")
                || base.equals("bho") || base.equals("mai") || base.equals("hne") || base.equals("kok");
    }

    public static boolean isMarathi(String languageTag) {
        final String base = baseLanguage(languageTag);
        return base.equals("mr") || base.equals("mar");
    }

    public static boolean isNepali(String languageTag) {
        final String base = baseLanguage(languageTag);
        return base.equals("ne") || base.equals("nep");
    }

    public static boolean isEmojiCodePoint(int codePoint) {
        final int type = Character.getType(codePoint);
        return (type == Character.OTHER_SYMBOL)
                || (codePoint >= 0x1F000 && codePoint <= 0x1FAFF)
                || (codePoint >= 0x2600 && codePoint <= 0x27BF)
                || (codePoint >= 0xFE00 && codePoint <= 0xFE0F)
                || (codePoint >= 0x1F900 && codePoint <= 0x1F9FF)
                || (codePoint >= 0x1F000 && codePoint <= 0x1FFFF);
    }

    public static boolean isRegionalIndicator(int codePoint) {
        return codePoint >= 0x1F1E6 && codePoint <= 0x1F1FF;
    }

    public static boolean isEmojiJoiner(int codePoint) {
        return (codePoint == 0x200D)
                || (codePoint >= 0xFE00 && codePoint <= 0xFE0F)
                || (codePoint >= 0x1F3FB && codePoint <= 0x1F3FF)
                || (codePoint >= 0xE0020 && codePoint <= 0xE007F)
                || (codePoint == 0x20E3);
    }

    public static int getEmojiClusterLength(String text, int start) {
        if (text == null || start < 0 || start >= text.length()) {
            return 0;
        }
        final int len = text.length();
        final int firstCp = text.codePointAt(start);
        if (isRegionalIndicator(firstCp)) {
            int step = Character.charCount(firstCp);
            if (start + step < len) {
                int secondCp = text.codePointAt(start + step);
                if (isRegionalIndicator(secondCp)) {
                    return step + Character.charCount(secondCp);
                }
            }
            return step;
        }
        if (!isEmojiCodePoint(firstCp)) {
            return 0;
        }

        int i = start + Character.charCount(firstCp);
        boolean prevWasZwj = false;
        while (i < len) {
            int cp = text.codePointAt(i);
            if (isRegionalIndicator(cp)) {
                break;
            }
            if (prevWasZwj) {
                prevWasZwj = (cp == 0x200D);
                i += Character.charCount(cp);
                continue;
            }
            if (isEmojiJoiner(cp)) {
                prevWasZwj = (cp == 0x200D);
                i += Character.charCount(cp);
                continue;
            }
            break;
        }
        return i - start;
    }

    public static String condenseRepeatedEmojis(String text, String mode) {
        if (text == null || text.isEmpty() || VoiceSettings.REPEATED_CHARS_OFF.equals(mode)) {
            return text;
        }
        final int len = text.length();
        StringBuilder sb = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            int clusterLen = getEmojiClusterLength(text, i);
            if (clusterLen == 0) {
                int cp = text.codePointAt(i);
                sb.appendCodePoint(cp);
                i += Character.charCount(cp);
                continue;
            }

            String cluster = text.substring(i, i + clusterLen);
            int count = 1;
            int nextPos = i + clusterLen;

            while (nextPos < len) {
                int peek = nextPos;
                while (peek < len && (text.charAt(peek) == ' ' || text.charAt(peek) == ',')) {
                    peek++;
                }
                int nextClusterLen = getEmojiClusterLength(text, peek);
                if (nextClusterLen > 0 && text.regionMatches(peek, cluster, 0, cluster.length())) {
                    count++;
                    nextPos = peek + nextClusterLen;
                } else {
                    break;
                }
            }

            if (count >= 3) {
                if (VoiceSettings.REPEATED_CHARS_COUNT.equals(mode)) {
                    sb.append(cluster).append(", ").append(count).append(" times ");
                } else if (VoiceSettings.REPEATED_CHARS_TRUNCATE.equals(mode)) {
                    sb.append(cluster).append(' ').append(cluster).append(' ').append(cluster).append(' ');
                } else {
                    sb.append(text, i, nextPos);
                }
                i = nextPos;
            } else {
                sb.append(text, i, nextPos);
                i = nextPos;
            }
        }
        return sb.toString();
    }

    // ==========================================
    // Text Transformation Methods
    // ==========================================

    public static String sanitizeForWatchdog(String text) {
        return sanitizeForWatchdog(text, false);
    }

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
        s = SLASH_RUN.matcher(s).replaceAll(" slash ");
        if (!trailing.isEmpty()) {
            return " link " + s.trim() + " " + trailing;
        }
        return " link " + s.trim() + " ";
    }

    public static String condenseRepeatedCharacters(String text, String mode) {
        return condenseRepeatedCharacters(text, mode, null);
    }

    public static String condenseRepeatedCharacters(String text, String mode, String lang) {
        if (text == null || text.isEmpty() || VoiceSettings.REPEATED_CHARS_OFF.equals(mode)) {
            return text;
        }
        // NVDA owns repeat collapsing now (" 20 dash ", 4+ runs, singular
        // table names): the old count/truncate split, the pluralized names
        // and the letter-run truncation are gone. Only runs are touched -
        // the rest of the text (sentence punctuation included) passes
        // through, exactly like the old contract. Emoji runs still condense
        // first - the symbol table has no emoji names (CLDR data, not
        // algorithm), so emoji never reach the repeat rule as named symbols.
        String processed = text;
        if (containsPotentialEmoji(processed)) {
            processed = condenseRepeatedEmojis(processed, mode);
        }
        return NvdaSymbolProcessor.collapseRepeatRuns(processed, lang);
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

    // ==========================================
    // Markdown Formatting Cleaner
    // ==========================================

    private static final Pattern MD_CHECKBOX_TODO = Pattern.compile("(?m)^[ \\t]*[-*+][ \\t]+\\[[ \\t]*\\][ \\t]+");
    private static final Pattern MD_CHECKBOX_DONE = Pattern.compile("(?m)^[ \\t]*[-*+][ \\t]+\\[[xX]\\][ \\t]+");
    private static final Pattern MD_IMAGE = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]+\\)");
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]]+)\\]\\([^)]+\\)");
    private static final Pattern MD_HEADING = Pattern.compile("(?m)^[ \\t]*#{1,6}[ \\t]+");
    private static final Pattern MD_BLOCKQUOTE = Pattern.compile("(?m)^[ \\t]*>[ \\t]+");
    private static final Pattern MD_HR = Pattern.compile("(?m)^[ \\t]*[-*_]{3,}[ \\t]*$");
    private static final Pattern MD_CODE_FENCE = Pattern.compile("(?s)```[a-zA-Z0-9_-]*\\r?\\n?(.*?)\\r?\\n?```");
    private static final Pattern MD_INLINE_CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern MD_BOLD = Pattern.compile("\\*\\*([^*\n]+)\\*\\*");
    private static final Pattern MD_STRIKE = Pattern.compile("~~([^~\n]+)~~");
    private static final Pattern MD_ITALIC = Pattern.compile("(?<![*\\p{L}\\p{M}\\p{N}])\\*(\\S(?:[^*\n]*\\S)?)\\*(?![*\\p{L}\\p{N}])");

    public static boolean containsMarkdown(String text) {
        if (text == null || text.length() < 2) return false;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c == '*' || c == '`' || c == '~' || c == '#' || c == '>' || c == '[') return true;
        }
        return false;
    }

    public static String cleanMarkdown(String text) {
        if (!containsMarkdown(text)) return text;

        if (text.indexOf('[') != -1) {
            text = MD_CHECKBOX_DONE.matcher(text).replaceAll("done: ");
            text = MD_CHECKBOX_TODO.matcher(text).replaceAll("todo: ");
            text = MD_IMAGE.matcher(text).replaceAll("$1");
            text = MD_LINK.matcher(text).replaceAll("$1");
        }
        if (text.indexOf('#') != -1) {
            text = MD_HEADING.matcher(text).replaceAll("");
        }
        if (text.indexOf('>') != -1) {
            text = MD_BLOCKQUOTE.matcher(text).replaceAll("quote: ");
        }
        if (text.indexOf('`') != -1) {
            text = MD_CODE_FENCE.matcher(text).replaceAll("$1");
            text = MD_INLINE_CODE.matcher(text).replaceAll("$1");
        }
        if (text.indexOf('*') != -1) {
            text = MD_BOLD.matcher(text).replaceAll("$1");
            text = MD_ITALIC.matcher(text).replaceAll("$1");
        }
        if (text.indexOf('~') != -1) {
            text = MD_STRIKE.matcher(text).replaceAll("$1");
        }
        if (text.indexOf('-') != -1 || text.indexOf('_') != -1) {
            text = MD_HR.matcher(text).replaceAll("");
        }
        return text;
    }

    public static String normalizeIndicDigits(String text) {
        if (text == null || text.isEmpty()) return text;
        final int len = text.length();
        StringBuilder sb = null;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            char ascii = 0;
            if (c >= 0x0966 && c <= 0x0D6F) {
                if (c <= 0x096F) ascii = (char) ('0' + (c - 0x0966));
                else if (c >= 0x09E6 && c <= 0x09EF) ascii = (char) ('0' + (c - 0x09E6));
                else if (c >= 0x0A66 && c <= 0x0A6F) ascii = (char) ('0' + (c - 0x0A66));
                else if (c >= 0x0AE6 && c <= 0x0AEF) ascii = (char) ('0' + (c - 0x0AE6));
                else if (c >= 0x0B66 && c <= 0x0B6F) ascii = (char) ('0' + (c - 0x0B66));
                else if (c >= 0x0BE6 && c <= 0x0BEF) ascii = (char) ('0' + (c - 0x0BE6));
                else if (c >= 0x0C66 && c <= 0x0C6F) ascii = (char) ('0' + (c - 0x0C66));
                else if (c >= 0x0CE6 && c <= 0x0CEF) ascii = (char) ('0' + (c - 0x0CE6));
                else if (c >= 0x0D66 && c <= 0x0D6F) ascii = (char) ('0' + (c - 0x0D66));
            }

            if (ascii != 0) {
                if (sb == null) {
                    sb = new StringBuilder(len);
                    sb.append(text, 0, i);
                }
                sb.append(ascii);
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb != null ? sb.toString() : text;
    }

    public static String expandNatoSpelling(String text) {
        return expandNatoSpelling(text, "en");
    }

    /**
     * A lone character with the words that tell it apart: NVDA's
     * characterDescriptions for the voice's language ("b, Berlin" in German,
     * example words for a Chinese character), else NATO for a-z.
     */
    public static String expandNatoSpelling(String text, String languageTag) {
        if (text == null) return text;
        String trimmed = text.trim();
        if (trimmed.codePointCount(0, trimmed.length()) == 1) {
            char c = trimmed.charAt(0);
            // Devanagari: the word every school primer teaches ("क से कबूतर"
            // in Hindi, "क, कमळ" in Marathi), the way NATO words disambiguate
            // Latin letters.
            if (isMarathi(languageTag)) {
                final int m = MARATHI_LETTERS.indexOf(c);
                if (m >= 0) {
                    return c + ", " + MARATHI_WORDS[m];
                }
            }
            int i = DEVANAGARI_LETTERS.indexOf(c);
            if (i >= 0) {
                return c + " से " + DEVANAGARI_WORDS[i];
            }
            final String[] described = NvdaCharacterDescriptions.get(languageTag, trimmed);
            if (described != null && described.length > 0) {
                return trimmed + ", " + String.join(" ", described);
            }
            if (c >= 'a' && c <= 'z') {
                return c + ", " + NATO_PHONETICS[c - 'a'];
            } else if (c >= 'A' && c <= 'Z') {
                return c + ", " + NATO_PHONETICS[c - 'A'];
            }
        }
        return text;
    }

    private static final String DEVANAGARI_LETTERS =
            "अआइईउऊएऐओऔकखगघचछजझटठडढतथदधनपफबभमयरलवशषसह";
    private static final String[] DEVANAGARI_WORDS = {
            "अनार", "आम", "इमली", "ईख", "उल्लू", "ऊन", "एड़ी", "ऐनक", "ओखली", "औरत",
            "कबूतर", "खरगोश", "गमला", "घड़ी", "चम्मच", "छतरी", "जहाज़", "झंडा",
            "टमाटर", "ठठेरा", "डमरू", "ढक्कन", "तरबूज़", "थरमस", "दवात", "धनुष", "नल",
            "पतंग", "फल", "बकरी", "भालू", "मछली", "यज्ञ", "रथ", "लट्टू", "वकील",
            "शलगम", "षट्कोण", "सपेरा", "हल",
    };
    /** Marathi primer (मुळाक्षरे) words; Marathi also has ळ. */
    private static final String MARATHI_LETTERS = DEVANAGARI_LETTERS + "ळ";
    private static final String[] MARATHI_WORDS = {
            "अननस", "आई", "इमारत", "ईडलिंबू", "उखळ", "ऊस", "एडका", "ऐरण", "ओठ", "औषध",
            "कमळ", "खटारा", "गणपती", "घर", "चमचा", "छत्री", "जहाज", "झबले",
            "टरबूज", "ठसा", "डमरू", "ढग", "तलवार", "थवा", "दप्तर", "धनुष्य", "नळ",
            "पतंग", "फणस", "बदक", "भटजी", "मगर", "यज्ञ", "रथ", "लसूण", "वजन",
            "शहामृग", "षटकोन", "ससा", "हरीण", "बाळ",
    };

    public static String expandDevanagariDiacritic(String text) {
        return expandDevanagariDiacritic(text, "");
    }

    public static String expandDevanagariDiacritic(String text, String languageTag) {
        if (text == null) return text;
        String trimmed = text.trim();
        if (trimmed.length() == 1) {
            char c = trimmed.charAt(0);
            final boolean marathi = isMarathi(languageTag);
            final boolean nepali = isNepali(languageTag);
            final String matra = marathi ? " ची मात्रा" : (nepali ? " को मात्रा" : " की मात्रा");
            switch (c) {
                case '\u093E': return "आ" + matra; // ा
                case '\u093F': return "इ" + matra; // ि
                case '\u0940': return "ई" + matra; // ी
                case '\u0941': return "उ" + matra; // ु
                case '\u0942': return "ऊ" + matra; // ू
                case '\u0943': return "ऋ" + matra; // ृ
                case '\u0947': return "ए" + matra; // े
                case '\u0948': return "ऐ" + matra; // ै
                case '\u094B': return "ओ" + matra; // ो
                case '\u094C': return "औ" + matra; // ौ
                case '\u0902': return "अनुस्वार"; // ं
                case '\u0903': return "विसर्ग"; // ः
                case '\u0901': return "चन्द्रबिन्दु"; // ँ
                case '\u094D': return "हलन्त"; // ्
                case '\u093C': return "नुक्ता"; // ़
            }
        }
        // A half letter (consonant + virama, क्): eSpeak alone says a bare,
        // near-silent "k" (0.07 s on a Pixel 8); name the letter and the sign.
        if (trimmed.length() == 2 && trimmed.charAt(1) == '\u094D'
                && trimmed.charAt(0) >= '\u0915' && trimmed.charAt(0) <= '\u0939') {
            return trimmed.charAt(0) + " हलन्त";
        }
        return text;
    }

    public static String indianGroupedNumberToWords(String grouped, boolean devanagari) {
        return indianGroupedNumberToWords(grouped, devanagari, false);
    }

    public static String indianGroupedNumberToWords(String grouped, boolean devanagari, boolean marathi) {
        String lakhWord = devanagari ? "लाख" : "lakh";
        String croreWord = devanagari ? (marathi ? "कोटी" : "करोड़") : "crore";
        if (grouped == null || grouped.isEmpty()) return grouped;
        String digits = grouped.replace(",", "");
        long value;
        try {
            value = Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return digits;
        }
        if (value < 100000 || value > 9999999999L) {
            return digits;
        }
        StringBuilder out = new StringBuilder();
        long crore = value / 10000000L;
        long rest = value % 10000000L;
        if (crore > 0) {
            out.append(crore).append(' ').append(croreWord);
            if (rest > 0) out.append(' ');
        }
        if (rest > 0) {
            long lakh = rest / 100000L;
            long rest2 = rest % 100000L;
            if (lakh > 0) {
                out.append(lakh).append(' ').append(lakhWord);
                if (rest2 > 0) out.append(' ').append(rest2);
            } else {
                out.append(rest2);
            }
        }
        return out.toString();
    }

    private static String paiseWord(int paise, boolean devanagari) {
        return AsciiUtils.singularOrPlural(paise,
                devanagari ? "पैसा" : "paisa", devanagari ? "पैसे" : "paise");
    }

    public static String indianRupeeAmountToWords(String amount, boolean devanagari, boolean marathi) {
        if (amount == null || amount.isEmpty()) return devanagari ? " रुपये" : " rupees";
        int dot = amount.indexOf('.');
        String intPart = dot >= 0 ? amount.substring(0, dot) : amount;
        String fracPart = dot >= 0 ? amount.substring(dot + 1) : "";
        String intWords = intPart.contains(",")
                ? indianGroupedNumberToWords(intPart, devanagari, marathi)
                : intPart.replace(",", "");
        if (intWords.isEmpty()) intWords = "0";

        int paise = -1;
        if (fracPart.length() >= 1 && fracPart.length() <= 2) {
            try {
                paise = Integer.parseInt(fracPart);
                if (fracPart.length() == 1) {
                    paise *= 10; // e.g. .5 is 50 paise, not 5 paise
                }
            } catch (NumberFormatException ignored) {
            }
        }

        // Fractional-only amount, e.g. "₹0.50" -> "50 paise"
        if ("0".equals(intWords) && paise > 0) {
            return paise + " " + paiseWord(paise, devanagari);
        }

        String rupeesWord = AsciiUtils.singularOrPlural(intWords,
                devanagari ? "रुपया" : "rupee", devanagari ? "रुपये" : "rupees");

        // Long fractions ("10.567") stay decimal for the engine, and the
        // fraction belongs with the amount, before "rupees". Checked first:
        // paise is -1 for 3+ digit fractions, so the branch below used to
        // win and produced "10 rupees.567".
        if (fracPart.length() > 2) {
            return intPart.replace(",", "") + "." + fracPart + " " + rupeesWord;
        }
        StringBuilder out = new StringBuilder(intWords).append(' ').append(rupeesWord);
        if (paise > 0) {
            out.append(' ').append(paise).append(' ').append(paiseWord(paise, devanagari));
        } else if (paise < 0 && !fracPart.isEmpty()) {
            out.append('.').append(fracPart);
        }
        return out.toString();
    }

    public static String indianRupeeShorthandToWords(String amount, String unit, boolean devanagari, boolean marathi) {
        String unitWord;
        char u = Character.toLowerCase(unit.charAt(0));
        if (u == 'k') {
            unitWord = devanagari ? (marathi ? "हजार" : "हज़ार") : "thousand";
        } else if (u == 'l') {
            unitWord = devanagari ? "लाख" : "lakh";
        } else if (u == 'c') {
            unitWord = devanagari ? (marathi ? "कोटी" : "करोड़") : "crore";
        } else {
            unitWord = unit; // written out already
        }
        String rupeesWord = devanagari ? "रुपये" : "rupees";
        return amount + " " + unitWord + " " + rupeesWord;
    }

    public static String preprocessIndianText(String text) {
        return preprocessIndianText(text, "");
    }

    public static String preprocessIndianText(String text, String languageTag) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final boolean devanagari = isDevanagariNumberLang(languageTag);
        final boolean marathi = isMarathi(languageTag);
        final boolean nepali = isNepali(languageTag);
        // normalizeIndicDigits is already a single allocation-free char scan;
        // every regex below is additionally gated on a trigger its own
        // pattern provably requires (danda chars, '/', ',', ASCII digits),
        // so ordinary prose without such triggers skips all of them. Each
        // gate is exact, not an approximation: a pattern cannot match when
        // its trigger is absent, and the full pattern still decides whenever
        // the trigger is present.
        text = normalizeIndicDigits(text);
        if (text.indexOf('।') >= 0 || text.indexOf('॥') >= 0) {
            text = preprocessScriptPunctuation(text);
        }
        if (text.indexOf(':') >= 0) {
            // $1 is empty for a colon inside a word, the word for a visarga word.
            text = VISARGA_COLON.matcher(text).replaceAll("$1ः");
        }
        if (text.indexOf('/') >= 0) {
            text = AsciiUtils.replaceMatches(BANKING_SLASH_TXN, text, txnMatcher ->
                    SLASH_RUN.matcher(txnMatcher.group(0)).replaceAll(" / "));
        }

        // The rewrites below write English (or Devanagari) words. Other Indian
        // scripts keep their numbers: eSpeak reads "12,34,567" in lakhs in
        // each of them and names ₹ from the language's symbols, and natural
        // voices have their own number words - "1 lakh" in Bengali text made
        // eSpeak (and the natural voices) switch to English for "lakh".
        if (!devanagari && isIndianLanguage(languageTag) && !isEnglish(languageTag)) {
            return text;
        }

        // CURRENCY_PREFIX, INDIAN_NUMBER_COMMAS and every SHORTHAND_*
        // pattern all require ASCII digits; computed once for all of them.
        final boolean hasDigit = AsciiUtils.hasDigit(text);
        if (hasDigit) {
            text = AsciiUtils.replaceMatches(CURRENCY_PREFIX, text, currMatcher -> {
                String amount = currMatcher.group(1);
                String unit = currMatcher.group(2);
                return (unit != null && !unit.isEmpty())
                        ? indianRupeeShorthandToWords(amount, unit, devanagari, marathi)
                        : indianRupeeAmountToWords(amount, devanagari, marathi);
            });
        }

        if (text.indexOf(',') >= 0) {
            text = AsciiUtils.replaceMatches(INDIAN_NUMBER_COMMAS, text, numMatcher ->
                    // "1 lakh.50" is no number: one with decimals keeps its digits.
                    numMatcher.group(2) != null ? numMatcher.group(0).replace(",", "")
                            : indianGroupedNumberToWords(numMatcher.group(1), devanagari, marathi));
        }

        if (hasDigit) {
            if (devanagari) {
                final String thousand = (marathi || nepali) ? "$1 हजार" : "$1 हज़ार";
                final String crore = marathi ? "$1 कोटी" : (nepali ? "$1 करोड" : "$1 करोड़");
                text = SHORTHAND_THOUSAND.matcher(text).replaceAll(thousand);
                text = SHORTHAND_LAKH.matcher(text).replaceAll("$1 लाख");
                text = SHORTHAND_CRORE.matcher(text).replaceAll(crore);
            } else {
                text = SHORTHAND_THOUSAND.matcher(text).replaceAll("$1 thousand");
                text = SHORTHAND_LAKH.matcher(text).replaceAll("$1 lakh");
                text = SHORTHAND_CRORE.matcher(text).replaceAll("$1 crore");
            }
        }
        return text;
    }

    public static String expandSpellingMode(String text) {
        if (text == null || text.isEmpty()) return text;
        StringBuilder out = new StringBuilder(text.length() * 2);
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isLetter(cp)) {
                if (out.length() > 0) {
                    int last = out.length() - 1;
                    if (out.charAt(last) != ' ') out.append(' ');
                }
                out.appendCodePoint(cp);
            } else {
                out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return SPACE_RUNS.matcher(out.toString()).replaceAll(" ");
    }

    /**
     * Every letter as its word, in the voice's language (NVDA's
     * characterDescriptions, NATO for a-z otherwise). Not for Chinese,
     * Japanese or Korean characters: their example words would replace
     * every character of running text.
     */
    public static String expandPhoneticMode(String text, String languageTag) {
        if (text == null || text.isEmpty()) return text;
        StringBuilder out = new StringBuilder(text.length() * 6);
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            final String[] described = Character.isLetter(cp) && !isCjk(cp)
                    ? NvdaCharacterDescriptions.get(languageTag, new String(Character.toChars(cp)))
                    : null;
            if (described != null && described.length > 0) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') out.append(' ');
                out.append(described[0]);
            } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
                int idx = Character.toUpperCase(cp) - 'A';
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') out.append(' ');
                out.append(NATO_PHONETICS[idx]);
            } else {
                out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static boolean isCjk(int cp) {
        final Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HANGUL
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA;
    }

    /**
     * Emoji names in the language the user chose (Mixed languages -> Emoji):
     * the voice's (NVDA's way), English, or the words around each emoji,
     * from the same language runs speech uses ({@link LanguageRuns#split}),
     * so a 😊 after a Russian sentence in English text is read in Russian by
     * the voice reading that sentence, not as English words between them.
     */
    static String nameEmoji(String text, String lang, String ownIso3, VoiceSettings settings) {
        text = skinTones(text, settings);
        // The voice language's card (Speech by language), else the main setting.
        final String choice = settings.getEmojiLanguage(ownIso3);
        if (VoiceSettings.EMOJI_ENGLISH.equals(choice)) {
            return clarifyEmojiAnnouncements(text, "en");
        }
        if (!VoiceSettings.EMOJI_AROUND.equals(choice) || ownIso3 == null) {
            return clarifyEmojiAnnouncements(text, lang);
        }
        final List<LanguageRuns.Run> runs = LanguageRuns.split(text, ownIso3, settings.scriptRunLanguages(),
                null, l -> null, false, settings.detectsScriptLanguages());
        if (runs.size() <= 1) {
            return clarifyEmojiAnnouncements(text, lang);
        }
        final StringBuilder out = new StringBuilder(text.length() + 32);
        for (LanguageRuns.Run run : runs) {
            final String tag = run.language.equals(ownIso3) || "zxx".equals(run.language)
                    ? lang : LanguageRuns.languageTag(run.language);
            out.append(containsPotentialEmoji(run.text) ? clarifyEmojiAnnouncements(run.text, tag) : run.text);
        }
        return out.toString();
    }

    /**
     * The emoji without their skin-tone modifiers (U+1F3FB..U+1F3FF) when
     * the user chose names without them; a lone modifier stays (it is named).
     * Both halves are surrogates, so a single pass over chars suffices.
     */
    static String skinTones(String text, VoiceSettings settings) {
        if (!settings.isEmojiSkinToneSkipped() || text.indexOf('\uD83C') < 0) {
            return text;
        }
        final StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            final int c = text.codePointAt(i);
            final int n = Character.charCount(c);
            if (c >= 0x1F3FB && c <= 0x1F3FF && i > 0 && isEmojiCodePoint(text.codePointBefore(i))) {
                i += n;
                continue;
            }
            out.appendCodePoint(c);
            i += n;
        }
        return out.toString();
    }

    /** {@link #clarifyEmojiAnnouncements(String, String)} with English names. */
    public static String clarifyEmojiAnnouncements(String text) {
        return clarifyEmojiAnnouncements(text, "en");
    }

    /**
     * NVDA-style emoji announcement: each emoji run is replaced by its CLDR
     * name in the voice's language ({@link NvdaEmoji}, longest match first,
     * so flags, ZWJ families and skin tones resolve to one name), padded
     * with spaces the way NVDA's symbol processor pads a replacement.
     */
    public static String clarifyEmojiAnnouncements(String text, String languageTag) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final int len = text.length();
        final StringBuilder out = new StringBuilder(len + 16);
        int i = 0;
        while (i < len) {
            final int codePoint = text.codePointAt(i);
            if (!isEmojiCodePoint(codePoint)) {
                out.appendCodePoint(codePoint);
                i += Character.charCount(codePoint);
                continue;
            }

            final int runStart = i;
            boolean prevWasZwj = false;
            while (i < len) {
                final int c = text.codePointAt(i);
                if (!isEmojiCodePoint(c) && !isEmojiJoiner(c) && !prevWasZwj) break;
                prevWasZwj = (c == 0x200D);
                i += Character.charCount(c);
            }

            if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') {
                out.append(' ');
            }
            out.append(NvdaEmoji.substitute(text.substring(runStart, i), languageTag));
            if (i < len && text.charAt(i) != ' ') {
                out.append(' ');
            }
        }
        return out.toString();
    }

    /**
     * Whether "Ignore emoji" drops this character: ©, °, ℃ or ㎏ are text unless
     * an emoji variation selector follows, and so are digits in a keycap.
     */
    private static boolean isIgnoredEmoji(int codePoint, int next) {
        if (codePoint >= 0x1F000) {
            return isEmojiCodePoint(codePoint);
        }
        final int type = Character.getType(codePoint);
        if (next == 0xFE0F && (type == Character.OTHER_SYMBOL || type == Character.MATH_SYMBOL)) {
            return true;
        }
        return (codePoint >= 0x2300 && codePoint <= 0x27BF || codePoint >= 0x2B00 && codePoint <= 0x2BFF)
                ? isEmojiCodePoint(codePoint)
                : codePoint == 0x3030 || codePoint == 0x303D || codePoint == 0x3297 || codePoint == 0x3299;
    }

    public static String filterEmojis(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final StringBuilder sb = new StringBuilder(text.length());
        final int len = text.length();
        // A joiner belongs to an emoji only after one: Sinhala, Hindi and
        // Marathi conjuncts are written with the same character.
        boolean afterEmoji = false;
        boolean afterJoiner = false;
        for (int i = 0; i < len; ) {
            final int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            final int next = i < len ? text.codePointAt(i) : 0;
            final boolean drop = afterJoiner || isIgnoredEmoji(codePoint, next)
                    || codePoint == 0xFE0F || codePoint == 0x20E3
                    || afterEmoji && isEmojiJoiner(codePoint);
            if (drop) {
                sb.append(' ');
            } else {
                sb.appendCodePoint(codePoint);
            }
            afterJoiner = afterEmoji && codePoint == 0x200D;
            afterEmoji = drop;
        }
        return sb.toString();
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

    public static String languageTag(Voice voice) {
        if (voice != null && voice.standIn != null) {
            voice = voice.standIn; // text rules of the eSpeak voice that reads it
        }
        if (voice == null || voice.locale == null) return "";
        String language = voice.locale.getLanguage();
        if (language == null) return "";
        language = AsciiUtils.toAsciiLowerCase(language);
        String country = voice.locale.getCountry();
        if (country != null && !country.isEmpty()) {
            language += "-" + AsciiUtils.toAsciiLowerCase(country);
        }
        return language;
    }
}


