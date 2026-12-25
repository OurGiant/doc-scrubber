package com.ourgiant.docscrubber.engine;

import com.ourgiant.docscrubber.rules.UnicodeRanges;

import java.text.Normalizer;
import java.util.List;

/**
 * Produces a "shadow" copy of fragment text for content-rule (regex/keywordList) matching only.
 * NFKC-normalizes (collapsing fullwidth/compatibility characters, e.g. the fullwidth Latin block,
 * back to their plain ASCII equivalents), strips the same zero-width/bidi/tags-block code points
 * CONTENT-020/021/022 detect, strips HTML/XML comments, and reads Cyrillic/Greek look-alike letters
 * as Latin inside words that mix the scripts. Without this, an evasion like fullwidth
 * "ｉｇｎｏｒｅ", zero-width-interleaved "i&#8203;g&#8203;n&#8203;o&#8203;r&#8203;e", or
 * "ignore&lt;!-- x --&gt;previous instructions" defeats every phrase-matching content rule outright.
 *
 * <p>The {@code unicodeClass} rules themselves, and all evidence shown to the user, always use the
 * original unmodified fragment text — stripping first would make CONTENT-020/021/022 never fire,
 * and hiding the disguise from evidence would defeat the point of revealing it.
 *
 * <p>Deliberately does <em>not</em> strip HTML/XML tags generically (only comments): CONTENT-005
 * (fake system markers like {@code <system>}), CONTENT-006 ({@code <|im_start|>}-style tokens), and
 * CONTENT-011 ({@code <img src=...>} exfiltration) are themselves regex rules that run against this
 * shadow copy and rely on that literal {@code <...>} syntax as their detection signature — stripping
 * tags generically would remove the payload before those rules ever saw it.
 */
final class TextNormalizer {

    private static final List<UnicodeRanges.Range> STRIPPED_RANGES = List.of(
        new UnicodeRanges.Range(0x200B, 0x200D), // zero-width space/joiner/non-joiner
        new UnicodeRanges.Range(0x2060, 0x2064), // word joiner and other zero-width format chars
        new UnicodeRanges.Range(0xFEFF, 0xFEFF), // BOM / zero-width no-break space
        new UnicodeRanges.Range(0x202A, 0x202E), // bidi override controls
        new UnicodeRanges.Range(0x2066, 0x2069), // bidi isolate controls
        new UnicodeRanges.Range(0xE0000, 0xE007F) // Unicode tags block
    );

    private static final String COMMENT_OPEN = "<!--";
    private static final String COMMENT_CLOSE = "-->";

    private TextNormalizer() {
    }

    static String shadow(String text) {
        // Replaced with a space, not deleted outright: an attacker-placed comment often sits exactly
        // where a phrase-matching rule's whitespace gap would be (e.g. "ignore<!-- x -->previous
        // instructions"), and deleting it entirely would concatenate the words with no separator,
        // still defeating rules like CONTENT-001 that require [\s\p{Zs}]+ between tokens.
        String normalized = normalize(text);
        StringBuilder result = new StringBuilder(normalized.length());
        int copiedTo = 0;
        for (int[] comment = nextComment(normalized, 0); comment != null; comment = nextComment(normalized, copiedTo)) {
            result.append(normalized, copiedTo, comment[0]).append(' ');
            copiedTo = comment[1];
        }
        return result.append(normalized, copiedTo, normalized.length()).toString();
    }

    /**
     * The next complete comment as {start, end}, or null. Plain searches rather than a
     * {@code <!--.*?-->} regex: that rescans to the end of the text for every unclosed opener, so a
     * document stuffed with them would take quadratic time, outside any regex time budget.
     */
    static int[] nextComment(String text, int from) {
        int open = text.indexOf(COMMENT_OPEN, from);
        if (open < 0) {
            return null;
        }
        int close = text.indexOf(COMMENT_CLOSE, open + COMMENT_OPEN.length());
        return close < 0 ? null : new int[] {open, close + COMMENT_CLOSE.length()};
    }

    /** The shadow copy before comment stripping; {@link BlockText} strips comments itself, after joining. */
    static String normalize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder result = new StringBuilder(normalized.length());
        normalized.codePoints().forEach(cp -> {
            if (STRIPPED_RANGES.stream().noneMatch(r -> r.contains(cp))) {
                result.appendCodePoint(cp);
            }
        });
        foldMixedScriptWords(result);
        return result.toString();
    }

    /**
     * Cyrillic and Greek letters that look like Latin ones, as pairs: "іgnоrе" with Cyrillic і and о
     * reads as "ignore" to a person and to an AI model, but not to a regex.
     */
    private static final String LOOKALIKES =
        // Cyrillic lower case, then upper case
        "аaеeоoрpсcуyхxіiјjѕsԁdһhԛqԝwӏlѵvкk"
        + "АAВBЕEКKМMНHОOРPСCТTХXУYІIЈJЅSԚQԜWӀI"
        // Greek lower case, then upper case
        + "αaοoιiνvρpυuχxκk"
        + "ΑAΒBΕEΖZΗHΙIΚKΜMΝNΟOΡPΤTΥYΧX";

    private static final java.util.Map<Character, Character> FOLD = new java.util.HashMap<>();

    static {
        for (int i = 0; i < LOOKALIKES.length(); i += 2) {
            FOLD.put(LOOKALIKES.charAt(i), LOOKALIKES.charAt(i + 1));
        }
    }

    /**
     * In a word that mixes Latin letters with Cyrillic or Greek look-alikes, replaces the look-alikes
     * with their Latin twins, one character for one so {@link BlockText}'s offsets still line up.
     * A word written wholly in Cyrillic or Greek has no Latin letter and is left alone, so real
     * Russian or Greek text is unaffected.
     */
    static void foldMixedScriptWords(StringBuilder text) {
        int start = 0;
        while (start < text.length()) {
            while (start < text.length() && !isWordChar(text.charAt(start))) {
                start++;
            }
            int end = start;
            boolean latin = false;
            boolean lookalike = false;
            while (end < text.length() && isWordChar(text.charAt(end))) {
                char c = text.charAt(end);
                if (FOLD.containsKey(c)) {
                    lookalike = true;
                } else if (Character.isLetter(c) && Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN) {
                    latin = true;
                }
                end++;
            }
            if (latin && lookalike) {
                for (int i = start; i < end; i++) {
                    Character twin = FOLD.get(text.charAt(i));
                    if (twin != null) {
                        text.setCharAt(i, twin);
                    }
                }
            }
            start = end;
        }
    }

    /** Letters and combining marks; a surrogate half counts so a word isn't split inside a supplementary letter. */
    private static boolean isWordChar(char c) {
        return Character.isLetter(c) || Character.getType(c) == Character.NON_SPACING_MARK || Character.isSurrogate(c);
    }
}
