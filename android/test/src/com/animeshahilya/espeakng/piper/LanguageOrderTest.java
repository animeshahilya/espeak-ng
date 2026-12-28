package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;

import org.junit.After;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Lists of languages: the phone's own first, the rest by name, accented initials in their place. */
public class LanguageOrderTest {
    private final Locale mBefore = Locale.getDefault();

    @After
    public void restoreLocale() {
        Locale.setDefault(mBefore);
    }

    @Test
    public void ownLanguageThenByNameWithAccents() {
        Locale.setDefault(new Locale("es", "ES"));
        final List<String> codes = Arrays.asList("zh", "ru", "es", "ar", "bg", "de"); // chino, ruso, árabe, búlgaro, alemán
        codes.sort(PiperSettings.languageOrder());
        assertEquals(Arrays.asList("es", "de", "ar", "bg", "zh", "ru"), codes);
    }
}
