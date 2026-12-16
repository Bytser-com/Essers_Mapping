package be.essers.services.versioncontrol.domain.dto;

/**
 * Details of one version of a package type of a company.
 * {@code activatedAt} and {@code activatedBy} are populated from {@code active.json} for the active version.
 */
public record PackageVersionDto(
        String version,
        boolean isActive,
        String createdAt,
        String createdBy,
        String description,
        String activatedAt,
        String activatedBy
) {
    public PackageVersionDto(String version, boolean isActive, String createdAt, String createdBy, String description) {
        this(version, isActive, createdAt, createdBy, description, null, null);
    }
}
