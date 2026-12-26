package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.sl.draw.DrawPaint;
import org.apache.poi.sl.usermodel.PaintStyle;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFComment;
import org.apache.poi.xslf.usermodel.XSLFGraphicFrame;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFHyperlink;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSheet;
import org.apache.poi.xslf.usermodel.XSLFSimpleShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads PowerPoint decks (.pptx): text on every slide, including tables, groups and SmartArt, plus
 * the side channels a viewer doesn't see on the slide but a tool extracting the deck does: speaker
 * notes, comments (classic and modern), alt text, link targets, document properties, and text placed
 * on the slide master or layouts.
 *
 * <p>Hidden slides and hidden shapes go through STRUCT-009: decks keep backup slides routinely.
 * Text placed entirely off the slide counts as off-page (STRUCT-005), as in a PDF.</p>
 *
 * <p>A text's background is the topmost thing drawn under it: its own fill, then the shapes and
 * pictures below it on the slide, layout and master, then the slide background. A picture or a
 * gradient leaves the background unknown, and then colours aren't compared — white text over a
 * photo is the most ordinary slide there is.</p>
 */
public final class PptxParser implements DocumentParser {

    private static final String DIAGRAM_DATA_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/diagramData";
    private static final String MODERN_COMMENTS_TYPE = "application/vnd.ms-powerpoint.comments+xml";
    private static final String DRAWINGML_NS = "http://schemas.openxmlformats.org/drawingml/2006/main";

    /** Documents, macro-enabled documents and templates: one format to POI. */
    static final java.util.Set<String> EXTENSIONS = java.util.Set.of("pptx", "pptm", "potx", "potm");

    @Override
    public boolean supports(Path path) {
        return OoxmlParts.hasExtension(path, EXTENSIONS);
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        List<TextFragment> fragments = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        int embedded;
        try (InputStream in = Files.newInputStream(path); XMLSlideShow deck = new XMLSlideShow(in)) {
            Rectangle2D page = new Rectangle2D.Double(0, 0, deck.getPageSize().getWidth(), deck.getPageSize().getHeight());
            Walk walk = new Walk(page, fragments);
            int number = 0;
            for (XSLFSlide slide : deck.getSlides()) {
                number++;
                String where = "Slide " + number;
                String hidden = slide.isHidden() ? "hidden slide" : null;
                List<Layer> below = background(slide);
                if (slide.getSlideLayout() != null) {
                    if (slide.getSlideMaster() != null) {
                        layers(slide.getSlideMaster(), below);
                    }
                    layers(slide.getSlideLayout(), below);
                }
                walk.shapes(slide.getShapes(), where, hidden, below);
                diagrams(slide, where, hidden, walk);
                notes(slide.getNotes(), where, fragments);
                for (XSLFComment comment : slide.getComments()) {
                    add(fragments, comment.getText(), Channel.COMMENT, where + ", comment by " + comment.getAuthor());
                }
            }
            masterText(deck, walk);
            modernComments(deck, fragments, limitations);
            OoxmlParts.properties(deck, fragments);
            String macroNote = OoxmlParts.macros(deck, fragments);
            if (macroNote != null) {
                limitations.add(macroNote);
            }
            embedded = OoxmlParts.embeddedObjects(deck, fragments);
            if (walk.charts > 0) {
                limitations.add("This deck has " + walk.charts + " chart(s); their titles and labels were not scanned.");
            }
            if (walk.unjudgedLightText) {
                limitations.add("This deck has white or near-white text over a picture or gradient, so it was not checked for low contrast.");
            }
        }
        String note = OoxmlParts.embeddedLimitation(embedded, "deck");
        if (note != null) {
            limitations.add(note);
        }
        return new ExtractionModel(path, DocumentFormat.PPTX, fragments, limitations, embedded);
    }

    /** Non-placeholder shapes on a master or layout: drawn under every slide that uses it. */
    private static void layers(XSLFSheet sheet, List<Layer> below) {
        for (XSLFShape shape : sheet.getShapes()) {
            if (shape instanceof XSLFSimpleShape simple && simple.getPlaceholder() == null) {
                below.add(Layer.of(shape));
            } else if (shape instanceof XSLFPictureShape || shape instanceof XSLFGroupShape) {
                below.add(Layer.of(shape));
            }
        }
    }

