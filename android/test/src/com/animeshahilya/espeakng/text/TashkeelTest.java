package com.animeshahilya.espeakng.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TashkeelTest {
    @Test
    public void addedMarksBelongToTheirLetter() {
        final Tashkeel.Result r = Tashkeel.align("\u0645\u0646 😀", "\u0645\u0650\u0646\u0652 😀");
        assertEquals("\u0645\u0650\u0646\u0652 😀", r.text);
        assertArrayEquals(new int[]{0, 0, 1, 1, 2, 3, 4}, r.toOriginal);
    }

    @Test
    public void droppedStretchersAndReorderedMarksKeepTheirPlace() {
        // tatweel dropped from the middle and the end
        assertArrayEquals(new int[]{0, 0, 2, 4},
                Tashkeel.align("\u0643\u0640\u0628\u0640", "\u0643\u064E\u0628").toOriginal);
        // fatha + shadda written back as shadda + fatha
        assertArrayEquals(new int[]{0, 0, 1, 3, 4},
                Tashkeel.align("\u062F\u064E\u0651\u0631", "\u062F\u0651\u064E\u0631").toOriginal);
    }

    @Test
    public void changedLettersAreRefused() {
        assertNull(Tashkeel.align("\u0645\u0646", "\u0645\u0650"));
        assertNull(Tashkeel.align("\u0645", "\u0645\u0646"));
        assertNull(Tashkeel.align("\u0645\u0646", "\u0645\u0644"));
    }

    @Test
    public void onlyVowelledTextIsLeftAlone() {
        assertTrue(Tashkeel.isVowelled("\u0643\u064E\u062A\u064E\u0628\u064E"));
        assertFalse(Tashkeel.isVowelled("\u063A\u0627\u0644\u0628\u064B\u0627 \u0639\u0627\u062F\u0629"));
        assertFalse(Tashkeel.isVowelled("\u0645\u0631\u062D\u0628\u0627"));
        assertFalse(Tashkeel.isVowelled("hello"));
    }
}
