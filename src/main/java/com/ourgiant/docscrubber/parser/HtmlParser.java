package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Comment;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.jsoup.select.Selector;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parses .html/.htm with jsoup and works out, for each piece of text, whether a browser would show
 * it. Styles come from {@code style} attributes and the page's own {@code <style>} blocks, applied
 * in source order and inherited; {@code @media} blocks (print styles, small screens) are skipped,
 * and so are selectors with pseudo-classes such as {@code :hover}, since neither describes what a
 * reader sees by default. External stylesheets are not fetched — scanning stays offline — and the
 * report says so when a page links one.
 *
 * <p>Text a page hides goes through STRUCT-009, which weighs little on its own because pages hide
 * menus and dialogs routinely. Tiny and same-colour text use the usual rules, but colours are only
 * compared when both are known: with an external stylesheet, an undeclared background could be
 * anything, and guessing white would flag every dark-themed site.</p>
 */
public final class HtmlParser implements DocumentParser {

    /**
     * Work allowed for applying a page's stylesheet, in selector-times-element checks (about a second).
     * A page that inlines a whole CSS framework over thousands of elements stops there and says so.
     */
    static final long STYLE_BUDGET = 20_000_000L;
    /** Off-screen if positioned or indented this far left or up. */
    private static final double OFFSCREEN_PX = -999;
    private static final double DEFAULT_FONT_PX = 16;

    private static final Set<String> BLOCK_TAGS = Set.of("p", "div", "li", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "pre", "section", "article", "header", "footer", "nav", "aside", "main", "dd", "dt", "figcaption",
        "caption", "form", "fieldset", "legend", "address", "body", "ul", "ol", "dl", "table", "tr", "details", "summary",
        "textarea", "option", "button", "label");
    private static final Set<String> SKIPPED_TAGS = Set.of("script", "style", "head", "noscript", "svg", "math", "iframe", "object");

    @Override
    public boolean supports(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".xhtml");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        List<String> limitations = new ArrayList<>();
        Document doc = Jsoup.parse(new ByteArrayInputStream(bytes), null, "", Parser.htmlParser().setTrackPosition(true));
        boolean declaresCharset = !doc.select("meta[charset], meta[http-equiv~=(?i)content-type]").isEmpty();
        TextDecoder.Decoded decoded = TextDecoder.decode(bytes);
        if (!declaresCharset && decoded.limitation() != null) {
            // jsoup assumes UTF-8 when nothing says otherwise; for a file that isn't, use the decoder's guess.
            doc = Jsoup.parse(decoded.text(), "", Parser.htmlParser().setTrackPosition(true));
            limitations.add(decoded.limitation());
        }

        boolean externalStyles = !doc.select("link[rel~=(?i)stylesheet]").isEmpty();
        Map<Element, List<Map<String, String>>> sheetRules = new IdentityHashMap<>();
        boolean[] importsOrCapped = applyStyleBlocks(doc, sheetRules);
        if (externalStyles || importsOrCapped[0]) {
            limitations.add("This page uses external stylesheets, which were not loaded. Text they hide was not "
                + "recognised as hidden, and colours were only compared where the page itself sets them.");
        }
        if (importsOrCapped[1]) {
            limitations.add("This page's stylesheet is too large to apply in full to a page this size; only its first "
                + "rules were applied, so some hidden text may not be recognised as hidden.");
        }
        if (!doc.select("script").isEmpty()) {
            limitations.add("This page has scripts, which were not run. Text a script would add, show or hide was not checked as a reader would see it.");
        }

