/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the native phonemizer's clause records into model input: chunks of
 * phonemes to synthesize one at a time, each mapped to Piper's phoneme ids.
 *
 * <p>Pure Java (no Android, no ONNX), so all of it is unit-tested off-device;
 * the id encoding follows piper's own {@code phonemes_to_ids()} exactly: BOS,
 * PAD, then every phoneme followed by PAD, then EOS; unknown phonemes are
 * dropped.
 */
public final class PiperPhonemes {
    private PiperPhonemes() {
    }

    static final char RECORD_SEP = '\u001e';
    static final char FIELD_SEP = '\u001f';

    /**
     * Phoneme budget for the first chunk of an utterance. Piper renders a
     * whole chunk before any of it can play, so a screen reader's
     * time-to-first-sound is the time to synthesize this chunk: a long first
     * sentence is split at its first comma/semicolon past this length.
     */
    static final int FIRST_CHUNK_PHONEMES = 60;
    /** Later chunks play while the next one renders; bigger ones sound smoother. */
    static final int CHUNK_PHONEMES = 220;
    /** Letters per piece for voices that collapse on long input ({@link PiperVoiceConfig#shortChunks}). */
    static final int SHORT_CHUNK = 70;

    /** One eSpeak clause, as piperPhonemizer.c reports it. */
    static final class Clause {
        final boolean endsSentence;
        /** Code point span of the clause in the text that was phonemized. */
        final int start;
        final int end;
        final String ipa;

        Clause(boolean endsSentence, int start, int end, String ipa) {
            this.endsSentence = endsSentence;
            this.start = start;
            this.end = end;
            this.ipa = ipa;
        }
    }

    /** What gets synthesized in one model run. */
    static final class Chunk {
        /** Code point span in the phonemized text, for word-boundary reports. */
        final int start;
        final int end;
        final String ipa;
        /** True when the chunk ends a sentence (gets the sentence pause). */
        final boolean endsSentence;

        Chunk(int start, int end, String ipa, boolean endsSentence) {
            this.start = start;
            this.end = end;
            this.ipa = ipa;
            this.endsSentence = endsSentence;
        }
    }

    static List<Clause> parseRecords(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        final List<Clause> clauses = new ArrayList<>();
        int pos = 0;
        while (pos < raw.length()) {
            int recordEnd = raw.indexOf(RECORD_SEP, pos);
            if (recordEnd < 0) {
                recordEnd = raw.length();
            }
            final Clause clause = parseRecord(raw, pos, recordEnd);
            if (clause != null) {
                clauses.add(clause);
            }
            pos = recordEnd + 1;
        }
        return clauses;
    }

