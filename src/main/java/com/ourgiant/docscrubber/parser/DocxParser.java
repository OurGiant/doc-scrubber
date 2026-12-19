package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.poi.ooxml.POIXMLDocumentPart;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFEndnote;
import org.apache.poi.xwpf.usermodel.XWPFEndnotes;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFFootnote;
import org.apache.poi.xwpf.usermodel.XWPFFootnotes;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.xmlbeans.XmlObject;
import org.openxmlformats.schemas.officeDocument.x2006.customProperties.CTProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Extracts body text (including tables, text boxes and content controls), headers/footers,
 * comments, footnotes/endnotes, tracked changes, image/object alt-text, hyperlink targets, and core
 * + custom document properties. {@link DocxTextWalker} does the text extraction.
 *
 * <p>Tracked deletions matter for this tool: text an author "deleted" with tracked changes on is
 * still physically present in the file until the change is accepted, which makes it a plausible
 * place to bury an instruction that was never meant to render.</p>
 */
public final class DocxParser implements DocumentParser {

    private static final Logger logger = LoggerFactory.getLogger(DocxParser.class);

    @Override
    public boolean supports(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".docx");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        List<TextFragment> fragments = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        int embeddedObjectCount;
        try (InputStream in = Files.newInputStream(path); XWPFDocument doc = new XWPFDocument(in)) {
            DocxStyles styles = new DocxStyles(doc.getStyles() == null ? null : element(doc.getStyles().getCtStyles()));
            List<DocxTextWalker> walkers = new ArrayList<>();
            walkers.add(walk(doc.getDocument(), Channel.BODY, null, doc.getPackagePart(), styles, fragments));
            int number = 0;
            for (XWPFHeader header : doc.getHeaderList()) {
                walkers.add(walk(header._getHdrFtr(), Channel.HEADER_FOOTER, "Header " + ++number, header.getPackagePart(), styles, fragments));
            }
            number = 0;
            for (XWPFFooter footer : doc.getFooterList()) {
                walkers.add(walk(footer._getHdrFtr(), Channel.HEADER_FOOTER, "Footer " + ++number, footer.getPackagePart(), styles, fragments));
            }
            for (XWPFFootnote footnote : doc.getFootnotes()) {
                walkers.add(walk(footnote.getCTFtnEdn(), Channel.FOOTNOTE, "Footnote " + footnote.getId(), notesPart(doc, XWPFFootnotes.class), styles, fragments));
            }
            for (XWPFEndnote endnote : doc.getEndnotes()) {
                walkers.add(walk(endnote.getCTFtnEdn(), Channel.FOOTNOTE, "Endnote " + endnote.getId(), notesPart(doc, XWPFEndnotes.class), styles, fragments));
            }
            extractComments(doc, styles, fragments, walkers);
            addWalkLimitations(walkers, limitations);
            extractProperties(doc, fragments);
            List<PackagePart> embeddedParts = embeddedParts(doc);
            embeddedObjectCount = embeddedParts.size();
            inspectEmbeddedParts(embeddedParts, fragments);
        }

