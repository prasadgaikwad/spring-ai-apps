package dev.prasadgaikwad.springaiapps.observability;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Primary seam for the {@code ai-observability} module (issue #20): tests the DuckDB
 * trace sink write→query path through the public REST contract and exercises the
 * observation capture integration.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("ollama")
class TraceSinkIntegrationTests {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void duckdbProperties(DynamicPropertyRegistry registry) {
        registry.add("trace.duckdb.url", () -> "jdbc:duckdb:" + tempDir.resolve("sink-test-traces.duckdb"));
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    TraceSpanRepository repository;

    @Test
    void recordAndQuerySpans() throws Exception {
        String body = """
                {
                  "traceId": "trace-123",
                  "name": "gen_ai.client.operation",
                  "kind": "CLIENT",
                  "startTime": "%s",
                  "tags": {"model": "llama3.2", "provider": "ollama"}
                }
                """.formatted(Instant.now());

        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value("trace-123"))
                .andExpect(jsonPath("$.name").value("gen_ai.client.operation"))
                .andExpect(jsonPath("$.serviceName").value("ai-observability"));

        mockMvc.perform(get("/api/observability/spans").param("traceId", "trace-123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));

        mockMvc.perform(get("/api/observability/traces"))
                .andExpect(status().isOk());
    }

    @Test
    void recordSpanWithOmittedTagsSucceeds() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"trace-omitted-tags\",\"name\":\"omitted.tags.span\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value("trace-omitted-tags"))
                .andExpect(jsonPath("$.tags").isMap())
                .andExpect(jsonPath("$.tags").isEmpty());

        mockMvc.perform(get("/api/observability/spans").param("traceId", "trace-omitted-tags"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].tags").isEmpty());
    }

    @Test
    void recordSpanWithExplicitNullTagsSucceeds() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"trace-null-tags\",\"name\":\"null.tags.span\",\"tags\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value("trace-null-tags"))
                .andExpect(jsonPath("$.tags").isMap())
                .andExpect(jsonPath("$.tags").isEmpty());

        mockMvc.perform(get("/api/observability/spans").param("traceId", "trace-null-tags"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].tags").isEmpty());
    }

    @Test
    void rejectsBlankSpanName() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"t1\",\"name\":\"  \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void invalidLimitReturnsBadRequest() throws Exception {
        mockMvc.perform(get("/api/observability/spans").param("limit", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid request parameter"))
                .andExpect(jsonPath("$.path").value("/api/observability/spans"));
    }

    @Test
    void unsupportedMethodReturnsMethodNotAllowed() throws Exception {
        mockMvc.perform(put("/api/observability/spans"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value("Method not allowed"));
    }

    @Test
    void malformedJsonReturnsBadRequestWithoutLeakingParserDetail() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Malformed request body"));
    }

    @Test
    void nullTagValueReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"t1\",\"name\":\"span\",\"tags\":{\"model\":null}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("'tags' must not contain null keys or values"));
    }

    @Test
    void malformedTagsObjectReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/observability/spans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"t1\",\"name\":\"span\",\"tags\":\"not-a-map\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void directSaveUsesConfiguredServiceName() {
        Instant now = Instant.now();
        TraceSpan span = this.repository.save("service-name-check", "trace-service", null, "config.span", "SPAN",
                now, now, Map.of(), "OK");

        assertThat(span.id()).isEqualTo("service-name-check");
        assertThat(span.traceId()).isEqualTo("trace-service");
        assertThat(span.serviceName()).isEqualTo("ai-observability");
    }
}