    private static Clause parseRecord(String raw, int from, int to) {
        final int f1 = raw.indexOf(FIELD_SEP, from);
        if (f1 < 0 || f1 >= to) {
            return null;
        }
        final int f2 = raw.indexOf(FIELD_SEP, f1 + 1);
        if (f2 < 0 || f2 >= to) {
            return null;
        }
        final int f3 = raw.indexOf(FIELD_SEP, f2 + 1);
        if (f3 < 0 || f3 >= to) {
            return null;
        }
        try {
            final boolean sentence = raw.charAt(from) == 'S';
            final int start = Integer.parseInt(raw.substring(f1 + 1, f2));
            final int end = Integer.parseInt(raw.substring(f2 + 1, f3));
            return new Clause(sentence, start, Math.max(start, end), raw.substring(f3 + 1, to));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Clause spans of a rewritten text (vowel marks added) moved back onto
     * the caller's text, so word ranges point at what the caller sent.
     *
     * @param toOriginal code point of the rewritten text -> of the original, plus the end
     */
    static List<Clause> remap(List<Clause> clauses, int[] toOriginal) {
        if (clauses == null || clauses.isEmpty()) {
            return clauses == null ? Collections.emptyList() : clauses;
        }
        if (toOriginal == null || toOriginal.length == 0) {
            return clauses;
        }
        final List<Clause> out = new ArrayList<>(clauses.size());
        final int last = toOriginal.length - 1;
        for (Clause c : clauses) {
            final int s = toOriginal[Math.max(0, Math.min(c.start, last))];
            final int e = toOriginal[Math.max(0, Math.min(c.end, last))];
            out.add(new Clause(c.endsSentence, s, Math.max(s, e), c.ipa));
        }
        return out;
    }

    /**
     * Pulls each clause boundary back to where the clause really ended.
     * eSpeak's clause reader looks one character ahead ("Hello, t|his"), and
     * the decoder position it leaves behind counts that character as read, so
     * the reported end lands inside the next clause's first word. Walking
     * back over word characters puts it after the space or punctuation again,
     * which is what word highlighting needs.
     */
    static List<Clause> alignToText(List<Clause> clauses, String text) {
        if (clauses == null || clauses.isEmpty() || text == null || text.isEmpty()) {
            return clauses == null ? Collections.emptyList() : clauses;
        }
        final int cps = text.codePointCount(0, text.length());
        final List<Clause> out = new ArrayList<>(clauses.size());
        int prevEnd = 0;
        int prevIdx = 0;
        for (int i = 0; i < clauses.size(); i++) {
            final Clause c = clauses.get(i);
            // Clauses tile the text: each starts where the previous one ended.
            int start = i == 0 ? Math.min(c.start, cps) : prevEnd;
            int end = Math.max(start, Math.min(c.end, cps));
            if (i + 1 < clauses.size() && end < cps && end > start) {
                int idx = text.offsetByCodePoints(prevIdx, end - prevEnd);
                int back = end;
                while (back > start) {
                    final int before = text.codePointBefore(idx);
                    if (!isWordChar(before)) {
                        break;
                    }
                    idx -= Character.charCount(before);
                    back--;
                }
                if (back > start) {
                    end = back;
                }
            }
            out.add(new Clause(c.endsSentence, start, end, c.ipa));
            prevIdx = text.offsetByCodePoints(prevIdx, end - prevEnd);
            prevEnd = end;
        }
        return out;
    }

    private static boolean isWordChar(int cp) {
        if (Character.isLetterOrDigit(cp) || cp == 0x200C || cp == 0x200D) {
            return true;
        }
        final int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    /**
     * Groups clauses into synthesis chunks: whole sentences, except that a
     * sentence running past the budget is cut at a clause boundary (never
     * mid-clause, so prosody only breaks where eSpeak already heard a comma).
     */
    static List<Chunk> chunk(List<Clause> clauses, int firstBudget, int budget) {
        return chunk(clauses, firstBudget, budget, false);
    }

    /**
     * @param finalStop end a sentence that has no closing punctuation (a
     *        label, a list item, the last words of a request) with '.', for
     *        voices that garble such input ({@link PiperVoiceConfig#finalStop})
     */
    static List<Chunk> chunk(List<Clause> clauses, int firstBudget, int budget, boolean finalStop) {
        return chunk(clauses, firstBudget, budget, finalStop, 0);
    }

    /**
     * @param maxPhonemes 0, or the most phonemes one model run may take
     *        ({@link PiperVoiceConfig#maxChunkPhonemes}): a longer clause (a
     *        run-on list, OCR text: eSpeak only splits clauses near 800
     *        characters) is cut at word boundaries, and a chunk is closed
     *        before a clause that would take it past the limit
     */
    static List<Chunk> chunk(List<Clause> clauses, int firstBudget, int budget, boolean finalStop,
                             int maxPhonemes) {
        if (clauses == null || clauses.isEmpty()) {
            return Collections.emptyList();
        }
        final List<Chunk> chunks = new ArrayList<>();
        final StringBuilder ipa = new StringBuilder();
        int start = -1;
        int end = 0;
        int length = 0;
        for (Clause clause : maxPhonemes > 0 ? capped(clauses, maxPhonemes) : clauses) {
            if (maxPhonemes > 0 && start >= 0
                    && length + clause.ipa.codePointCount(0, clause.ipa.length()) > maxPhonemes) {
                addChunk(chunks, start, end, ipa, false, finalStop);
                ipa.setLength(0);
                start = -1;
                length = 0;
            }
            if (start < 0) {
                start = clause.start;
            }
            ipa.append(clause.ipa);
            end = clause.end;
            length += clause.ipa.codePointCount(0, clause.ipa.length());
            final int limit = chunks.isEmpty() ? firstBudget : budget;
            if (clause.endsSentence || length >= limit) {
                addChunk(chunks, start, end, ipa, clause.endsSentence, finalStop);
                ipa.setLength(0);
                start = -1;
                length = 0;
            }
        }
        if (start >= 0) {
            addChunk(chunks, start, end, ipa, true, finalStop);
        }
        return chunks;
    }

    /**
     * Clauses with each one longer than {@code max} phonemes cut at the
     * last word boundary before the limit (or at the limit, for one endless
     * word); the pieces share the clause's text span in proportion to their
     * phonemes, so word reports stay near the words. Only the last piece
     * keeps the sentence end.
     */
    static List<Clause> capped(List<Clause> clauses, int max) {
        List<Clause> out = null;
        for (int c = 0; c < clauses.size(); c++) {
            final Clause clause = clauses.get(c);
            final String ipa = clause.ipa;
            final int total = ipa.codePointCount(0, ipa.length());
            if (total <= max) {
                if (out != null) {
                    out.add(clause);
                }
                continue;
            }
            if (out == null) {
                out = new ArrayList<>(clauses.subList(0, c));
            }
            int from = 0; // char index
            int done = 0; // code points before from
            while (from < ipa.length()) {
                final int left = ipa.codePointCount(from, ipa.length());
                int cut;
                if (left <= max) {
                    cut = ipa.length();
                } else {
                    final int limit = ipa.offsetByCodePoints(from, max);
                    cut = ipa.lastIndexOf(' ', limit);
                    cut = cut > from ? cut + 1 : limit;
                }
                final int n = ipa.codePointCount(from, cut);
                final int span = clause.end - clause.start;
                final int s = clause.start + (int) ((long) span * done / total);
                final int e = cut == ipa.length() ? clause.end
                        : clause.start + (int) ((long) span * (done + n) / total);
                out.add(new Clause(cut == ipa.length() && clause.endsSentence, s, e, ipa.substring(from, cut)));
                done += n;
                from = cut;
            }
        }
        return out == null ? clauses : out;
    }

    private static void addChunk(List<Chunk> chunks, int start, int end, StringBuilder ipa,
                                 boolean endsSentence, boolean finalStop) {
        String text = ipa.toString().trim();
        if (finalStop && endsSentence && !text.isEmpty()
                && !isPunctuation(text.substring(text.offsetByCodePoints(text.length(), -1)))) {
            text += ".";
        }
        if (!text.isEmpty()) {
            chunks.add(new Chunk(start, end, text, endsSentence));
        }
    }

    /**
     * IPA respellings that put today's eSpeak output back the way a voice
     * was trained. Every published voice learned from the eSpeak NG of its
     * day: piper 1.0-1.2 voices from rhasspy's 2023 snapshot, 1.3+ from
     * upstream. A symbol the voice never heard still has an id (Piper's id
     * map is shared by all voices), so it is not skipped - it is garbled.
     * Two sources: this fork's own changes (ड़/ढ़ became "ɽ"/"ɽʱ" where
     * upstream wrote the raw text "r."/"r.h"; Nepali च/ज became "ts"/"dz"),
     * and upstream's changes since 2023 (Swedish retroflexes, Ukrainian в,
     * Portuguese nasals and r). Measured with android/tools/piper_spellings.py
     * as words spelled exactly as the voice was trained, of 1500 per
     * language; only rules that raise that count are kept. Pronunciation
     * improvements (schwa deletion, vowel length) are left alone: they are
     * sequences of symbols the voice knows. Whisper on Hindi: ड़/ढ़ words
     * recognised 0/54 -> 34/54.
     */
    static final class Spelling {
        final Pattern pattern;
        final String replacement;

        Spelling(String regex, String replacement) {
            this.pattern = Pattern.compile(regex);
            this.replacement = Matcher.quoteReplacement(replacement);
        }
    }

    /** Word end: no letter, mark or length follows. */
    private static final String END = "(?![\\p{L}\\p{M}ː])";

    private static final Spelling[] NO_SPELLINGS = {};
    /** ड़/ढ़ and breathy stops in the languages built on the Hindi phoneme table. */
    private static final String[] FLAP = {"ɽʱ", "r.h", "ɽ", "r.", "ʱ", "ʰ"};

    /** Key: eSpeak voice, plus ":old" for voices trained on the 2023 eSpeak. */
    private static final Map<String, Spelling[]> SPELLINGS = new java.util.HashMap<>();

    private static void put(String key, String[]... parts) {
        final List<Spelling> all = new ArrayList<>();
        for (String[] part : parts) {
            for (int i = 0; i + 1 < part.length; i += 2) {
                all.add(new Spelling(part[i], part[i + 1]));
            }
        }
        SPELLINGS.put(key, all.toArray(new Spelling[0]));
    }

    static {
        for (String lang : new String[] {"pa", "gu", "mr", "or", "as", "sd", "bn", "ta",
                "si", "kok", "bpy"}) {
            put(lang, FLAP);
        }
        put("hi", FLAP, new String[] {"æ", "ɛ"});                    // बैंक
        put("ur", FLAP, new String[] {"ɾ", "r", "ɑ", "a", "ɳ", "n", "ŋ", "n"}); // ŋ: upstream Urdu never wrote it
        put("ml", new String[] {"ɻ", "r."}, FLAP);                    // ഴ
        put("ne", new String[] {"ɽʱ", "ɖʰ", "ɽ", "ɖ", "dzʱ", "ɟʰ", "dz", "ɟ", "tsʰ", "cʰ",
                "ts", "c", "ʱ", "ʰ"});
        put("kn", FLAP, new String[] {"ɾ", "ɹ"});                    // ರ: Google's voice learned upstream's ɹ
        put("te", new String[] {"ŋ", "n", "ɲ", "n"});                  // పంక్తి
        put("ar", new String[] {"ðˤ", "ð"});                    // upstream IPA for zah (2026-12-11); trained voices heard ð
        put("sv:old", new String[] {"ɧ", "sx", "ɳ", "rn", "ɭ", "rl", "ɖ", "rd", "ʈ", "t"});
        put("uk:old", new String[] {"w(?=[ptkfsʃxʧ])", "f", "[ʋw]", "β", "ʲ", "j"});
        put("ca:old", new String[] {"ʃ", "ɕ", "ʒ", "ʑ", "ɱ", "n", "ə" + END, "ɐ",
                "(?<!ˈ[^\\s\\p{M}aeiouɛɔəɐ]{0,3})u", "ʊ", "i(?=[ˈˌ]?[aeoɔɛɐə])", "j"});
        put("de:old", new String[] {"ʏ", "y", "ʊɐ", "??"});
        // No Portuguese rules since 2026-11-16: with upstream's revert of its
        // January Portuguese update (taken to stay with NVDA) the fork writes
        // what the 2023 eSpeak did, and the old rules only cost matches
        // (pt-br 956 -> 942 of 1479, Faber by ASR 11.5/12.2% without vs 13.3/12.4% with).
    }

    /**
     * @param oldEspeak the voice was trained with piper 1.0-1.2 (or does not
     *                  say), i.e. on rhasspy's 2023 eSpeak NG
     */
    /** A stop with the length mark: "kː", "dʰː" (Telugu/Tamil since upstream PRs 2834/2823). */
    private static final Pattern LONG_STOP = Pattern.compile("([kgcɟʈɖtdpb])([ʰʱ]?)ː");

    /**
     * Telugu and Tamil eSpeak write a doubled stop as one long stop ("kː");
     * every natural voice that reads their IPA (Piper, Paradee, RL10x Indic)
     * was trained on the earlier "kk" / "ddʰ", so the phonemizer's records
     * are spelled that way again for all of them. Byte-identical to the
     * previous IPA over the voice-eval te/ta corpora (Tamil differs only in
     * where a secondary stress falls, which is kept).
     */
    static String doubledStops(String espeakVoice, String records) {
        if (records == null || espeakVoice == null || records.indexOf('ː') < 0) {
            return records;
        }
        final String voice = espeakVoice.toLowerCase(Locale.ROOT);
        final String lang = voice.indexOf('-') > 0 ? voice.substring(0, voice.indexOf('-')) : voice;
        return lang.equals("te") || lang.equals("ta")
                ? LONG_STOP.matcher(records).replaceAll("$1$1$2") : records;
    }

    static Spelling[] trainedSpellings(String espeakVoice, boolean oldEspeak) {
        if (espeakVoice == null) {
            return NO_SPELLINGS;
        }
        final String voice = espeakVoice.toLowerCase(Locale.ROOT);
        Spelling[] s = oldEspeak ? SPELLINGS.get(voice + ":old") : null;
        if (s == null) {
            s = SPELLINGS.get(voice);
        }
        if (s == null && voice.indexOf('-') > 0) {
            s = SPELLINGS.get(voice.substring(0, voice.indexOf('-')));
        }
        return s != null ? s : NO_SPELLINGS;
    }

    /**
     * Splits IPA into Piper "phonemes": NFD code points (so "ç" is "c" plus
     * a combining cedilla, as in training), then the voice's vowel clusters
     * merged back into single symbols. Fork-only spellings are first put
     * back the way the voice learned them ({@link #trainedSpellings}).
     */
    private static final String[] ASCII_STRINGS = new String[128];
    static {
        for (int i = 0; i < 128; i++) {
            ASCII_STRINGS[i] = String.valueOf((char) i);
        }
    }

    static List<String> tokenize(String ipa, PiperVoiceConfig config) {
        if (!config.usesEspeak()) {
            return textTokens(englishChunkEnd(ipa, config), config);
        }
        if (config.trainedSpellings.length > 0) {
            ipa = Normalizer.normalize(ipa, Normalizer.Form.NFC);
            for (Spelling spelling : config.trainedSpellings) {
                ipa = spelling.pattern.matcher(ipa).replaceAll(spelling.replacement);
            }
        }
        final String nfd = Normalizer.normalize(ipa, Normalizer.Form.NFD);
        final List<String> phones = new ArrayList<>(nfd.length());
        for (int i = 0; i < nfd.length(); ) {
            final int cp = nfd.codePointAt(i);
            final int n = Character.charCount(cp);
            phones.add(cp < 128 ? ASCII_STRINGS[cp] : nfd.substring(i, i + n));
            i += n;
        }
        if (config.vowelClusters.isEmpty()) {
            return phones;
        }
        final List<String> merged = new ArrayList<>(phones.size());
        int i = 0;
        outer:
        while (i < phones.size()) {
            for (String[] cluster : config.vowelClusters) {
                if (i + cluster.length > phones.size()) {
                    continue;
                }
                boolean match = true;
                for (int j = 0; j < cluster.length; j++) {
                    if (!cluster[j].equals(phones.get(i + j))) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    final String mergedCluster;
                    if (cluster.length == 2) {
                        mergedCluster = cluster[0] + cluster[1];
                    } else {
                        final StringBuilder sb = new StringBuilder();
                        for (String part : cluster) {
                            sb.append(part);
                        }
                        mergedCluster = sb.toString();
                    }
                    merged.add(mergedCluster);
                    i += cluster.length;
                    continue outer;
                }
            }
            merged.add(phones.get(i));
            i++;
        }
        return merged;
    }

    /**
     * Piper's phonemes_to_ids(). Phonemes the voice has no id for are skipped
     * and, when {@code missing} is given, collected so the caller can log them
     * once instead of per utterance.
     *
     * @param wordStarts if not null, receives the id index where each word
     *                   (a space-separated run with a letter in it) starts,
     *                   for timing words with the model's durations
     */
    static long[] toIds(List<String> phonemes, PiperVoiceConfig config, List<String> missing,
                        List<Integer> wordStarts) {
        if (phonemes == null || config == null) {
            return new long[0];
        }
        final int[] pad = config.phonemeIdMap.get(PiperVoiceConfig.PAD);
        final int[] bos = config.phonemeIdMap.get(PiperVoiceConfig.BOS);
        final int[] eos = config.phonemeIdMap.get(PiperVoiceConfig.EOS);
        final LongList ids = new LongList(phonemes.size() * 2 + 4);
        ids.addAll(bos);
        ids.addAll(pad);
        boolean inWord = false;
        for (String phoneme : phonemes) {
            int[] mapped = config.phonemeIdMap.get(phoneme);
            if (mapped == null) {
                // A modifier letter the voice was trained without (this fork's
                // Sinhala prenasal "ⁿ" in a voice from an older eSpeak):
                // its plain letter is closer than dropping the sound.
                mapped = config.phonemeIdMap.get(
                        java.text.Normalizer.normalize(phoneme, java.text.Normalizer.Form.NFKC));
            }
            if (mapped == null) {
                if (missing != null && !missing.contains(phoneme)) {
                    missing.add(phoneme);
                }
                continue;
            }
            if (" ".equals(phoneme) || phoneme.trim().isEmpty()) {
                inWord = false;
            } else if (!inWord && wordStarts != null && !isPunctuation(phoneme)) {
                wordStarts.add(ids.size);
                inWord = true;
            }
            ids.addAll(mapped);
            ids.addAll(pad);
        }
        ids.addAll(eos);
        return ids.toArray();
    }

    static long[] toIds(List<String> phonemes, PiperVoiceConfig config, List<String> missing) {
        return toIds(phonemes, config, missing, null);
    }

    private static boolean isPunctuation(String phoneme) {
        if (phoneme == null || phoneme.isEmpty()) {
            return false;
        }
        switch (Character.getType(phoneme.codePointAt(0))) {
            case Character.CONNECTOR_PUNCTUATION:
            case Character.DASH_PUNCTUATION:
            case Character.START_PUNCTUATION:
            case Character.END_PUNCTUATION:
            case Character.INITIAL_QUOTE_PUNCTUATION:
            case Character.FINAL_QUOTE_PUNCTUATION:
            case Character.OTHER_PUNCTUATION:
                return true;
            default:
                return false;
        }
    }

    private static final java.util.regex.Pattern FINAL_STOP = java.util.regex.Pattern.compile("\\.+\\s*$");

    /**
     * English text voices (SYSPIN Priya, Rahul) add a syllable after a
     * chunk-final full stop: "missed call on phone." came out "...phoned".
     * Measured 2026-10-03 (Whisper, short phrases): ending with a comma
     * instead, Priya 10/24 phrases misheard -> 0/24, Rahul 6/18 -> 3/18. For
     * the Indic voices the comma was no better, so their full stop stays.
     */
    static String englishChunkEnd(String text, PiperVoiceConfig config) {
        return "en".equals(config.languageFamily) ? FINAL_STOP.matcher(text).replaceFirst(",") : text;
    }

    /**
     * A "text" voice's letters, lower-cased: each composed letter as is when
     * the voice has it (character VITS voices trained on NFC script, so
     * Bengali "ো" stays one letter), else its NFD parts (Piper's own text
     * voices map decomposed letters).
     */
    private static List<String> textTokens(String text, PiperVoiceConfig config) {
        // text_fold: one letter for another, so spans keep their length
        final String nfc = TinyVoca.trained(
                Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT), config);
        final List<String> out = new ArrayList<>(nfc.length());
        for (int i = 0; i < nfc.length(); ) {
            final int n = Character.charCount(nfc.codePointAt(i));
            final String letter = nfc.substring(i, i + n);
            i += n;
            if (config.phonemeIdMap.containsKey(letter)) {
                out.add(letter);
                continue;
            }
            final String nfd = Normalizer.normalize(letter, Normalizer.Form.NFD);
            for (int j = 0; j < nfd.length(); ) {
                final int m = Character.charCount(nfd.codePointAt(j));
                out.add(nfd.substring(j, j + m));
                j += m;
            }
        }
        return out;
    }

    /**
     * For "text" voices (phonemes are the letters themselves): split at
     * sentence punctuation so long input still streams sentence by sentence.
     */
    static List<Clause> textClauses(String text) {
        return textClauses(text, null);
    }

    /** @param spell rewrites each sentence before it is read (numbers into words), or null */
    static List<Clause> textClauses(String text, java.util.function.UnaryOperator<String> spell) {
        return textClauses(text, spell, false);
    }

    /**
     * @param shortChunks a sentence longer than {@link #SHORT_CHUNK} letters
     *        becomes one clause per word, so {@link #chunk} with that budget
     *        reads it in pieces ({@link PiperVoiceConfig#shortChunks})
     */
    static List<Clause> textClauses(String text, java.util.function.UnaryOperator<String> spell,
                                    boolean shortChunks) {
        return textClauses(text, spell, shortChunks ? SHORT_CHUNK : 0);
    }

    /**
     * @param splitOver a sentence longer than this many letters becomes one
     *        clause per word, so {@link #chunk} can cut it at its budgets
     *        (0: never)
     */
    static List<Clause> textClauses(String text, java.util.function.UnaryOperator<String> spell,
                                    int splitOver) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        final List<Clause> clauses = new ArrayList<>();
        int start = 0;
        int cpStart = 0;
        int cp = 0;
        for (int i = 0; i < text.length(); ) {
            final int c = text.codePointAt(i);
            i += Character.charCount(c);
            cp++;
            // '.' '!' '?' end a sentence only before a space: "3.5" and "10.30" stay one
            // number, not "3." and "5" spelled out as two.
            final boolean spaceNext = i >= text.length() || Character.isWhitespace(text.codePointAt(i));
            final boolean sentenceEnd = ((c == '.' || c == '!' || c == '?') && spaceNext) || c == '\n'
                    || c == '।' || c == '。' || c == '॥' || c == '؟';
            if (sentenceEnd || i >= text.length()) {
                final String piece = text.substring(start, i);
                if (!piece.trim().isEmpty()) {
                    final String said = spell != null ? spell.apply(piece.trim()) : piece.trim();
                    if (splitOver > 0 && said.length() > splitOver) {
                        // One clause per word, each with its own span of the
                        // piece: chunk() cuts between them, and a span shared
                        // by every word made each chunk "contain" the whole
                        // sentence (wrong word ranges, split rendering off).
                        // Spans map by proportion, as capped() does: exact
                        // when nothing was rewritten, near the word when the
                        // spelling pass changed lengths (digits into words).
                        int lead = 0;
                        while (lead < piece.length()
                                && Character.isWhitespace(piece.codePointAt(lead))) {
                            lead += Character.charCount(piece.codePointAt(lead));
                        }
                        final int leadCp = piece.codePointCount(0, lead);
                        final String trimmedPiece = piece.trim();
                        final int pieceCp = trimmedPiece.codePointCount(0, trimmedPiece.length());
                        final int saidCp = said.codePointCount(0, said.length());
                        final List<int[]> ranges = new ArrayList<>();
                        for (int p = 0; p < said.length(); ) {
                            while (p < said.length()
                                    && Character.isWhitespace(said.codePointAt(p))) {
                                p += Character.charCount(said.codePointAt(p));
                            }
                            if (p >= said.length()) {
                                break;
                            }
                            final int a = p;
                            while (p < said.length()
                                    && !Character.isWhitespace(said.codePointAt(p))) {
                                p += Character.charCount(said.codePointAt(p));
                            }
                            ranges.add(new int[] {a, p});
                        }
                        if (ranges.isEmpty()) {
                            ranges.add(new int[] {0, said.length()});
                        }
                        for (int w = 0; w < ranges.size(); w++) {
                            final int[] r = ranges.get(w);
                            final int s = cpStart + leadCp + (saidCp == 0 ? 0
                                    : (int) ((long) pieceCp * said.codePointCount(0, r[0]) / saidCp));
                            final int e = w == ranges.size() - 1 ? cp
                                    : cpStart + leadCp + (int) ((long) pieceCp
                                            * said.codePointCount(0, r[1]) / Math.max(1, saidCp));
                            clauses.add(new Clause(w == ranges.size() - 1, s, Math.max(s, e),
                                    said.substring(r[0], r[1]) + " "));
                        }
                    } else {
                        clauses.add(new Clause(true, cpStart, cp, said + " "));
                    }
                }
                start = i;
                cpStart = cp;
            }
        }
        return clauses;
    }

    /** Minimal growable long[], avoiding a boxed List<Long> per phoneme. */
    private static final class LongList {
        private long[] data;
        private int size;

        LongList(int capacity) {
            data = new long[Math.max(capacity, 8)];
        }

        void addAll(int[] values) {
            if (values == null) {
                return;
            }
            if (size + values.length > data.length) {
                long[] grown = new long[Math.max(data.length * 2, size + values.length)];
                System.arraycopy(data, 0, grown, 0, size);
                data = grown;
            }
            for (int v : values) {
                data[size++] = v;
            }
        }

        long[] toArray() {
            final long[] out = new long[size];
            System.arraycopy(data, 0, out, 0, size);
            return out;
        }
    }
}


