package com.animeshahilya.espeakng.tts;

import com.animeshahilya.espeakng.text.LanguageRuns;
import com.animeshahilya.espeakng.text.TextPreprocessor;

import java.util.ArrayList;
import java.util.List;

/**
 * Who reads each part of a text: the one routing decision behind both of
 * TtsService's paths (a natural voice speaking the request, or eSpeak with
 * natural voices taking over runs). Each language run goes to its natural
 * voice when one is chosen and already loaded, else to the eSpeak voice that
 * reads that language; neighbouring runs with the same reader are one
 * segment. A lone letter stays with eSpeak (natural voices garble a lone
 * syllable: TalkBack's "क्ष, deleted" with an English UI), but not a word of
 * one syllable inside a sentence ("है" in "Meeting है": {@link #isWordOfOneSyllable}).
 * A language's card
 * can choose another reader for its runs inside other text
 * ({@link Readers#whenMixed}).
 *
 * <p>Android-free: the voices come in through {@link Readers}, so the rules
 * are tested on the JVM. {@code V} is the eSpeak voice type.
 */
public final class RunPlan {
    private RunPlan() {
    }

    /** What the routing needs to know about the phone's voices. */
    public interface Readers<V> {
        /** The natural voice chosen for this language, or null. */
        String naturalFor(String language);

        boolean isLoaded(String naturalKey);

        /** Called for a chosen voice that is not loaded yet, so a later request finds it ready. */
        void preload(String naturalKey);

        /** The eSpeak voice that reads this language when no natural voice does. */
        V espeakVoiceFor(String language);

        /**
         * Who reads a run of this language inside another language's text
         * (its card, "Voice when inside other text"): {@link #MIXED_DEFAULT},
         * {@link #MIXED_ESPEAK}, {@link #MIXED_SURROUNDING} or a natural
         * voice's key.
         */
        String whenMixed(String language);
    }

    /** The usual rule: the language's natural voice if chosen and loaded, else eSpeak. */
    public static final String MIXED_DEFAULT = "";
    /** Always eSpeak for this language inside other text. */
    public static final String MIXED_ESPEAK = "espeak";
    /** No switch: the voice reading the request's own language reads it too. */
    public static final String MIXED_SURROUNDING = "surrounding";

    /**
     * {@link Readers#whenMixed} under "Natural voices only": a language with
     * no natural voice ready for it is read by the voice around it, as long
     * as that voice reads other scripts.
     */
    public static String withoutEspeak(String mixed, boolean hasNatural, boolean ownReadsOthers) {
        if (!mixed.isEmpty() && !MIXED_ESPEAK.equals(mixed)) {
            return mixed;
        }
        return hasNatural || !ownReadsOthers ? MIXED_DEFAULT : MIXED_SURROUNDING;
    }

    /** A part of the text and its reader: {@code naturalKey} when a natural voice reads it, else {@code espeakVoice}. */
    public static final class Segment<V> {
        /** Code-point offset within the planned text. */
        public final int start;
        public final String text;
        public final String naturalKey;
        public final V espeakVoice;
        /**
         * The runs it reads, each in the language it is read as (the
         * request's for "surrounding"): the routing preview shows them.
         */
        public final List<LanguageRuns.Run> runs;

        Segment(int start, String text, String naturalKey, V espeakVoice, List<LanguageRuns.Run> runs) {
            this.start = start;
            this.text = text;
            this.naturalKey = naturalKey;
            this.espeakVoice = espeakVoice;
            this.runs = runs;
        }

        public boolean isNatural() {
            return naturalKey != null;
        }

        boolean sameReader(String key, V voice) {
            return key != null ? key.equals(naturalKey) : naturalKey == null && java.util.Objects.equals(voice, espeakVoice);
        }
    }