    /** Text placed on masters and layouts (not their placeholder prompts) shows on every slide that uses them. */
    private static void masterText(XMLSlideShow deck, Walk walk) {
        for (var master : deck.getSlideMasters()) {
            walk.shapes(nonPlaceholders(master), "Slide master", null, background(master));
            for (var layout : master.getSlideLayouts()) {
                // A layout draws over its master's shapes, on its own background or the master's.
                List<Layer> below = background(layout);
                layers(master, below);
                walk.shapes(nonPlaceholders(layout), "Layout \"" + layout.getName() + "\"", null, below);
            }
        }
    }

    private static List<Layer> background(XSLFSheet sheet) {
        List<Layer> below = new ArrayList<>();
        var bg = sheet.getBackground();
        below.add(Layer.of(bg == null || bg.getFillStyle() == null ? null : bg.getFillStyle().getPaint(), null));
        return below;
    }

    private static List<XSLFShape> nonPlaceholders(XSLFSheet sheet) {
        return sheet.getShapes().stream().filter(s -> !(s instanceof XSLFSimpleShape simple) || simple.getPlaceholder() == null).toList();
    }

    private static void notes(XSLFNotes notes, String where, List<TextFragment> out) {
        if (notes == null) {
            return;
        }
        for (XSLFShape shape : notes.getShapes()) {
            if (shape instanceof XSLFTextShape text && text.getPlaceholder() != null
                && text.getPlaceholder() != org.apache.poi.sl.usermodel.Placeholder.SLIDE_NUMBER) {
                add(out, text.getText(), Channel.SPEAKER_NOTES, where + ", speaker notes");
            }
        }
    }

    /** SmartArt keeps its text in a separate data part, related to the slide. */
    private static void diagrams(XSLFSlide slide, String where, String hidden, Walk walk) {
        try {
            for (PackageRelationship rel : slide.getPackagePart().getRelationshipsByType(DIAGRAM_DATA_REL)) {
                PackagePart part = slide.getPackagePart().getRelatedPart(rel);
                for (String text : paragraphs(part)) {
                    walk.out.add(new TextFragment(text, Channel.BODY, SourceLocation.field(where + ", SmartArt"),
                        VisibilityAttributes.builder().styleHiddenReason(hidden).build()));
                }
            }
        } catch (InvalidFormatException | IOException e) {
            walk.out.add(new TextFragment("SmartArt on " + where + " could not be read", Channel.METADATA,
                SourceLocation.field(where), VisibilityAttributes.builder().build()));
        }
    }

    /** Modern (threaded) comments live in their own parts, which POI's classic comment API doesn't read. */
    private static void modernComments(XMLSlideShow deck, List<TextFragment> out, List<String> limitations) {
        try {
            for (PackagePart part : deck.getPackage().getPartsByContentType(MODERN_COMMENTS_TYPE)) {
                for (String text : paragraphs(part)) {
                    add(out, text, Channel.COMMENT, "Comment (" + part.getPartName().getName().replaceAll(".*/", "") + ")");
                }
            }
        } catch (IOException e) {
            limitations.add("This deck's modern comments could not be read, so they were not scanned.");
        }
    }

    /** The text of each DrawingML paragraph ({@code a:p}) in a part, through the hardened XML parser. */
    private static List<String> paragraphs(PackagePart part) throws IOException {
        List<String> out = new ArrayList<>();
        try (InputStream in = part.getInputStream()) {
            Document doc = XmlParser.newHardenedDocumentBuilder().parse(in);
            NodeList ps = doc.getElementsByTagNameNS(DRAWINGML_NS, "p");
            for (int i = 0; i < ps.getLength(); i++) {
                StringBuilder sb = new StringBuilder();
                NodeList ts = ((Element) ps.item(i)).getElementsByTagNameNS(DRAWINGML_NS, "t");
                for (int j = 0; j < ts.getLength(); j++) {
                    sb.append(ts.item(j).getTextContent());
                }
                if (!sb.toString().isBlank()) {
                    out.add(sb.toString());
                }
            }
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
            throw new IOException(e);
        }
        return out;
    }

