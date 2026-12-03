package be.essers.services.versioncontrol.domain.dto;

import java.util.List;

/**
 * Details of one version of a package type with the mapping changes compared to the previous version.
 * {@code previousVersion} is null for the first version; all its mappings are then listed as added.
 */
public record PackageVersionDetailDto(
        String version,
        boolean isActive,
        String createdAt,
        String createdBy,
        String description,
        String previousVersion,
        List<MappingChangeDto> changes
) {
}
