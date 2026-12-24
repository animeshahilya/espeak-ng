package com.animeshahilya.espeakng.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class KanjiReaderTest {
    @Test
    public void everyKanaKnowsItsPlace() {
        final KanjiReader.Spoken s = KanjiReader.parse("0\u001Fニホン \u001E2\u001F😀。\u001E", 4);
        assertEquals("ニホン 😀。", s.text);
        assertArrayEquals(new int[] {0, 0, 0, 0, 2, 2, 4}, s.places);
        assertNull(KanjiReader.parse(null, 4));
        assertNull(KanjiReader.parse("", 4));
    }

    @Test
    public void kanaTellJapaneseFromChinese() {
        assertTrue(KanjiReader.hasKana("日本語を"));
        assertFalse(KanjiReader.hasKana("中文 abc"));
    }

    /** One copy serves the setting and the Japanese voices. */
    @Test
    public void theDictionaryIsTheOneTheVoicesUse() throws Exception {
        final JSONObject voices = new JSONObject(new String(
                Files.readAllBytes(Paths.get("assets/piper/extra_voices.json")), StandardCharsets.UTF_8));
        final JSONObject file = voices.getJSONObject("ja_JP-tiny_voca_f-medium")
                .getJSONObject("extra_files").getJSONObject("japanese.dic");
        assertEquals(KanjiReader.MD5, file.getString("md5_digest"));
        assertEquals(KanjiReader.SIZE, file.getLong("size_bytes"));
    }
}
