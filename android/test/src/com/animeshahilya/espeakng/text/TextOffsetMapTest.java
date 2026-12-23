package com.animeshahilya.espeakng.text;

import com.animeshahilya.espeakng.text.TextOffsetMap;

import org.junit.Test;
import static org.junit.Assert.*;

public class TextOffsetMapTest {

    @Test
    public void testIdentityMapping() {
        String s = "Hello world";
        TextOffsetMap map = TextOffsetMap.diff(s, s);
        for (int i = 0; i <= s.length(); i++) {
            assertEquals(i, map.toPrevious(i));
        }
    }

    @Test
    public void testInsertion() {
        String before = "Hello world";
        String after = "Hello brave world";
        TextOffsetMap map = TextOffsetMap.diff(before, after);

        // Before inserted word "brave "
        assertEquals(0, map.toPrevious(0));
        assertEquals(6, map.toPrevious(6));

        // After inserted word: "world" in after starts at index 12, in before starts at 6
        int worldAfterStart = after.indexOf("world");
        int worldBeforeStart = before.indexOf("world");
        assertEquals(worldBeforeStart, map.toPrevious(worldAfterStart));
        assertEquals(before.length(), map.toPrevious(after.length()));
    }

    @Test
    public void testDeletion() {
        String before = "Hello brave world";
        String after = "Hello world";
        TextOffsetMap map = TextOffsetMap.diff(before, after);

        assertEquals(0, map.toPrevious(0));
        assertEquals(5, map.toPrevious(5)); // end of 'Hello'
        assertEquals(12, map.toPrevious(6)); // 'world' in after starts at 6, maps to 12 in before
        assertEquals(before.length(), map.toPrevious(after.length()));
    }

    @Test
    public void testMultipleDisjointEdits() {
        String before = "foo and bar and baz";
        String after = "FOO and BAR and BAZ";
        TextOffsetMap map = TextOffsetMap.diff(before, after);

        // Common parts " and " should map to same offsets
        int and1Before = before.indexOf(" and ");
        int and1After = after.indexOf(" and ");
        assertEquals(and1Before, map.toPrevious(and1After));

        int and2Before = before.lastIndexOf(" and ");
        int and2After = after.lastIndexOf(" and ");
        assertEquals(and2Before, map.toPrevious(and2After));

        assertEquals(0, map.toPrevious(0));
        assertEquals(before.length(), map.toPrevious(after.length()));
    }

    @Test
    public void testComposition() {
        String step0 = "dog";
        String step1 = "a brown dog";
        String step2 = "a very brown dog";

        TextOffsetMap map1 = TextOffsetMap.diff(step0, step1); // step1 -> step0
        TextOffsetMap map2 = TextOffsetMap.diff(step1, step2); // step2 -> step1

        TextOffsetMap composed = map2.composeWith(map1); // step2 -> step0

        // In step2, "dog" is at index 13.
        // In step1, "dog" was at index 8.
        // In step0, "dog" was at index 0.
        int dogStep2 = step2.indexOf("dog");
        assertEquals(step1.indexOf("dog"), map2.toPrevious(dogStep2));
        assertEquals(step0.indexOf("dog"), composed.toPrevious(dogStep2));
    }

    @Test
    public void testBoundarySafety() {
        TextOffsetMap map = TextOffsetMap.diff("abc", "abcdef");
        assertEquals(0, map.toPrevious(-5));
        assertEquals(3, map.toPrevious(100));

        TextOffsetMap emptyMap = TextOffsetMap.diff("", "");
        assertEquals(0, emptyMap.toPrevious(0));
        assertEquals(0, emptyMap.toPrevious(10));

        TextOffsetMap nullMap = TextOffsetMap.diff(null, null);
        assertNotNull(nullMap);
        assertEquals(0, nullMap.toPrevious(0));

        TextOffsetMap nullBefore = TextOffsetMap.diff(null, "abc");
        assertNotNull(nullBefore);
        assertEquals(0, nullBefore.toPrevious(0));
        assertEquals(0, nullBefore.toPrevious(2));

        TextOffsetMap nullAfter = TextOffsetMap.diff("abc", null);
        assertNotNull(nullAfter);
        assertEquals(0, nullAfter.toPrevious(0));

        assertEquals(0, TextOffsetMap.clamp(null, 5));
        assertEquals(0, TextOffsetMap.clamp(new int[0], 5));

        assertSame(map, map.composeWith(null));
    }

    @Test
    public void testLargeSliceFallback() {
        // Construct two large strings that trigger the dimension bound fallback (> 2000 chars)
        StringBuilder b1 = new StringBuilder("prefix-");
        StringBuilder b2 = new StringBuilder("prefix-");
        for (int i = 0; i < 2100; i++) {
            b1.append('a');
            b2.append('b');
        }
        b1.append("-suffix");
        b2.append("-suffix");

        TextOffsetMap map = TextOffsetMap.diff(b1.toString(), b2.toString());
        assertNotNull(map);
        assertEquals(0, map.toPrevious(0));
        assertEquals(b1.length(), map.toPrevious(b2.length()));
    }

