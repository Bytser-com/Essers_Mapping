package be.pxl.services.runtime.mapping;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Builds a deterministic target XML DOM tree from normalized {@link MappingRule} entries,
 * resolving single, repeating, and nested repeating source scopes against the parsed input DOM.
 */
public class TargetTreeBuilder {

    private final XmlDocumentSupport xmlSupport;

    public TargetTreeBuilder(XmlDocumentSupport xmlSupport) {
        this.xmlSupport = Objects.requireNonNull(xmlSupport, "xmlSupport must not be null");
    }

    public TargetNodeTemplate buildTemplate(List<MappingRule> rules) {
        if (rules == null || rules.isEmpty()) {
            throw new InvalidMappingPackageException("Mapping package must contain at least one target mapping rule");
        }
        String rootElementName = rules.getFirst().targetPath().rootElement();
        TargetNodeTemplate root = new TargetNodeTemplate(
                rootElementName,
                XmlPath.ofElements(List.of(rootElementName)));

        for (MappingRule rule : rules) {
            String ruleRoot = rule.targetPath().rootElement();
            if (!rootElementName.equals(ruleRoot)) {
                throw new InvalidMappingPackageException(
                        "Mapping rules contain conflicting target root elements: "
                                + rootElementName + " vs " + ruleRoot);
            }
            insertRule(root, rule);
        }
        return root;
    }

    public Document buildTargetDocument(
            Document sourceDocument,
            List<MappingRule> rules,
            ExpressionEvaluator expressionEvaluator) {
        Objects.requireNonNull(sourceDocument, "sourceDocument must not be null");
        Objects.requireNonNull(expressionEvaluator, "expressionEvaluator must not be null");

        TargetNodeTemplate rootTemplate = buildTemplate(rules);
        Document targetDocument = xmlSupport.newEmptyDocument();
        ScopedSourceContext rootContext = ScopedSourceContext.fromDocument(xmlSupport, sourceDocument);

        emitRootElement(targetDocument, rootTemplate, rootContext, expressionEvaluator);
        return targetDocument;
    }

    private void insertRule(TargetNodeTemplate root, MappingRule rule) {
        XmlPath targetPath = rule.targetPath();
        List<String> segments = targetPath.elementSegments();
        TargetNodeTemplate current = root;
        for (int i = 1; i < segments.size(); i++) {
            String segment = segments.get(i);
            TargetNodeTemplate parent = current;
            current = parent.childElements.computeIfAbsent(
                    segment,
                    name -> new TargetNodeTemplate(name, parent.targetPath.childElement(name)));
        }
        if (targetPath.isAttribute()) {
            String attrName = targetPath.attributeName().orElseThrow();
            current.attributeRules.put(attrName, rule);
        } else {
            current.leafRules.add(rule);
        }
    }

    private void emitRootElement(
            Document targetDoc,
            TargetNodeTemplate rootNode,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Element rootElement = targetDoc.createElement(rootNode.elementName);
        targetDoc.appendChild(rootElement);
        applyAttributes(rootElement, rootNode, scope, evaluator);

        if (rootNode.isLeaf()) {
            if (!rootNode.leafRules.isEmpty()) {
                MappingRule firstRule = rootNode.leafRules.getFirst();
                String text = evaluator.evaluateSingle(firstRule.expression(), firstRule.dataType(), scope)
                        .orElse("");
                setTextIfNonEmpty(rootElement, text);
            }
            return;
        }
        for (TargetNodeTemplate child : rootNode.childElements.values()) {
            emitNode(targetDoc, rootElement, child, scope, evaluator);
        }
    }

    private void emitNode(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        if (node.isLeaf()) {
            emitLeafNode(targetDoc, parentElement, node, scope, evaluator);
        } else {
            emitContainerNode(targetDoc, parentElement, node, scope, evaluator);
        }
    }

    private void emitLeafNode(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Optional<XmlPath> leafRepeatPath = resolveLeafRepeatingSourcePath(node, scope);
        if (leafRepeatPath.isPresent()) {
            XmlPath repeatPath = leafRepeatPath.get();
            for (Element sourceElement : scope.resolveElements(repeatPath)) {
                ScopedSourceContext itemScope = scope.pushWithAncestors(repeatPath, sourceElement);
                emitSingleScopedLeaf(targetDoc, parentElement, node, itemScope, evaluator);
            }
            return;
        }
        emitSingleScopedLeaf(targetDoc, parentElement, node, scope, evaluator);
    }

