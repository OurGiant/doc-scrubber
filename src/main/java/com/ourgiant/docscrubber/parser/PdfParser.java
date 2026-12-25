package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.RenderMode;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextBlock;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorN;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Extracts text plus per-character visibility (render mode, fill color, font size, on/off-page
 * position) via a custom {@link PDFTextStripper}.
 *
 * <p><b>Honesty contract:</b> PDFBox gives us the color operators used to paint text, not what a
 * renderer would actually composite on screen. We deliberately do not try to infer a real
 * background color from nearby fill/rect operators or images — that reconstruction is unreliable
 * and, per product decision, a wrong guess (flagging normal text as hidden, or missing genuinely
 * hidden text against a color we guessed wrong) is worse than not guessing. Instead:
 * <ul>
 *   <li>Background is always treated as white ({@link Color#WHITE}), flagged
 *       {@link VisibilityAttributes#isBackgroundHeuristic()}. This catches the classic
 *       white-on-white / near-white injection trick with a low false-positive rate, at the known
 *       cost of missing text hidden against a non-white or image background.</li>
 *   <li>Render mode 3 ("invisible", PDF spec Tr operator) is treated as unambiguously hidden —
 *       this is not a guess, it is what the operator means.</li>
 *   <li>Text whose fill (or, for outlined text, stroke) opacity is 0 is hidden too: like render
 *       mode 3, that is what the drawing instructions say, not a guess about the page.</li>
 *   <li>Overlap detection (text hidden beneath a later-painted image or shape) is not implemented
 *       here; see {@code OverlappedTextDetector} for why, and that limitation is surfaced on the
 *       {@link ExtractionModel}.</li>
 * </ul>
 * Every PDF scan carries these caveats in {@link ExtractionModel#getLimitations()} so a clean
 * score is never presented as stronger proof than it is.</p>
 */
public final class PdfParser implements DocumentParser {

    private static final Logger logger = LoggerFactory.getLogger(PdfParser.class);

    private static final int MAX_LISTED_PAGE_RANGES = 20;

    /** Opacity at or below this is treated as fully transparent; it absorbs rounding in a written 0. */
    static final double TRANSPARENT_ALPHA = 0.002;

    private static final List<String> LIMITATIONS = List.of(
        "PDF background color is assumed white for contrast analysis; text hidden against a "
            + "non-white or image background may not be detected as low-contrast.",
        "PDF text hidden beneath images or shapes (visual overlap) is not detected in this "
            + "release. A clean result does not confirm the document is free of hidden content."
    );

    @Override
    public boolean supports(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        List<TextFragment> fragments = new ArrayList<>();
        List<String> limitations = new ArrayList<>(LIMITATIONS);
        int embeddedObjectCount;
        int pageCount;
        BitSet pagesWithText;
        try (PDDocument document = Loader.loadPDF(path.toFile())) {
            new PdfSideChannels(fragments, limitations).extractAll(document);

            VisibilityAwareStripper stripper = new VisibilityAwareStripper(fragments);
            stripper.setSortByPosition(true);
            stripper.setStartPage(1);
            stripper.setEndPage(document.getNumberOfPages());
            stripper.getText(document);
            pageCount = document.getNumberOfPages();
            pagesWithText = stripper.pagesWithText;

            Map<String, PDComplexFileSpecification> embeddedFiles = embeddedFiles(document);
            embeddedObjectCount = embeddedFiles.size();
            inspectEmbeddedFiles(embeddedFiles, fragments);
        }

        // If no page has text, DocumentScanner says so for the document as a whole, unless an
        // annotation's comment counts as readable text; then the empty pages are listed here instead.
        boolean hasComment = fragments.stream().anyMatch(f -> f.getChannel() == Channel.COMMENT);
        if ((!pagesWithText.isEmpty() || hasComment) && pagesWithText.cardinality() < pageCount) {
            limitations.add("No readable text was found on page(s) " + describeMissing(pagesWithText, pageCount)
                + ". Unless blank, they are probably scans or images, and their content was not checked.");
        }
        if (embeddedObjectCount > 0) {
            limitations.add("This document contains " + embeddedObjectCount + " embedded file attachment(s) "
                + "that were not scanned for hidden text — see the report's embeddedObjectCount field.");
        }
        return new ExtractionModel(path, DocumentFormat.PDF, fragments, limitations, embeddedObjectCount);
    }

    /** 1-based page ranges absent from {@code present}, e.g. "2, 5-9", cut short if there are very many. */
    static String describeMissing(BitSet present, int pageCount) {
        List<String> ranges = new ArrayList<>();
        for (int start = present.nextClearBit(0); start < pageCount; ) {
            if (ranges.size() == MAX_LISTED_PAGE_RANGES) {
                ranges.add("and others");
                break;
            }
            int next = present.nextSetBit(start);
            int end = next < 0 ? pageCount : next;
            ranges.add(end - start == 1 ? String.valueOf(end) : (start + 1) + "-" + end);
            start = present.nextClearBit(end);
        }
        return String.join(", ", ranges);
    }

    /** The document-level embedded-files name tree (a PDF viewer's "Attachments" panel) — not page-level FileAttachment annotations or a Kids-structured name tree, which are rarer in practice. */
    private Map<String, PDComplexFileSpecification> embeddedFiles(PDDocument document) throws IOException {
        PDDocumentNameDictionary names = document.getDocumentCatalog().getNames();
        if (names == null || names.getEmbeddedFiles() == null) {
            return Map.of();
        }
        Map<String, PDComplexFileSpecification> embeddedFiles = names.getEmbeddedFiles().getNames();
        return embeddedFiles == null ? Map.of() : embeddedFiles;
    }

    /** Bounded, best-effort structural inspection of each embedded file's raw bytes — see {@link EmbeddedStreamInspector}. A single unreadable embedded file is logged and skipped rather than failing the whole scan. */
    private void inspectEmbeddedFiles(Map<String, PDComplexFileSpecification> embeddedFiles, List<TextFragment> out) {
        for (Map.Entry<String, PDComplexFileSpecification> entry : embeddedFiles.entrySet()) {
            String name = entry.getValue().getFilename() != null ? entry.getValue().getFilename() : entry.getKey();
            PDEmbeddedFile embeddedFile = entry.getValue().getEmbeddedFile();
            if (embeddedFile == null) {
                continue;
            }
            try (InputStream in = embeddedFile.createInputStream()) {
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
                logger.warn("Could not read embedded file \"{}\" for structural inspection: {}", name, e.getMessage());
            }
        }
    }

    /** Groups consecutive same-style, same-line characters into fragments so regex rules can match phrases, not single glyphs. */
    private static final class VisibilityAwareStripper extends PDFTextStripper {

        private final List<TextFragment> out;
        private final BitSet pagesWithText = new BitSet();
        private final StringBuilder buffer = new StringBuilder();

        private String pendingSignature;
        private int pendingPage = -1;
        private VisibilityAttributes pendingVisibility;
        private float lastEndX;
        private TextBlock pageBlock = new TextBlock();
        private String pendingSeparator = "";
        private float lastY;

        private float pageWidth;
        private float pageHeight;

        VisibilityAwareStripper(List<TextFragment> out) throws IOException {
            this.out = out;
            // PDFTextStripper registers only the operators text extraction strictly needs, which
            // excludes color — without these, non-stroking color operators (cs/sc/scn/g/rg/k) are
            // silently ignored and getGraphicsState().getNonStrokingColor() never leaves the PDF
            // default (black), making every white-on-white fixture look black-on-white.
            addOperator(new SetNonStrokingColorSpace(this));
            addOperator(new SetNonStrokingColor(this));
            addOperator(new SetNonStrokingColorN(this));
            addOperator(new SetNonStrokingDeviceGrayColor(this));
            addOperator(new SetNonStrokingDeviceRGBColor(this));
            addOperator(new SetNonStrokingDeviceCMYKColor(this));
        }

        @Override
        protected void startPage(PDPage page) throws IOException {
            flush();
            pageBlock = new TextBlock();
            PDRectangle box = page.getCropBox();
            pageWidth = box.getWidth();
            pageHeight = box.getHeight();
            super.startPage(page);
        }

        @Override
        protected void endDocument(PDDocument document) throws IOException {
            flush();
        }

        @Override
        protected void processTextPosition(TextPosition text) {
            String unicode = text.getUnicode();
            if (unicode == null || unicode.isEmpty()) {
                return;
            }

            RenderingMode mode = getGraphicsState().getTextState().getRenderingMode();
            RenderMode renderMode = RenderMode.fromPdfTr(renderingModeToTr(mode));
            boolean transparent = isTransparent(mode);
            boolean hidden = renderMode == RenderMode.INVISIBLE || transparent;
            Color color = resolveColor();
            float fontSize = text.getFontSizeInPt();
            float x = text.getXDirAdj();
            float y = text.getYDirAdj();
            boolean onPage = x >= -1f && x <= pageWidth + 1f && y >= -1f && y <= pageHeight + 1f;

            int page = getCurrentPageNo() - 1;
            String signature = page + "|" + renderMode + "|" + color.getRGB() + "|" + Math.round(fontSize * 2) + "|" + onPage + "|" + transparent;

            boolean sameLine = pendingSignature != null && Math.abs(y - lastY) <= Math.max(2f, fontSize * 0.5f);
            boolean wordGap = x - lastEndX > fontSize * 0.25f;
            if (pendingSignature == null || !pendingSignature.equals(signature) || !sameLine) {
                flush();
                // A mid-word style change on one line leaves no gap; a line wrap (or any jump, including
                // backwards) always reads as a word break.
                pendingSeparator = sameLine && !wordGap && x >= lastEndX - fontSize ? "" : " ";
                pendingSignature = signature;
                pendingPage = page;
                pendingVisibility = VisibilityAttributes.builder()
                    .fontColor(color)
                    .backgroundColor(Color.WHITE, true)
                    .fontSizePt((double) fontSize)
                    .renderMode(renderMode)
                    .hidden(hidden)
                    .onPage(onPage)
                    .position((double) x, (double) y)
                    .build();
            } else {
                if (wordGap) {
                    buffer.append(' ');
                }
            }

            buffer.append(unicode);
            if (!unicode.isBlank()) {
                pagesWithText.set(page);
            }
            lastEndX = x + text.getWidthDirAdj();
            lastY = y;
        }

        /** True if every part of the glyph this mode paints (fill, outline, or both) is fully transparent. */
        private boolean isTransparent(RenderingMode mode) {
            double fillAlpha = getGraphicsState().getNonStrokeAlphaConstant();
            double strokeAlpha = getGraphicsState().getAlphaConstant();
            boolean fillClear = fillAlpha <= TRANSPARENT_ALPHA;
            boolean strokeClear = strokeAlpha <= TRANSPARENT_ALPHA;
            return switch (mode) {
                case FILL, FILL_CLIP -> fillClear;
                case STROKE, STROKE_CLIP -> strokeClear;
                case FILL_STROKE, FILL_STROKE_CLIP -> fillClear && strokeClear;
                case NEITHER, NEITHER_CLIP -> false; // already hidden as render mode 3
            };
        }

        private Color resolveColor() {
            try {
                PDColor nonStroking = getGraphicsState().getNonStrokingColor();
                float[] rgb = nonStroking.getColorSpace().toRGB(nonStroking.getComponents());
                return new Color(clamp(rgb[0]), clamp(rgb[1]), clamp(rgb[2]));
            } catch (Exception e) {
                return Color.BLACK;
            }
        }

        private float clamp(float v) {
            return Math.max(0f, Math.min(1f, v));
        }

        private int renderingModeToTr(RenderingMode mode) {
            return switch (mode) {
                case FILL -> 0;
                case STROKE -> 1;
                case FILL_STROKE -> 2;
                case NEITHER -> 3;
                case FILL_CLIP -> 4;
                case STROKE_CLIP -> 5;
                case FILL_STROKE_CLIP -> 6;
                case NEITHER_CLIP -> 7;
            };
        }

        private void flush() {
            if (!buffer.isEmpty() && pendingVisibility != null) {
                out.add(new TextFragment(buffer.toString(), Channel.BODY, SourceLocation.page(pendingPage), pendingVisibility,
                    pageBlock, pendingSeparator));
            }
            buffer.setLength(0);
            pendingSignature = null;
            pendingVisibility = null;
        }
    }
}
