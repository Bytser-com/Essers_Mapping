package be.essers.services.versioncontrol.security;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Extracts Keycloak realm roles ({@code realm_access.roles}) and optional client roles
 * ({@code resource_access.<clientId>.roles}) into Spring Security {@code ROLE_*} authorities.
 */
public class KeycloakJwtAuthenticationConverter implements Converter<Jwt, Collection<GrantedAuthority>> {

    private final String clientId;

    public KeycloakJwtAuthenticationConverter(String clientId) {
        this.clientId = clientId == null ? "" : clientId.trim();
    }

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
        Set<GrantedAuthority> authorities = new LinkedHashSet<>();

        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        addRoles(realmAccess, authorities);

        if (!clientId.isEmpty()) {
            Map<String, Object> resourceAccess = jwt.getClaimAsMap("resource_access");
            if (resourceAccess != null && resourceAccess.get(clientId) instanceof Map<?, ?> clientAccess) {
                addRoles(clientAccess, authorities);
            }
        }

        return authorities;
    }

    private void addRoles(Map<?, ?> accessMap, Set<GrantedAuthority> authorities) {
        if (accessMap == null) {
            return;
        }
        Object rawRoles = accessMap.get("roles");
        if (rawRoles instanceof Collection<?> roleCollection) {
            for (Object item : roleCollection) {
                if (item instanceof String role && !role.isBlank()) {
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + role.trim().toUpperCase(Locale.ROOT)));
                }
            }
        }
    }
}
