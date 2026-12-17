package be.pxl.services.runtime.mapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Immutable stack of source DOM element bindings used to evaluate mapping expressions
 * relative to the deepest active repeating scope.
 */
final class ScopedSourceContext implements SourceXmlContext {

    private final XmlDocumentSupport xmlSupport;
    private final List<ScopeBinding> bindings;

    private ScopedSourceContext(XmlDocumentSupport xmlSupport, List<ScopeBinding> bindings) {
        this.xmlSupport = xmlSupport;
        this.bindings = List.copyOf(bindings);
    }

    static ScopedSourceContext fromDocument(XmlDocumentSupport xmlSupport, Document sourceDocument) {
        Element root = sourceDocument.getDocumentElement();
        XmlPath rootPath = XmlPath.ofElements(List.of(xmlSupport.localName(root)));
        return new ScopedSourceContext(xmlSupport, List.of(new ScopeBinding(rootPath, root)));
    }

    /**
     * Pushes a binding for {@code sourceElement} together with every intermediate ancestor between
     * it and the deepest previously bound scope. Binding intermediate ancestors ensures sibling
     * fields under those ancestors (for example header fields on a repeating parent) resolve
     * against the same branch instead of re-scanning from the document root.
     */
    ScopedSourceContext pushWithAncestors(XmlPath sourcePath, Element sourceElement) {
        int boundDepth = findDeepestBinding(sourcePath)
                .map(binding -> binding.sourcePath().elementDepth())
                .orElse(0);
        List<ScopeBinding> chain = new ArrayList<>();
        XmlPath currentPath = sourcePath;
        Node currentNode = sourceElement;
        while (currentPath != null && currentPath.elementDepth() > boundDepth && currentNode instanceof Element el) {
            chain.add(new ScopeBinding(currentPath, el));
            currentPath = currentPath.parent().orElse(null);
            currentNode = el.getParentNode();
        }
        Collections.reverse(chain);

        List<ScopeBinding> next = new ArrayList<>(bindings.size() + chain.size());
        next.addAll(bindings);
        next.addAll(chain);
        return new ScopedSourceContext(xmlSupport, next);
    }

    // Returns the most specific active scope that is a prefix of sourcePath so expressions
    // evaluate relative to the innermost repeating parent (falling back to the root element).
    Optional<ScopeBinding> findDeepestBinding(XmlPath sourcePath) {
        ScopeBinding best = null;
        for (ScopeBinding binding : bindings) {
            if (sourcePath.startsWithElements(binding.sourcePath())
                    && (best == null || binding.sourcePath().elementDepth() >= best.sourcePath().elementDepth())) {
                best = binding;
            }
        }
        return Optional.ofNullable(best);
    }

    List<Element> resolveElements(XmlPath elementPath) {
        Optional<ScopeBinding> binding = findDeepestBinding(elementPath);
        if (binding.isEmpty()) {
            return List.of();
        }
        List<String> relative = elementPath.relativeElementSegments(binding.get().sourcePath());
        return xmlSupport.findElements(binding.get().sourceElement(), relative);
    }

    @Override
    public List<String> resolveValues(XmlPath sourcePath) {
        Objects.requireNonNull(sourcePath, "sourcePath must not be null");
        List<Element> elements = resolveElements(sourcePath.elementPath());
        if (elements.isEmpty()) {
            return List.of();
        }
        List<String> values = new ArrayList<>(elements.size());
        for (Element element : elements) {
            xmlSupport.readValue(element, sourcePath.attributeName()).ifPresent(values::add);
        }
        return values;
    }

    record ScopeBinding(XmlPath sourcePath, Element sourceElement) {
    }
}
