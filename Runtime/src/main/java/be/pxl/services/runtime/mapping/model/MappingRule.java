package be.pxl.services.runtime.mapping.model;

import java.util.Objects;

/**
 * Single normalized mapping rule targeting one XML path (after skipping {@code 1:0} rules
 * and expanding {@code 1:N}/{@code COMPOSITE} {@code target_paths} lists).
 */
public record MappingRule(
        String mappingType,
        XmlPath targetPath,
        DataType dataType,
        MappingExpression expression
) {
    public MappingRule {
        mappingType = (mappingType == null || mappingType.isBlank()) ? "1:1" : mappingType.trim();
        Objects.requireNonNull(targetPath, "targetPath must not be null");
        dataType = dataType != null ? dataType : DataType.STRING;
        Objects.requireNonNull(expression, "expression must not be null");
    }
}