    @Test
    public void testSurrogatePairHandling() {
        // Replacing emoji 😀 (\uD83D\uDE00) with 😁 (\uD83D\uDE01) where high surrogate is identical
        String before = "Hello 😀 world";
        String after = "Hello 😁 world";
        TextOffsetMap map = TextOffsetMap.diff(before, after);
        assertNotNull(map);
        assertEquals(0, map.toPrevious(0));
        int worldBefore = before.indexOf("world");
        int worldAfter = after.indexOf("world");
        assertEquals(worldBefore, map.toPrevious(worldAfter));
        assertEquals(before.length(), map.toPrevious(after.length()));

        // Mismatched emoji in middle slice without shared prefix/suffix surrogates
        String step1 = "Start 😀 mid 😁 end";
        String step2 = "Start 😃 mid 🎉 end";
        TextOffsetMap map2 = TextOffsetMap.diff(step1, step2);
        assertNotNull(map2);
        assertEquals(step1.indexOf("mid"), map2.toPrevious(step2.indexOf("mid")));
        assertEquals(step1.indexOf("end"), map2.toPrevious(step2.indexOf("end")));
    }

    @Test
    public void testLargeSliceKeepsInteriorOffsetsViaAnchorSplit() {
        // Two small edits at opposite ends of a long request: the slice
        // spans the whole unchanged middle and exceeds the DP budget, so
        // the coarse fallback used to map every interior offset to the end.
        String middle = "The quick brown fox jumps over the lazy dog. ".repeat(20);
        String before = "Hello, friend. " + middle + "Finalword here.";
        String after = "Hello; good friend. " + middle + "Finalword here!";
        assertTrue(before.length() > 633 && after.length() > 633);
        TextOffsetMap map = TextOffsetMap.diff(before, after);
        // A word deep in the unchanged middle maps to itself, not the end.
        int foxAfter = after.indexOf("fox jumps", 300);
        int foxBefore = before.indexOf("fox jumps", 300);
        assertEquals(foxBefore, map.toPrevious(foxAfter));
        assertEquals(foxBefore + 4, map.toPrevious(foxAfter + 4));
        // The last word still maps through the end edit.
        assertEquals(before.indexOf("Finalword"), map.toPrevious(after.indexOf("Finalword")));
        assertEquals(before.length(), map.toPrevious(after.length()));
    }

    /** Edits spread over a paragraph: every word left alone still maps to itself. */
    @Test
    public void untouchedWordsKeepTheirPlaceBetweenManyEdits() {
        final java.util.Random random = new java.util.Random(7);
        final String letters = "etaoinshrdlucmfw";
        for (int round = 0; round < 300; round++) {
            final StringBuilder before = new StringBuilder();
            final StringBuilder after = new StringBuilder();
            final java.util.List<int[]> kept = new java.util.ArrayList<>();
            for (int w = 0; w < 150; w++) {
                if (random.nextInt(12) == 0) {
                    before.append("$").append(random.nextInt(900) + 100).append(' ');
                    after.append("9 0 0 DOLLARS AND CENTS ");
                    continue;
                }
                final StringBuilder word = new StringBuilder();
                for (int c = random.nextInt(7) + 5; c > 0; c--) {
                    word.append(letters.charAt(random.nextInt(letters.length())));
                }
                kept.add(new int[] {after.length(), before.length()});
                before.append(word).append(' ');
                after.append(word).append(' ');
            }
            final TextOffsetMap map = TextOffsetMap.diff(before.toString(), after.toString());
            for (int[] pair : kept) {
                assertEquals("round " + round, pair[1], map.toPrevious(pair[0]));
            }
            int last = 0;
            for (int i = 0; i <= after.length(); i++) {
                assertTrue(map.toPrevious(i) >= last);
                last = map.toPrevious(i);
            }
        }
    }

    /** Every word after the first edit of this paragraph used to map to the text's end. */
    @Test
    public void aParagraphOfDatesAndAddressesKeepsItsPlaces() {
        final String[] what = {"The committee meeting", "Our flight to Jaipur", "A dental appointment",
                "Yesterday's cricket match", "Grandmother's birthday lunch", "The software release",
                "An evening music class", "Parent and teacher session"};
        final StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            text.append(what[i]).append(" on 12/10/2026 was moved to 5:30 PM, because Mr. Rao (from Delhi) paid $1,250 for ")
                    .append(what[7 - i]).append("; see https://www.example.com/a/b?x=1. ");
        }
        final String before = text.toString();
        final String after = before.replace("/", " slash ").replace(".", " dot ");
        final TextOffsetMap map = TextOffsetMap.diff(before, after);
        for (int from = -1, to = -1; (from = before.indexOf("because", from + 1)) >= 0; ) {
            to = after.indexOf("because", to + 1);
            assertEquals(from, map.toPrevious(to));
        }
    }
}
