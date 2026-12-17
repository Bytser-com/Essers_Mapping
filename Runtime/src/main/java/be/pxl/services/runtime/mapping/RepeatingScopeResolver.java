package be.pxl.services.runtime.mapping;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.w3c.dom.Element;

import be.pxl.services.runtime.mapping.TargetTreeBuilder.TargetNodeTemplate;
import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Resolves which source XML path drives repetition for leaf, direct container,
 * and wrapper container nodes in a {@link TargetNodeTemplate} tree.
 *
 * <p>Three repetition shapes exist when building target XML from a source DOM:
 * <ul>
 *   <li><b>Repeating leaf:</b> a target leaf references a repeating source element (e.g.
 *       multiple {@code <Note>} elements mapped to {@code /SHP/NOTE}).</li>
 *   <li><b>Direct container:</b> a target container owns leaf/attribute rules referencing a
 *       repeating source parent (e.g. {@code /SHP/ITEM/QTY} mapped from {@code /Order/Line/Qty}
 *       causes {@code <ITEM>} to repeat once per {@code <Line>}).</li>
 *   <li><b>Wrapper container:</b> a target container has no direct leaf rules of its own, only
 *       child containers sharing a common repeating source ancestor (e.g. {@code <SHIPMENT>}
 *       wrapping both {@code <HEADER>} and {@code <LINES>} under each repeating source
 *       {@code <Delivery>}).</li>
 * </ul>
 */
final class RepeatingScopeResolver {

    private final XmlDocumentSupport xmlSupport;

    RepeatingScopeResolver(XmlDocumentSupport xmlSupport) {
        this.xmlSupport = xmlSupport;
    }

    /**
     * Finds the deepest repeating source element for a target leaf node (including the leaf
     * element itself, so repeated sibling source leaves emit multiple target leaf elements).
     */
    Optional<XmlPath> resolveLeafRepeatingSourcePath(TargetNodeTemplate node, ScopedSourceContext scope) {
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

    /**
     * Resolves the repeating source scope for a target container node: first checks direct leaf
     * rules owned by the container, then falls back to wrapper-container inference when the
     * container only groups child containers.
     */
    Optional<XmlPath> resolveRepeatingSourcePath(TargetNodeTemplate node, ScopedSourceContext scope) {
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
        // When this container also wraps nested child containers (e.g. Delivery -> Line), bind the
        // shallowest repeating ancestor here so child containers can bind the deeper level next.
        // Otherwise bind the deepest repeating ancestor directly at this container.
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
        List<TargetNodeTemplate> sourceBearingChildren = node.sourceBearingChildContainers();
        if (sourceBearingChildren.isEmpty()) {
            return Optional.empty();
        }
        List<Set<XmlPath>> perChildPaths = new ArrayList<>(sourceBearingChildren.size());
        for (TargetNodeTemplate child : sourceBearingChildren) {
            perChildPaths.add(child.subtreeSourcePaths());
        }

        List<XmlPath> commonRepeating = findCommonRepeatingAncestors(perChildPaths, scope);
        if (commonRepeating.isEmpty()) {
            return Optional.empty();
        }
        XmlPath shallowest = commonRepeating.getFirst();
        // Repeat this wrapper when multiple child containers share the repeating ancestor (e.g. a
        // wrapper around HEADER + LINES), or when its tag name matches the repeating source tag.
        if (sourceBearingChildren.size() >= 2 || node.elementName().equals(shallowest.lastElement())) {
            return Optional.of(shallowest);
        }
        // For a single-child wrapper chain (e.g. <ITEMS><ITEM>...</ITEM></ITEMS>), keep the outer
        // collection tag single unless there are more nested repeating levels than wrapper levels.
        int chainDepthBelow = countSingleChildWrapperDepth(sourceBearingChildren.getFirst());
        return commonRepeating.size() > chainDepthBelow
                ? Optional.of(shallowest)
                : Optional.empty();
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
            intersection = retainOrInit(intersection, childCommon);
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
            common = retainOrInit(common, repeating);
            if (common.isEmpty()) {
                return List.of();
            }
        }
        return common == null ? List.of() : common;
    }

    private static List<XmlPath> retainOrInit(List<XmlPath> current, List<XmlPath> incoming) {
        if (current == null) {
            return new ArrayList<>(incoming);
        }
        current.retainAll(incoming);
        return current;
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
        Optional<ScopedSourceContext.ScopeBinding> deepest = scope.findDeepestBinding(sourcePath);
        if (deepest.isEmpty()) {
            return List.of();
        }
        // Exclude the leaf element itself for container checks (unless it is an attribute, whose
        // owning element may repeat); include it when resolving repetition for a target leaf node.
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
            boolean repeatsUnderAnyParent = collectNextGeneration(parents, segment, nextParents);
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

    private boolean collectNextGeneration(List<Element> parents, String segment, List<Element> sink) {
        boolean repeatsUnderAnyParent = false;
        for (Element parent : parents) {
            List<Element> children = xmlSupport.findDirectChildren(parent, segment);
            if (children.size() > 1) {
                repeatsUnderAnyParent = true;
            }
            sink.addAll(children);
        }
        return repeatsUnderAnyParent;
    }
}
