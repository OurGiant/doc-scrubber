package com.ourgiant.docscrubber.engine;

import java.lang.Character.UnicodeScript;
import java.util.EnumSet;
import java.util.Set;

/**
 * Zero-width joiners that are part of ordinary text, so {@code unicodeClass} rules don't flag them.
 *
 * <ul>
 *   <li>U+200D (ZWJ) between two emoji builds one emoji: 👩‍💻 is woman, ZWJ, laptop.</li>
 *   <li>U+200C (ZWNJ) and U+200D after a letter of a script that uses them, such as Persian, Hindi or
 *       Malayalam, where they change how letters join. They are followed by a letter of the same
 *       script, or end the word (Malayalam and Kannada use a word-final joiner to pick a letter form).</li>
 *   <li>U+200B (zero-width space) between two letters of Thai, Lao, Khmer or Myanmar, which are written
 *       without spaces and use it to mark word breaks.</li>
 * </ul>
 * Anywhere else (between Latin letters, at a word edge, in a run of joiners) they are still flagged.
 * The shadow copy strips them either way, so phrase matching is not affected.
 */
final class Joiners {

    private static final int ZWNJ = 0x200C;
    private static final int ZWJ = 0x200D;
    private static final int VARIATION_SELECTOR_16 = 0xFE0F;

    private static final Set<UnicodeScript> JOINING_SCRIPTS = EnumSet.of(
        UnicodeScript.ARABIC, UnicodeScript.SYRIAC, UnicodeScript.NKO, UnicodeScript.MONGOLIAN,
        UnicodeScript.DEVANAGARI, UnicodeScript.BENGALI, UnicodeScript.GURMUKHI, UnicodeScript.GUJARATI,
        UnicodeScript.ORIYA, UnicodeScript.TAMIL, UnicodeScript.TELUGU, UnicodeScript.KANNADA,
        UnicodeScript.MALAYALAM, UnicodeScript.SINHALA, UnicodeScript.MYANMAR, UnicodeScript.KHMER);

    private static final int ZWSP = 0x200B;

    private static final Set<UnicodeScript> UNSPACED_SCRIPTS = EnumSet.of(
        UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER, UnicodeScript.MYANMAR);

    private Joiners() {
    }

    /** True if the zero-width character {@code cp} at {@code index} in {@code text} is part of an emoji or a word. */
    static boolean isLegitimate(String text, int index, int cp) {
        if (cp != ZWJ && cp != ZWNJ && cp != ZWSP) {
            return false;
        }
        int before = previousBase(text, index);
        if (before < 0) {
            return false;
        }
        int afterIndex = index + Character.charCount(cp);
        int after = afterIndex < text.length() ? text.codePointAt(afterIndex) : -1;
        UnicodeScript script = UnicodeScript.of(before);
        if (cp == ZWSP) {
            return after >= 0 && UNSPACED_SCRIPTS.contains(script) && UnicodeScript.of(after) == script;
        }
        if (cp == ZWJ && after >= 0 && Character.isExtendedPictographic(before) && Character.isExtendedPictographic(after)) {
            return true;
        }
        if (!JOINING_SCRIPTS.contains(script)) {
            return false;
        }
        return after < 0 || UnicodeScript.of(after) == script || isWordEnd(after);
    }

    /** Whitespace or punctuation: the joiner ended its word. Another joiner, or a letter of a different script, is not. */
    private static boolean isWordEnd(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp)
            || switch (Character.getType(cp)) {
                case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                     Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                     Character.OTHER_PUNCTUATION -> true;
                default -> false;
            };
    }

    /** The code point before {@code index}, skipping the emoji variation selector and skin-tone modifiers; -1 if none. */
    private static int previousBase(String text, int index) {
        int i = index;
        while (i > 0) {
            int cp = text.codePointBefore(i);
            if (cp != VARIATION_SELECTOR_16 && !Character.isEmojiModifier(cp)) {
                return cp;
            }
            i -= Character.charCount(cp);
        }
        return -1;
    }
}
