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



/** Letters said one by one: the spelling and phonetic reading modes, and what a lone letter or vowel sign is called. */
public final class Spelling {
    private Spelling() {
    }

    // ICAO spellings, matching NVDA's characterDescriptions.dic ("Alfa",
    // "Juliett", "Xray" - the Consultative Committee's spellings, chosen for
    // cross-accent clarity, not the common misspellings).
    private static final String[] NATO_PHONETICS = {
            "Alfa", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf",
            "Hotel", "India", "Juliett", "Kilo", "Lima", "Mike", "November",
            "Oscar", "Papa", "Quebec", "Romeo", "Sierra", "Tango", "Uniform",
            "Victor", "Whiskey", "Xray", "Yankee", "Zulu"
    };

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
            if (LanguageTags.isMarathi(languageTag)) {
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
            final boolean marathi = LanguageTags.isMarathi(languageTag);
            final boolean nepali = LanguageTags.isNepali(languageTag);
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
        return TextPreprocessor.SPACE_RUNS.matcher(out.toString()).replaceAll(" ");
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
}
