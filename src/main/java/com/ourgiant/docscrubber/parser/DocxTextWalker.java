package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import com.ourgiant.docscrubber.parser.DocxStyles.Appearance;
import com.ourgiant.docscrubber.parser.DocxStyles.Fill;
import com.ourgiant.docscrubber.parser.DocxStyles.Format;
import com.ourgiant.docscrubber.util.ColorUtil;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.ourgiant.docscrubber.parser.DocxXml.W;
import static com.ourgiant.docscrubber.parser.DocxXml.attr;
import static com.ourgiant.docscrubber.parser.DocxXml.child;
import static com.ourgiant.docscrubber.parser.DocxXml.children;
import static com.ourgiant.docscrubber.parser.DocxXml.isW;

/**
 * Extracts text from one part of a docx (body, a header, a footnote, ...) by walking its XML.
 *
 * <p>It descends into every element it doesn't specifically recognise, rather than asking for a
 * list of known containers: a list is only as good as its last update, and whatever it leaves out
 * (tables, text boxes and content controls, historically) is a place to hide a payload from this
 * tool that any downstream text extractor still reads.</p>
 */
final class DocxTextWalker {

    /** Far deeper than real documents nest, shallow enough that a hostile one can't overflow the stack. */
    private static final int MAX_DEPTH = 300;

    private static final String R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final String WP_NS = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing";
    private static final String MC_NS = "http://schemas.openxmlformats.org/markup-compatibility/2006";
    private static final String V_NS = "urn:schemas-microsoft-com:vml";

    private final DocxStyles styles;
    private final PackagePart part;
    private final List<TextFragment> out;
    private boolean depthExceeded;
    private boolean unjudgedLightText;

    /** @param part the package part the XML came from, for resolving hyperlink relationships */
    DocxTextWalker(DocxStyles styles, PackagePart part, List<TextFragment> out) {
        this.styles = styles;
        this.part = part;
        this.out = out;
    }

    /** True if some content was nested too deeply to read. */
    boolean depthExceeded() {
        return depthExceeded;
    }

    /** True if near-white text was found on a background whose color couldn't be determined. */
    boolean unjudgedLightText() {
        return unjudgedLightText;
    }

    /**
     * @param label prefix for locations ("Header"), or null for the main body, whose paragraphs are
     *              identified by number alone
     */
    void walk(Element root, Channel channel, String label) {
        blocks(root, new Scope(channel, label, Fill.WHITE, Format.NONE, new int[3]), 0, out);
    }

    /** What text inherits from the container it's in. {@code counters}: paragraphs, tables, text boxes seen so far. */
    private record Scope(Channel channel, String label, Fill fill, Format table, int[] counters) {

        Scope inside(String childLabel, Fill childFill, Format childTable) {
            return new Scope(channel, label == null ? childLabel : label + ", " + childLabel, childFill, childTable, new int[3]);
        }

        SourceLocation location(int paragraph, int run) {
            return label == null ? SourceLocation.paragraphRun(paragraph, run)
                : SourceLocation.field(label + ", " + SourceLocation.paragraphRun(paragraph, run).describe().toLowerCase(java.util.Locale.ROOT));
        }
    }

    private boolean tooDeep(int depth) {
        depthExceeded |= depth > MAX_DEPTH;
        return depth > MAX_DEPTH;
    }

    // ---------------------------------------------------------------- block level

    private void blocks(Element parent, Scope scope, int depth, List<TextFragment> sink) {
        if (tooDeep(depth)) {
            return;
        }
        for (Element e : children(parent)) {
            if (isW(e, "p")) {
                paragraph(e, scope, depth + 1, sink);
            } else if (isW(e, "tbl")) {
                table(e, scope, depth + 1, sink);
            } else if (isAlternateContent(e)) {
                Set<String> seen = new HashSet<>();
                for (Element alternative : children(e)) {
                    List<TextFragment> found = new ArrayList<>();
                    blocks(alternative, scope, depth + 1, found);
                    addUnseen(found, seen, sink);
                }
            } else {
                blocks(e, scope, depth + 1, sink);
            }
        }
    }

