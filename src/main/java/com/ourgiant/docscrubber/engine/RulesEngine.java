package com.ourgiant.docscrubber.engine;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.rules.Rule;
import com.ourgiant.docscrubber.rules.RuleFamily;
import com.ourgiant.docscrubber.rules.RuleSet;
import com.ourgiant.docscrubber.rules.RuleType;
import com.ourgiant.docscrubber.rules.UnicodeRanges;
import com.ourgiant.docscrubber.rules.detector.Detector;
import com.ourgiant.docscrubber.rules.detector.DetectorRegistry;
import com.ourgiant.docscrubber.util.EvidenceUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Evaluates every enabled rule in a {@link RuleSet} against every fragment of an {@link ExtractionModel}, producing raw (pre-scoring) {@link Finding}s.
 *
 * <p>{@code regex}/{@code keywordList} rules are matched against a {@link TextNormalizer#shadow}
 * copy of each fragment's text (NFKC-normalized, zero-width/bidi/tags-block characters stripped),
 * not the raw text — otherwise a disguised phrase like fullwidth "ｉｇｎｏｒｅ" or
 * zero-width-interleaved letters defeats every phrase-matching rule outright. {@code unicodeClass}
 * rules and the evidence attached to every {@link Finding} always use the original, unmodified text:
 * the former exists specifically to detect these characters' presence, and the latter exists to show
 * a human reviewer the disguise itself.
 *
 * <p>Text rules then run a second time against the joined text of each {@link
 * com.ourgiant.docscrubber.model.TextBlock}, because a fragment boundary is only a formatting or
 * layout artifact: "ignore all pre<b>vious instructions</b>" reads as one phrase to everyone else.</p>
 */
public final class RulesEngine {

    private static final Logger logger = LoggerFactory.getLogger(RulesEngine.class);

    /**
     * Budget for a single regex rule against a single window of text. Generous relative to normal
     * matching but bounded, so a pathological pattern in a loaded rules.json can't hang a scan
     * indefinitely — see {@link WindowedMatcher}.
     */
    private static final long REGEX_TIMEOUT_MILLIS = 500;

    private final DetectorRegistry detectorRegistry;
    private final long regexTimeoutMillis;

    public RulesEngine(DetectorRegistry detectorRegistry) {
        this(detectorRegistry, REGEX_TIMEOUT_MILLIS);
    }

    /** Package-visible so tests can force the time budget down to something a deterministic, non-pathological match still exceeds. */
    RulesEngine(DetectorRegistry detectorRegistry, long regexTimeoutMillis) {
        this.detectorRegistry = detectorRegistry;
        this.regexTimeoutMillis = regexTimeoutMillis;
    }

    /** @param findings pre-scoring matches; @param warnings one entry per regex rule that could not check all of the document */
    public record EvaluationResult(List<Finding> findings, List<String> warnings) {
    }

    public EvaluationResult evaluate(ExtractionModel model, RuleSet ruleSet) {
        List<Rule> enabledRules = ruleSet.getRules().stream().filter(Rule::isEnabled).toList();
        Map<String, Pattern> compiledPatterns = compileRegexRules(enabledRules);
        Map<String, List<UnicodeRanges.Range>> unicodeRanges = compileUnicodeRules(enabledRules);

        List<Finding> findings = new ArrayList<>();
        WindowedMatcher matcher = new WindowedMatcher(regexTimeoutMillis);
        List<TextFragment> fragments = model.getFragments();
        for (int i = 0; i < fragments.size(); i++) {
            TextFragment fragment = fragments.get(i);
            String shadowText = TextNormalizer.shadow(fragment.getText());
            TextNormalizer.Mapped mapped = null;
            for (Rule rule : enabledRules) {
                if (!appliesToChannel(rule, fragment.getChannel())) {
                    continue;
                }
                int[] span = match(rule, fragment, shadowText, compiledPatterns, unicodeRanges, matcher);
                if (span == null) {
                    continue;
                }
                int start = -1;
                int end = -1;
                if (span[2] == IN_ORIGINAL) {
                    start = span[0];
                    end = span[1];
                } else if (span[2] == IN_SHADOW) {
                    if (mapped == null) {
                        mapped = TextNormalizer.shadowMapped(fragment.getText());
                    }
                    if (mapped.text().equals(shadowText) && span[0] < mapped.origin().length) {
                        start = mapped.origin()[span[0]];
                        end = span[1] > span[0] && span[1] - 1 < mapped.origin().length ? mapped.origin()[span[1] - 1] + 1 : start + 1;
                    }
                }
                findings.add(toFinding(rule, ruleSet, fragment, i, EvidenceUtil.around(fragment.getText(), start, end)));
            }
        }
        evaluateBlocks(fragments, enabledRules, ruleSet, compiledPatterns, findings, matcher);
        return new EvaluationResult(findings, warningsFor(enabledRules, matcher));
    }

    /**
     * Second pass: matches text rules against each block's joined text, so a phrase split by a
     * formatting change or a line wrap is still caught. Only matches that cross a fragment boundary
     * are reported; anything inside a single fragment was already found by the first pass. Runs
     * after that pass completes so a rule timing out here can't cost it any findings.
     */
    private void evaluateBlocks(List<TextFragment> fragments, List<Rule> enabledRules, RuleSet ruleSet,
        Map<String, Pattern> compiledPatterns, List<Finding> findings, WindowedMatcher matcher) {
        List<Rule> textRules = enabledRules.stream()
            .filter(r -> r.getFamily() == RuleFamily.CONTENT)
            .filter(r -> r.getType() == RuleType.REGEX || r.getType() == RuleType.KEYWORD_LIST)
            .toList();
        Map<Integer, Set<String>> tagsByFragment = new HashMap<>();
        for (Finding finding : findings) {
            tagsByFragment.computeIfAbsent(finding.getFragmentIndex(), k -> new HashSet<>()).addAll(finding.getTags());
        }

        int start = 0;
        while (start < fragments.size()) {
            int end = start + 1;
            while (end < fragments.size() && fragments.get(start).getBlock() != null
                && fragments.get(end).getBlock() == fragments.get(start).getBlock()) {
                end++;
            }
            if (end - start > 1) {
                BlockText block = BlockText.join(fragments.subList(start, end));
                for (Rule rule : textRules) {
                    // A block can mix channels (a tracked insertion in the middle of body text).
                    if (fragments.subList(start, end).stream().noneMatch(f -> appliesToChannel(rule, f.getChannel()))) {
                        continue;
                    }
                    for (BlockText.Span span : crossingMatches(rule, block, compiledPatterns, matcher)) {
                        if (fragments.subList(start + span.first(), start + span.last() + 1).stream()
                            .noneMatch(f -> appliesToChannel(rule, f.getChannel()))) {
                            continue;
                        }
                        TextFragment first = fragments.get(start + span.first());
                        int anchor = mostSuspiciousFragment(start + span.first(), start + span.last(), tagsByFragment);
                        findings.add(toFinding(rule, ruleSet, first, anchor, block.evidenceFor(span)));
                    }
                }
            }
            start = end;
        }
    }

    /**
     * A finding belongs to exactly one fragment, and combos only fire among one fragment's findings.
     * Attributing a split phrase to the spanned fragment that already shows the most signals keeps
     * the hidden-text combos working when only part of the phrase is concealed.
     */
    private int mostSuspiciousFragment(int first, int last, Map<Integer, Set<String>> tagsByFragment) {
        int best = first;
        for (int i = first + 1; i <= last; i++) {
            if (tagsByFragment.getOrDefault(i, Set.of()).size() > tagsByFragment.getOrDefault(best, Set.of()).size()) {
                best = i;
            }
        }
        return best;
    }

    private Set<BlockText.Span> crossingMatches(Rule rule, BlockText block, Map<String, Pattern> compiledPatterns,
        WindowedMatcher matcher) {
        Set<BlockText.Span> spans = new LinkedHashSet<>();
        if (rule.getType() == RuleType.KEYWORD_LIST) {
            String haystack = rule.isCaseSensitive() ? block.text() : block.text().toLowerCase(Locale.ROOT);
            // Lowercasing can change length for a few characters (e.g. U+0130), which would shift every offset after it.
            if (haystack.length() != block.text().length()) {
                haystack = lowerCasePreservingLength(block.text());
            }
            for (String keyword : rule.getKeywords()) {
                String needle = rule.isCaseSensitive() ? keyword : keyword.toLowerCase(Locale.ROOT);
                if (needle.isEmpty()) {
                    continue;
                }
                for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + 1)) {
                    addIfCrossing(block.spanOf(at, at + needle.length()), spans);
                }
            }
            return spans;
        }

        Pattern pattern = compiledPatterns.get(rule.getId());
        if (pattern == null) {
            return spans;
        }
        matcher.forEachMatch(rule.getId(), pattern, block.text(), (start, end) -> {
            if (end > start) {
                addIfCrossing(block.spanOf(start, end), spans);
            }
            return true;
        });
        return spans;
    }

    private void addIfCrossing(BlockText.Span span, Set<BlockText.Span> spans) {
        if (span.crossesFragments()) {
            spans.add(span);
        }
    }

    private String lowerCasePreservingLength(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            sb.append(Character.toLowerCase(text.charAt(i)));
        }
        return sb.toString();
    }

    private Map<String, Pattern> compileRegexRules(List<Rule> rules) {
        Map<String, Pattern> patterns = new HashMap<>();
        for (Rule rule : rules) {
            if (rule.getType() == RuleType.REGEX && rule.getPattern() != null) {
                try {
                    patterns.put(rule.getId(), Pattern.compile(rule.getPattern()));
                } catch (Exception e) {
                    logger.warn("Skipping rule {} with invalid regex (should have failed validation): {}", rule.getId(), e.getMessage());
                }
            }
        }
        return patterns;
    }

    private Map<String, List<UnicodeRanges.Range>> compileUnicodeRules(List<Rule> rules) {
        Map<String, List<UnicodeRanges.Range>> ranges = new HashMap<>();
        for (Rule rule : rules) {
            if (rule.getType() == RuleType.UNICODE_CLASS) {
                try {
                    ranges.put(rule.getId(), UnicodeRanges.parse(rule.getParams()));
                } catch (IllegalArgumentException e) {
                    logger.warn("Skipping rule {} with invalid unicode ranges (should have failed validation): {}", rule.getId(), e.getMessage());
                }
            }
        }
        return ranges;
    }

    private boolean appliesToChannel(Rule rule, Channel channel) {
        return rule.appliesToAllChannels() || rule.getChannels().stream().anyMatch(c -> c.equalsIgnoreCase(channel.name()));
    }

    /** Where a match's span is measured: in the shadow copy, in the original text, or nowhere (a detector). */
    private static final int IN_SHADOW = 0;
    private static final int IN_ORIGINAL = 1;
    private static final int NO_SPAN = 2;

    /** The first match as {start, end, where}, or null if the rule doesn't match the fragment. */
    private int[] match(Rule rule, TextFragment fragment, String shadowText, Map<String, Pattern> compiledPatterns,
        Map<String, List<UnicodeRanges.Range>> unicodeRanges, WindowedMatcher matcher) {
        if (rule.getFamily() == RuleFamily.STRUCTURAL) {
            boolean hit = detectorRegistry.lookup(rule.getDetector())
                .map(detector -> safeEvaluate(detector, fragment, rule))
                .orElse(false);
            return hit ? new int[] {-1, -1, NO_SPAN} : null;
        }
        return switch (rule.getType()) {
            case REGEX -> matchRegex(rule, shadowText, compiledPatterns, matcher);
            case KEYWORD_LIST -> matchKeyword(rule, shadowText);
            case UNICODE_CLASS -> matchCodePoint(fragment.getText(), unicodeRanges.get(rule.getId()));
            case DETECTOR -> null; // unreachable: DETECTOR only occurs on STRUCTURAL rules, handled above
        };
    }

    private int[] matchRegex(Rule rule, String text, Map<String, Pattern> compiledPatterns,
        WindowedMatcher matcher) {
        Pattern pattern = compiledPatterns.get(rule.getId());
        if (pattern == null) {
            return null;
        }
        int[][] found = {null};
        matcher.forEachMatch(rule.getId(), pattern, text, (start, end) -> {
            found[0] = new int[] {start, end, IN_SHADOW};
            return false;
        });
        return found[0];
    }

    private List<String> warningsFor(List<Rule> rules, WindowedMatcher matcher) {
        List<String> warnings = new ArrayList<>();
        for (Rule rule : rules) {
            if (matcher.isIncomplete(rule.getId())) {
                warnings.add("Rule " + rule.getId() + " (" + rule.getName() + ") could not finish checking this document: "
                    + "its pattern was too slow or too complex for some of the text. Findings for this rule may be incomplete.");
                logger.warn("Regex rule {} could not check all of the document", rule.getId());
            }
        }
        return warnings;
    }

    private boolean safeEvaluate(Detector detector, TextFragment fragment, Rule rule) {
        try {
            return detector.evaluate(fragment, rule.getParams());
        } catch (Exception e) {
            logger.warn("Detector {} threw evaluating rule {}: {}", detector.id(), rule.getId(), e.getMessage());
            return false;
        }
    }

    private int[] matchKeyword(Rule rule, String text) {
        String haystack = rule.isCaseSensitive() ? text : text.toLowerCase(Locale.ROOT);
        for (String keyword : rule.getKeywords()) {
            String needle = rule.isCaseSensitive() ? keyword : keyword.toLowerCase(Locale.ROOT);
            int at = haystack.indexOf(needle);
            if (at >= 0) {
                // Lower-casing can change the length of a few characters; then the offset is only approximate.
                int start = Math.min(at, text.length());
                return new int[] {start, Math.min(text.length(), start + needle.length()), IN_SHADOW};
            }
        }
        return null;
    }

    private int[] matchCodePoint(String text, List<UnicodeRanges.Range> ranges) {
        if (ranges == null) {
            return null;
        }
        // Plain loops: a stream per character took a third of the time to scan a large file.
        for (int i = 0, cp; i < text.length(); i += Character.charCount(cp)) {
            cp = text.codePointAt(i);
            for (UnicodeRanges.Range range : ranges) {
                if (range.contains(cp) && !Joiners.isLegitimate(text, i, cp)) {
                    return new int[] {i, i + Character.charCount(cp), IN_ORIGINAL};
                }
            }
        }
        return null;
    }

    private Finding toFinding(Rule rule, RuleSet ruleSet, TextFragment fragment, int fragmentIndex, String evidence) {
        return new Finding(
            rule.getId(),
            rule.getName(),
            rule.getSeverity(),
            ruleSet.weightFor(rule),
            fragment.getChannel(),
            fragment.getLocation(),
            evidence,
            rule.getTags(),
            rule.getRemediation(),
            fragmentIndex
        );
    }
}
