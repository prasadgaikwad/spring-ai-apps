package dev.prasadgaikwad.springaiapps.common.security;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

/**
 * Wires the opt-in guardrails only when the {@code security} profile is active.
 */
@Configuration
@Profile("security")
public class SecurityGuardrailsConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SecurityGuardrailsConfiguration.class);

    @Bean
    FilterRegistrationBean<SecurityGuardrailsFilter> securityGuardrailsFilter(
            @Value("${app.security.api-key}") String apiKey,
            @Value("${app.security.username}") String username,
            @Value("${app.security.password}") String password,
            @Value("${app.security.allowed-origins:}") String allowedOrigins,
            @Value("${app.security.rate-limit-per-minute:60}") int rateLimitPerMinute) {
        boolean hasApiKey = apiKey != null && !apiKey.isBlank();
        boolean hasBasic = username != null && !username.isBlank()
                && password != null && !password.isBlank();
        if (!hasApiKey && !hasBasic) {
            log.warn("Security profile active without any configured API key or Basic credentials; protected requests will be rejected.");
        }
        else if ("local-demo-key".equals(apiKey) || "local-demo-password".equals(password)) {
            log.warn("Security profile is using default local demo credentials; override AI_SECURITY_API_KEY and AI_SECURITY_PASSWORD outside local development.");
        }
        Set<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .collect(Collectors.toSet());
        SecurityGuardrailsFilter filter =
                new SecurityGuardrailsFilter(apiKey, username, password, origins, rateLimitPerMinute);
        FilterRegistrationBean<SecurityGuardrailsFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setName("securityGuardrailsFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
