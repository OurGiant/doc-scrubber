package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.CharConversionException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Extracts element text content and attribute values in a .xml file as
 * {@link com.ourgiant.docscrubber.model.Channel#BODY} fragments, and {@code <!-- -->} comments as
 * {@link Channel#COMMENT}. Text split by inline elements is joined for matching, like a docx
 * paragraph's runs. There is no hidden-text concept in XML, so every fragment gets the same
 * neutral visibility — the same pattern {@link PlainTextParser} uses for the same reason.
 *
 * <p><b>XXE hardening:</b> this parser scans untrusted, potentially adversarial input, so DOCTYPE
 * declarations are rejected outright and external entity resolution is disabled — otherwise a
 * malicious document could trigger external entity injection (XXE), reading local files or making
 * outbound requests during what is supposed to be a purely offline scan.</p>
 */
public final class XmlParser implements DocumentParser {

    @Override
    public boolean supports(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        List<TextFragment> fragments = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        try {
            Document document;
            try {
                document = newHardenedDocumentBuilder().parse(path.toFile());
            } catch (SAXException | CharConversionException e) {
                if (!isEncodingError(e)) {
                    throw e;
                }
                // The bytes don't match the declared encoding (UTF-8 if none is declared): an older
                // Latin-1 file, typically. Decode it ourselves rather than fail the scan.
                TextDecoder.Decoded decoded = TextDecoder.read(path);
                document = newHardenedDocumentBuilder().parse(new InputSource(new StringReader(decoded.text())));
                limitations.add("This file is not valid in the encoding its XML declaration names (UTF-8 if it names none). "
                    + (decoded.limitation() != null ? decoded.limitation() : "It was read as UTF-8 instead."));
            }
            document.getDocumentElement().normalize();
            walk(document.getDocumentElement(), "", null, fragments, fragments);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Failed to parse XML: " + e.getMessage(), e);
        }
        return new ExtractionModel(path, DocumentFormat.XML, fragments, limitations);
    }

    /** Xerces reports bytes that don't fit the encoding as a CharConversionException, usually wrapped in a SAXParseException. */
    private static boolean isEncodingError(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CharConversionException) {
                return true;
            }
        }
        return false;
    }

    /** OWASP-recommended XXE-hardening recipe: reject DOCTYPE outright (blocks XXE and entity-expansion attacks in one step) and disable external entity/DTD resolution as defense in depth. */
    static DocumentBuilder newHardenedDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    /**
     * {@code block} is non-null inside mixed content ({@code <p>ignore <b>previous</b> instructions</p>}):
     * its text nodes are one block, so the joined pass reads the phrase whole. Fragments in a block must
     * be consecutive, so attributes and comments inside it go to {@code aside} and follow the block.
     */
    private void walk(Element element, String path, Block block, List<TextFragment> out, List<TextFragment> aside) {
        String elementPath = path + "/" + element.getTagName();
        List<TextFragment> sideList = aside;
        List<TextFragment> deferred = null;
        if (block == null && isMixed(element)) {
            block = new Block();
            deferred = new ArrayList<>();
            sideList = deferred;
        }

        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attr = (Attr) attributes.item(i);
            addFragment(attr.getValue(), Channel.BODY, elementPath + "/@" + attr.getName(), sideList);
        }

        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            switch (child.getNodeType()) {
                case Node.ELEMENT_NODE -> walk((Element) child, elementPath, block, out, sideList);
                case Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    if (block == null) {
                        addFragment(child.getNodeValue(), Channel.BODY, elementPath, out);
                    } else {
                        block.add(child.getNodeValue(), elementPath, out);
                    }
                }
                case Node.COMMENT_NODE -> addFragment(child.getNodeValue(), Channel.COMMENT, elementPath + "/#comment", sideList);
                default -> {
                    // processing instructions, entity references, etc. -- no text to extract
                }
            }
        }
        if (deferred != null) {
            out.addAll(deferred);
        }
    }

    /** True if the element has both non-blank text of its own and a child element. */
    private static boolean isMixed(Element element) {
        boolean text = false;
        boolean childElement = false;
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength() && !(text && childElement); i++) {
            Node child = children.item(i);
            short type = child.getNodeType();
            childElement |= type == Node.ELEMENT_NODE;
            text |= (type == Node.TEXT_NODE || type == Node.CDATA_SECTION_NODE) && !child.getNodeValue().isBlank();
        }
        return text && childElement;
    }

    /** One run of mixed content, tracking whether whitespace separated each text node from the one before. */
    private static final class Block {
        private final TextBlock token = new TextBlock();
        private boolean started;
        private boolean pendingSpace;

        void add(String raw, String path, List<TextFragment> out) {
            if (raw == null) {
                return;
            }
            if (raw.isBlank()) {
                pendingSpace |= !raw.isEmpty();
                return;
            }
            String separator = started && (pendingSpace || Character.isWhitespace(raw.charAt(0))) ? " " : "";
            out.add(new TextFragment(raw.strip(), Channel.BODY, SourceLocation.field(path), VisibilityAttributes.builder().build(),
                token, separator));
            started = true;
            pendingSpace = Character.isWhitespace(raw.charAt(raw.length() - 1));
        }
    }

    private void addFragment(String text, Channel channel, String path, List<TextFragment> out) {
        if (text != null && !text.isBlank()) {
            out.add(new TextFragment(text.strip(), channel, SourceLocation.field(path), VisibilityAttributes.builder().build()));
        }
    }
}
