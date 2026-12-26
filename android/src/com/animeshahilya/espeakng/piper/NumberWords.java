package com.animeshahilya.espeakng.piper;

import android.icu.text.MessageFormat;
import android.icu.util.ULocale;

import com.animeshahilya.espeakng.text.AsciiUtils;
import com.animeshahilya.espeakng.text.BundledData;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Numbers as words for "text" natural voices, which read letters and whose
 * alphabets have no digits. Indian languages use CLDR's rules bundled in
 * {@code data/numbers/} (Android's ICU has only a few of them); other
 * languages use the phone's ICU.
 */
public final class NumberWords {
    private NumberWords() {
    }

    private static final Pattern DIGITS =
            Pattern.compile("(\\p{Nd}+(?:,\\p{Nd}{2,3})*)((?:\\.\\p{Nd}+)*)");
    private static final Pattern HAS_DIGIT =
            Pattern.compile(".*\\d.*");
    private static final Pattern HAS_SEVEN =
            Pattern.compile("(?i).*seven.*");
    private static final Pattern WHITESPACE_RUN =
            Pattern.compile("\\s+");

    /**
     * Rewrites the numbers of a text in the language's words, or null when
     * there are no rules for it: the digits then go to eSpeak
     * (RequestSettings.needsDigitHelp).
     */
    public static UnaryOperator<String> of(String language) {
        if (language == null) {
            return null;
        }
        final UnaryOperator<String> words =
                WORDS.computeIfAbsent(language, NumberWords::build);
        return words == NONE ? null : words;
    }

    private static final Map<String, UnaryOperator<String>> WORDS =
            new ConcurrentHashMap<>();
    private static final UnaryOperator<String> NONE = s -> s;

    /**
     * Devanagari languages eSpeak has no voice for: its Hindi stand-in
     * already read their digits as Hindi words, so their natural voices get
     * the same words (every letter checked against their alphabets).
     */
    private static final Set<String> HINDI_NUMBERS = new HashSet<>(
            Arrays.asList("bho", "brx", "doi", "hne", "mag", "mai", "sa"));

    private static UnaryOperator<String> build(String language) {
        final Words format;
        try {
            format = spellout(language);
            // Without rules for the language ICU falls back to English words (or digits).
            final String seven = format == null ? null : format.of(7L, null);
            if (seven == null || HAS_DIGIT.matcher(seven).matches()
                    || (!"en".equals(language) && HAS_SEVEN.matcher(seven).matches())) {
                return NONE;
            }
        } catch (RuntimeException e) { // no ICU data for it: digits stay
            return NONE;
        }
        return s -> {
            if (s == null) {
                return null;
            }
            final String out = AsciiUtils.replaceMatches(DIGITS, s, m -> {
                // "3.5" has a point; "1.2.3" (a version, a date) is numbers with dots between.
                final String[] parts = m.group(2).split("\\.");
                if (parts.length == 2) {
                    final String decimal = inWords(format, m.group(1), toAscii(parts[1]));
                    if (decimal != null) {
                        return " " + decimal + " ";
                    }
                }
                final StringBuilder all = new StringBuilder(" ");
                for (int i = 0; i < Math.max(parts.length, 1); i++) {
                    final String part = i == 0 ? m.group(1) : parts[i];
                    final String words = inWords(format, part, null);
                    all.append(i == 0 ? "" : ". ").append(words == null ? part : words).append(' ');
                }
                return all.toString();
            });
            // No digits: replaceMatches returns the same instance, and the
            // text goes back exactly as it arrived (no trim).
            return out == s ? s : WHITESPACE_RUN.matcher(out).replaceAll(" ").trim();
        };
    }

    /** A number in words; {@code fraction} is its digits after the point, or null. */
    private interface Words {
        String of(long whole, String fraction);
    }

    /** Null when the number is too long or cannot be worded. */
    private static String inWords(Words format, String number, String fraction) {
        final String digits = toAscii(number.replace(",", ""));
        if (digits.length() + (fraction == null ? 0 : fraction.length()) > 15) {
            return null;
        }
        try {
            return format.of(Long.parseLong(digits), fraction);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The bundled CLDR rules for the language, else the phone's ICU; null if neither loads. */
    private static Words spellout(String language) {
        final String rules = bundledRules(HINDI_NUMBERS.contains(language) ? "hi" : language);
        if (rules != null) {
            final Spellout f = new Spellout(rules); // immutable, thread-safe
            return (n, fraction) -> fraction == null ? f.format(n, "%spellout-numbering")
                    : f.formatDecimal(n, fraction, "%spellout-numbering");
        }
        final MessageFormat f = new MessageFormat("{0,spellout}",
                new ULocale(language));
        return (n, fraction) -> {
            final Number number = fraction == null ? (Number) n : (Number) Double.valueOf(n + "." + fraction);
            synchronized (f) {
                return f.format(new Object[] {number});
            }
        };
    }

    /** data/numbers/&lt;language&gt;.txt (tools/update_number_words.py), or null. */
    static String bundledRules(String language) {
        if (!BundledData.ready()) {
            return null;
        }
        try (BufferedReader in = BundledData.reader("numbers/" + language + ".txt")) {
            final StringBuilder sb = new StringBuilder();
            for (String line; (line = in.readLine()) != null; ) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * "१,००,०००" -> "100000": Long.parseLong reads only ASCII digits, so the
     * group commas DIGITS matches are dropped along with the conversion.
     */
    static String toAscii(String digits) {
        final StringBuilder sb = new StringBuilder(digits.length());
        for (int i = 0; i < digits.length(); ) {
            final int cp = digits.codePointAt(i);
            final int d = Character.digit(cp, 10);
            if (d >= 0) {
                sb.append((char) ('0' + d));
            }
            i += Character.charCount(cp);
        }
        return sb.toString();
    }
}
