package com.fongmi.android.tv.subtitle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SubtitleDocumentTest {

    @Test
    public void parsesSrtAndPreservesMultilineCue() {
        SubtitleDocument document = SubtitleDocument.parse("1\n00:00:01,000 --> 00:00:02,000\nHello\nworld\n\n");
        assertEquals(1, document.getCues().size());
        assertEquals("Hello\nworld", document.getCues().get(0).getText());
        assertTrue(document.toSrt().contains("00:00:01,000 --> 00:00:02,000"));
    }

    @Test
    public void parsesVttAndNormalizesTimestamps() {
        SubtitleDocument document = SubtitleDocument.parse("WEBVTT\n\n00:00:01.000 --> 00:00:02.500 align:start\nHello\n\n");
        assertEquals(1, document.getCues().size());
        assertTrue(document.toSrt().contains("00:00:01,000 --> 00:00:02,500"));
    }

    @Test
    public void parsesAssDialogueAndRemovesFormattingTags() {
        SubtitleDocument document = SubtitleDocument.parse("[Events]\nFormat: Layer, Start, End, Style, Text\nDialogue: 0,0:00:01.00,0:00:02.50,Default,{\\i1}Hello\\Nworld\n");
        assertEquals(1, document.getCues().size());
        assertEquals("Hello\nworld", document.getCues().get(0).getText());
        assertTrue(document.toSrt().contains("00:00:01,000 --> 00:00:02,500"));
    }
}
