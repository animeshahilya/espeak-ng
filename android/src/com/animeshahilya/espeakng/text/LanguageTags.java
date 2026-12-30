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
import com.animeshahilya.espeakng.Voice;



/** What a language tag means for the text steps: its script, and the languages with rules of their own. */
public final class LanguageTags {
    private LanguageTags() {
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
            case "kok": case "bpy": case "mni":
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
