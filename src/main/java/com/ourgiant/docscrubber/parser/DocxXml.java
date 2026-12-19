package com.ourgiant.docscrubber.parser;

import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.ArrayList;
import java.util.List;

/** Small namespace-aware DOM helpers shared by the docx text walker and style resolver. */
final class DocxXml {

    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    private DocxXml() {
    }

    static List<Element> children(Node parent) {
        List<Element> result = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) {
                result.add(e);
            }
        }
        return result;
    }

    /** First direct child with this WordprocessingML name, or null. Null-safe on {@code parent} so lookups can be chained. */
    static Element child(Element parent, String wName) {
        if (parent != null) {
            for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element e && isW(e, wName)) {
                    return e;
                }
            }
        }
        return null;
    }

    /** An element's own character data. XmlBeans' DOM doesn't implement {@code getTextContent()}. */
    static String text(Element e) {
        StringBuilder sb = new StringBuilder();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                sb.append(n.getNodeValue());
            }
        }
        return sb.toString();
    }

    static boolean isW(Element e, String name) {
        return W.equals(e.getNamespaceURI()) && name.equals(e.getLocalName());
    }

    /** A {@code w:}-namespaced attribute, or null when the element or attribute is absent. */
    static String attr(Element e, String name) {
        return e != null && e.hasAttributeNS(W, name) ? e.getAttributeNS(W, name) : null;
    }

    /** Value of an on/off property element: null if absent, true if present without an explicit "off" value. */
    static Boolean onOff(Element e) {
        if (e == null) {
            return null;
        }
        String val = attr(e, "val");
        return !("0".equals(val) || "false".equals(val) || "off".equals(val));
    }
}
