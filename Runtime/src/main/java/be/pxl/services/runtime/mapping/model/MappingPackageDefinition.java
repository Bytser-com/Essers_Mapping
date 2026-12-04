package be.pxl.services.runtime.mapping.model;

import java.util.List;
import java.util.Objects;

/**
 * Parsed, validated representation of {@code MPackage.json} ready for XML conversion.
 */
public record MappingPackageDefinition(
        String schemaVersion,
        List<MappingRule> rules
) {
    public MappingPackageDefinition {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? "3.0" : schemaVersion.trim();
        Objects.requireNonNull(rules, "rules must not be null");
        rules = List.copyOf(rules);
    }
}
