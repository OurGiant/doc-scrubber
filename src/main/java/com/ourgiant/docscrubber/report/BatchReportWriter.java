package com.ourgiant.docscrubber.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ourgiant.docscrubber.DocumentScanner.ScanResult;
import com.ourgiant.docscrubber.score.Verdict;
import com.ourgiant.docscrubber.util.AppVersion;
import com.ourgiant.docscrubber.util.JsonMapperFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * One JSON report for many documents, written by the command line ({@code doc-scrubber scan --json})
 * and by File &gt; Export All Results in the window. Each document has the same fields as a
 * single-document report from {@link JsonReportWriter}, or an {@code error} if it could not be scanned,
 * so a pipeline can tell "scanned and clean" from "never scanned".
 */
public final class BatchReportWriter {

    /** One document: exactly one of {@code result} and {@code error} is set, or neither if its scan hasn't finished. */
    public record Entry(Path file, ScanResult result, String error) {

        public static Entry scanned(ScanResult result) {
            return new Entry(result.file(), result, null);
        }

        public static Entry failed(Path file, String error) {
            return new Entry(file, null, error);
        }

        public static Entry pending(Path file) {
            return new Entry(file, null, null);
        }
    }

    private final ObjectMapper mapper = JsonMapperFactory.createMapper();

    public void write(Path target, List<Entry> entries, String rulesSource) throws IOException {
        try (OutputStream out = Files.newOutputStream(target)) {
            write(out, entries, rulesSource);
        }
    }

    /** Leaves {@code out} open, so it can be standard output. */
    public void write(OutputStream out, List<Entry> entries, String rulesSource) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("generatedAt", Instant.now().toString());
        root.put("toolVersion", AppVersion.resolve());
        root.put("rules", rulesSource);

        Map<Verdict, Integer> counts = new EnumMap<>(Verdict.class);
        int failed = 0;
        int pending = 0;
        int unreadable = 0;
        ArrayNode documents = mapper.createArrayNode();
        for (Entry entry : entries) {
            ObjectNode doc = documents.addObject();
            doc.put("sourceDocument", entry.file().toString());
            if (entry.result() != null) {
                doc.put("status", "scanned");
                doc.put("hasReadableText", entry.result().hasReadableText());
                JsonReportWriter.fill(doc, entry.result().report());
                counts.merge(entry.result().report().getVerdict(), 1, Integer::sum);
                if (!entry.result().hasReadableText()) {
                    unreadable++;
                }
            } else if (entry.error() != null) {
                doc.put("status", "error");
                doc.put("error", entry.error());
                failed++;
            } else {
                doc.put("status", "pending");
                pending++;
            }
        }

        ObjectNode summary = root.putObject("summary");
        summary.put("documents", entries.size());
        for (Verdict verdict : Verdict.values()) {
            summary.put(camel(verdict), counts.getOrDefault(verdict, 0));
        }
        summary.put("noReadableText", unreadable);
        summary.put("errors", failed);
        if (pending > 0) {
            summary.put("pending", pending);
        }
        root.set("documents", documents);

        mapper.writerWithDefaultPrettyPrinter().without(com.fasterxml.jackson.core.JsonGenerator.Feature.AUTO_CLOSE_TARGET)
            .writeValue(out, root);
        out.write('\n');
        out.flush();
    }

    /** LIKELY_COMPROMISED -> likelyCompromised */
    private static String camel(Verdict verdict) {
        String[] parts = verdict.name().toLowerCase(java.util.Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return sb.toString();
    }
}