    /**
     * @param runs         the text's language runs, in order
     * @param own          the request's language
     * @param espeakLetters lone letters stay with eSpeak
     * @param mayPreload   a voice of another language may start loading (a
     *                     one-voice phone still loading the request's own
     *                     natural voice must not evict it for another's)
     */
    public static <V> List<Segment<V>> plan(List<LanguageRuns.Run> runs, String own, Readers<V> readers,
                                           boolean espeakLetters, boolean mayPreload) {
        final String ownKey = readers.naturalFor(own);
        final List<Segment<V>> out = new ArrayList<>();
        StringBuilder pendingText = null;
        for (int i = 0; i < runs.size(); i++) {
            final LanguageRuns.Run run = runs.get(i);
            String language = run.language;
            final String chosen;
            if (espeakLetters && isLoneLetter(run.text) && !isWordOfOneSyllable(runs, i)) {
                chosen = null;
            } else if (language.equals(own)) {
                chosen = ownKey;
            } else {
                final String mixed = readers.whenMixed(language);
                if (MIXED_SURROUNDING.equals(mixed)) {
                    language = own;
                    chosen = ownKey;
                } else if (MIXED_ESPEAK.equals(mixed)) {
                    chosen = null;
                } else if (!mixed.isEmpty()) {
                    chosen = mixed;
                } else {
                    chosen = readers.naturalFor(language);
                }
            }
            final boolean loaded = chosen != null && readers.isLoaded(chosen);
            if (chosen != null && !loaded && !chosen.equals(ownKey) && mayPreload) {
                readers.preload(chosen);
            }
            final String key = loaded ? chosen : null;
            final V voice = loaded ? null : readers.espeakVoiceFor(language);
            final LanguageRuns.Run read = language.equals(run.language) ? run
                    : new LanguageRuns.Run(run.start, run.text, language);
            final int last = out.size() - 1;
            if (last >= 0 && out.get(last).sameReader(key, voice)) {
                final Segment<V> prev = out.get(last);
                prev.runs.add(read);
                if (pendingText == null) {
                    pendingText = new StringBuilder(prev.text.length() + run.text.length());
                    pendingText.append(prev.text);
                }
                pendingText.append(run.text);
            } else {
                if (pendingText != null) {
                    final Segment<V> prev = out.get(last);
                    out.set(last, new Segment<>(prev.start, pendingText.toString(), prev.naturalKey, prev.espeakVoice, prev.runs));
                    pendingText = null;
                }
                final List<LanguageRuns.Run> read1 = new ArrayList<>();
                read1.add(read);
                out.add(new Segment<>(run.start, run.text, key, voice, read1));
            }
        }
        if (pendingText != null) {
            final int last = out.size() - 1;
            final Segment<V> prev = out.get(last);
            out.set(last, new Segment<>(prev.start, pendingText.toString(), prev.naturalKey, prev.espeakVoice, prev.runs));
        }
        return out;
    }

    /**
     * Whether a lone letter is a word of the sentence, not a letter TalkBack
     * names: a syllable with its vowel sign ("है", "की", "को") that only
     * spaces part from the words around it, or any lone letter when its
     * language has a longer word elsewhere in the text.
     */
    private static boolean isWordOfOneSyllable(List<LanguageRuns.Run> runs, int index) {
        final LanguageRuns.Run run = runs.get(index);
        for (LanguageRuns.Run other : runs) {
            if (other != run && other.language.equals(run.language) && other.text.codePoints().anyMatch(Character::isLetter)
                    && !isLoneLetter(other.text)) {
                return true;
            }
        }
        final String before = index > 0 ? runs.get(index - 1).text : "";
        final String after = index + 1 < runs.size() ? runs.get(index + 1).text : "";
        final String around = before + run.text + after;
        final int from = before.length() + run.text.length() - run.text.stripLeading().length();
        final int to = before.length() + run.text.stripTrailing().length();
        final boolean vowelSign = run.text.codePoints()
                .anyMatch(cp -> Character.getType(cp) == Character.COMBINING_SPACING_MARK
                        || Character.getType(cp) == Character.NON_SPACING_MARK);
        return vowelSign && (touchesWord(around, from, -1) || touchesWord(around, to, 1));
    }

    /** Whether the next thing from {@code i} in this direction, past spaces, is a letter or digit. */
    private static boolean touchesWord(String text, int i, int step) {
        for (int k = step < 0 ? i - 1 : i; k >= 0 && k < text.length(); k += step) {
            if (!Character.isWhitespace(text.charAt(k))) {
                return isLetterOrMark(text.charAt(k));
            }
        }
        return false;
    }

    /**
     * One character, ignoring the punctuation and spaces around it: what a
     * run holds when TalkBack says "क्ष, deleted" with an English UI.
     */
    static boolean isLoneLetter(String run) {
        if (run == null || run.isEmpty()) return false;
        int start = 0;
        int end = run.length();
        while (start < end) {
            final int cp = run.codePointAt(start);
            if (isLetterOrMark(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            final int cp = run.codePointBefore(end);
            if (isLetterOrMark(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return start < end && TextPreprocessor.isSingleCharacter(run.substring(start, end));
    }

    private static boolean isLetterOrMark(int cp) {
        final int type = Character.getType(cp);
        return Character.isLetterOrDigit(cp) || type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
    }
}
