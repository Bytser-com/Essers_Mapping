package be.pxl.services.runtime.mapping;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Builds a deterministic target XML DOM tree from normalized {@link MappingRule} entries,
 * resolving single, repeating, and nested repeating source scopes against the parsed input DOM.
 */
public class TargetTreeBuilder {

    private final XmlDocumentSupport xmlSupport;
    private final RepeatingScopeResolver scopeResolver;

    public TargetTreeBuilder(XmlDocumentSupport xmlSupport) {
        this.xmlSupport = Objects.requireNonNull(xmlSupport, "xmlSupport must not be null");
        this.scopeResolver = new RepeatingScopeResolver(this.xmlSupport);
    }

    /**
     * Folds a flat list of {@link MappingRule} entries into a deterministic target XML tree
     * template preserving rule insertion order (via {@link LinkedHashMap}). The compiled template
     * is stateless and cached per package definition in {@link XmlConversionEngine}.
     */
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
        TargetNodeTemplate rootTemplate = buildTemplate(rules);
        return buildTargetDocument(sourceDocument, rootTemplate, expressionEvaluator);
    }

    /**
     * Evaluates a pre-compiled {@link TargetNodeTemplate} against {@code sourceDocument} to build
     * the target H. Essers XML DOM tree, expanding repeating source scopes along the way.
     */
    public Document buildTargetDocument(
            Document sourceDocument,
            TargetNodeTemplate rootTemplate,
            ExpressionEvaluator expressionEvaluator) {
        Objects.requireNonNull(sourceDocument, "sourceDocument must not be null");
        Objects.requireNonNull(rootTemplate, "rootTemplate must not be null");
        Objects.requireNonNull(expressionEvaluator, "expressionEvaluator must not be null");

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
            applyFirstLeafText(rootElement, rootNode, scope, evaluator);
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

    // Emits a leaf element, repeating it once per matching source element when its own rules
    // reference a repeating source path not yet bound by an enclosing container scope.
    private void emitLeafNode(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Optional<XmlPath> leafRepeatPath = scopeResolver.resolveLeafRepeatingSourcePath(node, scope);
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
            appendLeafElement(targetDoc, parentElement, node, scope, evaluator, null);
            return;
        }
        for (MappingRule rule : node.leafRules) {
            List<String> values = evaluator.evaluateValues(rule.expression(), rule.dataType(), scope);
            if (values.isEmpty()) {
                appendLeafElement(targetDoc, parentElement, node, scope, evaluator, null);
            } else {
                for (String value : values) {
                    appendLeafElement(targetDoc, parentElement, node, scope, evaluator, value);
                }
            }
        }
    }

    private void appendLeafElement(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator,
            String value) {
        Element element = targetDoc.createElement(node.elementName);
        setTextIfNonEmpty(element, value);
        applyAttributes(element, node, scope, evaluator);
        parentElement.appendChild(element);
    }

    // Emits a container element once per matched repeating source instance (pushing each source
    // element onto the scope stack so all descendant rules stay aligned to that same instance),
    // or once under the current scope when no new repeating source level applies.
    private void emitContainerNode(
            Document targetDoc,
            Element parentElement,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        Optional<XmlPath> repeatingPath = scopeResolver.resolveRepeatingSourcePath(node, scope);
        if (repeatingPath.isPresent()) {
            XmlPath sourceRepeatPath = repeatingPath.get();
            for (Element sourceElement : scope.resolveElements(sourceRepeatPath)) {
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
        applyFirstLeafText(containerElement, node, scope, evaluator);
        parentElement.appendChild(containerElement);
        for (TargetNodeTemplate child : node.childElements.values()) {
            emitNode(targetDoc, containerElement, child, scope, evaluator);
        }
    }

    private void applyFirstLeafText(
            Element element,
            TargetNodeTemplate node,
            ScopedSourceContext scope,
            ExpressionEvaluator evaluator) {
        if (!node.leafRules.isEmpty()) {
            MappingRule firstRule = node.leafRules.getFirst();
            String text = evaluator.evaluateSingle(firstRule.expression(), firstRule.dataType(), scope)
                    .orElse("");
            setTextIfNonEmpty(element, text);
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

        /** Source paths referenced directly on this node's own attributes and leaf rules. */
        Set<XmlPath> ownSourcePaths() {
            Set<XmlPath> paths = new LinkedHashSet<>();
            collectRuleSourcePaths(attributeRules.values(), paths);
            collectRuleSourcePaths(leafRules, paths);
            return paths;
        }

        /** Source paths referenced by this node itself or its immediate leaf children (excluding nested containers). */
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

        /** All source paths referenced anywhere in this node's entire target subtree. */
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
}