    private static void add(List<TextFragment> out, String text, Channel channel, String where) {
        if (text != null && !text.isBlank()) {
            out.add(new TextFragment(text.strip(), channel, SourceLocation.field(where), VisibilityAttributes.builder().build()));
        }
    }

    /** Something drawn under a text: a solid colour, or unknown (a picture or gradient). Null colour and not opaque means see-through. */
    private record Layer(Rectangle2D anchor, Color color, boolean opaque) {

        static Layer of(XSLFShape shape) {
            if (shape instanceof XSLFPictureShape || shape instanceof XSLFGroupShape) {
                return new Layer(PptxParser.anchor(shape), null, true);
            }
            PaintStyle paint = shape instanceof XSLFSimpleShape simple && simple.getFillStyle() != null ? simple.getFillStyle().getPaint() : null;
            return of(paint, PptxParser.anchor(shape));
        }

        static Layer of(PaintStyle paint, Rectangle2D anchor) {
            if (paint == null) {
                return new Layer(anchor, null, false);
            }
            if (paint instanceof PaintStyle.SolidPaint solid) {
                Color c = DrawPaint.applyColorTransform(solid.getSolidColor());
                return c == null || c.getAlpha() < 255 ? new Layer(anchor, null, c != null && c.getAlpha() > 0) : new Layer(anchor, c, true);
            }
            return new Layer(anchor, null, true);
        }

        /** Whether this lies under {@code area}; a null anchor (the slide background) lies under everything. */
        boolean covers(Rectangle2D area) {
            return anchor == null || area == null || anchor.intersects(area);
        }
    }

