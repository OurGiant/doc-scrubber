package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.interactive.action.PDAction;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationMarkup;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDChoice;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.w3c.dom.Attr;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The parts of a PDF that are not page text: document properties, XMP metadata, annotations
 * (comments, sticky notes, link targets) and form fields. A viewer shows most of these only on
 * request, so they are a convenient place to hide an instruction.
 *
 * <p>Some properties are deliberately left out, because software writes them and they are long
 * enough to trip STRUCT-006A on ordinary PDFs: the names of the programs that made the file (Info
 * {@code Creator}/{@code Producer} and pdfTeX's {@code PTEX.*} banner, XMP {@code CreatorTool}/
 * {@code Producer}), and XMP's identifiers, dates and edit history. RULES_AND_SCORING.md says so.</p>
 */
final class PdfSideChannels {

    /** XMP larger than this is not read; a real XMP packet is a few KB, rarely more than a few hundred. */
    static final int MAX_XMP_BYTES = 4 * 1024 * 1024;

    private static final Set<String> SKIPPED_INFO_KEYS = Set.of("Creator", "Producer", "CreationDate", "ModDate", "Trapped");
    /** Properties named here, or ending in ID, date or timestamp, are written by software, not people. */
    private static final Set<String> SKIPPED_XMP_PROPERTIES = Set.of("CreatorTool", "Producer", "Format", "PDFVersion",
        "Trapped", "History", "DerivedFrom", "Ingredients", "Manifest", "Versions", "RenditionClass");
    /** stRef/stEvt describe file references and edit events; rdf/x are the XMP container itself. */
    private static final Set<String> SKIPPED_XMP_PREFIXES = Set.of("stRef", "stEvt", "stVer", "stMfs", "xmlns", "x");
    private static final Pattern TAG = Pattern.compile("<[^<>]*>");

    private final List<TextFragment> out;
    private final List<String> limitations;
    /** Values already taken from the Info dictionary, so XMP's copy of the same title is not counted twice. */
    private final Set<String> infoValues = new HashSet<>();

    PdfSideChannels(List<TextFragment> out, List<String> limitations) {
        this.out = out;
        this.limitations = limitations;
    }

    void extractAll(PDDocument document) {
        extractInfo(document.getDocumentInformation());
        extractXmp(document.getDocumentCatalog().getMetadata());
        extractAnnotations(document);
        extractFormFields(document.getDocumentCatalog().getAcroForm(null));
    }

    private void extractInfo(PDDocumentInformation info) {
        if (info == null) {
            return;
        }
        addInfo("Title", info.getTitle());
        addInfo("Author", info.getAuthor());
        addInfo("Subject", info.getSubject());
        addInfo("Keywords", info.getKeywords());
        for (String key : info.getMetadataKeys()) {
            if (!SKIPPED_INFO_KEYS.contains(key) && !key.startsWith("PTEX.")
                && !List.of("Title", "Author", "Subject", "Keywords").contains(key)) {
                addInfo(key, info.getCustomMetadataValue(key));
            }
        }
    }

    private void addInfo(String field, String value) {
        if (add(value, Channel.METADATA, field)) {
            infoValues.add(value.strip());
        }
    }

    private void extractXmp(PDMetadata metadata) {
        if (metadata == null) {
            return;
        }
        byte[] bytes;
        try (InputStream in = metadata.exportXMPMetadata()) {
            bytes = in.readNBytes(MAX_XMP_BYTES + 1);
        } catch (IOException e) {
            limitations.add("The XMP metadata could not be read, so it was not checked.");
            return;
        }
        if (bytes.length > MAX_XMP_BYTES) {
            limitations.add("The XMP metadata is larger than " + (MAX_XMP_BYTES >> 20) + " MB, so it was not checked.");
            return;
        }
        try {
            Element root = XmlParser.newHardenedDocumentBuilder().parse(new ByteArrayInputStream(bytes)).getDocumentElement();
            walkXmp(root, null);
        } catch (SAXException | ParserConfigurationException | IOException e) {
            // A DOCTYPE lands here too: XmlParser's builder refuses it rather than resolve entities.
            limitations.add("The XMP metadata is not well-formed XML, so it was not checked.");
        }
    }

