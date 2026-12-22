package com.animeshahilya.espeakng.text;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** NVDA .dic import and export. */
public class NvdaDicTest {

    private static UserDictionary read(String line) {
        return new NvdaDic.Reader().read(line);
    }

    /** The rule after an export and import. */
    static UserDictionary back(UserDictionary rule) {
        final NvdaDic.Reader reader = new NvdaDic.Reader();
        UserDictionary back = null;
        for (String line : NvdaDic.write(rule).split("\n")) {
            back = reader.read(line);
        }
        return back;
    }

    /** Lines as NVDA's own builtin.dic and dictionaries write them: four columns. */
    @Test
    public void readsNvdaColumns() {
        final UserDictionary anywhere = read("colour\tcolor\t0\t0");
        assertFalse(anywhere.isRegex());
        assertFalse(anywhere.isWholeWord());
        assertFalse(anywhere.isCaseSensitive());
        assertEquals("my color", anywhere.apply("my colour"));

        final UserDictionary word = read("gif\tjif\t1\t2");
        assertTrue(word.isWholeWord());
        assertTrue(word.isCaseSensitive());

        final UserDictionary regex = read("([a-z])([A-Z])\t\\1 \\2\t1\t1");
        assertTrue(regex.isRegex());
        assertEquals("camel Case", regex.apply("camelCase"));
    }

    @Test
    public void readsTheOtherMatchTypes() {
        final UserDictionary part = read("bird\tfrog\t0\t3");
        assertEquals("frogs bluefrog bird", part.apply("birds bluebird bird"));
        final UserDictionary start = read("bird\tfrog\t0\t4");
        assertEquals("frogs bluebird bird", start.apply("birds bluebird bird"));
        final UserDictionary end = read("bird\tfrog\t0\t5");
        assertEquals("birds bluefrog bird", end.apply("birds bluebird bird"));
        final UserDictionary wildcard = read("a?c.\tx$1\t0\t6");
        assertEquals("x$1 abcd", wildcard.apply("abc. abcd"));
    }

    @Test
    public void hashesAndCommentsAreNvdas() {
        assertNull(read("#a comment"));
        assertEquals("C sharp", read("C\\#\tC sharp\t0\t0").apply("C#"));
        assertEquals("C\\#\tC sharp\t0\t0\n",
                NvdaDic.write(new UserDictionary("C#", "C sharp", false, false, false)));
    }

    @Test
    public void replacementsConvertBothWays() {
        assertEquals("v12", read("(x)(1)\tv\\g<2>2\t0\t1").apply("x1"));
        assertEquals("$5", read("five\t$5\t0\t1").apply("five"));
        assertEquals("b a", read("(?P<l>a)(b)\t\\2 \\g<l>\t0\t1").apply("ab"));
        final UserDictionary rule = new UserDictionary("(a)(b)", "$2\\$$1 5", false, true, false);
        assertEquals("(a)(b)\t\\g<2>$\\g<1> 5\t0\t1\n", NvdaDic.write(rule));
        assertEquals("b$a 5", back(rule).apply("ab"));
    }

    /** What this app exported before 2.19: the comment was a column of its own. */
    @Test
    public void readsOlderExportsAndPlainLists() {
        final UserDictionary rule = read(
                "s\tess\teSpeakAndroid {\"category\":\"character\",\"language\":\"hi\"}\t1\t0");
        assertTrue(rule.isCaseSensitive());
        assertFalse(rule.isWholeWord());
        assertEquals("hi", rule.getLanguage());
        assertEquals(UserDictionary.CATEGORY_CHARACTER, rule.getCategory());
        assertTrue(read("a+\tb\t\t0\t1").isRegex());
        assertTrue(read("gif\tjif").isWholeWord());
        assertTrue(read("gif=jif").isWholeWord());
        assertEquals(" & ", read("and\t & \t\t0\t0").getReplacement());
        assertEquals("", read("bar\t").getReplacement());
        assertEquals("", read("baz=").getReplacement());
    }

    @Test
    public void everyFieldSurvivesExportAndImport() {
        final UserDictionary rule = new UserDictionary("s", "", true, false, false, "hi",
                UserDictionary.CATEGORY_CHARACTER, "E s");
        final String[] lines = NvdaDic.write(rule).split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].startsWith("#"));
        // NVDA must not silence a word that only has its own phonemes here.
        assertEquals("s\ts\t1\t0", lines[1]);
        final UserDictionary back = back(rule);
        assertEquals("s", back.getPattern());
        assertEquals("", back.getReplacement());
        assertTrue(back.isCaseSensitive());
        assertFalse(back.isRegex());
        assertFalse(back.isWholeWord());
        assertEquals("hi", back.getLanguage());
        assertEquals(UserDictionary.CATEGORY_CHARACTER, back.getCategory());
        assertEquals("E s", back.getPhonemes());
    }

    /** A blank line ends a comment, so a file's header is not read into its first rule. */
    @Test
    public void commentBelongsToTheNextRuleOnly() {
        final NvdaDic.Reader reader = new NvdaDic.Reader();
        reader.read("#eSpeakAndroid {\"language\":\"hi\"}");
        assertEquals("hi", reader.read("a\tb\t0\t0").getLanguage());
        assertEquals("", reader.read("c\td\t0\t0").getLanguage());
        reader.read("#eSpeakAndroid {\"language\":\"hi\"}");
        reader.read("");
        assertEquals("", reader.read("c\td\t0\t0").getLanguage());
    }

    @Test
    public void tabsInsideFieldsDoNotBreakTheLine() {
        assertEquals("a b\tc d\t0\t2\n",
                NvdaDic.write(new UserDictionary("a\tb", "c\nd", false, false, true)));
    }
}
