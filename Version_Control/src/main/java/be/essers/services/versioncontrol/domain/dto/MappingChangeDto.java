package be.essers.services.versioncontrol.domain.dto;

/**
 * One changed mapping between two versions of a package, identified by its target_path.
 * {@code oldValue} is null for a mapping that was added, {@code newValue} is null for one that was removed.
 */
public record MappingChangeDto(
        String mapping,
        String oldValue,
        String newValue
) {
}
