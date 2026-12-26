package com.ourgiant.docscrubber.parser;

import java.awt.Color;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The few CSS values the HTML parser needs: declarations, colours and lengths. Anything it can't read is null, and then isn't judged. */
final class CssValues {

    /** Fully transparent; compared by identity. */
    static final Color TRANSPARENT = new Color(0, 0, 0, 0);

    private static final Map<String, Color> NAMED = Map.ofEntries(
        Map.entry("black", Color.BLACK), Map.entry("white", Color.WHITE), Map.entry("red", new Color(0xFF0000)),
        Map.entry("green", new Color(0x008000)), Map.entry("blue", new Color(0x0000FF)), Map.entry("yellow", new Color(0xFFFF00)),
        Map.entry("gray", new Color(0x808080)), Map.entry("grey", new Color(0x808080)), Map.entry("silver", new Color(0xC0C0C0)),
        Map.entry("maroon", new Color(0x800000)), Map.entry("navy", new Color(0x000080)), Map.entry("purple", new Color(0x800080)),
        Map.entry("teal", new Color(0x008080)), Map.entry("olive", new Color(0x808000)), Map.entry("lime", new Color(0x00FF00)),
        Map.entry("aqua", new Color(0x00FFFF)), Map.entry("fuchsia", new Color(0xFF00FF)), Map.entry("orange", new Color(0xFFA500)),
        Map.entry("whitesmoke", new Color(0xF5F5F5)), Map.entry("snow", new Color(0xFFFAFA)), Map.entry("ivory", new Color(0xFFFFF0)),
        Map.entry("ghostwhite", new Color(0xF8F8FF)), Map.entry("lightgray", new Color(0xD3D3D3)), Map.entry("lightgrey", new Color(0xD3D3D3)),
        Map.entry("darkgray", new Color(0xA9A9A9)), Map.entry("darkgrey", new Color(0xA9A9A9)));

    private static final Pattern RGB = Pattern.compile("rgba?\\(\\s*([\\d.]+%?)[\\s,]+([\\d.]+%?)[\\s,]+([\\d.]+%?)(?:\\s*[,/]\\s*([\\d.]+%?))?\\s*\\)");
    private static final Pattern LENGTH = Pattern.compile("(-?[\\d.]+)(px|pt|em|rem|%)?");

    private CssValues() {
    }

    /** "a: b; c: d !important" as an ordered map of lower-case property to value, without !important. */
    static Map<String, String> declarations(String block) {
        Map<String, String> out = new LinkedHashMap<>();
        if (block == null) {
            return out;
        }
        for (String part : block.split(";")) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String property = part.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = part.substring(colon + 1).replaceAll("(?i)!\\s*important", "").strip();
            if (!property.isEmpty() && !value.isEmpty()) {
                out.put(property, value);
            }
        }
        return out;
    }

    /** A colour, {@link #TRANSPARENT}, or null if it isn't one this can read (a gradient, a variable, currentColor). */
    static Color color(String value) {
        if (value == null) {
            return null;
        }
        String v = value.strip().toLowerCase(Locale.ROOT);
        if (v.equals("transparent")) {
            return TRANSPARENT;
        }
        if (NAMED.containsKey(v)) {
            return NAMED.get(v);
        }
        if (v.startsWith("#")) {
            return hex(v.substring(1));
        }
        Matcher m = RGB.matcher(v);
        if (m.matches()) {
            int r = channel(m.group(1));
            int g = channel(m.group(2));
            int b = channel(m.group(3));
            if (m.group(4) != null && alpha(m.group(4)) <= 0.01) {
                return TRANSPARENT;
            }
            return r < 0 || g < 0 || b < 0 ? null : new Color(r, g, b);
        }
        return null;
    }

    /** The colour in a {@code background} shorthand, if it has exactly one readable colour and no image. */
    static Color backgroundColor(String shorthand) {
        if (shorthand == null || shorthand.contains("url(") || shorthand.contains("gradient(")) {
            return null;
        }
        Color found = null;
        for (String token : shorthand.replaceAll("\\s*,\\s*", ",").split("\\s+")) {
            Color c = color(token);
            if (c != null) {
                if (found != null) {
                    return null;
                }
                found = c;
            }
        }
        return found;
    }

    private static Color hex(String h) {
        try {
            return switch (h.length()) {
                case 3 -> new Color(dup(h.charAt(0)), dup(h.charAt(1)), dup(h.charAt(2)));
                case 4 -> dup(h.charAt(3)) == 0 ? TRANSPARENT : new Color(dup(h.charAt(0)), dup(h.charAt(1)), dup(h.charAt(2)));
                case 6 -> new Color(Integer.parseInt(h, 16));
                case 8 -> Integer.parseInt(h.substring(6), 16) == 0 ? TRANSPARENT : new Color(Integer.parseInt(h.substring(0, 6), 16));
                default -> null;
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int dup(char c) {
        int d = Character.digit(c, 16);
        if (d < 0) {
            throw new NumberFormatException();
        }
        return d * 17;
    }

    private static int channel(String s) {
        try {
            double v = s.endsWith("%") ? Double.parseDouble(s.substring(0, s.length() - 1)) * 2.55 : Double.parseDouble(s);
            return (int) Math.round(Math.max(0, Math.min(255, v)));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static double alpha(String s) {
        try {
            return s.endsWith("%") ? Double.parseDouble(s.substring(0, s.length() - 1)) / 100 : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** A length in CSS pixels, relative to {@code parentPx} for em and %, or null if unreadable (calc(), vw, keywords). */
    static Double lengthPx(String value, double parentPx) {
        if (value == null) {
            return null;
        }
        String v = value.strip().toLowerCase(Locale.ROOT);
        if (v.equals("0")) {
            return 0.0;
        }
        Matcher m = LENGTH.matcher(v);
        if (!m.matches()) {
            return null;
        }
        double n;
        try {
            n = Double.parseDouble(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        String unit = m.group(2) == null ? "" : m.group(2);
        return switch (unit) {
            case "px" -> n;
            case "pt" -> n * 4 / 3;
            case "em" -> n * parentPx;
            case "rem" -> n * 16;
            case "%" -> n * parentPx / 100;
            default -> n == 0 ? 0.0 : null;
        };
    }

    /** A number such as an opacity, 0 to 1; percentages allowed. Null if unreadable. */
    static Double number(String value) {
        if (value == null) {
            return null;
        }
        String v = value.strip();
        try {
            return v.endsWith("%") ? Double.parseDouble(v.substring(0, v.length() - 1)) / 100 : Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
