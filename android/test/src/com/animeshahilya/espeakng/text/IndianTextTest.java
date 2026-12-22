package com.animeshahilya.espeakng.text;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Rupee amounts, Indian grouping, markdown emphasis and "Ignore emoji". */
public class IndianTextTest {

    private static String hindi(String s) {
        return TextPreprocessor.preprocessIndianText(s, "hi");
    }

    private static String english(String s) {
        return TextPreprocessor.preprocessIndianText(s, "en-IN");
    }

    @Test
    public void rupeesComeAfterTheScale() {
        assertEquals("500 करोड़ रुपये का", hindi("₹500 करोड़ का"));
        assertEquals("5 लाख रुपये", hindi("₹5 लाख"));
        assertEquals("2.5 हजार रुपये", hindi("₹2.5 हजार"));
        assertEquals("5 lakh rupees", english("₹5 lacs"));
        assertEquals("5 million rupees", english("Rs. 5 million"));
        assertEquals("5 lakh rupees", english("₹5L"));
        // A longer word that only starts like a scale is left alone.
        assertEquals("5 रुपये लाखों", hindi("₹5 लाखों"));
        assertEquals("5 rupees less", english("₹5 less"));
        assertEquals("50 rupees", english("₹50/-"));
        assertEquals("5 lakh", english("5 lacs"));
    }

    @Test
    public void marathiCrore() {
        assertEquals("1 कोटी रुपये", TextPreprocessor.preprocessIndianText("₹1,00,00,000", "mr"));
        assertEquals("1 करोड़ रुपये", hindi("₹1,00,00,000"));
    }

    @Test
    public void groupedNumbersWithDecimals() {
        assertEquals("1 lakh", english("1,00,000"));
        assertEquals("100000.50", english("1,00,000.50"));
        assertEquals("1 lakh.", english("1,00,000."));
        assertEquals("100000.567 rupees", english("₹1,00,000.567"));
    }

    @Test
    public void multiplicationIsNotEmphasis() {
        assertEquals("2*3*4", TextPreprocessor.cleanMarkdown("2*3*4"));
        assertEquals("very important.", TextPreprocessor.cleanMarkdown("*very* important."));
    }

    @Test
    public void ignoringEmojiKeepsLettersAndSigns() {
        // The joiner inside a conjunct is not an emoji's.
        final String sinhala = "\u0DC1\u0DCA\u200D\u0DBB\u0DD3 ලංකා";
        assertEquals(sinhala, TextPreprocessor.filterEmojis(sinhala));
        assertEquals("20° © ™ ㎏ ⅓", TextPreprocessor.filterEmojis("20° © ™ ㎏ ⅓"));
        assertEquals("a b", TextPreprocessor.filterEmojis("a 👩\u200D❤\uFE0F\u200D👩🏽 b").replaceAll(" +", " "));
        assertEquals("a b", TextPreprocessor.filterEmojis("a ☀ ©\uFE0F 🇮🇳 b").replaceAll(" +", " "));
    }
}
