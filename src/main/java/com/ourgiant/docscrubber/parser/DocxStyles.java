package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.util.ColorUtil;
import org.w3c.dom.Element;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.ourgiant.docscrubber.parser.DocxXml.attr;
import static com.ourgiant.docscrubber.parser.DocxXml.child;
import static com.ourgiant.docscrubber.parser.DocxXml.children;
import static com.ourgiant.docscrubber.parser.DocxXml.isW;
import static com.ourgiant.docscrubber.parser.DocxXml.onOff;

/**
 * Resolves the few formatting properties that decide whether text is visible (hidden flag, font
 * color, size, background) through docx's style hierarchy. Reading only a run's own properties
 * misses text hidden by its style, and would mistake an ordinary white-on-dark table header for
 * hidden text.
 */
final class DocxStyles {

    /** A background. {@code color} is null when there is one but its color can't be determined. */
    record Fill(Color color) {
        static final Fill WHITE = new Fill(Color.WHITE);
        static final Fill UNKNOWN = new Fill(null);
    }

    /** Null members mean "not specified here". */
    record Format(Boolean vanish, String color, Double sizePt, Fill fill) {
        static final Format NONE = new Format(null, null, null, null);

        /** This format's values where specified, otherwise {@code lower}'s. */
        Format over(Format lower) {
            return new Format(vanish != null ? vanish : lower.vanish, color != null ? color : lower.color,
                sizePt != null ? sizePt : lower.sizePt, fill != null ? fill : lower.fill);
        }
    }

    /** Fully resolved appearance of a run. {@code background} is null when unknown. */
    record Appearance(boolean hidden, Color fontColor, Color background, Double sizePt) {
    }

    private static final Map<String, Color> HIGHLIGHTS = Map.ofEntries(
        Map.entry("black", Color.BLACK), Map.entry("white", Color.WHITE),
        Map.entry("blue", new Color(0, 0, 255)), Map.entry("cyan", new Color(0, 255, 255)),
        Map.entry("green", new Color(0, 255, 0)), Map.entry("magenta", new Color(255, 0, 255)),
        Map.entry("red", new Color(255, 0, 0)), Map.entry("yellow", new Color(255, 255, 0)),
        Map.entry("darkBlue", new Color(0, 0, 139)), Map.entry("darkCyan", new Color(0, 139, 139)),
        Map.entry("darkGreen", new Color(0, 100, 0)), Map.entry("darkMagenta", new Color(128, 0, 128)),
        Map.entry("darkRed", new Color(139, 0, 0)), Map.entry("darkYellow", new Color(128, 128, 0)),
        Map.entry("darkGray", new Color(169, 169, 169)), Map.entry("lightGray", new Color(211, 211, 211)));

    private final Map<String, Element> stylesById = new HashMap<>();
    private final Map<String, Format> runFormats = new HashMap<>();
    private String defaultParagraphStyle;
    private Format documentDefaults = Format.NONE;

    /** @param stylesRoot the {@code w:styles} element, or null for a document without one */
    DocxStyles(Element stylesRoot) {
        if (stylesRoot == null) {
            return;
        }
        documentDefaults = format(child(child(child(stylesRoot, "docDefaults"), "rPrDefault"), "rPr"));
        for (Element style : children(stylesRoot)) {
            String id = attr(style, "styleId");
            if (!isW(style, "style") || id == null) {
                continue;
            }
            stylesById.put(id, style);
            String isDefault = attr(style, "default");
            if ("paragraph".equals(attr(style, "type")) && ("1".equals(isDefault) || "true".equals(isDefault) || "on".equals(isDefault))) {
                defaultParagraphStyle = id;
            }
        }
    }

    String paragraphStyleId(Element pPr) {
        String id = attr(child(pPr, "pStyle"), "val");
        return id != null ? id : defaultParagraphStyle;
    }

    /** A paragraph's own background: direct shading, else its style's. Null if neither sets one. */
    Fill paragraphFill(Element pPr, String styleId) {
        Fill fill = shading(child(pPr, "shd"), null);
        for (Element style : chain(styleId)) {
            if (fill != null) {
                break;
            }
            fill = shading(child(child(style, "pPr"), "shd"), null);
        }
        return fill;
    }

    Appearance appearance(Element rPr, String paragraphStyleId, Fill paragraphFill, Format table, Fill surrounding) {
        Format direct = format(rPr);
        Format character = runFormat(attr(child(rPr, "rStyle"), "val"));
        Format paragraph = runFormat(paragraphStyleId);
        Format merged = direct.over(character).over(paragraph);

        Fill fill = merged.fill() != null ? merged.fill() : paragraphFill != null ? paragraphFill : surrounding;
        merged = merged.over(table).over(documentDefaults);

        // w:vanish is a toggle property: set at two style levels it cancels out. Direct formatting is absolute.
        boolean hidden = direct.vanish() != null ? direct.vanish()
            : isTrue(documentDefaults.vanish()) || (isTrue(character.vanish()) ^ isTrue(paragraph.vanish()) ^ isTrue(table.vanish()));

        return new Appearance(hidden, fontColor(merged.color(), fill.color()), fill.color(), merged.sizePt());
    }

    /** "auto" (or nothing at all) means Word picks black or white, whichever is readable on the background. */
    private static Color fontColor(String color, Color background) {
        boolean dark = background != null
            && (background.getRed() * 299 + background.getGreen() * 587 + background.getBlue() * 114) / 1000 < 60;
        return ColorUtil.parseHex(color, dark ? Color.WHITE : Color.BLACK);
    }

