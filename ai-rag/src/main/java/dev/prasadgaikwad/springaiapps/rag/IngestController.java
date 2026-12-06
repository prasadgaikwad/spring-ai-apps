package dev.prasadgaikwad.springaiapps.rag;

import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import dev.prasadgaikwad.springaiapps.common.BadRequestException;

/**
 * Ingestion REST surface for the {@code ai-rag} Demo module.
 *
 * <p>Accepts either a resource location ({@code source}) within the configured
 * allowlisted prefixes or inline text ({@code text}) and runs it through the ETL
 * pipeline. {@link IngestResponse} reports how many chunks were embedded and stored.
 */
@RestController
@RequestMapping("/api/rag")
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);
    private static final List<String> DEFAULT_ALLOWED_SOURCE_PREFIXES = List.of("classpath:samples/");

    private final DocumentIngestionService ingestionService;
    private final ResourceLoader resourceLoader;
    private final List<String> allowedSourcePrefixes;

    public IngestController(DocumentIngestionService ingestionService, ResourceLoader resourceLoader) {
        this(ingestionService, resourceLoader, DEFAULT_ALLOWED_SOURCE_PREFIXES);
    }

    @Autowired
    public IngestController(DocumentIngestionService ingestionService, ResourceLoader resourceLoader,
                            @Value("${ai.rag.ingest.allowed-source-prefixes:classpath:samples/}")
                            List<String> allowedSourcePrefixes) {
        this.ingestionService = ingestionService;
        this.resourceLoader = resourceLoader;
        List<String> sanitized = allowedSourcePrefixes == null
                ? List.of()
                : allowedSourcePrefixes.stream()
                        .filter(StringUtils::hasText)
                        .map(String::trim)
                        .toList();
        this.allowedSourcePrefixes = sanitized.isEmpty() ? DEFAULT_ALLOWED_SOURCE_PREFIXES : sanitized;
    }

    @PostMapping("/ingest")
    @ResponseStatus(HttpStatus.OK)
    public IngestResponse ingest(@RequestBody IngestRequest request) {
        boolean hasText = request != null && StringUtils.hasText(request.text());
        boolean hasSource = request != null && StringUtils.hasText(request.source());
        if (hasText == hasSource) {
            throw new BadRequestException("Provide exactly one of 'text' or 'source'");
        }
        if (hasText) {
            return ingestionService.ingestText(request.text());
        }
        String source = validateAllowedSource(request.source());
        Resource resource = resourceLoader.getResource(source);
        if (!resource.exists() || !resource.isReadable()) {
            log.warn("Requested ingest source resource is not available: {}", source);
            throw new BadRequestException("Source resource is not available");
        }
        return ingestionService.ingestResource(resource);
    }

    private String validateAllowedSource(String rawSource) {
        String source = rawSource.trim();
        if (containsUnsafeCharacters(source)) {
            log.warn("Rejected unsafe ingest source location");
            throw new BadRequestException("Source location is not allowed");
        }
        for (String prefix : allowedSourcePrefixes) {
            if (source.startsWith(prefix)) {
                String remainder = source.substring(prefix.length());
                if (isSafeRelativePath(remainder)) {
                    return prefix + StringUtils.cleanPath(remainder);
                }
            }
        }
        log.warn("Rejected ingest source outside allowlisted prefixes: {}", source);
        throw new BadRequestException("Source location is not allowed");
    }

    private static boolean containsUnsafeCharacters(String source) {
        if (source.indexOf('\\') >= 0) {
            return true;
        }
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return true;
            }
        }
        String lower = source.toLowerCase(Locale.ROOT);
        return lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c");
    }

    private static boolean isSafeRelativePath(String remainder) {
        if (!StringUtils.hasText(remainder) || remainder.startsWith("/") || remainder.indexOf(':') >= 0) {
            return false;
        }
        for (String segment : remainder.split("/", -1)) {
            if ("..".equals(segment)) {
                return false;
            }
        }
        String cleaned = StringUtils.cleanPath(remainder);
        if (!StringUtils.hasText(cleaned) || cleaned.startsWith("/") || ".".equals(cleaned)) {
            return false;
        }
        for (String segment : cleaned.split("/", -1)) {
            if ("..".equals(segment)) {
                return false;
            }
        }
        return true;
    }
}