    private void emitSingleScopedLeaf(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        if (node.leafRules.isEmpty()) {
            Element element = targetDoc.createElement(node.elementName);
            applyAttributes(element, node, scope, evaluator);
            parentElement.appendChild(element);
            return;
        }
        for (MappingRule rule : node.leafRules) {
            List<String> values = evaluator.evaluateValues(rule.expression(), rule.dataType(), scope);
            if (values.isEmpty()) {
                Element emptyElement = targetDoc.createElement(node.elementName);
                applyAttributes(emptyElement, node, scope, evaluator);
                parentElement.appendChild(emptyElement);
            } else {
                for (String value : values) {
                    Element element = targetDoc.createElement(node.elementName);
                    setTextIfNonEmpty(element, value);
                    applyAttributes(element, node, scope, evaluator);
                    parentElement.appendChild(element);
                }
            }
        }
    }

    private Optional<XmlPath> resolveLeafRepeatingSourcePath(TargetNodeTemplate node, ScopedSourceContext scope) {
        Set<XmlPath> leafSourcePaths = node.ownSourcePaths();
        if (leafSourcePaths.isEmpty()) {
            return Optional.empty();
        }
        Set<XmlPath> deepestPerPath = new LinkedHashSet<>();
        for (XmlPath sourcePath : leafSourcePaths) {
            List<XmlPath> repeating = repeatingAncestors(sourcePath, scope, true);
            if (!repeating.isEmpty()) {
                deepestPerPath.add(repeating.getLast());
            }
        }
        return deepestPerPath.stream()
                .max(Comparator.comparingInt(XmlPath::elementDepth));
    }

    private void emitContainerNode(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Optional<XmlPath> repeatingPath = resolveRepeatingSourcePath(node, scope);
        if (repeatingPath.isPresent()) {
            XmlPath sourceRepeatPath = repeatingPath.get();
            List<Element> matchingSourceElements = scope.resolveElements(sourceRepeatPath);
            for (Element sourceElement : matchingSourceElements) {
                ScopedSourceContext childScope = scope.pushWithAncestors(sourceRepeatPath, sourceElement);
                populateContainer(targetDoc, parentElement, node, childScope, evaluator);
            }
            return;
        }
        populateContainer(targetDoc, parentElement, node, scope, evaluator);
    }

    private void populateContainer(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Element containerElement = targetDoc.createElement(node.elementName);
        applyAttributes(containerElement, node, scope, evaluator);
        if (!node.leafRules.isEmpty()) {
            MappingRule firstRule = node.leafRules.getFirst();
            String text = evaluator.evaluateSingle(firstRule.expression(), firstRule.dataType(), scope)
                    .orElse("");
            setTextIfNonEmpty(containerElement, text);
        }
        parentElement.appendChild(containerElement);
        for (TargetNodeTemplate child : node.childElements.values()) {
            emitNode(targetDoc, containerElement, child, scope, evaluator);
        }
    }

    private void applyAttributes(
            Element element,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        for (Map.Entry<String, MappingRule> entry : node.attributeRules.entrySet()) {
            MappingRule rule = entry.getValue();
            String value = evaluator.evaluateSingle(rule.expression(), rule.dataType(), scope).orElse("");
            element.setAttribute(entry.getKey(), value);
        }
    }

    private Optional<XmlPath> resolveRepeatingSourcePath(TargetNodeTemplate node, ScopedSourceContext scope) {
        Set<XmlPath> directSourcePaths = node.directSourcePaths();
        if (!directSourcePaths.isEmpty()) {
            Optional<XmlPath> directMatch = resolveDirectRepeatingSourcePath(node, directSourcePaths, scope);
            if (directMatch.isPresent()) {
                return directMatch;
            }
        }
        return resolveWrapperRepeatingSourcePath(node, scope);
    }

