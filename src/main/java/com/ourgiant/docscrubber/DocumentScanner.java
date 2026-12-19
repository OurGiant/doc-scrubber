package com.ourgiant.docscrubber;

import com.ourgiant.docscrubber.engine.Finding;
import com.ourgiant.docscrubber.engine.RulesEngine;
import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.parser.ParserRegistry;
import com.ourgiant.docscrubber.rules.RuleSet;
import com.ourgiant.docscrubber.score.ScoreReport;
import com.ourgiant.docscrubber.score.Scorer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Ties parse -> rules -> score into the one call the GUI (and tests) actually need. */
public final class DocumentScanner {

    /** Channels holding the document's own text, as opposed to facts about it or its attachments. */
    private static final Set<Channel> DOCUMENT_TEXT = EnumSet.of(
        Channel.BODY, Channel.HEADER_FOOTER, Channel.COMMENT, Channel.TRACKED_CHANGE, Channel.FOOTNOTE);

    private static final String NO_TEXT_LIMITATION = "No readable text was found in this document, so its content "
        + "was not checked. It may be a scan or image (DocScrubber does not read text in images) or simply empty. "
        + "A clean result here is not evidence that it is safe.";

    private final ParserRegistry parsers;
    private final RulesEngine engine;
    private final Scorer scorer;

    public DocumentScanner(ParserRegistry parsers, RulesEngine engine, Scorer scorer) {
        this.parsers = parsers;
        this.engine = engine;
        this.scorer = scorer;
    }

    public ScanResult scan(Path file, RuleSet ruleSet) throws IOException {
        long size = Files.size(file);
        if (size > ScanLimits.MAX_FILE_SIZE_BYTES) {
            throw new IOException("File is " + ScanLimits.formatSize(size) + ", over the "
                + ScanLimits.describeMaxFileSize() + " scan limit — skipped rather than risk an "
                + "incomplete or hung scan on a file this large.");
        }

        ExtractionModel model = parsers.parse(file);
        RulesEngine.EvaluationResult evaluation = engine.evaluate(model, ruleSet);

        List<String> limitations = new ArrayList<>(model.getLimitations());
        limitations.addAll(evaluation.warnings());
        boolean hasReadableText = model.getFragments().stream()
            .anyMatch(f -> DOCUMENT_TEXT.contains(f.getChannel()) && !f.getText().isBlank());
        if (!hasReadableText) {
            limitations.addFirst(NO_TEXT_LIMITATION);
        }

        ScoreReport report = scorer.score(evaluation.findings(), ruleSet, limitations, model.getEmbeddedObjectCount());
        return new ScanResult(file, model.getFormat(), report, hasReadableText);
    }

    /** @param hasReadableText false if the document itself yielded no text, so its score says nothing about its content */
    public record ScanResult(Path file, DocumentFormat format, ScoreReport report, boolean hasReadableText) {

        /** One-line verdict for places with no room for the limitations list, e.g. "Clean (0)". */
        public String summary() {
            return report.getVerdict().display() + " (" + report.getScore() + ")" + (hasReadableText ? "" : ", no readable text");
        }
    }
}
