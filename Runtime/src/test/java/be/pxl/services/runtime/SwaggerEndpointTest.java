package be.pxl.services.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "runtime.poller.enabled=false")
class SwaggerEndpointTest {

    @Autowired
    private WebApplicationContext context;

    @Test
    @DisplayName("Swagger endpoints respond in default/development environment")
    void swaggerAvailableInDevelopment() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        mvc.perform(get("/docs"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/swagger-ui/index.html"));
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/actuator/health")));
        mvc.perform(get("/swagger"))
                .andExpect(status().isNotFound());
    }

    @Nested
    @SpringBootTest
    @TestPropertySource(properties = { "ENVIRONMENT=testing", "runtime.poller.enabled=false" })
    class TestingSwaggerTest {
        @Autowired
        private WebApplicationContext testingContext;

        @Test
        @DisplayName("Swagger endpoints respond when ENVIRONMENT is testing")
        void swaggerEnabledInTesting() throws Exception {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(testingContext).build();
            mvc.perform(get("/docs"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Location", "/swagger-ui/index.html"));
            mvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
            mvc.perform(get("/swagger")).andExpect(status().isNotFound());
        }
    }

    @Nested
    @SpringBootTest
    @TestPropertySource(properties = { "ENVIRONMENT=production", "SWAGGER_ENABLED=true", "runtime.poller.enabled=false" })
    class ProductionSwaggerTest {
        @Autowired
        private WebApplicationContext productionContext;

        @Test
        @DisplayName("Swagger endpoints return 404 when ENVIRONMENT is production")
        void swaggerDisabledInProduction() throws Exception {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(productionContext).build();
            mvc.perform(get("/swagger")).andExpect(status().isNotFound());
            mvc.perform(get("/docs")).andExpect(status().isNotFound());
            mvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        }
    }

    @Nested
    @SpringBootTest
    @TestPropertySource(properties = { "ENVIRONMENT=staging", "runtime.poller.enabled=false" })
    class StagingSwaggerTest {
        @Autowired
        private WebApplicationContext stagingContext;

        @Test
        @DisplayName("Swagger endpoints return 404 when ENVIRONMENT is staging")
        void swaggerDisabledInStaging() throws Exception {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(stagingContext).build();
            mvc.perform(get("/swagger")).andExpect(status().isNotFound());
            mvc.perform(get("/docs")).andExpect(status().isNotFound());
            mvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        }
    }
}