    private Optional<XmlPath> resolveDirectRepeatingSourcePath(
            TargetNodeTemplate node,
            Set<XmlPath> directSourcePaths,
            ScopedSourceContext scope) {
        boolean hasChildContainers = !node.sourceBearingChildContainers().isEmpty();
        Set<XmlPath> candidates = new LinkedHashSet<>();
        for (XmlPath sourcePath : directSourcePaths) {
            List<XmlPath> repeating = repeatingAncestors(sourcePath, scope, false);
            if (!repeating.isEmpty()) {
                candidates.add(hasChildContainers ? repeating.getFirst() : repeating.getLast());
            }
        }
        Comparator<XmlPath> depthOrder = Comparator.comparingInt(XmlPath::elementDepth);
        return hasChildContainers
                ? candidates.stream().min(depthOrder)
                : candidates.stream().max(depthOrder);
    }

    private Optional<XmlPath> resolveWrapperRepeatingSourcePath(
            TargetNodeTemplate node,
            ScopedSourceContext scope) {
        List<TargetNodeTemplate> sourceBearingChildren = new ArrayList<>();
        List<Set<XmlPath>> perChildPaths = new ArrayList<>();
        for (TargetNodeTemplate child : node.childElements.values()) {
            if (!child.isLeaf()) {
                Set<XmlPath> subtreePaths = child.subtreeSourcePaths();
                if (!subtreePaths.isEmpty()) {
                    sourceBearingChildren.add(child);
                    perChildPaths.add(subtreePaths);
                }
            }
        }
        if (perChildPaths.isEmpty()) {
            return Optional.empty();
        }

        List<XmlPath> commonRepeating = findCommonRepeatingAncestors(perChildPaths, scope);
        if (commonRepeating.isEmpty()) {
            return Optional.empty();
        }
        XmlPath shallowest = commonRepeating.getFirst();
        if (sourceBearingChildren.size() >= 2) {
            return Optional.of(shallowest);
        }
        if (node.elementName.equals(shallowest.lastElement())) {
            return Optional.of(shallowest);
        }
        int chainDepthBelow = countSingleChildWrapperDepth(sourceBearingChildren.getFirst());
        if (commonRepeating.size() > chainDepthBelow) {
            return Optional.of(shallowest);
        }
        return Optional.empty();
    }

    private List<XmlPath> findCommonRepeatingAncestors(
            List<Set<XmlPath>> perChildPaths,
            ScopedSourceContext scope) {
        List<XmlPath> intersection = null;
        for (Set<XmlPath> childPaths : perChildPaths) {
            List<XmlPath> childCommon = intersectRepeatingPaths(childPaths, scope);
            if (childCommon.isEmpty()) {
                return List.of();
            }
            if (intersection == null) {
                intersection = new ArrayList<>(childCommon);
            } else {
                intersection.retainAll(childCommon);
            }
            if (intersection.isEmpty()) {
                return List.of();
            }
        }
        return intersection == null ? List.of() : intersection;
    }

    private List<XmlPath> intersectRepeatingPaths(Set<XmlPath> paths, ScopedSourceContext scope) {
        List<XmlPath> common = null;
        for (XmlPath path : paths) {
            List<XmlPath> repeating = repeatingAncestors(path, scope, false);
            if (repeating.isEmpty()) {
                continue;
            }
            if (common == null) {
                common = new ArrayList<>(repeating);
            } else {
                common.retainAll(repeating);
            }
            if (common.isEmpty()) {
                return List.of();
            }
        }
        return common == null ? List.of() : common;
    }

    private int countSingleChildWrapperDepth(TargetNodeTemplate start) {
        int depth = 1;
        TargetNodeTemplate current = start;
        while (current.directSourcePaths().isEmpty()) {
            List<TargetNodeTemplate> nextContainers = current.sourceBearingChildContainers();
            if (nextContainers.size() != 1) {
                break;
            }
            depth++;
            current = nextContainers.getFirst();
        }
        return depth;
    }

