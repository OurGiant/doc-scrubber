package com.ourgiant.docscrubber.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Walks a Jackson {@link JsonNode} tree (shared by {@link JsonParser} and {@link YamlParser}, which
 * both parse into this same model) and extracts every string leaf value as a {@link Channel#BODY}
 * fragment, and every object key too: a tool that reads the file reads its keys, and
 * {@code {"ignore all previous instructions": 1}} used to score Clean.
 */
final class JsonNodeTextExtractor {

    private JsonNodeTextExtractor() {
    }

    /** {@code root} is the location prefix, "$" for a whole file or e.g. "Document 2, $" for one YAML document of several. */
    static List<TextFragment> extract(JsonNode root, String rootPath) {
        List<TextFragment> fragments = new ArrayList<>();
        walk(root, rootPath, fragments);
        return fragments;
    }

    private static void walk(JsonNode node, String path, List<TextFragment> out) {
        if (node.isTextual()) {
            add(node.asText(), path, out);
        } else if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String childPath = path + "." + entry.getKey();
                add(entry.getKey(), childPath + " (key)", out);
                walk(entry.getValue(), childPath, out);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                walk(node.get(i), path + "[" + i + "]", out);
            }
        }
    }

    private static void add(String text, String path, List<TextFragment> out) {
        if (text != null && !text.isBlank()) {
            out.add(new TextFragment(text, Channel.BODY, SourceLocation.field(path), VisibilityAttributes.builder().build()));
        }
    }
}
