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


import java.util.regex.Pattern;

/** Takes Markdown's signs out of text (opt-in). */
final class MarkdownText {
    private MarkdownText() {
    }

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
}
