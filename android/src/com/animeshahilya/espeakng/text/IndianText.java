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


import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Text steps for Indian voices only: digits, lakh and crore, rupees, visarga, danda, aksharas. */
public final class IndianText {
    private IndianText() {
    }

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
        if (text == null || text.length() < 3) {
            return text;
        }
        boolean hasIndic = false;
        boolean hasPunct = false;
        for (int i = 0, n = text.length(); i < n; i++) {
            final char c = text.charAt(i);
            if (c >= '\u0900' && c <= '\u0DFF') {
                hasIndic = true;
            } else if (c == '.' || c == '!' || c == '?') {
                hasPunct = true;
            }
            if (hasIndic && hasPunct) {
                break;
            }
        }
        if (!hasIndic || !hasPunct) {
            return text;
        }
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
    static final Pattern SLASH_RUN =
            Pattern.compile("/+");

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
                // Not digits: paise stays -1 and the decimals are read as written.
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

    public static String preprocessIndianText(String text, String languageTag) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final boolean devanagari = LanguageTags.isDevanagariNumberLang(languageTag);
        final boolean marathi = LanguageTags.isMarathi(languageTag);
        final boolean nepali = LanguageTags.isNepali(languageTag);
        // normalizeIndicDigits is already a single allocation-free char scan;
        // every regex below is additionally gated on a trigger its own
        // pattern provably requires (danda chars, '/', ',', ASCII digits),
        // so ordinary prose without such triggers skips all of them. Each
        // gate is exact, not an approximation: a pattern cannot match when
        // its trigger is absent, and the full pattern still decides whenever
        // the trigger is present.
        text = normalizeIndicDigits(text);
        if (text.indexOf('।') >= 0 || text.indexOf('॥') >= 0) {
            text = TextPreprocessor.preprocessScriptPunctuation(text);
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
        if (!devanagari && LanguageTags.isIndianLanguage(languageTag) && !LanguageTags.isEnglish(languageTag)) {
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
}
