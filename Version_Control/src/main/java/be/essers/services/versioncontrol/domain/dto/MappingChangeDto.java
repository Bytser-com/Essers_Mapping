package be.essers.services.versioncontrol.domain.dto;

/**
 * One changed mapping between two versions of a package: {@code mapping} is the source_path,
 * {@code oldValue} and {@code newValue} are its target_path in the previous and the current version.
 * When a source_path maps to several target_paths, the value holds all of them sorted and joined with ", ".
 * {@code oldValue} is null for a mapping that was added, {@code newValue} is null for one that was removed.
 */
public record MappingChangeDto(
        String mapping,
        String oldValue,
        String newValue
) {
}
