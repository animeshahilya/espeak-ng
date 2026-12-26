package com.animeshahilya.espeakng.text;

import java.lang.Character.UnicodeScript;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** {@link LanguageRuns#split} with the settings a test does not care about at their defaults. */
public final class TestRuns {
    private TestRuns() {
    }

    public static List<LanguageRuns.Run> split(String text, String language) {
        return split(text, language, Collections.emptyMap());
    }

    static List<LanguageRuns.Run> split(String text, String language, Map<UnicodeScript, String> chosen) {
        return split(text, language, chosen, null);
    }

    static List<LanguageRuns.Run> split(String text, String language, Map<UnicodeScript, String> chosen,
                                        String numbers) {
        return split(text, language, chosen, numbers, null);
    }

    static List<LanguageRuns.Run> split(String text, String language, Map<UnicodeScript, String> chosen,
                                        String numbers, String sensitivity) {
        return split(text, language, chosen, numbers, sensitivity, false);
    }

    static List<LanguageRuns.Run> split(String text, String language, Map<UnicodeScript, String> chosen,
                                        String numbers, String sensitivity, boolean lettersOnly) {
        return LanguageRuns.split(text, language, chosen, numbers, l -> sensitivity, lettersOnly, false);
    }
}