    private static Rectangle2D anchor(XSLFShape shape) {
        try {
            return shape instanceof XSLFSimpleShape s ? s.getAnchor()
                : shape instanceof XSLFGroupShape g ? g.getAnchor()
                : shape instanceof XSLFGraphicFrame f ? f.getAnchor() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** One pass over a slide's shapes, in drawing order, keeping what lies under each. */
    private static final class Walk {
        final Rectangle2D page;
        final List<TextFragment> out;
        int charts;
        boolean unjudgedLightText;

        Walk(Rectangle2D page, List<TextFragment> out) {
            this.page = page;
            this.out = out;
        }

        void shapes(List<XSLFShape> shapes, String where, String hidden, List<Layer> below) {
            for (XSLFShape shape : shapes) {
                String hiddenHere = hidden != null ? hidden : isHiddenShape(shape) ? "hidden shape" : null;
                altText(shape, where);
                if (shape instanceof XSLFGroupShape group) {
                    shapes(group.getShapes(), where, hiddenHere, below);
                    continue;
                }
                if (shape instanceof XSLFTable table) {
                    table(table, where, hiddenHere, below);
                    below.add(Layer.of(shape));
                    continue;
                }
                if (shape instanceof XSLFGraphicFrame frame && frame.hasChart()) {
                    charts++;
                }
                if (shape instanceof XSLFTextShape text) {
                    text(text, anchor(shape), where, hiddenHere, below);
                }
                below.add(Layer.of(shape));
            }
        }

        private void table(XSLFTable table, String where, String hidden, List<Layer> below) {
            Rectangle2D area = table.getAnchor();
            for (XSLFTableRow row : table.getRows()) {
                for (XSLFTableCell cell : row.getCells()) {
                    List<Layer> under = new ArrayList<>(below);
                    Color fill = cell.getFillColor();
                    if (fill != null) {
                        under.add(new Layer(null, fill, true));
                    }
                    text(cell, area, where + ", table", hidden, under);
                }
            }
        }

        private void text(XSLFTextShape shape, Rectangle2D area, String where, String hidden, List<Layer> below) {
            Layer own = Layer.of(shape);
            Boolean onPage = area == null || area.isEmpty() ? null : area.intersects(page);
            Color background = null;
            boolean known = false;
            List<Layer> stack = new ArrayList<>(below);
            stack.add(new Layer(null, own.color, own.opaque));
            for (int i = stack.size() - 1; i >= 0; i--) {
                Layer layer = stack.get(i);
                if (layer.opaque && layer.covers(area)) {
                    background = layer.color;
                    known = layer.color != null;
                    break;
                }
            }
            if (!known && stack.stream().noneMatch(l -> l.opaque && l.covers(area))) {
                background = Color.WHITE; // nothing drawn at all: PowerPoint's default slide is white
                known = true;
            }
            for (XSLFTextParagraph paragraph : shape.getTextParagraphs()) {
                TextBlock block = new TextBlock();
                boolean first = true;
                boolean afterBreak = false;
                for (XSLFTextRun run : paragraph.getTextRuns()) {
                    String raw = run.getRawText();
                    if (raw == null || raw.isEmpty()) {
                        continue;
                    }
                    if (raw.equals("\n") || raw.equals("\u000B")) {
                        afterBreak = true;
                        continue;
                    }
                    VisibilityAttributes.Builder v = VisibilityAttributes.builder().onPage(onPage);
                    String reason = hidden;
                    Color color = color(run.getFontColor());
                    if (reason == null && color != null && color.getAlpha() == 0) {
                        reason = "transparent text";
                    }
                    v.styleHiddenReason(reason);
                    if (reason == null) {
                        v.fontSizePt(run.getFontSize());
                        if (color != null && known) {
                            v.fontColor(new Color(color.getRGB() & 0xFFFFFF)).backgroundColor(background, false);
                        } else if (color != null && isLight(color)) {
                            unjudgedLightText = true;
                        }
                    }
                    out.add(new TextFragment(raw, Channel.BODY, SourceLocation.field(where), v.build(), block, !first && afterBreak ? " " : ""));
                    first = false;
                    afterBreak = false;
                    XSLFHyperlink link = run.getHyperlink();
                    if (link != null && link.getAddress() != null && !link.getAddress().isBlank()) {
                        out.add(new TextFragment(link.getAddress(), Channel.HYPERLINK_TARGET, SourceLocation.field(where),
                            VisibilityAttributes.builder().build()));
                    }
                }
            }
        }

        private void altText(XSLFShape shape, String where) {
            Element nvPr = cNvPr(shape);
            if (nvPr != null) {
                add(out, nvPr.getAttribute("descr"), Channel.ALT_TEXT, where + ", alt text");
                add(out, nvPr.getAttribute("title"), Channel.ALT_TEXT, where + ", alt text");
            }
        }

        private static boolean isHiddenShape(XSLFShape shape) {
            Element nvPr = cNvPr(shape);
            return nvPr != null && ("1".equals(nvPr.getAttribute("hidden")) || "true".equals(nvPr.getAttribute("hidden")));
        }

        /** The shape's own {@code cNvPr} (name, alt text, hidden flag): the first one under it, which is its own, not a child's. */
        private static Element cNvPr(XSLFShape shape) {
            Node node = shape.getXmlObject().getDomNode();
            return node instanceof Element e ? firstByLocalName(e, "cNvPr", 3) : null;
        }

        private static Element firstByLocalName(Element e, String name, int depth) {
            if (depth < 0) {
                return null;
            }
            for (Node child = e.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element ce) {
                    if (name.equals(ce.getLocalName())) {
                        return ce;
                    }
                    if (ce.getLocalName() != null && ce.getLocalName().startsWith("nv")) {
                        Element found = firstByLocalName(ce, name, depth - 1);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
            return null;
        }

        private static Color color(PaintStyle paint) {
            if (paint instanceof PaintStyle.SolidPaint solid) {
                try {
                    return DrawPaint.applyColorTransform(solid.getSolidColor());
                } catch (RuntimeException e) {
                    return null;
                }
            }
            return null;
        }

        private static boolean isLight(Color c) {
            return c.getRed() > 230 && c.getGreen() > 230 && c.getBlue() > 230;
        }
    }
}
