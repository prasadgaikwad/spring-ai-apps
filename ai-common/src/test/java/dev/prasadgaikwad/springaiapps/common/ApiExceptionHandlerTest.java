package dev.prasadgaikwad.springaiapps.common;

import java.lang.reflect.Method;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.DefaultMessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.MethodValidationResult;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Focused tests for {@link ApiExceptionHandler} HTTP status mappings and error sanitization.
 */
class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TestController())
            .setControllerAdvice(this.handler)
            .build();

    @Test
    void unsupportedMediaTypeReturns415WithoutLeakingDetails() throws Exception {
        mockMvc.perform(post("/test/echo")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(jsonPath("$.message").value("Unsupported request content type"))
                .andExpect(jsonPath("$.path").value("/test/echo"));
    }

    @Test
    void notAcceptableReturns406() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/test/produce-json");
        var response = handler.handleNotAcceptable(request);
        assertThat(response.getStatusCode().value()).isEqualTo(406);
        assertThat(response.getBody().code()).isEqualTo("NOT_ACCEPTABLE");

        mockMvc.perform(get("/test/produce-json")
                        .accept(MediaType.TEXT_XML))
                .andExpect(status().isNotAcceptable());
    }

    @Test
    void missingHeaderBindingReturns400WithoutLeakingInternalName() throws Exception {
        mockMvc.perform(get("/test/header"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid request binding"))
                .andExpect(jsonPath("$.message", not(containsString("X-Internal-Header"))));
    }

    @Test
    void methodArgumentNotValidReturns400WithoutLeakingFieldDetails() throws Exception {
        mockMvc.perform(get("/test/validation-error"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid request body"))
                .andExpect(jsonPath("$.message", not(containsString("secretField"))));
    }

    @Test
    void handlerMethodValidationReturns400WithoutLeakingDetails() throws Exception {
        mockMvc.perform(get("/test/param-validated"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid request parameter"));
    }

    @Test
    void noResourceFoundMapsTo404CommonError() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/does-not-exist");
        var ex = new NoResourceFoundException(HttpMethod.GET, "/api/does-not-exist", "/api/does-not-exist");

        var response = handler.handleNoHandler(request);

        assertThat(ex.getResourcePath()).isEqualTo("/api/does-not-exist");
        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody().code()).isEqualTo("NOT_FOUND");
        assertThat(response.getBody().message()).isEqualTo("Resource not found");
        assertThat(response.getBody().path()).isEqualTo("/api/does-not-exist");
    }

    @Test
    void payloadTooLargeMapsTo413CommonError() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/multimodal/vision");
        var ex = new MaxUploadSizeExceededException(1024);

        var response = handler.handlePayloadTooLarge(request);

        assertThat(ex.getMaxUploadSize()).isEqualTo(1024);
        assertThat(response.getStatusCode().value()).isEqualTo(413);
        assertThat(response.getBody().code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(response.getBody().message()).isEqualTo("Request payload too large");
    }

    @Test
    void upstreamAndGenericExceptionsUseFixedSafeMessages() throws Exception {
        mockMvc.perform(get("/test/upstream-fail"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("BAD_GATEWAY"))
                .andExpect(jsonPath("$.message").value("Upstream service failed"))
                .andExpect(jsonPath("$.message", not(containsString("secret-upstream-host"))));

        mockMvc.perform(get("/test/upstream-timeout"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("GATEWAY_TIMEOUT"))
                .andExpect(jsonPath("$.message").value("Upstream service timed out"))
                .andExpect(jsonPath("$.message", not(containsString("internal-socket"))));

        mockMvc.perform(get("/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Unexpected server error"))
                .andExpect(jsonPath("$.message", not(containsString("secret-db-password"))));
    }

    @RestController
    static class TestController {

        @PostMapping(value = "/test/echo", consumes = MediaType.APPLICATION_JSON_VALUE)
        String echo(@RequestBody Payload payload) {
            return payload.secretField();
        }

        @GetMapping(value = "/test/produce-json", produces = MediaType.APPLICATION_JSON_VALUE)
        List<String> produceJson() {
            return List.of("ok");
        }

        @GetMapping("/test/header")
        String requireHeader(@RequestHeader("X-Internal-Header") String header) {
            return header;
        }

        @GetMapping("/test/validation-error")
        String validationError() throws Exception {
            Method method = TestController.class.getDeclaredMethod("echo", Payload.class);
            BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Payload(""), "payload");
            binding.addError(new FieldError("payload", "secretField", "secretField must not be blank"));
            throw new MethodArgumentNotValidException(new MethodParameter(method, 0), binding);
        }

        @GetMapping("/test/param-validated")
        String paramValidated() throws Exception {
            Method method = TestController.class.getDeclaredMethod("echo", Payload.class);
            MethodParameter parameter = new MethodParameter(method, 0);
            ParameterValidationResult paramResult = new ParameterValidationResult(
                    parameter, "", List.of(new DefaultMessageSourceResolvable("blank")),
                    null, null, null, (err, sourceType) -> err);
            MethodValidationResult result = MethodValidationResult.create(
                    this, method, List.of(paramResult));
            throw new HandlerMethodValidationException(result);
        }

        @GetMapping("/test/upstream-fail")
        String upstreamFail() {
            throw new UpstreamServiceException("Failed connecting to secret-upstream-host:8443",
                    new RuntimeException("connection refused"));
        }

        @GetMapping("/test/upstream-timeout")
        String upstreamTimeout() {
            throw new UpstreamTimeoutException("Timed out on internal-socket:9999",
                    new RuntimeException("socket timeout"));
        }

        @GetMapping("/test/boom")
        String boom() {
            throw new IllegalStateException("secret-db-password leaked");
        }
    }

    record Payload(String secretField) {
    }
}