    /** {@code property} is the nearest enclosing XMP property, e.g. dc:description, which an rdf:Alt/rdf:li value belongs to. */
    private void walkXmp(Element element, String property) {
        String name = element.getTagName();
        if (!isXmpContainer(name)) {
            if (skippedXmpName(name)) {
                return;
            }
            property = name;
        }
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            String attrName = ((Attr) attributes.item(i)).getName();
            if (!isXmpContainer(attrName) && !skippedXmpName(attrName)) {
                addXmp(attributes.item(i).getNodeValue(), attrName);
            }
        }
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                walkXmp((Element) child, property);
            } else if (property != null
                && (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE)) {
                addXmp(child.getNodeValue(), property);
            }
        }
    }

    private static boolean isXmpContainer(String name) {
        return name.startsWith("rdf:") || name.equals("x:xmpmeta") || name.equals("x:xapmeta") || name.equals("xml:lang");
    }

    private static boolean skippedXmpName(String name) {
        int colon = name.indexOf(':');
        String prefix = colon < 0 ? "" : name.substring(0, colon);
        String local = name.substring(colon + 1);
        return SKIPPED_XMP_PREFIXES.contains(prefix) || SKIPPED_XMP_PROPERTIES.contains(local)
            || local.endsWith("ID") || local.toLowerCase(Locale.ROOT).endsWith("date")
            || local.toLowerCase(Locale.ROOT).endsWith("timestamp");
    }

    private void addXmp(String value, String property) {
        if (value != null && !infoValues.contains(value.strip())) {
            add(value, Channel.METADATA, "XMP " + property);
        }
    }

    private void extractAnnotations(PDDocument document) {
        int pageIndex = 0;
        for (PDPage page : document.getPages()) {
            pageIndex++;
            List<PDAnnotation> annotations;
            try {
                annotations = page.getAnnotations();
            } catch (IOException e) {
                limitations.add("The annotations on page " + pageIndex + " could not be read, so they were not checked.");
                continue;
            }
            for (PDAnnotation annotation : annotations) {
                // A popup only displays its parent's note; reading both would count it twice.
                if (annotation instanceof PDAnnotationPopup) {
                    continue;
                }
                String where = "Page " + pageIndex + " " + describe(annotation);
                String contents = annotation.getContents();
                add(contents, Channel.COMMENT, where);
                if (annotation instanceof PDAnnotationMarkup markup) {
                    add(markup.getSubject(), Channel.COMMENT, where + " subject");
                    String rich = markup.getRichContents();
                    if (rich != null) {
                        String plain = TAG.matcher(rich).replaceAll(" ").replaceAll("\\s+", " ").strip();
                        if (contents == null || !plain.equals(contents.replaceAll("\\s+", " ").strip())) {
                            add(plain, Channel.COMMENT, where + " (formatted)");
                        }
                    }
                }
                if (annotation instanceof PDAnnotationLink link) {
                    add(uri(link), Channel.HYPERLINK_TARGET, where);
                }
            }
        }
    }

    private static String describe(PDAnnotation annotation) {
        String subtype = annotation.getSubtype();
        return subtype == null || subtype.isBlank() ? "annotation" : subtype.toLowerCase(Locale.ROOT) + " annotation";
    }

    private static String uri(PDAnnotationLink link) {
        try {
            PDAction action = link.getAction();
            return action instanceof PDActionURI uriAction ? uriAction.getURI() : null;
        } catch (RuntimeException e) {
            // A malformed action dictionary has no target worth reporting.
            return null;
        }
    }

    private void extractFormFields(PDAcroForm form) {
        if (form == null) {
            return;
        }
        if (form.hasXFA()) {
            limitations.add("This PDF contains an XFA form. Its fields and scripts are not read, so they were not checked.");
        }
        for (PDField field : form.getFieldTree()) {
            String name = field.getFullyQualifiedName();
            String where = "Form field " + (name == null || name.isBlank() ? "(unnamed)" : name);
            add(field.getAlternateFieldName(), Channel.FORM_FIELD, where + " tooltip");
            if (field instanceof PDTextField text) {
                add(text.getValueAsString(), Channel.FORM_FIELD, where);
            } else if (field instanceof PDChoice choice) {
                add(String.join(" / ", choice.getOptionsDisplayValues()), Channel.FORM_FIELD, where + " options");
                add(String.join(" / ", choice.getValue()), Channel.FORM_FIELD, where);
            }
        }
    }

    private boolean add(String text, Channel channel, String field) {
        if (text == null || text.isBlank()) {
            return false;
        }
        out.add(new TextFragment(text.strip(), channel, SourceLocation.field(field), VisibilityAttributes.builder().build()));
        return true;
    }
}
