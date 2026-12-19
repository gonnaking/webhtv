package com.fongmi.android.tv.subtitle;

import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class AiSubtitleTest {

    @Test
    public void parsesIndexedObjectWithoutReordering() {
        List<String> result = AiSubtitle.parseTranslations(
                JsonParser.parseString("{\"0\":\"第一句\",\"1\":\"第二句\",\"2\":\"第三句\"}"), 3);
        assertEquals(3, result.size());
        assertEquals("第一句", result.get(0));
        assertEquals("第二句", result.get(1));
        assertEquals("第三句", result.get(2));
    }

    @Test
    public void parsesMarkdownWrappedArray() {
        List<String> result = AiSubtitle.parseTranslations(
                JsonParser.parseString("\"```json\\n[\\\"甲\\\",\\\"乙\\\"]\\n```\""), 2);
        assertEquals("甲", result.get(0));
        assertEquals("乙", result.get(1));
    }

    @Test
    public void rejectsMissingSubtitleEntry() {
        try {
            AiSubtitle.parseTranslations(JsonParser.parseString("{\"0\":\"只有一句\"}"), 2);
            fail("missing entries must fail instead of silently shifting subtitles");
        } catch (IllegalStateException expected) {
            // expected
        }
    }
}
