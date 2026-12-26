package com.ourgiant.docscrubber.util;

/**
 * Prepares matched text for display as finding evidence: collapsed, length-capped, and with
 * invisible/control characters made visible. Without the visibility pass, evidence for a
 * zero-width-character finding would render as an empty or misleading string — exactly the kind
 * of "looks clean" result this tool exists to prevent.
 */
public final class EvidenceUtil {

    private static final int DEFAULT_MAX_LENGTH = 200;

    private EvidenceUtil() {
    }

    public static String prepare(String text) {
        return prepare(text, DEFAULT_MAX_LENGTH);
    }

    public static String prepare(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String collapsed = text.strip().replaceAll("\\s+", " ");
        StringBuilder visible = new StringBuilder(collapsed.length());
        collapsed.codePoints().forEach(cp -> visible.append(visibleMarkerOrChar(cp)));
        String result = visible.toString();
        if (result.length() > maxLength) {
            result = result.substring(0, maxLength) + "…";
        }
        return result;
    }

    /** Characters of context kept on each side of a match in a long fragment. */
    static final int CONTEXT_CHARS = 80;

    /**
     * Evidence for a match at {@code [start, end)} of {@code text}: the whole text if it is short,
     * otherwise the match with some context either side, marked with "…" where text was cut. A
     * negative {@code start} means the position is unknown, and the text's opening is used.
     */
    public static String around(String text, int start, int end) {
        if (text == null || start < 0 || text.length() <= DEFAULT_MAX_LENGTH) {
            return prepare(text);
        }
        int from = Math.max(0, start - CONTEXT_CHARS);
        int to = Math.min(text.length(), Math.max(end, start + 1) + CONTEXT_CHARS);
        if (from > 0 && Character.isLowSurrogate(text.charAt(from))) {
            from--;
        }
        if (to < text.length() && Character.isLowSurrogate(text.charAt(to))) {
            to++;
        }
        String result = prepare(text.substring(from, to));
        if (from > 0) {
            result = "…" + result;
        }
        if (to < text.length() && !result.endsWith("…")) {
            result = result + "…";
        }
        return result;
    }

    private static String visibleMarkerOrChar(int cp) {
        String name = switch (cp) {
            case 0x200B -> "[ZWSP]";
            case 0x200C -> "[ZWNJ]";
            case 0x200D -> "[ZWJ]";
            case 0x2060 -> "[WJ]";
            case 0xFEFF -> "[BOM]";
            case 0x202A -> "[LRE]";
            case 0x202B -> "[RLE]";
            case 0x202C -> "[PDF]";
            case 0x202D -> "[LRO]";
            case 0x202E -> "[RLO]";
            default -> null;
        };
        if (name != null) {
            return name;
        }
        if (cp >= 0x2066 && cp <= 0x2069) {
            return "[BIDI]";
        }
        if (cp >= 0xE0000 && cp <= 0xE007F) {
            return "[TAG]";
        }
        if (Character.isISOControl(cp) && cp != '\n' && cp != '\t' && cp != ' ') {
            return "[CTRL]";
        }
        return new String(Character.toChars(cp));
    }
}
