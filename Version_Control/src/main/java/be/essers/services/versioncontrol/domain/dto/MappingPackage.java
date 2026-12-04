package be.essers.services.versioncontrol.domain.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Objects;

/**
 * A mapping package (MPackage.json): the {@code meta} block and the {@code mappings}
 * (pairs of {@code source_path} / {@code target_path}).
 *
 * <pre>
 * {
 *   "schema_version": "1.0",
 *   "meta": {
 *     "client_name": "nouryon",
 *     "package_version": "1.0.0",
 *     "package_type": "inbound",
 *     "date_created": "2024-06-19T12:00:00Z",
 *     "user_created": "analist_a",
 *     "description": "..."
 *   },
 *   "mappings": [ ... ]
 * }
 * </pre>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MappingPackage(
        @JsonProperty("schema_version")
        @JsonAlias("schemaVersion")
        String schemaVersion,

        @JsonProperty("meta")
        @JsonAlias("metadata")
        Meta meta,

        @JsonProperty("mappings")
        List<Mapping> mappings
) {

    // Missing "mappings" or null entries must not make the meta block unreadable
    public MappingPackage {
        mappings = mappings != null ? mappings.stream().filter(Objects::nonNull).toList() : List.of();
    }

    /**
     * One mapping rule: the {@code target_path} gets its value from {@code source_path} (may be null).
     * When comparing versions a mapping is identified by its {@code source_path} and its value is the
     * {@code target_path}; mappings without {@code source_path} are not compared.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Mapping(
            @JsonProperty("source_path")
            @JsonAlias("sourcePath")
            String sourcePath,

            @JsonProperty("target_path")
            @JsonAlias("targetPath")
            String targetPath
    ) {
    }

    /**
     * The {@code meta} block of a mapping package.
     * {@code company} (the SFTP folder) is not part of it, it comes from the directory structure.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Meta(
            @JsonProperty("client_name")
            @JsonAlias({"clientName", "customer", "company"})
            String clientName,

            @JsonProperty("package_version")
            @JsonAlias({"packageVersion", "version"})
            String packageVersion,

            @JsonProperty("package_type")
            @JsonAlias({"packageType", "proposal_type", "type"})
            String packageType,

            @JsonProperty("date_created")
            @JsonAlias({"dateCreated", "created_at", "createdDate"})
            String dateCreated,

            @JsonProperty("user_created")
            @JsonAlias({"userCreated", "created_by", "createdBy"})
            String userCreated,

            @JsonProperty("description")
            String description
    ) {
        public Meta {
            packageType = (packageType != null) ? packageType.toLowerCase() : null;
        }
    }
}