    private static boolean isTrue(Boolean b) {
        return Boolean.TRUE.equals(b);
    }

    private Format runFormat(String styleId) {
        if (styleId == null) {
            return Format.NONE;
        }
        Format cached = runFormats.get(styleId);
        if (cached == null) {
            cached = Format.NONE;
            for (Element style : chain(styleId)) {
                cached = cached.over(format(child(style, "rPr")));
            }
            runFormats.put(styleId, cached);
        }
        return cached;
    }

    /** The style followed by everything it is based on. Safe against a cyclic {@code basedOn}. */
    private List<Element> chain(String styleId) {
        List<Element> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String id = styleId;
        while (id != null && seen.add(id)) {
            Element style = stylesById.get(id);
            if (style == null) {
                break;
            }
            chain.add(style);
            id = attr(child(style, "basedOn"), "val");
        }
        return chain;
    }

    private static Format format(Element rPr) {
        if (rPr == null) {
            return Format.NONE;
        }
        Double size = null;
        String halfPoints = attr(child(rPr, "sz"), "val");
        if (halfPoints != null) {
            try {
                size = Double.parseDouble(halfPoints) / 2;
            } catch (NumberFormatException e) {
                // Not a plain half-point number; leave the size unknown rather than guess.
            }
        }
        Color highlight = HIGHLIGHTS.get(String.valueOf(attr(child(rPr, "highlight"), "val")));
        Fill fill = highlight != null ? new Fill(highlight) : shading(child(rPr, "shd"), null);
        return new Format(onOff(child(rPr, "vanish")), attr(child(rPr, "color"), "val"), size, fill);
    }

    /** @param whenAuto what an explicit "no color" means here: null to show whatever is behind, or a fill that overrides it */
    static Fill shading(Element shd, Fill whenAuto) {
        if (shd == null) {
            return null;
        }
        if ("solid".equals(attr(shd, "val"))) {
            return new Fill(ColorUtil.parseHex(attr(shd, "color"), Color.BLACK));
        }
        Color fill = ColorUtil.parseHex(attr(shd, "fill"), null);
        if (fill != null) {
            return new Fill(fill);
        }
        return attr(shd, "themeFill") != null ? Fill.UNKNOWN : whenAuto;
    }

    /** Where a cell sits in its table, for style conditions such as "header row" and banding. */
    record CellPosition(int row, int rowCount, int column, int columnCount) {
    }

    /**
     * What a cell inherits from its table: text formatting plus, as {@code fill}, its background
     * (null if nothing in the table sets one).
     */
    Format cellFormat(Element tblPr, Element tcPr, CellPosition position) {
        List<Element> chain = chain(attr(child(tblPr, "tblStyle"), "val"));
        Format styled = Format.NONE;
        List<String> conditions = conditions(child(tblPr, "tblLook"), position);
        for (String condition : conditions) {
            for (Element style : chain) {
                for (Element conditional : children(style)) {
                    if (isW(conditional, "tblStylePr") && condition.equals(attr(conditional, "type"))) {
                        styled = styled.over(tableStyleFormat(conditional));
                    }
                }
            }
        }
        Fill tableFill = shading(child(tblPr, "shd"), null);
        styled = styled.over(new Format(null, null, null, tableFill));
        for (Element style : chain) {
            styled = styled.over(tableStyleFormat(style));
        }
        return new Format(null, null, null, shading(child(tcPr, "shd"), Fill.WHITE)).over(styled);
    }

    private static Format tableStyleFormat(Element styleOrCondition) {
        Format text = format(child(styleOrCondition, "rPr"));
        Fill fill = shading(child(child(styleOrCondition, "tcPr"), "shd"), null);
        if (fill == null) {
            fill = shading(child(child(styleOrCondition, "tblPr"), "shd"), null);
        }
        return new Format(text.vanish(), text.color(), text.sizePt(), fill);
    }

    /** Conditions that apply to the cell, strongest first. */
    private static List<String> conditions(Element look, CellPosition p) {
        boolean firstRow = looks(look, "firstRow", 0x20);
        boolean firstColumn = looks(look, "firstColumn", 0x80);
        List<String> result = new ArrayList<>();
        if (look == null) {
            return result;
        }
        if (firstRow && p.row() == 0) {
            result.add("firstRow");
        }
        if (looks(look, "lastRow", 0x40) && p.row() == p.rowCount() - 1) {
            result.add("lastRow");
        }
        if (firstColumn && p.column() == 0) {
            result.add("firstCol");
        }
        if (looks(look, "lastColumn", 0x100) && p.column() == p.columnCount() - 1) {
            result.add("lastCol");
        }
        if (!looks(look, "noHBand", 0x200)) {
            result.add((p.row() - (firstRow ? 1 : 0)) % 2 == 0 ? "band1Horz" : "band2Horz");
        }
        if (!looks(look, "noVBand", 0x400)) {
            result.add((p.column() - (firstColumn ? 1 : 0)) % 2 == 0 ? "band1Vert" : "band2Vert");
        }
        return result;
    }

    private static boolean looks(Element look, String name, int bit) {
        String explicit = attr(look, name);
        if (explicit != null) {
            return "1".equals(explicit) || "true".equals(explicit) || "on".equals(explicit);
        }
        String mask = attr(look, "val");
        try {
            return mask != null && (Integer.parseInt(mask, 16) & bit) != 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
