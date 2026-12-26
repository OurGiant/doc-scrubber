package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import org.apache.poi.ooxml.POIXMLDocument;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.openxmlformats.schemas.officeDocument.x2006.customProperties.CTProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** What every Office Open XML document (docx, pptx, xlsx) shares: document properties and embedded objects. */
final class OoxmlParts {

    private static final Logger logger = LoggerFactory.getLogger(OoxmlParts.class);

    private OoxmlParts() {
    }

    /** Core and custom document properties, as metadata fragments. */
    static void properties(POIXMLDocument doc, List<TextFragment> out) {
        var core = doc.getProperties().getCoreProperties();
        metadata("Title", core.getTitle(), out);
        metadata("Subject", core.getSubject(), out);
        metadata("Creator", core.getCreator(), out);
        metadata("Description", core.getDescription(), out);
        metadata("Keywords", core.getKeywords(), out);

        var custom = doc.getProperties().getCustomProperties();
        if (custom != null) {
            for (CTProperty prop : custom.getUnderlyingProperties().getPropertyArray()) {
                String value = prop.isSetLpwstr() ? prop.getLpwstr() : (prop.isSetLpstr() ? prop.getLpstr() : null);
                metadata("Custom property: " + prop.getName(), value, out);
            }
        }
    }

    static void metadata(String fieldName, String value, List<TextFragment> out) {
        if (value != null && !value.isBlank()) {
            out.add(new TextFragment(value, Channel.METADATA, SourceLocation.field(fieldName), VisibilityAttributes.builder().build()));
        }
    }

    /**
     * Checks each embedded object's raw bytes for executable or macro signatures (see
     * {@link EmbeddedStreamInspector}), adding a fragment for any that trip, and returns how many
     * embedded objects there are. An unreadable one is logged and skipped rather than failing the scan.
     */
    static int embeddedObjects(POIXMLDocument doc, List<TextFragment> out) throws IOException {
        List<PackagePart> parts;
        try {
            parts = doc.getAllEmbeddedParts();
        } catch (OpenXML4JException e) {
            throw new IOException("Failed to enumerate embedded objects", e);
        }
        for (PackagePart part : parts) {
            String name = displayName(part);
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
        return parts.size();
    }

    /** The limitation for embedded objects whose own text wasn't scanned, or null if there are none. */
    static String embeddedLimitation(int count, String noun) {
        return count == 0 ? null : "This " + noun + " contains " + count + " embedded object(s) (e.g. OLE "
            + "objects, embedded files) that were not scanned for hidden text — see the report's "
            + "embeddedObjectCount field.";
    }

    private static String displayName(PackagePart part) {
        String name = part.getPartName().getName();
        int lastSlash = name.lastIndexOf('/');
        return lastSlash >= 0 ? name.substring(lastSlash + 1) : name;
    }
}
