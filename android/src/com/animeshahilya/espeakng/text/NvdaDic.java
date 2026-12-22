/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.text;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NVDA's speech dictionary files (.dic, UTF-8, possibly with a BOM). A rule is
 * one line of four tab-separated columns: pattern, replacement, case sensitive
 * (0/1), match type. A comment is on '#' lines of its own before the rule, a
 * blank line ends it, and '#' inside a rule is written "\#". NVDA skips any
 * line with another number of columns.
 *
 * <p>What NVDA has no column for (section, language, phonemes, "read in") goes
 * in such a comment as {@code eSpeakAndroid {json}}, so an export imports back
 * unchanged.
 */
public final class NvdaDic {
    private static final String ANYWHERE = "0";
    private static final String REGEX = "1";
    private static final String WORD = "2";
    private static final String PART_OF_WORD = "3";
    private static final String START_OF_WORD = "4";
    private static final String END_OF_WORD = "5";
    private static final String WILDCARDS = "6";

    private static final String EXTRAS = "eSpeakAndroid";

    private NvdaDic() {
    }

    /** Reads a file line by line: the comment before a rule belongs to it. */
    public static final class Reader {
        private String mComment = "";

        /** The rule on this line, or null for blanks, comments and anything else. */
        public UserDictionary read(String line) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                mComment = "";
                return null;
            }
            if (trimmed.startsWith("#")) {
                mComment = trimmed.substring(1);
                return null;
            }
            final String comment = mComment;
            mComment = "";
            final String[] parts = line.split("\t", -1);
            if (parts.length == 4 && isFlag(parts[2].trim()) && parts[3].trim().matches("[0-9]")) {
                return nvdaRule(parts[0].replace("\\#", "#"), parts[1].replace("\\#", "#"),
                        "1".equals(parts[2].trim()), parts[3].trim(), extras(comment));
            }
            return otherRule(line, parts);
        }
    }

    private static boolean isFlag(String s) {
        return "0".equals(s) || "1".equals(s);
    }

    private static UserDictionary nvdaRule(String pattern, String replacement, boolean caseSensitive,
                                           String type, JSONObject extras) {
        boolean regex = true;
        final String literal = escape(pattern);
        switch (type) {
            case REGEX:
                pattern = pattern.replace("(?P<", "(?<").replaceAll("\\(\\?P=(\\w+)\\)", "\\\\k<$1>");
                replacement = toJavaReplacement(replacement);
                break;
            case PART_OF_WORD:
                pattern = "(?<=\\w)" + literal + "|" + literal + "(?=\\w)";
                break;
            case START_OF_WORD:
                pattern = "(?<!\\w)" + literal + "(?=\\w)";
                break;
            case END_OF_WORD:
                pattern = "(?<=\\w)" + literal + "(?!\\w)";
                break;
            case WILDCARDS:
                pattern = literal.replace("\\*", ".*").replace("\\?", ".");
                break;
            default:
                regex = false;
        }
        if (regex && !REGEX.equals(type)) replacement = Matcher.quoteReplacement(replacement);
        if (extras != null) replacement = extras.optString("replacement", replacement);
        return rule(pattern, replacement, caseSensitive, regex, WORD.equals(type), extras);
    }

    /**
     * What this app wrote before it followed NVDA's columns (pattern,
     * replacement, comment, case sensitive, type), a plain pattern and
     * replacement, or "word=replacement".
     */
    private static UserDictionary otherRule(String line, String[] parts) {
        if (parts.length < 2) {
            final int eq = line.indexOf('=');
            return eq < 0 ? null : rule(line.substring(0, eq).trim(), line.substring(eq + 1),
                    false, false, true, null);
        }
        final String type = parts.length >= 5 ? parts[4].trim() : WORD;
        return rule(parts[0].trim(), parts[1], parts.length >= 4 && "1".equals(parts[3].trim()),
                REGEX.equals(type), WORD.equals(type), parts.length >= 3 ? extras(parts[2]) : null);
    }

    private static UserDictionary rule(String pattern, String replacement, boolean caseSensitive,
                                       boolean regex, boolean wholeWord, JSONObject extras) {
        if (pattern.isEmpty()) return null;
        if (extras == null) {
            return new UserDictionary(pattern, replacement, caseSensitive, regex, wholeWord);
        }
        final UserDictionary rule = new UserDictionary(pattern, replacement, caseSensitive, regex, wholeWord,
                extras.optString("language", ""),
                extras.optString("category", UserDictionary.CATEGORY_MAIN),
                extras.optString("phonemes", ""));
        rule.setReadIn(extras.optString("readIn", ""));
        return rule;
    }

    private static JSONObject extras(String comment) {
        final String c = comment.trim();
        final int brace = c.indexOf('{');
        if (!c.startsWith(EXTRAS) || brace < 0) return null;
        try {
            return new JSONObject(c.substring(brace));
        } catch (JSONException e) {
            return null; // someone else's comment that happens to start the same way
        }
    }

    /** One rule as NVDA writes it, its comment line first when it needs one. */
    public static String write(UserDictionary rule) {
        final boolean regex = rule.isRegex();
        String replacement = rule.getReplacement();
        final JSONObject extras = new JSONObject();
        try {
            if (!UserDictionary.CATEGORY_MAIN.equals(rule.getCategory())) {
                extras.put("category", rule.getCategory());
            }
            if (!rule.getLanguage().isEmpty()) {
                extras.put("language", rule.getLanguage());
            }
            if (!rule.getPhonemes().isEmpty()) {
                extras.put("phonemes", rule.getPhonemes());
            }
            if (!rule.getReadIn().isEmpty()) {
                extras.put("readIn", rule.getReadIn());
            }
            if (replacement.isEmpty() && (rule.hasPhonemeOverride() || !rule.getReadIn().isEmpty())) {
                // Here the word is still spoken; an empty replacement in NVDA silences it.
                extras.put("replacement", "");
                replacement = regex ? "$0" : rule.getPattern();
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only strings go in
        }
        String pattern = rule.getPattern();
        if (regex) {
            replacement = toPythonReplacement(replacement, groups(pattern));
            pattern = pattern.replaceAll("\\(\\?<(?![=!])", "(?P<").replaceAll("\\\\k<(\\w+)>", "(?P=$1)");
        }
        return (extras.length() > 0 ? "#" + EXTRAS + " " + extras + "\n" : "")
                + field(pattern) + "\t" + field(replacement) + "\t"
                + (rule.isCaseSensitive() ? "1" : "0") + "\t"
                + (regex ? REGEX : rule.isWholeWord() ? WORD : ANYWHERE) + "\n";
    }

    private static String field(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').replace("#", "\\#");
    }

    private static int groups(String pattern) {
        try {
            return Pattern.compile(pattern).matcher("").groupCount();
        } catch (RuntimeException e) {
            return 9;
        }
    }

    private static String escape(String literal) {
        return literal.replaceAll("([\\\\.\\[\\]{}()*+?^$|])", "\\\\$1");
    }

    /** Python's "\1", "\g&lt;1&gt;", "\g&lt;name&gt;" and "\\" as Java writes them. */
    private static String toJavaReplacement(String python) {
        final StringBuilder out = new StringBuilder(python.length() + 8);
        for (int i = 0; i < python.length(); i++) {
            final char c = python.charAt(i);
            if (c == '$') {
                out.append("\\$");
                continue;
            }
            if (c != '\\' || i + 1 == python.length()) {
                out.append(c == '\\' ? "\\\\" : String.valueOf(c));
                continue;
            }
            final char next = python.charAt(++i);
            if (next == 'g' && i + 1 < python.length() && python.charAt(i + 1) == '<'
                    && python.indexOf('>', i) > 0) {
                final int end = python.indexOf('>', i);
                final String group = python.substring(i + 2, end);
                out.append(isNumber(group) ? "$" + group : "${" + group + "}");
                i = end;
                escapeDigit(python, i + 1, out);
            } else if (next >= '1' && next <= '9') {
                out.append('$').append(next);
                if (i + 1 < python.length() && isDigit(python.charAt(i + 1))) {
                    out.append(python.charAt(++i));
                }
                escapeDigit(python, i + 1, out);
            } else if (next == 'n' || next == 't' || next == 'r') {
                out.append(' ');
            } else {
                out.append('\\').append(next);
            }
        }
        return out.toString();
    }

    /** A digit after a group reference is text: Java would read it as part of the number. */
    private static void escapeDigit(String s, int at, StringBuilder out) {
        if (at < s.length() && isDigit(s.charAt(at))) {
            out.append('\\');
        }
    }

    private static String toPythonReplacement(String java, int groups) {
        final StringBuilder out = new StringBuilder(java.length() + 8);
        for (int i = 0; i < java.length(); i++) {
            final char c = java.charAt(i);
            if (c == '\\') {
                // The next character as it is.
                if (i + 1 < java.length()) i++;
                out.append(java.charAt(i) == '\\' ? "\\\\" : String.valueOf(java.charAt(i)));
            } else if (c == '$' && i + 1 < java.length() && isDigit(java.charAt(i + 1))) {
                int group = java.charAt(++i) - '0';
                while (i + 1 < java.length() && isDigit(java.charAt(i + 1))
                        && group * 10 + java.charAt(i + 1) - '0' <= groups) {
                    group = group * 10 + java.charAt(++i) - '0';
                }
                out.append("\\g<").append(group).append('>');
            } else if (c == '$' && java.startsWith("{", i + 1) && java.indexOf('}', i) > 0) {
                final int end = java.indexOf('}', i);
                out.append("\\g<").append(java, i + 2, end).append('>');
                i = end;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isNumber(String s) {
        return !s.isEmpty() && s.chars().allMatch(c -> isDigit((char) c));
    }
}
