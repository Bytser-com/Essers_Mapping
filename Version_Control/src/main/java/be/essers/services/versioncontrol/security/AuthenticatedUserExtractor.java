package be.essers.services.versioncontrol.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Extracts a human-readable analyst display name from a verified Keycloak OIDC JWT.
 */
public final class AuthenticatedUserExtractor {

    private AuthenticatedUserExtractor() {
    }

    public static String extractCurrentDisplayName() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            return extractDisplayName(jwt);
        }
        return null;
    }

    public static String extractDisplayName(Jwt jwt) {
        if (jwt == null) {
            return null;
        }
        String name = jwt.getClaimAsString("name");
        if (hasText(name)) {
            return name.trim();
        }
        String username = jwt.getClaimAsString("preferred_username");
        if (hasText(username)) {
            return username.trim();
        }
        String email = jwt.getClaimAsString("email");
        if (hasText(email)) {
            return email.trim();
        }
        String subject = jwt.getSubject();
        return hasText(subject) ? subject.trim() : null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
