package be.essers.services.versioncontrol.security;

import be.essers.services.versioncontrol.domain.dto.MappingPackageOverviewDto;
import be.essers.services.versioncontrol.service.PackageStorageService;
import be.essers.services.versioncontrol.service.ProposalStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class SecurityConfigTest {

    @Autowired
    private WebApplicationContext context;

    @MockitoBean
    private PackageStorageService packageStorageService;

    @MockitoBean
    private ProposalStorageService proposalStorageService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    @DisplayName("Actuator health endpoint remains public without authentication")
    void actuatorHealthIsPublic() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Unauthenticated requests to protected endpoints return 401 Unauthorized")
    void unauthenticatedRequestsReturn401() throws Exception {
        mockMvc.perform(get("/packages"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/proposals"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(put("/packages/active")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"nouryon\",\"packageType\":\"inbound\",\"version\":\"v1\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Authenticated user without analyst role receives 403 Forbidden")
    void authenticatedWithoutAnalystRoleReturns403() throws Exception {
        mockMvc.perform(get("/packages")
                        .with(jwt()
                                .jwt(builder -> builder
                                        .subject("viewer-1")
                                        .claim("name", "Bezoeker B")
                                        .claim("realm_access", Map.of("roles", List.of("viewer"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_VIEWER"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/proposals")
                        .with(jwt()
                                .jwt(builder -> builder
                                        .subject("viewer-1")
                                        .claim("realm_access", Map.of("roles", List.of())))
                                .authorities()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Authorized analyst succeeds and PUT /packages/active uses JWT identity over request body")
    void authorizedAnalystSucceedsAndUsesJwtIdentity() throws Exception {
        MappingPackageOverviewDto dto = new MappingPackageOverviewDto(
                "nouryon", "v2", "2026-12-15T12:00:00Z", "Robbe K.", "Nouryon", "inbound",
                "v2", "2026-12-15T12:05:00Z", "Robbe K."
        );
        when(packageStorageService.listPackages(null)).thenReturn(List.of(dto));
        when(packageStorageService.setActivePackage("nouryon", "inbound", "v2", "Robbe K.")).thenReturn(dto);

        mockMvc.perform(get("/packages")
                        .with(jwt()
                                .jwt(builder -> builder
                                        .subject("analyst-1")
                                        .claim("name", "Robbe K.")
                                        .claim("preferred_username", "robbe.k")
                                        .claim("realm_access", Map.of("roles", List.of("analyst"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk());

        mockMvc.perform(put("/packages/active")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"nouryon\",\"packageType\":\"inbound\",\"version\":\"v2\",\"updatedBy\":\"spoofed-user\"}")
                        .with(jwt()
                                .jwt(builder -> builder
                                        .subject("analyst-1")
                                        .claim("name", "Robbe K.")
                                        .claim("preferred_username", "robbe.k")
                                        .claim("realm_access", Map.of("roles", List.of("analyst"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk());

        verify(packageStorageService).setActivePackage(eq("nouryon"), eq("inbound"), eq("v2"), eq("Robbe K."));
    }
}