        if (embeddedObjectCount > 0) {
            limitations.add("This document contains " + embeddedObjectCount + " embedded object(s) (e.g. OLE "
                + "objects, embedded files) that were not scanned for hidden text — see the report's "
                + "embeddedObjectCount field.");
        }
        return new ExtractionModel(path, DocumentFormat.DOCX, fragments, limitations, embeddedObjectCount);
    }

    private List<PackagePart> embeddedParts(XWPFDocument doc) throws IOException {
        try {
            return doc.getAllEmbeddedParts();
        } catch (OpenXML4JException e) {
            throw new IOException("Failed to enumerate embedded objects", e);
        }
    }

    /** Bounded, best-effort structural inspection of each embedded part's raw bytes — see {@link EmbeddedStreamInspector}. A single unreadable embedded part is logged and skipped rather than failing the whole scan. */
    private void inspectEmbeddedParts(List<PackagePart> embeddedParts, List<TextFragment> out) {
        for (PackagePart part : embeddedParts) {
            String name = partDisplayName(part);
            try (InputStream in = part.getInputStream()) {
                EmbeddedStreamInspector.Signals signals = EmbeddedStreamInspector.inspect(in);
                if (!signals.isEmpty()) {
                    out.add(new TextFragment(EmbeddedStreamInspector.describe(name, signals), Channel.EMBEDDED_OBJECT,
                        SourceLocation.field("Embedded object: " + name),
                        VisibilityAttributes.builder()
                            .embeddedExecutableSignature(signals.executableSignature())
                            .embeddedMacroStorageNames(signals.macroStorageNames())
                            .build()));
                }
            } catch (IOException e) {
                logger.warn("Could not read embedded part \"{}\" for structural inspection: {}", name, e.getMessage());
            }
        }
    }

    private String partDisplayName(PackagePart part) {
        String name = part.getPartName().getName();
        int lastSlash = name.lastIndexOf('/');
        return lastSlash >= 0 ? name.substring(lastSlash + 1) : name;
    }

    private static Element element(XmlObject xml) {
        return (Element) xml.getDomNode();
    }

    private static DocxTextWalker walk(XmlObject root, Channel channel, String label, PackagePart part, DocxStyles styles, List<TextFragment> out) {
        DocxTextWalker walker = new DocxTextWalker(styles, part, out);
        walker.walk(element(root), channel, label);
        return walker;
    }

    /** Footnotes and endnotes keep their hyperlink relationships in their own package part, not the main document's. */
    private static PackagePart notesPart(XWPFDocument doc, Class<? extends POIXMLDocumentPart> type) {
        return doc.getRelations().stream().filter(type::isInstance).findFirst().orElse(doc).getPackagePart();
    }

    /** One fragment per comment: the length-based comment rule judges a comment as a whole, not paragraph by paragraph. */
    private void extractComments(XWPFDocument doc, DocxStyles styles, List<TextFragment> out, List<DocxTextWalker> walkers) {
        XWPFComment[] comments = doc.getComments();
        if (comments == null) {
            return;
        }
        for (XWPFComment comment : comments) {
            List<TextFragment> pieces = new ArrayList<>();
            walkers.add(walk(comment.getCtComment(), Channel.COMMENT, "Comment", doc.getDocComments().getPackagePart(), styles, pieces));
            StringBuilder text = new StringBuilder();
            TextBlock previous = null;
            for (TextFragment piece : pieces) {
                if (!text.isEmpty() && (piece.getBlock() == null || piece.getBlock() != previous)) {
                    text.append('\n');
                }
                text.append(piece.getText());
                previous = piece.getBlock();
            }
            if (!text.toString().isBlank()) {
                out.add(new TextFragment(text.toString(), Channel.COMMENT, SourceLocation.field("Comment: " + comment.getAuthor()),
                    VisibilityAttributes.builder().build()));
            }
        }
    }

    private void addWalkLimitations(List<DocxTextWalker> walkers, List<String> limitations) {
        if (walkers.stream().anyMatch(DocxTextWalker::unjudgedLightText)) {
            limitations.add("This document has white or near-white text on a background whose color could not be "
                + "determined (typically a text box over an image), so it was not checked for low contrast.");
        }
        if (walkers.stream().anyMatch(DocxTextWalker::depthExceeded)) {
            limitations.add("Part of this document is nested too deeply to read and was not scanned. Ordinary "
                + "documents are not built this way.");
        }
    }

    private void extractProperties(XWPFDocument doc, List<TextFragment> out) {
        var core = doc.getProperties().getCoreProperties();
        addMetadata("Title", core.getTitle(), out);
        addMetadata("Subject", core.getSubject(), out);
        addMetadata("Creator", core.getCreator(), out);
        addMetadata("Description", core.getDescription(), out);
        addMetadata("Keywords", core.getKeywords(), out);

        var custom = doc.getProperties().getCustomProperties();
        if (custom != null) {
            for (CTProperty prop : custom.getUnderlyingProperties().getPropertyArray()) {
                String value = prop.isSetLpwstr() ? prop.getLpwstr() : (prop.isSetLpstr() ? prop.getLpstr() : null);
                addMetadata("Custom property: " + prop.getName(), value, out);
            }
        }
    }

    private void addMetadata(String fieldName, String value, List<TextFragment> out) {
        if (value != null && !value.isBlank()) {
            out.add(new TextFragment(value, Channel.METADATA, SourceLocation.field(fieldName),
                VisibilityAttributes.builder().build()));
        }
    }
}
