package dev.prasadgaikwad.springaiapps.common.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Opt-in guardrails for the {@code security} profile.
 *
 * <p>Requires an API key ({@code X-API-Key}) or HTTP Basic credentials for protected
 * endpoints under {@code /api/} (except {@code GET /api/<module>/ping}) as well as MCP
 * transport endpoints ({@code /mcp}, {@code /sse}), enforces a deny-by-default CORS
 * allowlist (while permitting same-origin browser requests), and applies a fixed-window
 * per-principal rate limit to protected requests. Inert unless the profile is active.
 */
public class SecurityGuardrailsFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;
    private static final int EVICTION_THRESHOLD = 256;
    private static final int MAX_TRACKED_PRINCIPALS = 1024;
    private static final Pattern PING_PATH = Pattern.compile("^/api/[^/]+/ping$");

    private final String apiKey;
    private final String username;
    private final String password;
    private final Set<String> allowedOrigins;
    private final int rateLimitPerMinute;
    private final Map<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();

    public SecurityGuardrailsFilter(String apiKey, String username, String password,
                                    Set<String> allowedOrigins, int rateLimitPerMinute) {
        this.apiKey = apiKey;
        this.username = username;
        this.password = password;
        this.allowedOrigins = allowedOrigins == null ? Set.of() : Set.copyOf(allowedOrigins);
        this.rateLimitPerMinute = Math.max(1, rateLimitPerMinute);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            if (allowedOrigins.contains(origin)) {
                response.setHeader("Access-Control-Allow-Origin", origin);
                response.setHeader("Vary", "Origin");
                response.setHeader("Access-Control-Allow-Methods", "GET,POST,DELETE,OPTIONS");
                response.setHeader("Access-Control-Allow-Headers", "Content-Type,X-API-Key,Authorization");
            }
            else if (!isSameOrigin(origin, request)) {
                reject(request, response, HttpServletResponse.SC_FORBIDDEN, "CORS_ORIGIN_DENIED",
                        "Origin is not allowed");
                return;
            }
        }

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            response.setStatus(HttpServletResponse.SC_OK);
            return;
        }

        String normalizedPath = normalizePath(request);
        if (isProtectedRequest(request, normalizedPath)) {
            Optional<String> principal = authenticate(request);
            if (principal.isEmpty()) {
                response.setHeader("WWW-Authenticate", "Basic realm=\"spring-ai-apps\"");
                reject(request, response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                        "API key or basic auth required");
                return;
            }
            if (!consumeRateLimit(principal.get())) {
                reject(request, response, 429, "RATE_LIMITED", "Too many requests");
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    static String normalizePath(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return null;
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        String decoded = percentDecode(path);
        if (decoded == null) {
            return null;
        }
        String forwardSlashed = decoded.replace('\\', '/');
        Deque<String> segments = new ArrayDeque<>();
        for (String rawSegment : forwardSlashed.split("/", -1)) {
            int semicolon = rawSegment.indexOf(';');
            String segment = semicolon >= 0 ? rawSegment.substring(0, semicolon) : rawSegment;
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            segments.addLast(segment);
        }
        if (segments.isEmpty()) {
            return "/";
        }
        StringBuilder normalized = new StringBuilder();
        for (String segment : segments) {
            normalized.append('/').append(segment);
        }
        return normalized.toString();
    }

    private static String percentDecode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '%') {
                if (i + 2 >= value.length()) {
                    return null;
                }
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 2;
            }
            else {
                byte[] utf8 = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
                out.writeBytes(utf8);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean isProtectedRequest(HttpServletRequest request, String normalizedPath) {
        if (normalizedPath == null) {
            return true;
        }
        if ("GET".equalsIgnoreCase(request.getMethod()) && PING_PATH.matcher(normalizedPath).matches()) {
            return false;
        }
        if (normalizedPath.equals("/api") || normalizedPath.startsWith("/api/")) {
            return true;
        }
        return normalizedPath.equals("/mcp") || normalizedPath.startsWith("/mcp/")
                || normalizedPath.equals("/sse") || normalizedPath.startsWith("/sse/");
    }

    private Optional<String> authenticate(HttpServletRequest request) {
        String providedKey = request.getHeader("X-API-Key");
        if (apiKey != null && !apiKey.isBlank() && providedKey != null
                && constantEquals(apiKey, providedKey)) {
            return Optional.of("apikey:configured");
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return Optional.empty();
        }
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return Optional.empty();
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6)),
                    StandardCharsets.UTF_8);
            int separator = decoded.indexOf(':');
            if (separator < 0) {
                return Optional.empty();
            }
            if (constantEquals(username, decoded.substring(0, separator))
                    && constantEquals(password, decoded.substring(separator + 1))) {
                return Optional.of("basic:" + username);
            }
            return Optional.empty();
        }
        catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private boolean consumeRateLimit(String principalKey) {
        long now = System.currentTimeMillis();
        if (windows.size() >= EVICTION_THRESHOLD) {
            evictExpiredWindows(now);
        }
        if (!windows.containsKey(principalKey) && windows.size() >= MAX_TRACKED_PRINCIPALS) {
            return false;
        }
        ArrayDeque<Long> window = windows.computeIfAbsent(principalKey, key -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() >= WINDOW_MS) {
                window.pollFirst();
            }
            if (window.size() >= rateLimitPerMinute) {
                return false;
            }
            window.addLast(now);
            return true;
        }
    }

    private void evictExpiredWindows(long now) {
        Iterator<Map.Entry<String, ArrayDeque<Long>>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ArrayDeque<Long>> entry = it.next();
            ArrayDeque<Long> deque = entry.getValue();
            synchronized (deque) {
                while (!deque.isEmpty() && now - deque.peekFirst() >= WINDOW_MS) {
                    deque.pollFirst();
                }
                if (deque.isEmpty()) {
                    it.remove();
                }
            }
        }
    }

    private static boolean isSameOrigin(String origin, HttpServletRequest request) {
        try {
            URI originUri = URI.create(origin.trim());
            String originScheme = originUri.getScheme();
            String originHost = originUri.getHost();
            if (originScheme == null || originHost == null
                    || originUri.getRawUserInfo() != null
                    || originUri.getRawQuery() != null
                    || originUri.getRawFragment() != null
                    || (originUri.getRawPath() != null && !originUri.getRawPath().isEmpty())) {
                return false;
            }
            String requestScheme = request.getScheme();
            String requestHost = request.getServerName();
            if (requestScheme == null || requestHost == null) {
                return false;
            }
            int originPort = effectivePort(originUri.getPort(), originScheme);
            int requestPort = effectivePort(request.getServerPort(), requestScheme);
            return originScheme.equalsIgnoreCase(requestScheme)
                    && originHost.equalsIgnoreCase(requestHost)
                    && originPort == requestPort;
        }
        catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static int effectivePort(int port, String scheme) {
        if (port > 0) {
            return port;
        }
        if ("https".equalsIgnoreCase(scheme)) {
            return 443;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            return 80;
        }
        return -1;
    }

    private static boolean constantEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private static void reject(HttpServletRequest request, HttpServletResponse response,
                               int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String path = request.getRequestURI() == null ? "" : request.getRequestURI();
        String body = "{\"timestamp\":\"" + escapeJson(Instant.now().toString())
                + "\",\"code\":\"" + escapeJson(code)
                + "\",\"message\":\"" + escapeJson(message)
                + "\",\"path\":\"" + escapeJson(path) + "\"}";
        response.getWriter().write(body);
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    }
                    else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.toString();
    }
}
