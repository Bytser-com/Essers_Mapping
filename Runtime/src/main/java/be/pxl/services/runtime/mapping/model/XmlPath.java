package be.pxl.services.runtime.mapping.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable representation of an XML element or attribute path such as
 * {@code /DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1} or {@code /DELVRY03/IDOC/@BEGIN}.
 */
public final class XmlPath {

    private static final String XMLNS = "xmlns";

    private final List<String> elementSegments;
    private final String attributeName;
    private final String normalized;

    private XmlPath(List<String> elementSegments, String attributeName) {
        this.elementSegments = List.copyOf(elementSegments);
        this.attributeName = attributeName;
        this.normalized = buildNormalized(this.elementSegments, attributeName);
    }

    public static XmlPath parse(String rawPath) {
        String trimmed = requireNormalizedRawPath(rawPath);
        String[] parts = trimmed.split("/", -1);
        List<String> elements = new ArrayList<>(parts.length);
        String attribute = null;

        for (int i = 0; i < parts.length; i++) {
            boolean isLast = (i == parts.length - 1);
            String parsedAttr = parseSegment(parts[i], isLast, rawPath, elements);
            if (parsedAttr != null) {
                attribute = parsedAttr;
            }
        }

        if (elements.isEmpty()) {
            throw new IllegalArgumentException("XML path must contain at least one element segment: " + rawPath);
        }
        return new XmlPath(elements, attribute);
    }

    public static XmlPath ofElements(List<String> elementSegments) {
        if (elementSegments == null || elementSegments.isEmpty()) {
            throw new IllegalArgumentException("elementSegments must not be empty");
        }
        String joined = String.join("/", elementSegments);
        for (String segment : elementSegments) {
            validateNcName(segment, joined);
        }
        return new XmlPath(elementSegments, null);
    }

    public List<String> elementSegments() {
        return elementSegments;
    }

    public Optional<String> attributeName() {
        return Optional.ofNullable(attributeName);
    }

    public boolean isAttribute() {
        return attributeName != null;
    }

    public String normalized() {
        return normalized;
    }

    public String rootElement() {
        return elementSegments.getFirst();
    }

    public String lastElement() {
        return elementSegments.getLast();
    }

    public int elementDepth() {
        return elementSegments.size();
    }

    public XmlPath elementPath() {
        return attributeName == null ? this : new XmlPath(elementSegments, null);
    }

    public Optional<XmlPath> parent() {
        if (attributeName != null) {
            return Optional.of(elementPath());
        }
        if (elementSegments.size() <= 1) {
            return Optional.empty();
        }
        return Optional.of(new XmlPath(elementSegments.subList(0, elementSegments.size() - 1), null));
    }

    public XmlPath childElement(String childName) {
        validateNcName(childName, normalized + "/" + childName);
        List<String> next = new ArrayList<>(elementSegments.size() + 1);
        next.addAll(elementSegments);
        next.add(childName);
        return new XmlPath(next, null);
    }

    public boolean startsWithElements(XmlPath prefix) {
        Objects.requireNonNull(prefix, "prefix must not be null");
        if (prefix.isAttribute() || prefix.elementSegments.size() > elementSegments.size()) {
            return false;
        }
        for (int i = 0; i < prefix.elementSegments.size(); i++) {
            if (!elementSegments.get(i).equals(prefix.elementSegments.get(i))) {
                return false;
            }
        }
        return true;
    }

    public List<String> relativeElementSegments(XmlPath prefix) {
        if (!startsWithElements(prefix)) {
            throw new IllegalArgumentException("Path " + normalized + " does not start with " + prefix.normalized);
        }
        return elementSegments.subList(prefix.elementSegments.size(), elementSegments.size());
    }

    private static String requireNormalizedRawPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("XML path must not be blank");
        }
        String trimmed = rawPath.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.isEmpty() || trimmed.endsWith("/")) {
            throw new IllegalArgumentException("Invalid XML path: " + rawPath);
        }
        return trimmed;
    }

    private static String parseSegment(String rawSegment, boolean isLast, String fullPath, List<String> elements) {
        String segment = rawSegment.trim();
        if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
            throw new IllegalArgumentException("Invalid segment in XML path: " + fullPath);
        }
        if (segment.startsWith("@")) {
            if (!isLast || segment.length() == 1) {
                throw new IllegalArgumentException("Attribute segment must be non-empty and last in XML path: " + fullPath);
            }
            String attrLocalName = extractLocalName(segment.substring(1), fullPath);
            if (XMLNS.equals(attrLocalName)) {
                throw new IllegalArgumentException("Reserved namespace attribute 'xmlns' is not allowed in XML path: " + fullPath);
            }
            return attrLocalName;
        }
        elements.add(extractLocalName(segment, fullPath));
        return null;
    }

    private static String extractLocalName(String qName, String fullPath) {
        int firstColon = qName.indexOf(':');
        if (firstColon < 0) {
            validateNcName(qName, fullPath);
            return qName;
        }
        if (qName.indexOf(':', firstColon + 1) >= 0) {
            throw new IllegalArgumentException("Multiple colons in XML name: " + fullPath);
        }
        String prefix = qName.substring(0, firstColon);
        String local = qName.substring(firstColon + 1);
        validateNcName(prefix, fullPath);
        validateNcName(local, fullPath);
        return local;
    }

    private static void validateNcName(String name, String fullPath) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Empty XML name in path: " + fullPath);
        }
        if (!isNcNameStartChar(name.charAt(0))) {
            throw new IllegalArgumentException("Invalid XML name start character in path: " + fullPath);
        }
        for (int i = 1; i < name.length(); i++) {
            if (!isNcNameChar(name.charAt(i))) {
                throw new IllegalArgumentException("Illegal character in XML path: " + fullPath);
            }
        }
    }

    private static boolean isNcNameStartChar(char ch) {
        return ch == '_' || Character.isLetter(ch);
    }

    private static boolean isNcNameChar(char ch) {
        return isNcNameStartChar(ch) || Character.isDigit(ch) || ch == '-' || ch == '.';
    }

    private static String buildNormalized(List<String> elements, String attribute) {
        StringBuilder sb = new StringBuilder();
        for (String element : elements) {
            sb.append('/').append(element);
        }
        if (attribute != null) {
            sb.append("/@").append(attribute);
        }
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof XmlPath other)) {
            return false;
        }
        return normalized.equals(other.normalized);
    }

    @Override
    public int hashCode() {
        return normalized.hashCode();
    }

    @Override
    public String toString() {
        return normalized;
    }
}
