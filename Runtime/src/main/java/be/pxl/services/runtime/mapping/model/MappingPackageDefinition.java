package be.pxl.services.runtime.mapping.model;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Parsed, validated representation of {@code MPackage.json} ready for interface conversion.
 *
 * <p>{@code inputFormat} is optional (populated from {@code meta.input_format}, e.g. {@code "xml"},
 * {@code "edi"}, {@code "pdf"}); when {@code null}, converters fall back to inspecting the incoming
 * file metadata (such as its filename extension).
 */
public record MappingPackageDefinition(
        String schemaVersion,
        String inputFormat,
        List<MappingRule> rules
) {
    public MappingPackageDefinition {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? "3.0" : schemaVersion.trim();
        inputFormat = (inputFormat == null || inputFormat.isBlank())
                ? null
                : inputFormat.trim().toLowerCase(Locale.ROOT);
        Objects.requireNonNull(rules, "rules must not be null");
        rules = List.copyOf(rules);
    }

    public MappingPackageDefinition(String schemaVersion, List<MappingRule> rules) {
        this(schemaVersion, null, rules);
    }
}
