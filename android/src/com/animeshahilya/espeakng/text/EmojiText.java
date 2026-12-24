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
import com.animeshahilya.espeakng.ui.VoiceSettings;


import java.util.List;

/** Finding emoji in text, and naming, counting or dropping them. The names come from {@link NvdaEmoji}. */
public final class EmojiText {
    private EmojiText() {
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

    /** Three or more of one emoji as the emoji and its count. */
    public static String condenseRepeatedEmojis(String text) {
        if (text == null || text.isEmpty()) {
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
                sb.append(cluster).append(", ").append(count).append(" times ");
            } else {
                sb.append(text, i, nextPos);
            }
            i = nextPos;
        }
        return sb.toString();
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
}
