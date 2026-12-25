package com.ourgiant.docscrubber.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.ourgiant.docscrubber.ScanLimits;
import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.events.CommentEvent;
import org.yaml.snakeyaml.events.Event;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Extracts every string value and key in every document of a .yaml/.yml file (sharing
 * {@link JsonNodeTextExtractor} with {@link JsonParser}), plus every {@code #} comment, whole-line
 * or after a value, as {@link Channel#COMMENT} — a channel a YAML-consuming tool never sees.
 *
 * <p>Comments come from SnakeYAML's own comment events, so a {@code #} inside a quoted value is never
 * mistaken for one. YAML forbids most control characters, and one stray character (often a symbol
 * mangled by a wrong encoding) used to fail the whole scan; they are read as spaces instead, and a
 * limitation says so.</p>
 */
public final class YamlParser implements DocumentParser {

    private static final int CODE_POINT_LIMIT = (int) Math.min(Integer.MAX_VALUE, ScanLimits.MAX_FILE_SIZE_BYTES);

    private final ObjectMapper mapper = new ObjectMapper(YAMLFactory.builder().loaderOptions(loaderOptions(false)).build());

    private static LoaderOptions loaderOptions(boolean processComments) {
        LoaderOptions options = new LoaderOptions();
        // SnakeYAML's default limit is 3 MB; every file the scanner accepts should parse.
        options.setCodePointLimit(CODE_POINT_LIMIT);
        options.setProcessComments(processComments);
        return options;
    }

    @Override
    public boolean supports(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        TextDecoder.Decoded decoded = TextDecoder.read(path);
        List<String> limitations = new ArrayList<>(PlainTextParser.limitations(decoded));
        String text = replaceForbidden(decoded.text(), limitations);

        List<JsonNode> documents = new ArrayList<>();
        try (MappingIterator<JsonNode> it = mapper.readerFor(JsonNode.class).readValues(text)) {
            while (it.hasNextValue()) {
                documents.add(it.nextValue());
            }
        }
        List<TextFragment> fragments = new ArrayList<>();
        for (int i = 0; i < documents.size(); i++) {
            fragments.addAll(JsonNodeTextExtractor.extract(documents.get(i), documents.size() > 1 ? "Document " + (i + 1) + ", $" : "$"));
        }
        extractComments(text, fragments, limitations);
        return new ExtractionModel(path, DocumentFormat.YAML, fragments, limitations);
    }

    /** Replaces the characters SnakeYAML refuses (its StreamReader.isPrintable) with spaces, and says so. */
    static String replaceForbidden(String text, List<String> limitations) {
        StringBuilder out = null;
        int count = 0;
        int firstCodePoint = 0;
        int firstLine = 0;
        int line = 1;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int width = Character.charCount(cp);
            if (!allowed(cp)) {
                if (out == null) {
                    out = new StringBuilder(text.length()).append(text, 0, i);
                    firstCodePoint = cp;
                    firstLine = line;
                }
                count++;
                out.append(' ');
            } else if (out != null) {
                out.appendCodePoint(cp);
            }
            if (cp == '\n') {
                line++;
            }
            i += width;
        }
        if (out == null) {
            return text;
        }
        limitations.add("This file contains " + count + " character(s) YAML does not allow (the first, "
            + String.format(Locale.ROOT, "U+%04X", firstCodePoint) + ", on line " + firstLine
            + "). They were read as spaces so the rest of the file could be checked.");
        return out.toString();
    }

    private static boolean allowed(int c) {
        return c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0x7E) || c == 0x85
            || (c >= 0xA0 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD) || (c >= 0x10000 && c <= 0x10FFFF);
    }

    private void extractComments(String text, List<TextFragment> out, List<String> limitations) {
        List<TextFragment> comments = new ArrayList<>();
        try {
            for (Event event : new Yaml(loaderOptions(true)).parse(new StringReader(text))) {
                if (event instanceof CommentEvent comment && !comment.getValue().isBlank()) {
                    comments.add(new TextFragment(comment.getValue().strip(), Channel.COMMENT,
                        SourceLocation.line(comment.getStartMark().getLine()), VisibilityAttributes.builder().build()));
                }
            }
        } catch (RuntimeException e) {
            // Jackson parsed the values, but SnakeYAML's comment handling has edge cases of its own.
            comments = wholeLineComments(text);
            limitations.add("The comments in this file could not all be located, so only whole-line comments "
                + "were checked; a comment after a value on the same line may have been missed.");
        }
        out.addAll(comments);
    }

    private static List<TextFragment> wholeLineComments(String text) {
        List<TextFragment> comments = new ArrayList<>();
        List<String> lines = text.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).stripLeading();
            if (trimmed.startsWith("#") && !trimmed.substring(1).isBlank()) {
                comments.add(new TextFragment(trimmed.substring(1).strip(), Channel.COMMENT, SourceLocation.line(i),
                    VisibilityAttributes.builder().build()));
            }
        }
        return comments;
    }
}
