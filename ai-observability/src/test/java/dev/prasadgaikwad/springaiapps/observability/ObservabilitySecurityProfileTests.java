package dev.prasadgaikwad.springaiapps.observability;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies the opt-in security profile restricts observability APIs and actuator endpoints.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({ "ollama", "security" })
class ObservabilitySecurityProfileTests {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void duckdbProperties(DynamicPropertyRegistry registry) {
        registry.add("trace.duckdb.url", () -> "jdbc:duckdb:" + tempDir.resolve("security-test-traces.duckdb"));
    }

    @Autowired
    MockMvc mockMvc;

    @Test
    void spansEndpointRequiresCredentials() throws Exception {
        mockMvc.perform(get("/api/observability/spans"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/observability/spans")
                        .header("X-API-Key", "local-demo-key"))
                .andExpect(status().isOk());
    }

    @Test
    void pingRemainsReachable() throws Exception {
        mockMvc.perform(get("/api/observability/ping"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
    }

    @Test
    void actuatorExposesOnlyHealthAndInfoWithoutDetailsAndDisablesMetrics() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist());

        mockMvc.perform(get("/actuator/info"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(result -> assertThat(result.getResponse().getStatus())
                        .isGreaterThanOrEqualTo(400));
    }
}
