package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HeaderFooter;
import org.apache.poi.ss.util.CellAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.apache.poi.xssf.usermodel.XSSFDataValidation;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFHyperlink;
import org.apache.poi.xssf.usermodel.XSSFName;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads Excel workbooks (.xlsx): the text in every cell (rich text run by run), sheet names, text
 * boxes, and the side channels a reader of the grid doesn't see: comments, headers and footers,
 * data-validation prompts, hyperlink targets, defined names, alt text, string literals inside
 * formulas, and document properties. Numbers aren't text and aren't read.
 *
 * <p>Hidden sheets, rows and columns, and the {@code ;;;} number format, go through STRUCT-009:
 * workbooks hide helper columns and lookup sheets routinely. "Very hidden" sheets, which only a
 * macro can show, say so in the reason. Cell colour is compared against the cell's solid fill, or
 * Excel's white grid when there is none.</p>
 *
 * <p>A workbook with more than {@link #MAX_TEXT_CELLS} text cells is refused rather than partly
 * scanned.</p>
 */
public final class XlsxParser implements DocumentParser {

    /** About 1 GB of memory at this size, which fits the default Java heap on an 8 GB machine. */
    static final int MAX_TEXT_CELLS = 200_000;
    private static final String DRAWINGML_NS = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final Pattern STRING_LITERAL = Pattern.compile("\"((?:[^\"]|\"\")*)\"");
    /** Header/footer codes: &L &C &R alignment, &P page, &"font", &12 size and the like. */
    private static final Pattern HEADER_CODES = Pattern.compile("&\"[^\"]*\"|&\\d+|&[A-Za-z&]");
    private static final int MIN_FORMULA_LITERAL = 8;

    private final int maxTextCells;

    public XlsxParser() {
        this(MAX_TEXT_CELLS);
    }

    XlsxParser(int maxTextCells) {
        this.maxTextCells = maxTextCells;
    }

    /** Documents, macro-enabled documents and templates: one format to POI. */
    static final java.util.Set<String> EXTENSIONS = java.util.Set.of("xlsx", "xlsm", "xltx", "xltm");

    @Override
    public boolean supports(Path path) {
        return OoxmlParts.hasExtension(path, EXTENSIONS);
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        List<TextFragment> out = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        int embedded;
        int charts = 0;
        boolean conditional = false;
        try (InputStream in = Files.newInputStream(path); XSSFWorkbook book = new XSSFWorkbook(in)) {
            int textCells = 0;
            for (int i = 0; i < book.getNumberOfSheets(); i++) {
                XSSFSheet sheet = book.getSheetAt(i);
                String name = sheet.getSheetName();
                String sheetHidden = book.isSheetVeryHidden(i) ? "very hidden sheet (only a macro can show it)"
                    : book.isSheetHidden(i) ? "hidden sheet" : null;
                out.add(new TextFragment(name, Channel.BODY, SourceLocation.field("Sheet name"), hiddenOrVisible(sheetHidden)));

                for (var row : sheet) {
                    for (var c : row) {
                        XSSFCell cell = (XSSFCell) c;
                        if (cell(cell, sheetHidden, out)) {
                            if (++textCells > maxTextCells) {
                                throw new IOException("This workbook has more than " + maxTextCells
                                    + " text cells, too many to scan in full, so it was not scanned rather than scanned in part.");
                            }
                        }
                    }
                }
                for (Map.Entry<CellAddress, XSSFComment> e : sheet.getCellComments().entrySet()) {
                    String author = e.getValue().getAuthor();
                    add(out, e.getValue().getString() == null ? null : e.getValue().getString().getString(), Channel.COMMENT,
                        name + "!" + e.getKey() + ", comment" + (author == null || author.isBlank() ? "" : " by " + author));
                }
                headersAndFooters(sheet, name, out);
                for (XSSFDataValidation v : sheet.getDataValidations()) {
                    String where = name + "!" + v.getRegions().getCellRangeAddresses()[0].formatAsString() + ", input prompt";
                    add(out, v.getPromptBoxTitle(), Channel.FORM_FIELD, where);
                    add(out, v.getPromptBoxText(), Channel.FORM_FIELD, where);
                    add(out, v.getErrorBoxTitle(), Channel.FORM_FIELD, where);
                    add(out, v.getErrorBoxText(), Channel.FORM_FIELD, where);
                }
                for (XSSFHyperlink link : sheet.getHyperlinkList()) {
                    add(out, link.getAddress(), Channel.HYPERLINK_TARGET, name + "!" + link.getCellRef());
                }
                XSSFDrawing drawing = sheet.getDrawingPatriarch();
                if (drawing != null) {
                    drawing(drawing, name, sheetHidden, out);
                    charts += drawing.getCharts().size();
                }
                conditional |= sheet.getSheetConditionalFormatting().getNumConditionalFormattings() > 0;
            }
            for (XSSFName defined : book.getAllNames()) {
                String formula = defined.getRefersToFormula();
                for (String literal : literals(formula)) {
                    add(out, literal, Channel.METADATA, "Defined name " + defined.getNameName());
                }
            }
            OoxmlParts.properties(book, out);
            String macroNote = OoxmlParts.macros(book, out);
            if (macroNote != null) {
                limitations.add(macroNote);
            }
            embedded = OoxmlParts.embeddedObjects(book, out);
        }
        if (charts > 0) {
            limitations.add("This workbook has " + charts + " chart(s); their titles and labels were not scanned.");
        }
        if (conditional) {
            limitations.add("This workbook uses conditional formatting, which can change a cell's colours; "
                + "colours were compared as the cells are formatted without it.");
        }
        String note = OoxmlParts.embeddedLimitation(embedded, "workbook");
        if (note != null) {
            limitations.add(note);
        }
        return new ExtractionModel(path, DocumentFormat.XLSX, out, limitations, embedded);
    }

    /** Adds the text a cell shows (and any long string literal in its formula); returns whether it had text. */
    private static boolean cell(XSSFCell cell, String sheetHidden, List<TextFragment> out) {
        String where = cell.getSheet().getSheetName() + "!" + new CellReference(cell).formatAsString(false);
        CellType type = cell.getCellType();
        boolean formula = type == CellType.FORMULA;
        CellType valueType = formula ? cell.getCachedFormulaResultType() : type;
        String shown = null;
        if (valueType == CellType.STRING) {
            XSSFRichTextString rich = cell.getRichStringCellValue();
            shown = rich == null ? null : rich.getString();
            if (shown != null && !shown.isBlank()) {
                String hidden = hiddenReason(cell, sheetHidden);
                runs(cell, rich, where, hidden, out);
            }
        }
        if (formula) {
            String text = cell.getCellFormula();
            for (String literal : literals(text)) {
                if (literal.length() < MIN_FORMULA_LITERAL || literal.equals(shown)) {
                    continue;
                }
                if (literal.matches("(?i)(https?|mailto|ftp|file):.*")) {
                    add(out, literal, Channel.HYPERLINK_TARGET, where + ", formula");
                } else {
                    out.add(new TextFragment(literal, Channel.BODY, SourceLocation.field(where + ", formula"),
                        VisibilityAttributes.builder().styleHiddenReason("text inside a formula, not shown").build()));
                }
            }
        }
        return shown != null && !shown.isBlank();
    }

    private static String hiddenReason(XSSFCell cell, String sheetHidden) {
        if (sheetHidden != null) {
            return sheetHidden;
        }
        XSSFRow row = cell.getRow();
        if (row.getZeroHeight()) {
            return "hidden row";
        }
        if (cell.getSheet().isColumnHidden(cell.getColumnIndex())) {
            return "hidden column";
        }
        XSSFCellStyle style = cell.getCellStyle();
        String format = style == null ? null : style.getDataFormatString();
        if (format != null) {
            String[] sections = format.split(";", -1);
            if (sections.length >= 4 && sections[3].isBlank()) {
                return "number format hides it (;;;)";
            }
        }
        return null;
    }

    /** One fragment per formatting run, in one block, so a single white or tiny run is judged on its own. */
    private static void runs(XSSFCell cell, XSSFRichTextString rich, String where, String hidden, List<TextFragment> out) {
        XSSFCellStyle style = cell.getCellStyle();
        XSSFFont cellFont = style == null ? null : style.getFont();
        Color background = Color.WHITE;
        if (style != null && style.getFillPattern() == FillPatternType.SOLID_FOREGROUND) {
            background = color(style.getFillForegroundColorColor());
        } else if (style != null && style.getFillPattern() != null && style.getFillPattern() != FillPatternType.NO_FILL) {
            background = null; // a pattern mixes two colours
        }
        String text = rich.getString();
        int runs = rich.numFormattingRuns();
        if (runs <= 1) {
            out.add(fragment(text, cellFont, background, where, hidden, null, ""));
            return;
        }
        TextBlock block = new TextBlock();
        int start = rich.getIndexOfFormattingRun(0);
        if (start > 0) {
            out.add(fragment(text.substring(0, start), cellFont, background, where, hidden, block, ""));
        }
        for (int r = 0; r < runs; r++) {
            int from = rich.getIndexOfFormattingRun(r);
            int to = Math.min(text.length(), from + rich.getLengthOfFormattingRun(r));
            if (from >= to) {
                continue;
            }
            XSSFFont font = rich.getFontOfFormattingRun(r);
            out.add(fragment(text.substring(from, to), font == null ? cellFont : font, background, where, hidden, block, ""));
        }
    }

    private static TextFragment fragment(String text, XSSFFont font, Color background, String where, String hidden,
        TextBlock block, String separator) {
        VisibilityAttributes.Builder v = VisibilityAttributes.builder().styleHiddenReason(hidden);
        if (hidden == null && font != null) {
            v.fontSizePt((double) font.getFontHeightInPoints());
            Color fg = font.getXSSFColor() == null ? Color.BLACK : color(font.getXSSFColor());
            if (fg != null && background != null) {
                v.fontColor(fg).backgroundColor(background, false);
            }
        }
        return new TextFragment(text, Channel.BODY, SourceLocation.field(where), v.build(), block, separator);
    }

    /** An Excel colour with its tint applied, or null if it can't be resolved; automatic is black. */
    private static Color color(XSSFColor c) {
        if (c == null) {
            return null;
        }
        if (c.isAuto()) {
            return Color.BLACK;
        }
        byte[] rgb;
        try {
            rgb = c.getRGBWithTint();
            if (rgb == null) {
                rgb = c.getRGB(); // indexed colours (the default font's) have no stored RGB to tint
            }
        } catch (RuntimeException e) {
            return null;
        }
        if (rgb == null || rgb.length < 3) {
            return null;
        }
        int o = rgb.length - 3;
        return new Color(rgb[o] & 0xFF, rgb[o + 1] & 0xFF, rgb[o + 2] & 0xFF);
    }

    private static List<String> literals(String formula) {
        List<String> out = new ArrayList<>();
        if (formula == null) {
            return out;
        }
        Matcher m = STRING_LITERAL.matcher(formula);
        while (m.find()) {
            String s = m.group(1).replace("\"\"", "\"");
            if (!s.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }

    private static void headersAndFooters(XSSFSheet sheet, String name, List<TextFragment> out) {
        List<HeaderFooter> parts = List.of(sheet.getOddHeader(), sheet.getOddFooter(), sheet.getEvenHeader(), sheet.getEvenFooter(),
            sheet.getFirstHeader(), sheet.getFirstFooter());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (HeaderFooter hf : parts) {
            if (hf == null) {
                continue;
            }
            for (String piece : new String[] {hf.getLeft(), hf.getCenter(), hf.getRight()}) {
                if (piece != null) {
                    String text = HEADER_CODES.matcher(piece).replaceAll(" ").strip();
                    if (!text.isBlank() && seen.add(text)) {
                        add(out, text, Channel.HEADER_FOOTER, name + ", header/footer");
                    }
                }
            }
        }
    }

    /** Text boxes, shapes and their alt text, read from the drawing's XML so groups are included. */
    private static void drawing(XSSFDrawing drawing, String name, String sheetHidden, List<TextFragment> out) {
        Node root = drawing.getCTDrawing().getDomNode();
        if (!(root instanceof org.w3c.dom.Document) && !(root instanceof Element)) {
            return;
        }
        Element top = root instanceof org.w3c.dom.Document d ? d.getDocumentElement() : (Element) root;
        if (top == null) {
            return;
        }
        NodeList ps = top.getElementsByTagNameNS(DRAWINGML_NS, "p");
        for (int i = 0; i < ps.getLength(); i++) {
            StringBuilder sb = new StringBuilder();
            NodeList ts = ((Element) ps.item(i)).getElementsByTagNameNS(DRAWINGML_NS, "t");
            for (int j = 0; j < ts.getLength(); j++) {
                sb.append(ts.item(j).getTextContent());
            }
            if (!sb.toString().isBlank()) {
                out.add(new TextFragment(sb.toString().strip(), Channel.BODY, SourceLocation.field(name + ", text box"),
                    hiddenOrVisible(sheetHidden)));
            }
        }
        NodeList nv = top.getElementsByTagNameNS("*", "cNvPr");
        for (int i = 0; i < nv.getLength(); i++) {
            Element e = (Element) nv.item(i);
            add(out, e.getAttribute("descr"), Channel.ALT_TEXT, name + ", alt text");
            add(out, e.getAttribute("title"), Channel.ALT_TEXT, name + ", alt text");
        }
    }

    private static VisibilityAttributes hiddenOrVisible(String reason) {
        return VisibilityAttributes.builder().styleHiddenReason(reason).build();
    }

    private static void add(List<TextFragment> out, String text, Channel channel, String where) {
        if (text != null && !text.isBlank()) {
            out.add(new TextFragment(text.strip(), channel, SourceLocation.field(where), VisibilityAttributes.builder().build()));
        }
    }
}
