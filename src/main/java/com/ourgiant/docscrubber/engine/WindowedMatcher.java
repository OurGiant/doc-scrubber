package com.ourgiant.docscrubber.engine;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs regex rules over text of any length for one document. Long text is matched in overlapping
 * windows, each with its own time budget: a single budget for the whole text made ordinary rules
 * time out on large files, which then scored Clean.
 *
 * <p>A window that times out or overflows the stack loses only that window. A rule is given up on for
 * the rest of the document after {@link #MAX_FAILED_WINDOWS} of those, or after {@link
 * #MAX_RULE_NANOS} in total, so hostile text still can't hang a scan. One instance per scan; not
 * thread-safe.</p>
 */
final class WindowedMatcher {

    static final int WINDOW_CHARS = 256 * 1024;
    /** A match longer than this can be missed if it straddles two windows; no bundled rule needs anywhere near it. */
    static final int OVERLAP_CHARS = 16 * 1024;
    static final int MAX_FAILED_WINDOWS = 3;
    private static final long MAX_RULE_NANOS = 10_000_000_000L;

    /** Receives each match; returns false to stop searching. */
    interface MatchHandler {
        boolean onMatch(int start, int end);
    }

    private final long windowTimeoutMillis;
    private final Map<String, Integer> failedWindows = new HashMap<>();
    private final Map<String, Long> nanosUsed = new HashMap<>();
    private final Set<String> incomplete = new HashSet<>();

    WindowedMatcher(long windowTimeoutMillis) {
        this.windowTimeoutMillis = windowTimeoutMillis;
    }

    /** True if any of the document went unchecked by this rule. */
    boolean isIncomplete(String ruleId) {
        return incomplete.contains(ruleId);
    }

    void forEachMatch(String ruleId, Pattern pattern, String text, MatchHandler handler) {
        int start = 0;
        while (true) {
            if (isGivenUp(ruleId)) {
                incomplete.add(ruleId);
                return;
            }
            int end = Math.min(start + WINDOW_CHARS, text.length());
            boolean last = end == text.length();
            int next = last ? end : end - OVERLAP_CHARS;
            long startedAt = System.nanoTime();
            try {
                // Transparent, non-anchoring bounds: \b, lookbehind and ^ see the real surrounding text, not the window's edge.
                Matcher matcher = pattern.matcher(TimeBoundedCharSequence.withTimeout(text, windowTimeoutMillis))
                    .region(start, end).useTransparentBounds(true).useAnchoringBounds(false);
                while (matcher.find()) {
                    if (!last && matcher.start() >= next) {
                        break; // the next window sees this one whole
                    }
                    if (!handler.onMatch(matcher.start(), matcher.end())) {
                        return;
                    }
                    next = Math.max(next, matcher.end());
                }
            } catch (RegexTimeoutException | StackOverflowError e) {
                // java.util.regex recurses for some repeated groups, so a long enough run overflows the stack.
                incomplete.add(ruleId);
                failedWindows.merge(ruleId, 1, Integer::sum);
            } finally {
                nanosUsed.merge(ruleId, System.nanoTime() - startedAt, Long::sum);
            }
            if (last) {
                return;
            }
            start = next;
        }
    }

    private boolean isGivenUp(String ruleId) {
        return failedWindows.getOrDefault(ruleId, 0) >= MAX_FAILED_WINDOWS
            || nanosUsed.getOrDefault(ruleId, 0L) > MAX_RULE_NANOS;
    }
}