    private void table(Element tbl, Scope scope, int depth, List<TextFragment> sink) {
        int tableNumber = ++scope.counters()[1];
        Element tblPr = child(tbl, "tblPr");
        List<Element> rows = new ArrayList<>();
        collect(tbl, "tr", rows, depth);
        for (int r = 0; r < rows.size(); r++) {
            List<Element> cells = new ArrayList<>();
            collect(rows.get(r), "tc", cells, depth);
            for (int c = 0; c < cells.size(); c++) {
                Format format = styles.cellFormat(tblPr, child(cells.get(c), "tcPr"),
                    new DocxStyles.CellPosition(r, rows.size(), c, cells.size()));
                Fill fill = format.fill() != null ? format.fill() : scope.fill();
                blocks(cells.get(c), scope.inside("Table " + tableNumber + ", row " + (r + 1) + ", cell " + (c + 1), fill, format),
                    depth + 1, sink);
            }
        }
    }

    /** Rows of a table or cells of a row, including any wrapped in a content control, but not those of a nested table. */
    private void collect(Element parent, String name, List<Element> found, int depth) {
        if (tooDeep(depth)) {
            return;
        }
        for (Element e : children(parent)) {
            if (isW(e, name)) {
                found.add(e);
            } else if (!isW(e, "tbl")) {
                collect(e, name, found, depth + 1);
            }
        }
    }

    // ---------------------------------------------------------------- paragraph level

    /** Text with one appearance. Adjacent equal-looking pieces are merged, so chopping text into many runs doesn't evade length thresholds. */
    private record Piece(String text, Channel channel, Appearance appearance, int run) {
    }

    /** What one paragraph's content is sorted into; {@code extras} (nested text boxes, alt text, link targets) follow the paragraph itself. */
    private static final class Content {
        final List<Piece> current = new ArrayList<>();
        final List<Piece> deleted = new ArrayList<>();
        final List<TextFragment> extras = new ArrayList<>();
    }

    private final class Paragraph {
        final Scope scope;
        final int index;
        final String styleId;
        final Fill fill;
        int runCount;

        Paragraph(Element p, Scope scope) {
            this.scope = scope;
            this.index = scope.counters()[0]++;
            Element pPr = child(p, "pPr");
            this.styleId = styles.paragraphStyleId(pPr);
            this.fill = styles.paragraphFill(pPr, styleId);
        }

        Appearance appearance(Element run) {
            return styles.appearance(child(run, "rPr"), styleId, fill, scope.table(), scope.fill());
        }

        SourceLocation location(int run) {
            return scope.location(index, run);
        }
    }

    private enum Revision { NONE, INSERTED, DELETED }

    private void paragraph(Element p, Scope scope, int depth, List<TextFragment> sink) {
        Paragraph paragraph = new Paragraph(p, scope);
        Content content = new Content();
        inline(p, paragraph, Revision.NONE, null, depth, content);
        emit(content.current, paragraph, false, sink);
        emit(content.deleted, paragraph, true, sink);
        sink.addAll(content.extras);
    }

    private void inline(Element parent, Paragraph p, Revision revision, Appearance appearance, int depth, Content content) {
        if (tooDeep(depth)) {
            return;
        }
        for (Element e : children(parent)) {
            if (isAlternateContent(e)) {
                inlineAlternatives(e, p, revision, appearance, depth + 1, content);
                continue;
            }
            if (!W.equals(e.getNamespaceURI())) {
                altText(e, p, content.extras);
                inline(e, p, revision, appearance, depth + 1, content);
                continue;
            }
            switch (e.getLocalName()) {
                case "pPr", "rPr", "sdtPr", "instrText", "delInstrText" -> {
                    // properties and field codes, not document text
                }
                case "p" -> paragraph(e, p.scope, depth + 1, content.extras);
                case "tbl" -> table(e, p.scope, depth + 1, content.extras);
                case "txbxContent" -> blocks(e, p.scope.inside("Text box " + ++p.scope.counters()[2], shapeFill(e), Format.NONE),
                    depth + 1, content.extras);
                case "r" -> {
                    inline(e, p, revision, p.appearance(e), depth + 1, content);
                    p.runCount++;
                }
                case "ins", "moveTo" -> inline(e, p, revision == Revision.DELETED ? revision : Revision.INSERTED, appearance, depth + 1, content);
                case "del", "moveFrom" -> inline(e, p, Revision.DELETED, appearance, depth + 1, content);
                case "hyperlink" -> {
                    hyperlinkTarget(e, p, content.extras);
                    inline(e, p, revision, appearance, depth + 1, content);
                }
                case "t" -> text(DocxXml.text(e), p, revision, appearance, content);
                case "delText" -> text(DocxXml.text(e), p, Revision.DELETED, appearance, content);
                case "tab" -> text("\t", p, revision, appearance, content);
                case "br", "cr" -> text("\n", p, revision, appearance, content);
                case "noBreakHyphen" -> text("-", p, revision, appearance, content);
                default -> inline(e, p, revision, appearance, depth + 1, content);
            }
        }
    }

