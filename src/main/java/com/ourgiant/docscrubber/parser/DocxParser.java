package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.poi.ooxml.POIXMLDocumentPart;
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

    /** Documents, macro-enabled documents and templates: one format to POI. */
    static final java.util.Set<String> EXTENSIONS = java.util.Set.of("docx", "docm", "dotx", "dotm");

    @Override
    public boolean supports(Path path) {
        return OoxmlParts.hasExtension(path, EXTENSIONS);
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
            OoxmlParts.properties(doc, fragments);
            String macroNote = OoxmlParts.macros(doc, fragments);
            if (macroNote != null) {
                limitations.add(macroNote);
            }
            embeddedObjectCount = OoxmlParts.embeddedObjects(doc, fragments);
        }

        String embedded = OoxmlParts.embeddedLimitation(embeddedObjectCount, "document");
        if (embedded != null) {
            limitations.add(embedded);
        }
        return new ExtractionModel(path, DocumentFormat.DOCX, fragments, limitations, embeddedObjectCount);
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
}
