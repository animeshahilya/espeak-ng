/*
 * Copyright (C) 2012-2013 Reece H. Dunn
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

package com.animeshahilya.espeakng;

import java.util.Locale;
import java.util.MissingResourceException;

import android.speech.tts.TextToSpeech;

public class Voice {
    public final String name;
    public final String identifier;
    public final int gender;
    public final int age;
    public final Locale locale;
    /**
     * For a language only a natural voice speaks (Chhattisgarhi): the eSpeak
     * voice that stands in for it - its rules read the text meanwhile and
     * its language drives text processing. Null for eSpeak's own voices.
     */
    public final Voice standIn;

    /**
     * ISO-3 codes computed once: {@link #match} runs per voice per scan (up
     * to ~150 voices on every run-voice lookup), and each getISO3* is a
     * resource lookup. Null language = the lookup threw (match() then
     * reports not-supported, as its catch did); empty country likewise.
     */
    private final String mIso3Language;
    private final String mIso3Country;
    private final boolean mScriptVariant;

    public Voice(String name, String identifier, int gender, int age, Locale locale) {
        this(name, identifier, gender, age, locale, null);
    }

    private Voice(String name, String identifier, int gender, int age, Locale locale, Voice standIn) {
        this.name = name;
        this.identifier = identifier;
        this.gender = gender;
        this.age = age;
        this.locale = locale;
        this.standIn = standIn;
        String lang = null;
        String country = "";
        if (locale != null) {
            try {
                lang = locale.getISO3Language();
            } catch (MissingResourceException ignored) {
                // No three-letter code for this language: stays null.
            }
            try {
                country = locale.getISO3Country();
            } catch (MissingResourceException ignored) {
                // No three-letter code for this country: stays empty.
            }
        }
        mIso3Language = lang;
        mIso3Country = country;
        mScriptVariant = computeScriptVariant(name);
    }

    /** Manual {@code split("-")} scan: same segments, no regex compile per call. */
    private static boolean computeScriptVariant(String name) {
        if (name == null) {
            return false;
        }
        int start = name.indexOf('-');
        if (start < 0) {
            return false;
        }
        while (start >= 0) {
            final int from = start + 1;
            int end = name.indexOf('-', from);
            if (end < 0) {
                end = name.length();
            }
            final int length = end - from;
            if (length == 1 && (name.charAt(from) == 'x' || name.charAt(from) == 'X')) {
                return false; // private-use tail: "x-west" is not a script
            }
            if (length == 4 && Character.isLetter(name.charAt(from))) {
                return true;
            }
            start = end < name.length() ? end : -1;
        }
        return false;
    }

    /** A voice for {@code locale} that eSpeak speaks as {@code standIn}. */
    public static Voice naturalOnly(String name, Locale locale, Voice standIn) {
        return new Voice(name, standIn.identifier, standIn.gender, standIn.age, locale, standIn);
    }

    /**
     * Attempts a partial match against a query locale.
     *
     * @param query The locale to match.
     * @return A text-to-speech availability code. One of:
     *         <ul>
     *         <li>{@link TextToSpeech#LANG_NOT_SUPPORTED}
     *         <li>{@link TextToSpeech#LANG_AVAILABLE}
     *         <li>{@link TextToSpeech#LANG_COUNTRY_AVAILABLE}
     *         <li>{@link TextToSpeech#LANG_COUNTRY_VAR_AVAILABLE}
     *         </ul>
     */
    public int match(Locale query) {
        if (query == null) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }
        if (locale == null) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }
        if (mIso3Language == null) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }
        final String queryLang;
        try {
            queryLang = query.getISO3Language();
        } catch (MissingResourceException e) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }
        if (!mIso3Language.equals(queryLang)) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }

        final String thisCountry = mIso3Country;
        String queryCountry;
        try {
            queryCountry = query.getISO3Country();
        } catch (MissingResourceException e) {
            queryCountry = "";
        }
        if (!thisCountry.equals(queryCountry)) {
            return TextToSpeech.LANG_AVAILABLE;
        }

        String thisVariant = locale.getVariant();
        String queryVariant = query.getVariant();
        if (!thisVariant.equals(queryVariant)) {
            return TextToSpeech.LANG_COUNTRY_AVAILABLE;
        }
        return TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE;
    }

    @Override
    public String toString() {
            String ret = iso3Language(locale);
        final String country = iso3Country(locale);
        if (!country.isEmpty()) {
            ret += '-' + country;
        }
        if (locale.getVariant() != null && !locale.getVariant().isEmpty()) {
            ret += '-' + locale.getVariant();
        }
        return ret;
    }

    /**
     * A voice for its language in another script than the usual one: a
     * four-letter script subtag in its name (fa-latn, cmn-latn-pinyin,
     * en-shaw, chr-US-Qaaa-x-west). Natural voices of the language were
     * trained on its usual script, so they must not read for it.
     */
    public boolean isScriptVariant() {
        return mScriptVariant;
    }

    /** ISO 639-2 code ("hin"), or the locale's own code when it has none. */
    public static String iso3Language(Locale locale) {
        try {
            return locale.getISO3Language();
        } catch (MissingResourceException e) {
            return locale.getLanguage();
        }
    }

    /** ISO 3166 alpha-3 code ("IND"), or the locale's own code when it has none. */
    static String iso3Country(Locale locale) {
        try {
            return locale.getISO3Country();
        } catch (MissingResourceException e) {
            return locale.getCountry();
        }
    }
}
