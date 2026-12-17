package be.essers.services.versioncontrol.domain.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Single activation event recorded in {@code /Packages/<company>/active-history.json}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ActiveHistoryEntry(
        @JsonProperty("version")
        String version,

        @JsonProperty("previous_version")
        @JsonAlias("previousVersion")
        String previousVersion,

        @JsonProperty("activated_at")
        @JsonAlias("activatedAt")
        String activatedAt,

        @JsonProperty("activated_by")
        @JsonAlias("activatedBy")
        String activatedBy
) {
}