    /**
     * Identifies genuinely repeating source segments using per-parent multiplicity
     * (a child level only counts as repeating if at least one parent instance contains > 1 matching children).
     */
    private List<XmlPath> repeatingAncestors(XmlPath sourcePath, ScopedSourceContext scope, boolean includeSelf) {
        Optional<ScopeBinding> deepest = scope.findDeepestBinding(sourcePath);
        if (deepest.isEmpty()) {
            return List.of();
        }
        int boundDepth = deepest.get().sourcePath().elementDepth();
        int maxDepth = (includeSelf || sourcePath.isAttribute())
                ? sourcePath.elementDepth()
                : sourcePath.elementDepth() - 1;
        if (maxDepth <= boundDepth) {
            return List.of();
        }

        List<String> segments = sourcePath.elementSegments();
        List<XmlPath> result = new ArrayList<>();
        List<Element> parents = List.of(deepest.get().sourceElement());

        for (int depth = boundDepth + 1; depth <= maxDepth; depth++) {
            String segment = segments.get(depth - 1);
            List<Element> nextParents = new ArrayList<>();
            boolean repeatsUnderAnyParent = false;

            for (Element parent : parents) {
                List<Element> children = xmlSupport.findDirectChildren(parent, segment);
                if (children.size() > 1) {
                    repeatsUnderAnyParent = true;
                }
                nextParents.addAll(children);
            }
            if (nextParents.isEmpty()) {
                break;
            }
            if (repeatsUnderAnyParent) {
                result.add(XmlPath.ofElements(segments.subList(0, depth)));
            }
            parents = nextParents;
        }
        return result;
    }

    private static void setTextIfNonEmpty(Element element, String value) {
        if (value != null && !value.isEmpty()) {
            element.setTextContent(value);
        }
    }

    /**
     * Tree node representing a target XML element in rule insertion order.
     */
    public static final class TargetNodeTemplate {

        private final String elementName;
        private final XmlPath targetPath;
        private final Map<String, MappingRule> attributeRules = new LinkedHashMap<>();
        private final Map<String, TargetNodeTemplate> childElements = new LinkedHashMap<>();
        private final List<MappingRule> leafRules = new ArrayList<>();

        TargetNodeTemplate(String elementName, XmlPath targetPath) {
            this.elementName = elementName;
            this.targetPath = targetPath;
        }

        public String elementName() {
            return elementName;
        }

        public XmlPath targetPath() {
            return targetPath;
        }

        public Map<String, MappingRule> attributeRules() {
            return Collections.unmodifiableMap(attributeRules);
        }

        public Map<String, TargetNodeTemplate> childElements() {
            return Collections.unmodifiableMap(childElements);
        }

        public List<MappingRule> leafRules() {
            return List.copyOf(leafRules);
        }

        public boolean isLeaf() {
            return childElements.isEmpty();
        }

        Set<XmlPath> ownSourcePaths() {
            Set<XmlPath> paths = new LinkedHashSet<>();
            collectRuleSourcePaths(attributeRules.values(), paths);
            collectRuleSourcePaths(leafRules, paths);
            return paths;
        }

        Set<XmlPath> directSourcePaths() {
            Set<XmlPath> paths = ownSourcePaths();
            for (TargetNodeTemplate child : childElements.values()) {
                if (child.isLeaf()) {
                    collectRuleSourcePaths(child.attributeRules.values(), paths);
                    collectRuleSourcePaths(child.leafRules, paths);
                }
            }
            return paths;
        }

        Set<XmlPath> subtreeSourcePaths() {
            Set<XmlPath> paths = new LinkedHashSet<>();
            collectSubtreeSourcePaths(paths);
            return paths;
        }

        List<TargetNodeTemplate> sourceBearingChildContainers() {
            List<TargetNodeTemplate> result = new ArrayList<>();
            for (TargetNodeTemplate child : childElements.values()) {
                if (!child.isLeaf() && !child.subtreeSourcePaths().isEmpty()) {
                    result.add(child);
                }
            }
            return result;
        }

        private void collectSubtreeSourcePaths(Set<XmlPath> sink) {
            collectRuleSourcePaths(attributeRules.values(), sink);
            collectRuleSourcePaths(leafRules, sink);
            for (TargetNodeTemplate child : childElements.values()) {
                child.collectSubtreeSourcePaths(sink);
            }
        }

        private static void collectRuleSourcePaths(Collection<MappingRule> rules, Set<XmlPath> sink) {
            for (MappingRule rule : rules) {
                rule.expression().collectSourcePaths(sink);
            }
        }
    }

    private record ScopeBinding(XmlPath sourcePath, Element sourceElement) {
    }

    private static final class ScopedSourceContext implements SourceXmlContext {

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

        ScopedSourceContext pushWithAncestors(XmlPath sourcePath, Element sourceElement) {
            int boundDepth = findDeepestBinding(sourcePath)
                    .map(b -> b.sourcePath().elementDepth())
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
    }
}
