package be.essers.services.versioncontrol.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

import java.util.List;
import java.util.Locale;

/**
 * Stateless OAuth2 Resource Server configuration validating Keycloak Bearer JWTs (story 322).
 *
 * <ul>
 *   <li>Public endpoints: Actuator health probes, Prometheus metrics, Swagger/OpenAPI docs.</li>
 *   <li>Protected endpoints: {@code /proposals/**} and {@code /packages/**} require the configured
 *       Keycloak realm role (default {@code analyst}), returning 401 when unauthenticated/invalid
 *       and 403 when authenticated without sufficient permissions.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${auth.enabled:true}")
    private boolean authEnabled;

    @Value("${auth.oidc.issuer-uri:http://localhost:8090/realms/essers-mapping}")
    private String issuerUri;

    @Value("${auth.oidc.jwks-uri:http://localhost:8090/realms/essers-mapping/protocol/openid-connect/certs}")
    private String jwksUri;

    @Value("${auth.oidc.audience:essers-frontend}")
    private String audience;

    @Value("${auth.oidc.required-role:analyst}")
    private String requiredRole;

    @Bean
    @SuppressWarnings("java:S4502") // Stateless Bearer-JWT OAuth2 resource server (no session cookies)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable) // NOSONAR: stateless JWT API without cookie-based sessions
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

        if (!authEnabled) {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }

        String normalizedRole = requiredRole == null ? "" : requiredRole.trim().toUpperCase(Locale.ROOT);

        http
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(
                            "/actuator/health",
                            "/actuator/health/**",
                            "/actuator/prometheus",
                            "/docs",
                            "/swagger-ui/**",
                            "/v3/api-docs/**"
                    ).permitAll();

                    if (normalizedRole.isEmpty()) {
                        auth.requestMatchers("/proposals/**", "/packages/**").authenticated();
                    } else {
                        auth.requestMatchers("/proposals/**", "/packages/**").hasRole(normalizedRole);
                    }
                    auth.anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                );

        return http.build();
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(new KeycloakJwtAuthenticationConverter(audience));
        return converter;
    }

    @Bean
    public JwtDecoder jwtDecoder() {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri).build();
        OAuth2TokenValidator<Jwt> withIssuer = JwtValidators.createDefaultWithIssuer(issuerUri);
        OAuth2TokenValidator<Jwt> audienceValidator = new AudienceOrAzpValidator(audience);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(withIssuer, audienceValidator));
        return decoder;
    }

    static class AudienceOrAzpValidator implements OAuth2TokenValidator<Jwt> {
        private static final OAuth2Error INVALID_AUDIENCE = new OAuth2Error(
                "invalid_token",
                "Token audience does not match this application",
                null
        );

        private final String expectedAudience;

        AudienceOrAzpValidator(String expectedAudience) {
            this.expectedAudience = expectedAudience == null ? "" : expectedAudience.trim();
        }

        @Override
        public OAuth2TokenValidatorResult validate(Jwt token) {
            if (expectedAudience.isEmpty()) {
                return OAuth2TokenValidatorResult.success();
            }
            List<String> aud = token.getAudience();
            if (aud != null && aud.contains(expectedAudience)) {
                return OAuth2TokenValidatorResult.success();
            }
            String azp = token.getClaimAsString("azp");
            if (expectedAudience.equals(azp)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(INVALID_AUDIENCE);
        }
    }
}
