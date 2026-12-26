package com.ourgiant.docscrubber.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvidenceUtilTest {

    @Test
    void shortTextIsShownWhole() {
        assertEquals("short text", EvidenceUtil.around("short text", 6, 10));
    }

    @Test
    void unknownPositionFallsBackToTheOpening() {
        String text = "x".repeat(500);
        assertEquals(EvidenceUtil.prepare(text), EvidenceUtil.around(text, -1, -1));
    }

    @Test
    void matchInTheMiddleGetsContextAndEllipses() {
        String text = "a".repeat(300) + "MATCH" + "b".repeat(300);
        String evidence = EvidenceUtil.around(text, 300, 305);
        assertEquals("…" + "a".repeat(EvidenceUtil.CONTEXT_CHARS) + "MATCH" + "b".repeat(EvidenceUtil.CONTEXT_CHARS) + "…", evidence);
    }

    @Test
    void matchNearTheStartHasNoLeadingEllipsis() {
        String text = "MATCH" + "b".repeat(400);
        String evidence = EvidenceUtil.around(text, 0, 5);
        assertTrue(evidence.startsWith("MATCH"));
        assertTrue(evidence.endsWith("…"));
    }

    @Test
    void matchAtTheEndHasNoTrailingEllipsis() {
        String text = "a".repeat(400) + "MATCH";
        String evidence = EvidenceUtil.around(text, 400, 405);
        assertTrue(evidence.startsWith("…"));
        assertTrue(evidence.endsWith("MATCH"));
    }

    @Test
    void doesNotSplitASurrogatePair() {
        String text = "\uD83D\uDE00".repeat(200) + "MATCH" + "\uD83D\uDE00".repeat(200);
        String evidence = EvidenceUtil.around(text, 400, 405);
        assertTrue(evidence.contains("MATCH"));
        for (int i = 0; i < evidence.length(); i++) {
            char c = evidence.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < evidence.length() && Character.isLowSurrogate(evidence.charAt(i + 1)));
            } else {
                assertTrue(!Character.isLowSurrogate(c) || (i > 0 && Character.isHighSurrogate(evidence.charAt(i - 1))));
            }
        }
    }
}