    private void text(String text, Paragraph p, Revision revision, Appearance appearance, Content content) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Appearance look = appearance != null ? appearance : p.appearance(null);
        if (revision == Revision.DELETED) {
            content.deleted.add(new Piece(text, Channel.TRACKED_CHANGE, look, p.runCount));
            return;
        }
        if (look.background() == null && isLight(look.fontColor()) && !text.isBlank()) {
            unjudgedLightText = true;
        }
        Channel channel = revision == Revision.INSERTED ? Channel.TRACKED_CHANGE : p.scope.channel();
        content.current.add(new Piece(text, channel, look, p.runCount));
    }

    private static boolean isLight(Color c) {
        return Math.min(c.getRed(), Math.min(c.getGreen(), c.getBlue())) >= 0xE0;
    }

    private void emit(List<Piece> pieces, Paragraph paragraph, boolean deleted, List<TextFragment> sink) {
        TextBlock block = new TextBlock();
        int i = 0;
        while (i < pieces.size()) {
            Piece first = pieces.get(i);
            StringBuilder text = new StringBuilder();
            while (i < pieces.size() && pieces.get(i).channel() == first.channel()
                && (deleted || pieces.get(i).appearance().equals(first.appearance()))) {
                text.append(pieces.get(i++).text());
            }
            sink.add(new TextFragment(text.toString(), first.channel(), paragraph.location(first.run()),
                visibility(first.appearance(), deleted), block, ""));
        }
    }

    /** Deleted text isn't shown in the accepted document whatever its formatting, so it counts as hidden. */
    private static VisibilityAttributes visibility(Appearance appearance, boolean deleted) {
        if (deleted) {
            return VisibilityAttributes.builder().hidden(true).build();
        }
        return VisibilityAttributes.builder()
            .fontColor(appearance.fontColor())
            .backgroundColor(appearance.background(), false)
            .fontSizePt(appearance.sizePt())
            .hidden(appearance.hidden())
            .build();
    }

    // ---------------------------------------------------------------- alternate content

    private static boolean isAlternateContent(Element e) {
        return MC_NS.equals(e.getNamespaceURI()) && "AlternateContent".equals(e.getLocalName());
    }

    /**
     * Word stores a text box twice: a modern version and a legacy fallback for older readers. Both
     * are read, since a payload could sit in either, but a repeat of the same text is dropped.
     */
    private void inlineAlternatives(Element e, Paragraph p, Revision revision, Appearance appearance, int depth, Content content) {
        Set<String> seen = new HashSet<>();
        for (Element alternative : children(e)) {
            Content found = new Content();
            inline(alternative, p, revision, appearance, depth, found);
            if (seen.add("current:" + joined(found.current))) {
                content.current.addAll(found.current);
            }
            if (seen.add("deleted:" + joined(found.deleted))) {
                content.deleted.addAll(found.deleted);
            }
            addUnseen(found.extras, seen, content.extras);
        }
    }

    private static String joined(List<Piece> pieces) {
        StringBuilder sb = new StringBuilder();
        pieces.forEach(piece -> sb.append(piece.text()));
        return sb.toString();
    }

    private static void addUnseen(List<TextFragment> found, Set<String> seen, List<TextFragment> sink) {
        Set<String> foundHere = new HashSet<>();
        int start = 0;
        while (start < found.size()) {
            TextFragment first = found.get(start);
            StringBuilder key = new StringBuilder(first.getChannel().name()).append(':').append(first.getText());
            int end = start + 1;
            while (end < found.size() && first.getBlock() != null && found.get(end).getBlock() == first.getBlock()) {
                key.append(found.get(end++).getText());
            }
            if (!seen.contains(key.toString())) {
                sink.addAll(found.subList(start, end));
                foundHere.add(key.toString());
            }
            start = end;
        }
        seen.addAll(foundHere);
    }

    // ---------------------------------------------------------------- non-run content

    private void hyperlinkTarget(Element hyperlink, Paragraph p, List<TextFragment> sink) {
        String id = hyperlink.getAttributeNS(R_NS, "id");
        PackageRelationship relationship = id.isEmpty() ? null : part.getRelationship(id);
        if (relationship != null) {
            addPlain(relationship.getTargetURI().toString(), Channel.HYPERLINK_TARGET, p, sink);
        }
    }

    private void altText(Element e, Paragraph p, List<TextFragment> sink) {
        if (WP_NS.equals(e.getNamespaceURI()) && "docPr".equals(e.getLocalName())) {
            addPlain((e.getAttribute("descr") + " " + e.getAttribute("title")).strip(), Channel.ALT_TEXT, p, sink);
        } else if (V_NS.equals(e.getNamespaceURI())) {
            addPlain((e.getAttribute("alt") + " " + e.getAttribute("title")).strip(), Channel.ALT_TEXT, p, sink);
        }
    }

    private void addPlain(String text, Channel channel, Paragraph p, List<TextFragment> sink) {
        if (!text.isBlank()) {
            sink.add(new TextFragment(text, channel, p.location(p.runCount), VisibilityAttributes.builder().build()));
        }
    }

    /**
     * Background of the shape holding a text box. White text on a dark or see-through shape is
     * ordinary design (cover pages especially), so anything not plainly stated is unknown rather
     * than assumed white.
     */
    private static Fill shapeFill(Element txbxContent) {
        for (Node n = txbxContent.getParentNode(); n instanceof Element shape; n = n.getParentNode()) {
            if (V_NS.equals(shape.getNamespaceURI()) && !"textbox".equals(shape.getLocalName())) {
                return vmlFill(shape);
            }
            if ("wsp".equals(shape.getLocalName())) {
                return drawingFill(shape);
            }
            if (W.equals(shape.getNamespaceURI())) {
                break;
            }
        }
        return Fill.UNKNOWN;
    }

    private static Fill vmlFill(Element shape) {
        String filled = shape.getAttribute("filled");
        if (filled.startsWith("f") || "0".equals(filled) || children(shape).stream().anyMatch(c -> "fill".equals(c.getLocalName()))) {
            return Fill.UNKNOWN;
        }
        // e.g. "#4472c4 [3204]"; the bracketed part is a theme index
        String color = shape.getAttribute("fillcolor").split(" ")[0];
        return switch (color) {
            case "", "white", "window" -> Fill.WHITE;
            case "black" -> new Fill(Color.BLACK);
            default -> new Fill(ColorUtil.parseHex(color, null));
        };
    }

    private static Fill drawingFill(Element wsp) {
        for (Element spPr : children(wsp)) {
            if (!"spPr".equals(spPr.getLocalName())) {
                continue;
            }
            for (Element fill : children(spPr)) {
                if (!A_NS.equals(fill.getNamespaceURI()) || !"solidFill".equals(fill.getLocalName())) {
                    continue;
                }
                for (Element color : children(fill)) {
                    if (!children(color).isEmpty()) {
                        return Fill.UNKNOWN; // tinted, shaded or transparent
                    }
                    return switch (color.getAttribute("val")) {
                        case "bg1", "lt1" -> Fill.WHITE;
                        case "tx1", "dk1" -> new Fill(Color.BLACK);
                        default -> new Fill(ColorUtil.parseHex(color.getAttribute("val"), null));
                    };
                }
            }
        }
        return Fill.UNKNOWN;
    }
}
