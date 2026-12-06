package dev.prasadgaikwad.springaiapps.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

/**
 * Context-load + REST smoke test for the {@code ai-rag} module (the agreed blanket seam).
 *
 * <p>The module deliberately depends on the PGVector starter, which needs a DataSource.
 * The full Vector store integration is exercised in the ETL/query work (issues #2/#3)
 * against a running Postgres; here we exclude the DB autoconfigurations so the context
 * loads standalone and mock the beans the query path would draw from them.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration," +
                "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("ollama")
class AiRagApplicationTests {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    VectorStore vectorStore;

    @MockitoBean
    JdbcTemplate jdbcTemplate;

    @Test
    void contextLoads() {
    }

    @Test
    void scaffoldEndpointResponds() throws Exception {
        mockMvc.perform(get("/api/rag/ping"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.module").value("ai-rag"))
                .andExpect(jsonPath("$.status").value("ok"));
    }

    @Test
    void apiDocsResponds() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists());
        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk());
    }

    @Test
    void ingestRejectsBothTextAndSource() throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"inline\",\"source\":\"classpath:docs/context.md\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Provide exactly one of 'text' or 'source'"));
    }

    @Test
    void ingestRejectsNeitherTextNorSource() throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Provide exactly one of 'text' or 'source'"));
    }

    @Test
    void ingestRejectsBlankText() throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void ingestAcceptsAllowedSampleSource() throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"classpath:samples/rag-overview.md\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.chunks").value(greaterThan(0)));

        verify(vectorStore).add(anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "http://169.254.169.254/latest/meta-data/",
            "classpath:application.yml",
            "classpath:samples/../application.yml",
            "classpath:samples/%2e%2e/application.yml",
            "classpath:samples\\\\..\\\\application.yml"
    })
    void ingestRejectsDisallowedSourceLocations(String source) throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"" + source + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Source location is not allowed"))
                .andExpect(jsonPath("$.message", not(containsString("passwd"))))
                .andExpect(jsonPath("$.message", not(containsString("169.254"))))
                .andExpect(jsonPath("$.message", not(containsString("application.yml"))));

        verifyNoInteractions(vectorStore);
    }

    @Test
    void ingestRejectsMissingAllowedSourceWithoutLeakingPath() throws Exception {
        mockMvc.perform(post("/api/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"classpath:samples/does-not-exist.md\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Source resource is not available"))
                .andExpect(jsonPath("$.message", not(containsString("does-not-exist.md"))));

        verifyNoInteractions(vectorStore);
    }

    @Test
    void chatPageLoads() throws Exception {
        mockMvc.perform(get("/chat"))
                .andExpect(status().isOk())
                .andExpect(view().name("chat"))
                .andExpect(content().string(containsString("ai-rag chat")));
    }
}
