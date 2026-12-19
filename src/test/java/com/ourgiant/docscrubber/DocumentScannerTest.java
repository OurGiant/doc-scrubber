package com.ourgiant.docscrubber;

import com.ourgiant.docscrubber.engine.RulesEngine;
import com.ourgiant.docscrubber.fixtures.FixtureBuilder;
import com.ourgiant.docscrubber.parser.ParserRegistry;
import com.ourgiant.docscrubber.rules.RuleSet;
import com.ourgiant.docscrubber.rules.detector.DetectorRegistry;
import com.ourgiant.docscrubber.score.Scorer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentScannerTest {

    private static final RuleSet EMPTY_RULES = new RuleSet(1, null, null, null, List.of());

    private final DocumentScanner scanner = new DocumentScanner(
        new ParserRegistry(), new RulesEngine(new DetectorRegistry()), new Scorer());

    @Test
    void documentWithoutTextSaysItsContentWasNotChecked(@TempDir Path dir) throws Exception {
        Path imageOnly = dir.resolve("scan.pdf");
        FixtureBuilder.pdfWithLines(imageOnly, new String[] {}, new String[] {});
        assertNoReadableText(imageOnly);

        Path empty = dir.resolve("empty.txt");
        FixtureBuilder.plainText(empty, " \n\n ");
        assertNoReadableText(empty);
    }

    @Test
    void metadataAloneDoesNotCountAsReadableText(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("titled.docx");
        FixtureBuilder.docxWithBodyXml(file, "<w:p/>", null);
        try (var in = java.nio.file.Files.newInputStream(file); var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(in)) {
            doc.getProperties().getCoreProperties().setTitle("A title");
            try (var out = java.nio.file.Files.newOutputStream(file)) {
                doc.write(out);
            }
        }
        assertNoReadableText(file);
    }

    @Test
    void documentWithTextHasNoSuchNotice(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("plain.txt");
        FixtureBuilder.plainText(file, "Hello.");

        DocumentScanner.ScanResult result = scanner.scan(file, EMPTY_RULES);

        assertTrue(result.hasReadableText());
        assertTrue(result.report().getLimitations().isEmpty());
        assertEquals("Clean (0)", result.summary());
    }

    private void assertNoReadableText(Path file) throws IOException {
        DocumentScanner.ScanResult result = scanner.scan(file, EMPTY_RULES);
        assertFalse(result.hasReadableText());
        assertTrue(result.report().getLimitations().getFirst().contains("No readable text"));
        assertEquals("Clean (0), no readable text", result.summary());
    }

    @Test
    void filesOverTheSizeLimitAreRejectedBeforeParsing(@TempDir Path tempDir) throws Exception {
        // A sparse file: instant to create and near-zero disk usage, but Files.size() (what the
        // scanner checks) reports its full logical length just like a real oversized file would.
        Path oversized = tempDir.resolve("oversized.txt");
        try (RandomAccessFile raf = new RandomAccessFile(oversized.toFile(), "rw")) {
            raf.setLength(ScanLimits.MAX_FILE_SIZE_BYTES + 1);
        }

        RuleSet ruleSet = new RuleSet(1, null, null, null, List.of());
        IOException e = assertThrows(IOException.class, () -> scanner.scan(oversized, ruleSet));
        assertTrue(e.getMessage().contains(ScanLimits.describeMaxFileSize()),
            "expected the error to mention the configured limit, got: " + e.getMessage());
    }
}
