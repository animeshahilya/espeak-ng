package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** {@link JaYomi#plain}: what the reading model is given; the add-on's tests read the same file. */
public class JaYomiTest {
    @Test
    public void lettersAreGivenByName() throws Exception {
        for (String line : new String(Files.readAllBytes(Paths.get("test/resources/ja_plain.txt")),
                StandardCharsets.UTF_8).split("\n")) {
            final String[] f = line.split("\t");
            assertEquals(f[0], f[1], JaYomi.plain(f[0]));
        }
    }
}
