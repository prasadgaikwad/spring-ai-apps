package dev.prasadgaikwad.springaiapps.common.security;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Focused unit tests for the opt-in security guardrails (no application context).
 */
class SecurityGuardrailsFilterTest {

    @Test
    void postWithoutCredentialsIsUnauthorizedWithCommonErrorShape() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Basic realm=\"spring-ai-apps\"");
        assertThat(response.getContentAsString())
                .contains("\"timestamp\":")
                .contains("\"code\":\"UNAUTHORIZED\"")
                .contains("\"message\":\"API key or basic auth required\"")
                .contains("\"path\":\"/api/rag/query\"");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void deleteAndProtectedGetRequireCredentialsWhilePingIsExempt() throws Exception {
        for (MockHttpServletRequest protectedReq : new MockHttpServletRequest[] {
                request("DELETE", "/api/eval/runs"),
                request("GET", "/api/observability/spans"),
                request("POST", "/mcp"),
                request("GET", "/sse")
        }) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter(60).doFilter(protectedReq, response, chain);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(chain.getRequest()).isNull();
        }

        MockHttpServletRequest pingReq = request("GET", "/api/eval/ping");
        MockHttpServletResponse pingRes = new MockHttpServletResponse();
        MockFilterChain pingChain = new MockFilterChain();
        filter(60).doFilter(pingReq, pingRes, pingChain);
        assertThat(pingRes.getStatus()).isEqualTo(200);
        assertThat(pingChain.getRequest()).isSameAs(pingReq);

        MockHttpServletRequest authedDelete = request("DELETE", "/api/eval/runs");
        authedDelete.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse deleteRes = new MockHttpServletResponse();
        MockFilterChain deleteChain = new MockFilterChain();
        filter(60).doFilter(authedDelete, deleteRes, deleteChain);
        assertThat(deleteRes.getStatus()).isEqualTo(200);
        assertThat(deleteChain.getRequest()).isSameAs(authedDelete);
    }

    @Test
    void pathNormalizationBlocksMatrixAndSlashBypasses() throws Exception {
        for (String uri : new String[] {
                "/api;x=1/eval/run",
                "//api/eval/run",
                "/x/../api/eval/run",
                "/api/%65val/run",
                "/api/%zz/run"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setRequestURI(uri);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter(60).doFilter(req, res, chain);
            assertThat(res.getStatus()).as("URI %s", uri).isEqualTo(401);
            assertThat(chain.getRequest()).isNull();
        }
    }

    @Test
    void apiKeyAllowsPost() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60).doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void basicAuthAllowsPost() throws Exception {
        String basic = Base64.getEncoder().encodeToString(
                "demo:local-demo-password".getBytes(StandardCharsets.UTF_8));
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("Authorization", "Basic " + basic);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60).doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    void blankConfiguredBasicCredentialsAreRejected() throws Exception {
        SecurityGuardrailsFilter filter = new SecurityGuardrailsFilter(
                "local-demo-key", "", "", Set.of(), 60);
        String basic = Base64.getEncoder().encodeToString(":".getBytes(StandardCharsets.UTF_8));
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("Authorization", "Basic " + basic);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void unknownOriginIsDenied() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("Origin", "https://evil.example");
        request.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString())
                .contains("\"code\":\"CORS_ORIGIN_DENIED\"")
                .contains("\"timestamp\":")
                .contains("\"path\":\"/api/rag/query\"");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void sameOriginRequestIsAllowedWithoutCorsAllowOriginHeader() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.setScheme("http");
        request.setServerName("localhost");
        request.setServerPort(8080);
        request.addHeader("Origin", "http://localhost:8080");
        request.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    void configuredOriginIsAllowed() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("Origin", "http://localhost:3000");
        request.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(60, "http://localhost:3000").doFilter(request, response, chain);

        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://localhost:3000");
        assertThat(response.getHeader("Access-Control-Allow-Methods")).contains("DELETE");
        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    void postIsRateLimitedAfterConfiguredLimit() throws Exception {
        SecurityGuardrailsFilter filter = filter(2);

        assertThat(postWithKey(filter).getStatus()).isEqualTo(200);
        assertThat(postWithKey(filter).getStatus()).isEqualTo(200);
        MockHttpServletResponse third = postWithKey(filter);

        assertThat(third.getStatus()).isEqualTo(429);
        assertThat(third.getContentAsString()).contains("RATE_LIMITED");
    }

    @Test
    void basicAuthWithDifferentFakeApiKeysSharesOneRateLimitBucket() throws Exception {
        SecurityGuardrailsFilter filter = filter(2);
        String basic = Base64.getEncoder().encodeToString(
                "demo:local-demo-password".getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = request("POST", "/api/rag/query");
            req.addHeader("Authorization", "Basic " + basic);
            req.addHeader("X-API-Key", "fake-key-" + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }

        MockHttpServletRequest third = request("POST", "/api/rag/query");
        third.addHeader("Authorization", "Basic " + basic);
        third.addHeader("X-API-Key", "fake-key-999");
        MockHttpServletResponse thirdRes = new MockHttpServletResponse();
        filter.doFilter(third, thirdRes, new MockFilterChain());
        assertThat(thirdRes.getStatus()).isEqualTo(429);
        assertThat(thirdRes.getContentAsString()).contains("RATE_LIMITED");
    }

    @Test
    void configurationRegistersFilterWithHighestPrecedence() {
        FilterRegistrationBean<SecurityGuardrailsFilter> bean = new SecurityGuardrailsConfiguration()
                .securityGuardrailsFilter("local-demo-key", "demo", "local-demo-password", "", 60);
        assertThat(bean.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }

    private static MockHttpServletResponse postWithKey(SecurityGuardrailsFilter filter) throws Exception {
        MockHttpServletRequest request = request("POST", "/api/rag/query");
        request.addHeader("X-API-Key", "local-demo-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private static SecurityGuardrailsFilter filter(int limit, String... origins) {
        return new SecurityGuardrailsFilter("local-demo-key", "demo", "local-demo-password",
                Set.of(origins), limit);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
