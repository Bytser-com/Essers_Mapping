package be.pxl.services.runtime.mapping;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.XmlConversionException;

/**
 * Stateless, thread-safe XML DOM parsing, namespace-agnostic traversal, and serialization helper.
 * Creates fresh XXE-hardened {@link DocumentBuilder} and {@link Transformer} instances per call
 * so parallel virtual threads never share mutable JAXP instances.
 */
@Component
public class XmlDocumentSupport {

    private static final String FEATURE_DISALLOW_DOCTYPE =
            "http://apache.org/xml/features/disallow-doctype-decl";
    private static final String FEATURE_EXTERNAL_GENERAL_ENTITIES =
            "http://xml.org/sax/features/external-general-entities";
    private static final String FEATURE_EXTERNAL_PARAMETER_ENTITIES =
            "http://xml.org/sax/features/external-parameter-entities";
    private static final String FEATURE_LOAD_EXTERNAL_DTD =
            "http://apache.org/xml/features/nonvalidating/load-external-dtd";

    private static final ErrorHandler STRICT_QUIET_ERROR_HANDLER = new ErrorHandler() {
        @Override
        public void warning(SAXParseException exception) {
            // Suppress stderr noise for non-fatal warnings.
        }

        @Override
        public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    };

    public Document parseXml(byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            throw new InvalidXmlException("Interface is empty and cannot be parsed as XML");
        }
        if (!FileTypeDetector.isXml(xmlBytes)) {
            String detected = FileTypeDetector.detectType(xmlBytes);
            throw new InvalidXmlException(
                    "Interface is geen geldige XML (gedetecteerd bestandstype: " + detected + ")");
        }
        try {
            DocumentBuilder builder = newDocumentBuilder();
            Document document = builder.parse(new ByteArrayInputStream(xmlBytes));
            if (document == null || document.getDocumentElement() == null) {
                throw new InvalidXmlException("Interface XML contains no root element");
            }
            return document;
        } catch (SAXException | IOException | ParserConfigurationException ex) {
            throw new InvalidXmlException("Interface is geen geldige XML: " + ex.getMessage(), ex);
        }
    }

    public Document newEmptyDocument() {
        try {
            return newDocumentBuilder().newDocument();
        } catch (ParserConfigurationException ex) {
            throw new XmlConversionException("Failed to initialize target XML document", ex);
        }
    }

    public byte[] serializeXml(Document document) {
        Objects.requireNonNull(document, "document must not be null");
        try {
            Transformer transformer = newTransformer();
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(document), new StreamResult(outputStream));
            return outputStream.toByteArray();
        } catch (TransformerException ex) {
            throw new XmlConversionException("Failed to serialize target XML document: " + ex.getMessage(), ex);
        }
    }

    public String localName(Node node) {
        if (node == null) {
            return "";
        }
        String local = node.getLocalName();
        return local != null ? local : stripPrefix(node.getNodeName());
    }

    public List<Element> findElements(Element startElement, List<String> relativeSegments) {
        if (startElement == null) {
            return List.of();
        }
        if (relativeSegments == null || relativeSegments.isEmpty()) {
            return List.of(startElement);
        }
        List<Element> current = List.of(startElement);
        for (String segment : relativeSegments) {
            current = findDirectChildren(current, segment);
            if (current.isEmpty()) {
                return List.of();
            }
        }
        return current;
    }

    public List<Element> findElementsFromRoot(Document document, List<String> absoluteSegments) {
        if (document == null || document.getDocumentElement() == null
                || absoluteSegments == null || absoluteSegments.isEmpty()) {
            return List.of();
        }
        Element root = document.getDocumentElement();
        if (!absoluteSegments.getFirst().equals(localName(root))) {
            return List.of();
        }
        return findElements(root, absoluteSegments.subList(1, absoluteSegments.size()));
    }

    public List<Element> findDirectChildren(Element parent, String targetLocalName) {
        if (parent == null || targetLocalName == null) {
            return List.of();
        }
        List<Element> matches = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element childElement && targetLocalName.equals(localName(childElement))) {
                matches.add(childElement);
            }
        }
        return matches;
    }

    public Optional<String> readValue(Element element, Optional<String> attributeName) {
        if (element == null) {
            return Optional.empty();
        }
        if (attributeName.isPresent()) {
            return readAttributeValue(element, attributeName.get());
        }
        String text = element.getTextContent();
        return Optional.of(text == null ? "" : text.trim());
    }

    private List<Element> findDirectChildren(List<Element> parents, String targetLocalName) {
        List<Element> matches = new ArrayList<>();
        for (Element parent : parents) {
            matches.addAll(findDirectChildren(parent, targetLocalName));
        }
        return matches;
    }

    private Optional<String> readAttributeValue(Element element, String targetAttributeLocalName) {
        NamedNodeMap attributes = element.getAttributes();
        if (attributes == null) {
            return Optional.empty();
        }
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attr = attributes.item(i);
            if (isNamespaceDeclaration(attr)) {
                continue;
            }
            if (targetAttributeLocalName.equals(localName(attr))) {
                String value = attr.getNodeValue();
                return Optional.of(value == null ? "" : value.trim());
            }
        }
        return Optional.empty();
    }

    private static boolean isNamespaceDeclaration(Node attr) {
        return XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attr.getNamespaceURI())
                || XMLConstants.XMLNS_ATTRIBUTE.equals(attr.getNodeName());
    }

    private DocumentBuilder newDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature(FEATURE_DISALLOW_DOCTYPE, true);
        factory.setFeature(FEATURE_EXTERNAL_GENERAL_ENTITIES, false);
        factory.setFeature(FEATURE_EXTERNAL_PARAMETER_ENTITIES, false);
        factory.setFeature(FEATURE_LOAD_EXTERNAL_DTD, false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(true);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(STRICT_QUIET_ERROR_HANDLER);
        return builder;
    }

    private Transformer newTransformer() throws TransformerException {
        TransformerFactory factory = TransformerFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");

        Transformer transformer = factory.newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, StandardCharsets.UTF_8.name());
        transformer.setOutputProperty(OutputKeys.METHOD, "xml");
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
        return transformer;
    }

    private static String stripPrefix(String name) {
        if (name == null) {
            return "";
        }
        int colon = name.lastIndexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }
}
