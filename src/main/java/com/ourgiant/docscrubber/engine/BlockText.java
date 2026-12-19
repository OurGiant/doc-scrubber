package com.ourgiant.docscrubber.engine;

import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.util.EvidenceUtil;

import java.util.Arrays;
import java.util.List;

/**
 * The joined, normalized text of one block's fragments, remembering which fragment each character
 * came from. That ownership is what lets the engine tell a match that genuinely spans fragments
 * from one the per-fragment pass has already reported.
 */
final class BlockText {

    /** Enough of each edge fragment to show a typical phrase on both sides of the boundary within the evidence length cap. */
    private static final int EVIDENCE_EDGE_CHARS = 95;

    private final List<TextFragment> fragments;
    private final String text;
    private final int[] owners;

    private BlockText(List<TextFragment> fragments, String text, int[] owners) {
        this.fragments = fragments;
        this.text = text;
        this.owners = owners;
    }

    /** Inclusive range of fragment positions within the block. */
    record Span(int first, int last) {
        boolean crossesFragments() {
            return first != last;
        }
    }

    static BlockText join(List<TextFragment> fragments) {
        StringBuilder joined = new StringBuilder();
        int[] owners = new int[64];
        for (int i = 0; i < fragments.size(); i++) {
            TextFragment fragment = fragments.get(i);
            int start = joined.length();
            if (i > 0) {
                joined.append(fragment.getSeparatorBefore());
            }
            joined.append(TextNormalizer.normalize(fragment.getText()));
            if (joined.length() > owners.length) {
                owners = Arrays.copyOf(owners, Math.max(joined.length(), owners.length * 2));
            }
            Arrays.fill(owners, start, joined.length(), i);
        }
        return stripComments(fragments, joined.toString(), owners);
    }

    /** Comments are stripped after joining, not per fragment, so one that itself straddles a boundary is still removed. */
    private static BlockText stripComments(List<TextFragment> fragments, String joined, int[] owners) {
        StringBuilder stripped = new StringBuilder(joined.length());
        int[] strippedOwners = new int[joined.length()];
        int copiedTo = 0;
        for (int[] comment = TextNormalizer.nextComment(joined, 0); comment != null; comment = TextNormalizer.nextComment(joined, copiedTo)) {
            copy(joined, owners, copiedTo, comment[0], stripped, strippedOwners);
            strippedOwners[stripped.length()] = owners[comment[0]];
            stripped.append(' ');
            copiedTo = comment[1];
        }
        copy(joined, owners, copiedTo, joined.length(), stripped, strippedOwners);
        return new BlockText(fragments, stripped.toString(), strippedOwners);
    }

    private static void copy(String from, int[] fromOwners, int start, int end, StringBuilder to, int[] toOwners) {
        System.arraycopy(fromOwners, start, toOwners, to.length(), end - start);
        to.append(from, start, end);
    }

    String text() {
        return text;
    }

    /** Which fragments a non-empty match touches, ignoring whitespace at its edges so a trailing {@code \s*} doesn't count as crossing. */
    Span spanOf(int start, int end) {
        int s = start;
        int e = end - 1;
        while (s < e && Character.isWhitespace(text.charAt(s))) {
            s++;
        }
        while (e > s && Character.isWhitespace(text.charAt(e))) {
            e--;
        }
        return new Span(owners[s], owners[e]);
    }

    /** Original (un-normalized) text around the spanned boundaries: a crossing match always touches the end of its first fragment and the start of its last. */
    String evidenceFor(Span span) {
        StringBuilder evidence = new StringBuilder();
        String first = fragments.get(span.first()).getText();
        int from = Math.max(0, first.length() - EVIDENCE_EDGE_CHARS);
        if (from > 0) {
            if (Character.isLowSurrogate(first.charAt(from))) {
                from++;
            }
            evidence.append('…');
        }
        evidence.append(first, from, first.length());
        for (int i = span.first() + 1; i <= span.last(); i++) {
            evidence.append(fragments.get(i).getSeparatorBefore()).append(fragments.get(i).getText());
        }
        return EvidenceUtil.prepare(evidence.toString());
    }
}
