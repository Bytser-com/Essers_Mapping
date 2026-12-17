package be.essers.services.versioncontrol.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KeycloakJwtAuthenticationConverterTest {

    private Jwt buildJwt(Map<String, Object> claims) {
        return new Jwt(
                "token-value",
                Instant.now(),
                Instant.now().plusSeconds(300),
                Map.of("alg", "RS256"),
                claims
        );
    }

    @Test
    @DisplayName("Extracts Keycloak realm_access and resource_access roles into ROLE_* authorities")
    void convertsRealmAndClientRoles() {
        KeycloakJwtAuthenticationConverter converter = new KeycloakJwtAuthenticationConverter("essers-frontend");
        Jwt jwt = buildJwt(Map.of(
                "sub", "user-1",
                "realm_access", Map.of("roles", List.of("analyst")),
                "resource_access", Map.of("essers-frontend", Map.of("roles", List.of("reviewer")))
        ));

        Collection<GrantedAuthority> authorities = converter.convert(jwt);
        assertThat(authorities)
                .extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_ANALYST", "ROLE_REVIEWER");
    }

    @Test
    @DisplayName("Extracts display name with fallback chain name -> preferred_username -> email -> sub")
    void extractsDisplayNameWithFallbacks() {
        assertThat(AuthenticatedUserExtractor.extractDisplayName(
                buildJwt(Map.of("sub", "s1", "name", "Lotte Verhoeven", "preferred_username", "lotte"))
        )).isEqualTo("Lotte Verhoeven");

        assertThat(AuthenticatedUserExtractor.extractDisplayName(
                buildJwt(Map.of("sub", "s1", "preferred_username", "lotte.v"))
        )).isEqualTo("lotte.v");

        assertThat(AuthenticatedUserExtractor.extractDisplayName(
                buildJwt(Map.of("sub", "s1", "email", "lotte@essers.com"))
        )).isEqualTo("lotte@essers.com");

        assertThat(AuthenticatedUserExtractor.extractDisplayName(
                buildJwt(Map.of("sub", "s1"))
        )).isEqualTo("s1");

        assertThat(AuthenticatedUserExtractor.extractDisplayName(null)).isNull();
    }

    @Test
    @DisplayName("Validates matching aud or azp claim and rejects mismatched audience")
    void validatesAudienceOrAzp() {
        SecurityConfig.AudienceOrAzpValidator validator = new SecurityConfig.AudienceOrAzpValidator("essers-frontend");

        assertThat(validator.validate(buildJwt(Map.of("sub", "s1", "aud", List.of("essers-frontend")))).hasErrors()).isFalse();
        assertThat(validator.validate(buildJwt(Map.of("sub", "s1", "azp", "essers-frontend"))).hasErrors()).isFalse();
        assertThat(validator.validate(buildJwt(Map.of("sub", "s1", "azp", "other-client"))).hasErrors()).isTrue();
    }
}
