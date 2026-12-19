package com.fongmi.android.tv.subtitle;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SubtitleDocumentEdgeTest {

    @Test
    public void parsesVttMinuteSecondCuesWithoutBlankLines() {
        SubtitleDocument document = SubtitleDocument.parse("WEBVTT\n\n00:01.000 --> 00:02.500\nHello\n2\n00:03.000 --> 00:04.000\nWorld\n");
        assertEquals(2, document.getCues().size());
        assertEquals("Hello", document.getCues().get(0).getText());
        assertEquals("World", document.getCues().get(1).getText());
        assertEquals("00:00:01,000 --> 00:00:02,500", document.toSrt().split("\\n")[1]);
    }

    @Test
    public void parsesTtmlSingleQuotedAttributesAndPlainPTag() {
        SubtitleDocument document = SubtitleDocument.parse("<tt><body><p begin='1s' dur='2s'>Hello<br/>world</p></body></tt>");
        assertEquals(1, document.getCues().size());
        assertEquals("Hello\nworld", document.getCues().get(0).getText());
        assertEquals("00:00:01,000 --> 00:00:03,000", document.toSrt().split("\\n")[1]);
    }
}
