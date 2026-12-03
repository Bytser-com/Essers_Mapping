package be.pxl.services.runtime.mapping;

import java.util.List;
import java.util.Optional;

import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Read-only lookup contract for resolving source XML values within the active repeating scope.
 */
@FunctionalInterface
public interface SourceXmlContext {

    /**
     * Resolve all matching values for {@code sourcePath} relative to the current scope
     * (falling back to enclosing scopes or document root when {@code sourcePath} lies outside
     * the current repeating element). Returns an empty list if not present.
     */
    List<String> resolveValues(XmlPath sourcePath);

    default Optional<String> resolveFirstValue(XmlPath sourcePath) {
        List<String> values = resolveValues(sourcePath);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }
}