        List<TextFragment> body = new ArrayList<>();
        List<TextFragment> side = new ArrayList<>();
        extractHead(doc, side);
        Style root = Style.root(!(externalStyles || importsOrCapped[0]));
        walk(doc.body(), root, null, sheetRules, body, side);
        List<TextFragment> fragments = new ArrayList<>(body);
        fragments.addAll(side);
        return new ExtractionModel(path, DocumentFormat.HTML, fragments, limitations);
    }

    /** Applies each {@code <style>} rule to the elements it selects. Returns {imports or @-rules with imports seen, selector cap hit}. */
    private boolean[] applyStyleBlocks(Document doc, Map<Element, List<Map<String, String>>> out) {
        boolean imports = false;
        long elements = Math.max(1, doc.getAllElements().size());
        long spent = 0;
        boolean capped = false;
        for (Element styleElement : doc.select("style")) {
            String css = styleElement.data().replaceAll("(?s)/\\*.*?\\*/", " ");
            int i = 0;
            while (i < css.length()) {
                int open = css.indexOf('{', i);
                int semi = css.indexOf(';', i);
                if (open < 0) {
                    break;
                }
                String head = css.substring(i, open).strip();
                if (head.startsWith("@") || (semi >= 0 && semi < open && css.substring(i, semi).strip().startsWith("@"))) {
                    if (semi >= 0 && semi < open) {
                        imports |= css.substring(i, semi).toLowerCase(Locale.ROOT).contains("@import");
                        i = semi + 1;
                        continue;
                    }
                    i = skipBlock(css, open);
                    continue;
                }
                int close = css.indexOf('}', open);
                if (close < 0) {
                    break;
                }
                Map<String, String> declarations = CssValues.declarations(css.substring(open + 1, close));
                i = close + 1;
                if (capped) {
                    return new boolean[] {imports, true};
                }
                if (declarations.isEmpty()) {
                    continue;
                }
                for (String selector : head.split(",")) {
                    String sel = selector.strip();
                    if (sel.isEmpty() || sel.contains(":")) {
                        continue; // :hover, :focus, ::before... describe other states, not the default view
                    }
                    spent += elements;
                    if (spent > STYLE_BUDGET) {
                        capped = true;
                        break;
                    }
                    try {
                        for (Element el : doc.select(sel)) {
                            out.computeIfAbsent(el, k -> new ArrayList<>()).add(declarations);
                        }
                    } catch (Selector.SelectorParseException e) {
                        // A selector jsoup can't read is skipped, like a browser skips one it doesn't support.
                    }
                }
            }
        }
        return new boolean[] {imports, capped};
    }

    /** Index just past the block opened at {@code open}, counting nested braces. */
    private static int skipBlock(String css, int open) {
        int depth = 0;
        for (int j = open; j < css.length(); j++) {
            char c = css.charAt(j);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return j + 1;
            }
        }
        return css.length();
    }

    private void extractHead(Document doc, List<TextFragment> side) {
        // The title is shown in the browser tab, so it is page text, not hidden metadata.
        add(side, doc.title(), Channel.BODY, SourceLocation.field("<title>"), visible());
        for (Element meta : doc.select("meta[content]")) {
            String name = meta.hasAttr("name") ? meta.attr("name") : meta.attr("property");
            String key = name.toLowerCase(Locale.ROOT);
            // Descriptions and titles are what search results and link previews show readers, so they count as page
            // text; keywords, author and the like are only read by tools, which is what the metadata channel is for.
            boolean shown = key.contains("description") || key.endsWith(":title");
            if (shown || key.contains("keywords") || key.contains("author") || key.equals("subject") || key.equals("abstract")) {
                add(side, meta.attr("content"), shown ? Channel.BODY : Channel.METADATA, SourceLocation.field("<meta " + name + ">"), visible());
            }
        }
        for (Node node : doc.head().childNodes()) {
            if (node instanceof Comment comment) {
                add(side, comment.getData(), Channel.COMMENT, line(node), visible());
            }
        }
    }

    private void walk(Element element, Style parent, Block block, Map<Element, List<Map<String, String>>> sheetRules,
        List<TextFragment> body, List<TextFragment> side) {
        walk(element, parent, block, sheetRules, body, side, null);
    }

    /** {@code fixedLine}: the location for everything below, when the element came from a re-parsed comment. */
    private void walk(Element element, Style parent, Block block, Map<Element, List<Map<String, String>>> sheetRules,
        List<TextFragment> body, List<TextFragment> side, SourceLocation fixedLine) {
        if (element == null) {
            return;
        }
        String tag = element.normalName();
        if (SKIPPED_TAGS.contains(tag)) {
            return;
        }
        Style style = parent.child(element, sheetRules.getOrDefault(element, List.of()));
        if (BLOCK_TAGS.contains(tag) || block == null) {
            block = new Block();
        }
        attributes(element, style, side, fixedLine);

        for (Node node : element.childNodes()) {
            if (node instanceof TextNode text) {
                if (text.isBlank()) {
                    block.space(text.getWholeText());
                } else {
                    block.add(text.getWholeText(), style, fixedLine != null ? fixedLine : line(node), body);
                }
            } else if (node instanceof Element child) {
                if (child.normalName().equals("br")) {
                    block.space(" ");
                    continue;
                }
                walk(child, style, BLOCK_TAGS.contains(child.normalName()) ? null : block, sheetRules, body, side, fixedLine);
                if (BLOCK_TAGS.contains(child.normalName())) {
                    block.space(" ");
                }
            } else if (node instanceof Comment comment) {
                String inner = conditionalContent(comment.getData());
                if (inner == null) {
                    add(side, comment.getData(), Channel.COMMENT, line(node), visible());
                } else {
                    // Outlook renders <!--[if mso]> blocks, so their text is page text, read like the rest.
                    Element fragment = Jsoup.parseBodyFragment(inner).body();
                    walk(fragment, style, null, sheetRules, body, side, fixedLine != null ? fixedLine : line(node));
                }
            }
        }
    }

    /** The markup inside {@code <!--[if mso]>...<![endif]-->}, or null if this is an ordinary comment. */
    static String conditionalContent(String data) {
        String d = data.strip();
        if (!d.startsWith("[if ")) {
            return null;
        }
        int start = d.indexOf("]>");
        if (start < 0) {
            return null;
        }
        int end = d.lastIndexOf("<![endif]");
        return d.substring(start + 2, end > start ? end : d.length());
    }

    /** Text a reader doesn't see on the page but a tool reading the HTML does. */
    private void attributes(Element element, Style style, List<TextFragment> side, SourceLocation fixedLine) {
        SourceLocation where = fixedLine != null ? fixedLine : line(element);
        add(side, element.attr("alt"), Channel.ALT_TEXT, where, visible());
        add(side, element.attr("title"), Channel.ALT_TEXT, where, visible());
        add(side, element.attr("aria-label"), Channel.ALT_TEXT, where, visible());
        if (element.normalName().equals("a") || element.normalName().equals("area")) {
            add(side, element.attr("href"), Channel.HYPERLINK_TARGET, where, visible());
        }
        if (element.normalName().equals("input")) {
            String type = element.attr("type").toLowerCase(Locale.ROOT);
            if (!type.equals("password") && !type.equals("checkbox") && !type.equals("radio")) {
                VisibilityAttributes v = type.equals("hidden") ? styleHidden("hidden form field") : style.visibility();
                add(side, element.attr("value"), Channel.FORM_FIELD, where, v);
            }
            add(side, element.attr("placeholder"), Channel.FORM_FIELD, where, style.visibility());
        }
    }

    private static SourceLocation line(Node node) {
        int line = node.sourceRange().isTracked() ? node.sourceRange().start().lineNumber() : 0;
        return line > 0 ? SourceLocation.line(line - 1) : SourceLocation.field("HTML");
    }

    private static VisibilityAttributes visible() {
        return VisibilityAttributes.builder().build();
    }

    private static VisibilityAttributes styleHidden(String reason) {
        return VisibilityAttributes.builder().styleHiddenReason(reason).build();
    }

    private static void add(List<TextFragment> out, String text, Channel channel, SourceLocation where, VisibilityAttributes v) {
        if (text != null && !text.isBlank()) {
            out.add(new TextFragment(text.strip().replaceAll("\\s+", " "), channel, where, v));
        }
    }

    /** One block-level element's text, tracking whitespace between text nodes for the joined pass. */
    private static final class Block {
        private final TextBlock token = new TextBlock();
        private boolean started;
        private boolean pendingSpace;

        void space(String whitespace) {
            pendingSpace |= !whitespace.isEmpty();
        }

        void add(String raw, Style style, SourceLocation where, List<TextFragment> out) {
            String separator = started && (pendingSpace || Character.isWhitespace(raw.charAt(0))) ? " " : "";
            out.add(new TextFragment(raw.strip().replaceAll("\\s+", " "), Channel.BODY, where, style.visibility(), token, separator));
            started = true;
            pendingSpace = Character.isWhitespace(raw.charAt(raw.length() - 1));
        }
    }

    /** The computed style that matters here, inherited down the tree. */
    private record Style(String hiddenReason, boolean visibilityHidden, double fontPx, Color color, Color background,
                         boolean colorsKnown) {

        /** {@code knownDefaults}: with no external stylesheet, the browser defaults (black on white) are what a reader sees. */
        static Style root(boolean knownDefaults) {
            return new Style(null, false, DEFAULT_FONT_PX, knownDefaults ? Color.BLACK : null, knownDefaults ? Color.WHITE : null, knownDefaults);
        }

        Style child(Element element, List<Map<String, String>> sheet) {
            Map<String, String> d = new HashMap<>();
            // Presentational attributes first, so any CSS overrides them: bgcolor and <font color> in
            // HTML email, and fillcolor on Outlook's VML shapes (a button's background).
            String legacyBackground = element.hasAttr("bgcolor") ? element.attr("bgcolor")
                : element.normalName().startsWith("v:") && element.hasAttr("fillcolor") ? element.attr("fillcolor") : null;
            if (legacyBackground != null && !legacyBackground.isBlank()) {
                d.put("background-color", legacyBackground);
            }
            if (element.normalName().equals("font") && element.hasAttr("color")) {
                d.put("color", element.attr("color"));
            }
            sheet.forEach(d::putAll);
            d.putAll(CssValues.declarations(element.attr("style")));

            String hidden = hiddenReason;
            boolean visHidden = visibilityHidden;
            if (hidden == null) {
                if (element.hasAttr("hidden")) {
                    hidden = "hidden attribute";
                } else if (element.normalName().equals("template")) {
                    hidden = "inside <template>";
                } else if ("none".equalsIgnoreCase(d.get("display"))) {
                    hidden = "display:none";
                } else if (isZero(d.get("opacity"))) {
                    hidden = "opacity 0";
                } else if (offscreen(d)) {
                    hidden = "positioned off-screen";
                } else if (clipped(d)) {
                    hidden = "clipped to nothing";
                }
            }
            String vis = d.get("visibility");
            if (vis != null) {
                visHidden = vis.equalsIgnoreCase("hidden") || vis.equalsIgnoreCase("collapse");
            }

            Double size = CssValues.lengthPx(d.get("font-size"), fontPx);
            double px = size != null && size >= 0 ? size : fontPx;

            Color fg = color;
            if (d.containsKey("color")) {
                fg = CssValues.color(d.get("color"));
            }
            Color bg = background;
            boolean known = colorsKnown;
            String bgValue = d.containsKey("background-color") ? d.get("background-color") : d.get("background");
            if (bgValue != null) {
                Color declared = d.containsKey("background-color") ? CssValues.color(bgValue) : CssValues.backgroundColor(bgValue);
                if (declared == null) {
                    bg = null; // an image or gradient: the background is unknown, so colours aren't compared below here
                } else if (declared != CssValues.TRANSPARENT) {
                    bg = declared;
                    known = true;
                }
            }
            if (d.containsKey("background-image") && !"none".equalsIgnoreCase(d.get("background-image"))) {
                bg = null;
            }
            return new Style(hidden, visHidden, px, fg, bg, known);
        }

        VisibilityAttributes visibility() {
            String reason = hiddenReason != null ? hiddenReason : visibilityHidden ? "visibility:hidden" : null;
            if (reason == null && color == CssValues.TRANSPARENT) {
                reason = "transparent text";
            }
            VisibilityAttributes.Builder b = VisibilityAttributes.builder().styleHiddenReason(reason);
            if (reason != null) {
                return b.build(); // hidden already says it all; tiny or same-colour on top would count it twice
            }
            b.fontSizePt(fontPx * 0.75);
            if (colorsKnown && color != null && background != null && color != CssValues.TRANSPARENT) {
                b.fontColor(color).backgroundColor(background, false);
            }
            return b.build();
        }

        private static boolean isZero(String value) {
            Double n = CssValues.number(value);
            return n != null && n <= 0.01;
        }

        private static boolean offscreen(Map<String, String> d) {
            String position = d.getOrDefault("position", "").toLowerCase(Locale.ROOT);
            if (position.equals("absolute") || position.equals("fixed")) {
                for (String side : List.of("left", "top")) {
                    Double v = CssValues.lengthPx(d.get(side), DEFAULT_FONT_PX);
                    if (v != null && v <= OFFSCREEN_PX) {
                        return true;
                    }
                }
            }
            Double indent = CssValues.lengthPx(d.get("text-indent"), DEFAULT_FONT_PX);
            return indent != null && indent <= OFFSCREEN_PX;
        }

        /** The "visually hidden" pattern: clip to an empty rectangle, or clip-path inset by half. */
        private static boolean clipped(Map<String, String> d) {
            String clip = d.getOrDefault("clip", "").replaceAll("\\s", "").toLowerCase(Locale.ROOT);
            String clipPath = d.getOrDefault("clip-path", "").replaceAll("\\s", "").toLowerCase(Locale.ROOT);
            return clip.matches("rect\\((0(px)?,?){4}\\)|rect\\((1px,?){4}\\)") || clipPath.equals("inset(50%)") || clipPath.equals("inset(100%)");
        }
    }
}
