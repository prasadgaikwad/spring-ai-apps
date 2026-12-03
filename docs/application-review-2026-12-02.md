# Application review backlog — 2026-12-02

> Point-in-time review snapshot at `main@3c54c97`. Update or archive this file as tranches are addressed; do not treat it as a live contract.

## Review baseline

Reviewed `main` at `3c54c97` across `ai-common` and all seven Demo modules (Spring Boot `4.2.0`, Spring AI `2.1.0`, Java `25`), including main sources, tests, POMs, YAML configuration, HTML templates, and documentation. This was a static source, configuration, build, and test-coverage review; no live provider calls or Docker Testcontainers runs were executed.

All 10 P1 items and most P3 items from [application-review-2026-11-17.md](application-review-2026-11-17.md) were shipped in PRs `#59`–`#67` and `#78`–`#82`. The sections below capture newly introduced regressions, remaining open module-level gaps, performance opportunities, test gaps, and documentation drift at `main@3c54c97`.

---

## Security fixes

### High severity

| # | Area | Finding | Evidence | Recommended action |
|---|---|---|---|---|
| 1 | `ai-rag` ingestion / SSRF & LFI | `resourceLoader.getResource(request.source())` accepts arbitrary Spring URLs (`file:///etc/passwd`, `file:///.../.env`, `http://169.254.169.254/...`, `classpath:application.yml`) with no scheme allowlist or base-directory restriction. Because `POST /api/rag/query` returns stored chunk text verbatim in `sources[].text`, ingested local files or internal HTTP responses are immediately exfiltrable; `IngestController` also acts as an existence oracle. | `ai-rag/src/main/java/dev/prasadgaikwad/springaiapps/rag/IngestController.java:45-49`, `IngestRequest.java:7`, `QueryResponse.java:24-29` | Restrict `source` to an allowlisted prefix (e.g., `classpath:samples/` or a configured safe directory), reject `..` traversal, and disallow `file:`/`http:`/`https:` schemes by default. |
| 2 | `ai-common` opt-in `security` profile | `SecurityGuardrailsFilter` has multiple bypasses and defects: (a) `isProtectedPost` only checks `POST /api/**`, leaving `DELETE /api/eval/runs`, `GET /api/observability/spans|traces`, `GET /api/eval/runs`, and MCP endpoints (`/mcp`, `/sse`, `/mcp/message` when MCP server is enabled) unauthenticated and un-rate-limited; (b) `consumeRateLimit` keys buckets on the unvalidated `X-API-Key` header, letting Basic Auth callers send unique fake keys per request to bypass rate limits and grow the never-evicted `windows` `ConcurrentHashMap` unboundedly; (c) `request.getRequestURI().startsWith("/api/")` lacks path normalization (matrix/path params like `/api;x=1/...` bypass prefix matching); (d) Basic Auth does not reject blank configured `username`/`password`; (e) `@Order(Ordered.HIGHEST_PRECEDENCE)` sits on the `@Bean` method rather than `registration.setOrder(...)`, leaving filter order at `LOWEST_PRECEDENCE`; (f) same-origin browser `POST` requests from `/chat` send `Origin` and fail with `403 CORS_ORIGIN_DENIED` when `AI_SECURITY_ALLOWED_ORIGINS` is empty. | `ai-common/src/main/java/dev/prasadgaikwad/springaiapps/common/security/SecurityGuardrailsFilter.java:36-154`, `SecurityGuardrailsConfiguration.java:22-41` | Protect all `/api/**` mutating/sensitive endpoints (including `DELETE`, sensitive `GET`s, and `/mcp/**`/`/sse`), key rate limits on the authenticated principal with bounded/expiring buckets, normalize paths, call `registration.setOrder(...)`, reject blank secrets, and emit standard `CommonError` JSON instead of `{"code","message"}`. |
| 3 | `ai-eval` ReDoS | `matchesRegex` compiles and evaluates arbitrary user-supplied regexes on Java's backtracking NFA engine with no pattern length cap, execution timeout, or linear-time engine (e.g., RE2/J). A single catastrophic pattern pins a servlet thread at 100% CPU. | `ai-eval/src/main/java/dev/prasadgaikwad/springaiapps/eval/CriterionSpec.java:31-38`, `ai-common/src/main/java/dev/prasadgaikwad/springaiapps/common/eval/Criterion.java:60-65` | Bound regex/answer lengths, add execution timeout or linear-time matching, and cap batch sizes. |

### Medium severity

| # | Area | Finding | Evidence | Recommended action |
|---|---|---|---|---|
| 4 | Cross-cutting error leakage | Raw internal/upstream `ex.getMessage()` (and resource descriptions) leak to callers: (a) `ai-agents` SSE `error` event sends `"The model stream failed: " + ex.getMessage()` and never logs `ex`; (b) `ai-rag` embeds `resource.getDescription()` and `ex.getMessage()` in `BadRequestException`; (c) `ai-multimodal` vision wraps all exceptions in `BadRequestException` with `ex.getMessage()`; (d) `ai-structured` wraps arbitrary upstream/parse exceptions in `BadRequestException` with `ex.getMessage()`. | `ai-agents/.../AgentController.java:58-61`, `ai-rag/.../DocumentIngestionService.java:44,63`, `ai-multimodal/.../MultimodalService.java:113-115`, `ai-structured/.../ExtractionService.java:47-49`, `ai-common/.../ApiExceptionHandler.java:36-39` | Log causes server-side and map upstream/unexpected failures to sanitized 502/504/400 messages matching `ApiExceptionHandler` conventions. |
| 5 | `ai-rag` SQL interpolation | `HybridDocumentRetriever` interpolates `tableName` raw via `.formatted(this.tableName)` without identifier validation/quoting and ignores `spring.ai.vectorstore.pgvector.schema-name`. | `ai-rag/src/main/java/dev/prasadgaikwad/springaiapps/rag/HybridDocumentRetriever.java:50,70-75`, `RagConfig.java:48` | Validate and quote SQL identifiers and support configured schema names. |
| 6 | Unbounded payloads & queues (DoS) | No body, string, or batch size caps across any demo's `application.yml` or controllers: acute for base64 JSON decoding in `ai-multimodal` (3–4x heap amplification), unbounded `pairs`/`criteria` + per-request thread pools in `ai-eval`, and unbounded `Executors.newSingleThreadExecutor()` queue in `ai-observability`. | `ai-multimodal/.../MultimodalService.java:97,148,158`, `ai-eval/.../EvalRunService.java:59-174`, `ai-observability/.../TraceSpanSink.java:32-36` | Enforce configurable payload, batch, and base64 limits; replace unbounded queue with bounded queue + global concurrency caps. |
| 7 | `ai-multimodal` MIME / format validation | `parseImageMimeType` accepts wildcard `image/*` and `image/svg+xml` without magic-byte verification; `audioMimeType` falls back to `"audio/" + format` reflecting unvalidated `SpeechRequest.format`; raw `mimeType` strings reflect into 400 responses. | `ai-multimodal/src/main/java/dev/prasadgaikwad/springaiapps/multimodal/MultimodalService.java:175-266` | Enforce strict MIME/format allowlists and validate decoded bytes against magic headers. |
| 8 | `ai-decision` config & secrets | Java record `DecisionProperties.toString()` exposes `apiKey` in plaintext; `baseUrl` is not validated for URI syntax or `http`/`https` scheme; `apiKey` is not checked for CR/LF characters; raw `question.id()` is reflected in 400 errors. | `ai-decision/src/main/java/dev/prasadgaikwad/springaiapps/decision/DecisionProperties.java:12-31`, `JevDecisionClient.java:55-59,97` | Override `toString()` to mask `apiKey`, validate `baseUrl` and `apiKey` at startup, and sanitize error messages. |
| 9 | `ai-multimodal` placeholder key behavior | Base `application.yml` sets `spring.ai.openai.api-key: ${OPENAI_API_KEY:not-configured}`. Under `ollama` or `anthropic` profiles, OpenAI media starters still instantiate beans, making outbound HTTPS calls with `Bearer not-configured` (or spending an exported `OPENAI_API_KEY`). | `ai-multimodal/src/main/resources/application.yml:10-13`, `ai-multimodal/pom.xml:31-34` | Disable unused media auto-configuration by default (`spring.ai.model.*=none`) and enable under the `openai` profile. |
| 10 | Weak DB fallback & SQL `LIKE` wildcards | `ai-rag` YAML falls back to `SPRING_DATASOURCE_PASSWORD:postgres` (diverging from fail-fast `docker-compose.yml`); `TraceSpanRepository` does not escape `%`, `_`, `\` in `name` `LIKE` filters (`gen_ai.*` underscores act as single-char wildcards and permit scan amplification). | `ai-rag/src/main/resources/application.yml:31`, `docker-compose.yml:7`, `ai-observability/.../TraceSpanRepository.java:101-104` | Align DB password handling; escape SQL `LIKE` metacharacters with an explicit `ESCAPE` clause and `Locale.ROOT`. |

---

## Bug and correctness fixes

### Critical / high-impact bugs

| Module | Bug | Evidence |
|---|---|---|
| `ai-observability` | **`POST /api/observability/spans` crashes with HTTP 500 `NullPointerException` when `tags` is omitted/null:** `Map.of().containsKey(null)` unconditionally calls `Objects.requireNonNull` before checking size. | `ai-observability/src/main/java/dev/prasadgaikwad/springaiapps/observability/ObservabilityController.java:44-47` |
| `ai-observability` | **`TraceSpanSink` concurrency, retention & lifecycle bugs:** (1) `flush()` runs `prune()` (`DELETE`) on the HTTP thread concurrently with the background writer; (2) automatic Micrometer observations never trigger `prune()` until restart; (3) shared `lastFailure` lets unrelated requests steal errors; (4) `destroy()` has no closed guard so late observations throw `RejectedExecutionException`. | `ai-observability/src/main/java/dev/prasadgaikwad/springaiapps/observability/TraceSpanSink.java:44-113` |
| `ai-observability` | **Default HikariCP pool (size 10) breaks `jdbc:duckdb:` in-memory DBs:** each physical connection creates an isolated empty database, failing concurrent queries with `Table trace_spans does not exist`. | `ai-observability/src/main/java/dev/prasadgaikwad/springaiapps/observability/DuckDbConfig.java:24-32` |
| `ai-common` | **Missing Spring Boot 4 / MVC 4xx handlers fall through to HTTP 500:** `NoResourceFoundException`, `MethodArgumentNotValidException`, `HandlerMethodValidationException`, `HttpMediaTypeNotAcceptableException`, `ServletRequestBindingException`, and `MaxUploadSizeExceededException` all hit `handleGeneric`. `HttpMediaTypeNotSupportedException` returns `400` instead of `415`, and `502`/`504` handlers log nothing. | `ai-common/src/main/java/dev/prasadgaikwad/springaiapps/common/ApiExceptionHandler.java:61-90` |
| `ai-eval` | **Orphaned LLM tasks & missed HTTP timeouts:** `generateAnswers` calls `executor.shutdown()` (not `shutdownNow()`) on partial failure/interruption without cancelling remaining futures, and `future.get()` has no timeout; `hasTimeoutCause` checks only `java.util.concurrent.TimeoutException`, missing `HttpTimeoutException`, `SocketTimeoutException`, and `ReadTimeoutException` (misclassifying real timeouts as 502 instead of 504). | `ai-eval/src/main/java/dev/prasadgaikwad/springaiapps/eval/EvalRunService.java:170-233` |
| `ai-rag` | **Keyword-only hybrid hits drop all document metadata:** `keywordSearch` queries only `SELECT id, content` and builds `Document` with empty metadata `{}`. | `ai-rag/src/main/java/dev/prasadgaikwad/springaiapps/rag/HybridDocumentRetriever.java:70-108` |
| `ai-rag` | **Duplicate identical chunks within one document break upsert / miscount `chunks`:** duplicate deterministic UUIDs in a single `vectorStore.add(...)` call trigger PostgreSQL `ON CONFLICT` errors or collapse rows while over-reporting `IngestResponse.chunks`. | `ai-rag/src/main/java/dev/prasadgaikwad/springaiapps/rag/DocumentIngestionService.java:70-83` |
| `ai-rag` | **Unchecked NPE chain on empty model output:** `response.chatResponse().getResult().getOutput().getText()` has no null checks. | `ai-rag/src/main/java/dev/prasadgaikwad/springaiapps/rag/RagQueryService.java:36` |
| `ai-agents` | **SSE `done` event omits `data:` line and blank message + `Accept: text/event-stream` returns 406:** spec-compliant SSE clients discard events without a `data:` field, and synchronous `BadRequestException` fails content negotiation on `produces = text/event-stream`. | `ai-agents/src/main/java/dev/prasadgaikwad/springaiapps/agents/AgentController.java:53-62` |
| `ai-agents` | **Multiple `ToolCallbackProvider` beans crash with `NoUniqueBeanDefinitionException`:** uses `getIfAvailable()` instead of `orderedStream()`. | `ai-agents/src/main/java/dev/prasadgaikwad/springaiapps/agents/AgentService.java:68-81` |
| `ai-agents` | **`CalculatorTools` rejects `"kilometres"` despite advertising it:** `@Tool` description and `ai-agents/README.md` use `"kilometres"`, while `unitAliases` only maps `"kilometer"`/`"kilometers"`. | `ai-agents/src/main/java/dev/prasadgaikwad/springaiapps/agents/CalculatorTools.java:25,45` |
| `ai-decision` | **JSON `null` on primary key breaks fallback aliases & missing answer-type/choice validation:** `node.get(primary)` returns non-null `NullNode`, skipping `id`/`choiceId`/`confidence` aliases; upstream answers are never checked against requested `QuestionType` or valid `ChoiceOption` IDs. | `ai-decision/src/main/java/dev/prasadgaikwad/springaiapps/decision/JevDecisionClient.java:131-213` |

### Medium and lower-severity bugs

- **`ai-observability`:**
  - `TraceSpanRepository.findTraces()` (`L142`) and `persist()` (`L80-81`) NPE when nullable `end_time`/`duration_ms` is null (`ai-observability/src/main/java/dev/prasadgaikwad/springaiapps/observability/TraceSpanRepository.java:79-81,141-142`).
  - Naive DuckDB `TIMESTAMP` + JVM-local `java.sql.Timestamp` corrupts instants across DST or timezone shifts (`DuckDbConfig.java:43-44`).
  - `DuckDbObservationHandler` does not guard null `context.getName()` (violating `NOT NULL` and poisoning `lastFailure`); removing parent state on `onStop` orphans async child spans (`DuckDbObservationHandler.java:55,71`).
  - Omitting both `startTime` and `endTime` on `POST /spans` calls `Instant.now()` twice (yielding `durationMs=1`); `endTime < startTime` silently clamps to `0` instead of returning 400 (`ObservabilityController.java:48-50`, `TraceSpanRepository.java:58-59`).
  - `@SpringBootTest` suites (`AiObservabilityApplicationTests.java:17-20`, `TraceSinkIntegrationTests.java:28-31`) do not override `trace.duckdb.url`, mutating `${user.home}/.spring-ai-apps/ai-observability/traces.duckdb`; `TraceSinkIntegrationTests.java:124` passes `(id, traceId, ...)` to the 7-arg `(traceId, parentSpanId, ...)` overload.
- **`ai-rag`:**
  - Bundled `samples/rag-overview.pdf` cannot be parsed by `TextReader` (`DocumentIngestionService.java:41`).
  - Whitespace-only resource files return `200 OK` with `chunks: 0`, whereas blank inline text returns `400`.
  - `LexicalReranker` strips non-ASCII characters via `[^a-z0-9]+` (`LexicalReranker.java:70`).
  - `openai` profile retains base `dimensions: 768` alongside `text-embedding-3-small` (`ai-rag/src/main/resources/application.yml:21,50-52`).
  - `ai-rag/src/main/resources/templates/chat.html:26-75`: `hidden` hides `<label>` from screen readers; lacks request disabling/cancellation; discards `CommonError.message`.
- **`ai-agents`:**
  - Locale-sensitive `.toLowerCase()` without `Locale.ROOT` (`CalculatorTools.java:74`, `KnowledgeMcpTools.java:24`); `CalculatorTools` lacks null/`NaN`/`Infinity` checks (`L36-62`).
  - `AgentService.content()` returns `400` instead of `502` on empty upstream responses and permits `answer: null` (`AgentService.java:89-94`); constructor wiring between `chatClient` and `toolAssistant` lacks `@Qualifier` (`L34-39`).
  - `ai-agents/src/main/resources/templates/chat.html:32-38` ignores `!r.ok`, rendering 4xx/5xx error JSON as normal agent answers.
- **`ai-multimodal`:**
  - Dead missing-bean guard (`MultimodalService.java:166-173`); inconsistent error mapping (`describeImage` -> 400, other 3 flows -> 500, none -> 502/504); `Double.NaN`/`Infinity` bypasses `request.speed() <= 0` (`L128`); `GeneratedImage` allows both `url` and `b64Json` null (`L84-88`); `transcribe` decodes base64 before validating audio subtype (`L158-159`).
- **`ai-structured`:**
  - `ExtractedResult` 3-arg canonical constructor does not enforce `valid == violations.isEmpty()` and NPEs on null `violations` (`ExtractedResult.java:11-19`).
  - Primitive `int` fields (`yearsOfExperience`, `startYear`, `endYear`) default to `0` when omitted and silently pass `@Min(0)`; `JobHistory` lacks `endYear >= startYear` and max year bounds; `List<JobHistory>` allows null elements (`CandidateProfile.java:22-32`).
  - Upstream/timeout errors map to `400`; `request.type()` is not trimmed before `switch` (`StructuredExtractionService.java:21-29`).
- **`ai-decision`:**
  - `DecisionConfig` throws `ArithmeticException` via `Math.toIntExact` for timeouts > ~24.8 days and sets `0ms` connect timeout for sub-millisecond durations (`DecisionConfig.java:31`).
  - `JevDecisionClient` NPEs on `state == null` or `questions == null` (`Map.of(...)` at `L53`), breaks URLs with query strings (`+ "/v1/systemone"`), runs `URI.create` outside `try`, maps 408/504 to 502 instead of 504, and does not reject duplicate `ChoiceOption.id` (`L47-98`).
  - Dead `choice == null` branch in `DecisionController.java:75` (Jackson fails earlier in `DecisionQuestion`'s `List.copyOf`).
- **`ai-common` / `ai-eval`:**
  - `EvalHarness.run` NPEs on null elements in `cases` (`EvalHarness.java:40-41`).
  - `EvalRunService` silently coerces non-positive `maxRuns`/`generationConcurrency` (`EvalRunService.java:50-51`) and wraps JVM `Error`s as 502 (`L198-204`).
  - `GET /api/eval/runs/{runId}` always returns `regressions: []` (`EvalRunService.java:138`).

---

## Performance and optimizations

1. **PGVector FTS GIN index & parallel hybrid search (`ai-rag`)** — `HybridDocumentRetriever.java:61-75`: add a GIN index on `to_tsvector('english', content)` (or generated `tsvector` column), evaluate `plainto_tsquery` once via `CROSS JOIN`, and run semantic + keyword legs concurrently.
2. **`LexicalReranker` O(N) precomputation (`ai-rag`)** — `LexicalReranker.java:51-70`: precompile `Pattern`, short-circuit empty `queryTerms`, and precompute document coverage scores once before sorting instead of re-tokenizing inside the comparator.
3. **Bounded micro-batching & periodic writer pruning (`ai-observability`)** — `TraceSpanSink.java:32-70`, `DuckDbConfig.java:52`: use a bounded `ArrayBlockingQueue` with batched JDBC transactions, schedule retention pruning periodically on the writer thread (not on every `POST`), drop unused `idx_trace_spans_name` (unusable by `lower(name) LIKE '%...%'`), right-size HikariCP (`maximumPoolSize=1` for `:memory:`), and exclude `/actuator/*` + `/api/observability/*` from self-observation.
4. **Shared virtual-thread executor & `SequencedMap` (`ai-eval`, `ai-common`)** — `EvalRunService.java:107-188`, `Criterion.java:105`: replace per-request `newFixedThreadPool` with a shared Java 25 virtual-thread executor gated by a `Semaphore`, replace `O(N)` `lastReport()` with `LinkedHashMap.lastEntry()` / `pollFirstEntry()`, use a private `ReentrantReadWriteLock`, and precompile `\s+` in `Criterion.normalize`.
5. **Migrate `ai-decision` from blocking `WebClient` + Jackson 2 to `RestClient` + Jackson 3** — `DecisionConfig.java:25-36`, `JevDecisionClient.java:55-69`: removes `spring-boot-starter-webclient` (Reactor Netty), thread-hopping, unconfigured idle-connection eviction, per-call URI building, and Jackson 2 dependency overhead.
6. **Cache `BeanOutputConverter` schemas (`ai-structured`)** — `ExtractionService.java:45`: avoid regenerating Victools JSON Schemas via reflection per request; configure deterministic extraction options (`temperature(0.0)`, `maxTokens`).
7. **Pre-decode size guard & streaming media (`ai-multimodal`)** — `MultimodalService.java:97-159`: validate encoded length and MIME/subtype before Base64 decoding; consider `multipart/form-data` and binary streaming to avoid 33% inflation and 3–4x heap copies.
8. **Async & HTTP client timeouts (`ai-agents`, chat demos)** — `AgentController.java:53-62`: configure `spring.mvc.async.request-timeout` + Reactor `.timeout(...)` for `/api/agents/stream` and explicit client connect/read timeouts across provider configs.

---

## Architectural and feature enhancements

- **`ai-rag`:** Expose configurable `similarity-threshold` and `TokenTextSplitter` chunk/overlap settings; add source listing/deletion/atomic re-ingest; add `PagePdfDocumentReader` (or remove `samples/rag-overview.pdf`); add streaming RAG (`POST /api/rag/query/stream`); map upstream errors to `502`/`504`.
- **`ai-agents`:** Expose `toolsCalled` in `AgentResponse`; derive local catalog from `@Tool` metadata instead of `CalculatorTools.toolNames()`; add SSE streaming and mode toggle to `chat.html`; map upstream errors to `502`/`504`.
- **`ai-eval`:** Persist `regressions` and `baselineRunId` with stored runs; support optional caller-supplied `caseId`, optional `baselineRunId`, returning generated answers on failed cases, and per-pair expected criteria; add configurable `max-pairs`/`max-criteria`/`generation-timeout`.
- **`ai-observability`:** Replace `List<Map<String, Object>>` in `findTraces` with a typed `TraceSummary` record (`List<String>` names instead of comma-joined `STRING_AGG`); add `order=desc|asc`, `since`/`until`, `status`, pagination, and `GET /api/observability/traces/{traceId}`; use per-write `CompletableFuture` acks (`201 Created`); add lightweight schema versioning for `TIMESTAMPTZ` migration.
- **`ai-multimodal`:** Profile-gate media auto-configuration (`spring.ai.model.image=none`, etc., enabled in `openai` profile) and add `GET /api/multimodal/capabilities`.
- **`ai-structured`:** Use boxed `@NotNull Integer` (and nullable `endYear`), `@AssertTrue` year ordering, typed enum target registry, and optional bounded repair-retry flag (`max-retries`, default `0`).
- **`ai-decision`:** Add `@JsonTypeInfo` discriminator on `DecisionAnswer`, log upstream failure details, and gate `JevDecisionClient` with `@ConditionalOnProperty(name = "ai.decision.provider", havingValue = "jev", matchIfMissing = true)`.

---

## Build, dependency, config, and repository hygiene

- **Unused / redundant dependencies:**
  - `io.micrometer:micrometer-tracing` in `ai-observability/pom.xml:40-42` (zero imports).
  - `spring-boot-starter-validation` in `ai-decision/pom.xml:31-34` (zero Jakarta validation usage).
  - `jackson-datatype-jsr310` in `ai-decision/pom.xml:44-47` and `ai-observability/pom.xml:64-67` (no `java.time` types serialized by Jackson 2; migrating the 2 remaining sites to Boot 4's Jackson 3 removes direct Jackson 2 dependencies entirely).
  - `com.networknt:json-schema-validator` in `ai-agents/pom.xml:56-59` is declared in `compile` scope despite comment stating it is for tests.
  - Redundant `spring-boot-starter` alongside `spring-boot-starter-web` in `ai-common/pom.xml:18-25`; unused `import java.util.List` in `AgentController.java:3`.
- **Configuration consistency:**
  - Add explicit `springdoc:` block to `ai-rag/src/main/resources/application.yml` (all other 6 demos define it).
  - Unify `ai.observability.service-name` and `management.observations.key-values.service` in `ai-observability/src/main/resources/application.yml:20-26`.
  - Add `restart: unless-stopped` in `docker-compose.yml` if desired; consider pinning GitHub Actions in `.github/workflows/ci.yml:17,20` to commit SHAs.
- **Workspace hygiene:** Untracked/git-ignored 2.9 MB file `ai-observability/data/ai-observability-traces.duckdb` remains on disk from the pre-#57 CWD-relative DuckDB path.

---

## Test coverage gaps

- **`ai-observability`:** Isolate `@SpringBootTest` suites with `@TempDir` (stop writing to `~/.spring-ai-apps/...`); fix positional argument bug in `TraceSinkIntegrationTests.java:124`; close `HikariDataSource` in unit tests; test omitted/null `tags`, `GET /traces` response fields, `TraceSpanSink` concurrency/error-isolation/shutdown/retention, `jdbc:duckdb:` concurrent reads/writes, and `security` profile actuator restrictions.
- **`ai-agents`:** Wire an actual `ToolCallbackProvider` (and 2 providers) into REST tests; verify `Prompt` tool registration; add default `STREAMABLE` `/mcp` integration test; test `Accept: text/event-stream` + blank message, mid-stream errors, `"kilometres"`, and `SecurityGuardrailsFilter` on `/mcp`/`/sse`.
- **`ai-rag`:** Test `QueryController` blank question (400), `IngestController` disallowed schemes/missing files/blank resources, keyword-only retrieval metadata preservation, duplicate identical chunks in one document, and null `ChatResponse`.
- **`ai-eval`:** Add MockMvc tests for `GET /runs/{runId}` (200 & 404), `matchesRegex` (valid & invalid), unknown criterion type, partial parallel failure + `SocketTimeoutException`/`HttpTimeoutException`, and `security` profile auth on `DELETE /runs` + rate limiting.
- **`ai-multimodal` / `ai-structured` / `ai-decision`:** Test missing-bean vs placeholder-key behavior and provider failures in `ai-multimodal`; invalid JSON / null output / `ExtractedResult` invariants / `JobHistory` year ordering in `ai-structured`; full-stack `DecisionConfig` + `JevDecisionClient` + `MockWebServer`, JSON `null` primary-key fallback, mismatched answer type / invalid `selectedChoiceId`, and timeout boundary values in `ai-decision`.

---

## Documentation drift

| File | Drift / issue | Evidence |
|---|---|---|
| `AGENTS.md` | Claims `ai-decision` lacks upstream HTTP mapping tests and `ai-observability` uses names as trace IDs and stop-time timestamps (both fixed); uses `mvn` instead of `./mvnw` and omits `-DexcludedGroups=docker` and the `security` profile. | `AGENTS.md:15-18,26,38` |
| `ai-common/README.md` | Claims `ApiExceptionHandler` maps non-domain errors to 500 and leaks raw exception messages; omits `security` profile components. | `ai-common/README.md:11,86` |
| `ai-rag/README.md` | Says *"Inline text wins when supplied"* (`IngestController` now rejects both with 400). | `ai-rag/README.md:39` |
| `ai-observability/README.md` | Claims a *"bounded single-writer queue"*, whereas `TraceSpanSink` uses an unbounded `newSingleThreadExecutor()`. | `ai-observability/README.md:93` |
| `ai-agents/README.md` | Still references `"Spring AI 2.1 RC2"` (`L18`) and claims MCP callback providers are covered by REST tests (`L107`). | `ai-agents/README.md:18,107` |
| `README.md` | Claims rate limiting is *"per credential"*, while Basic Auth falls back to remote IP. | `README.md:101` |
| `ai-multimodal/README.md` | States as fact that OpenAI inspects transcription filenames. | `ai-multimodal/README.md:59` |
| Stale Javadocs & snapshots | `CustomerOrder.java:7` (*"with line items"*), `ExtractionService.java:38` (*"Extracts a CandidateProfile"*), `EvalRunResponse.java:8-9`, `EvalController.java:18-23`, `EvalScaffoldController.java:8-11`, `AiObservabilityApplication.java:10`, `docs/upgrades/spring-boot-4.2-spring-ai-2.1.md:165`, `docs/spikes/46-decision-model-evaluation.md:20,36,39`. | See cited lines |

---

## Verification boundaries

**Verified statically in this review**

- Line-by-line review of all main sources, tests, POMs, YAML files, templates, and Markdown docs at `main@3c54c97`.
- `Map.of().containsKey(null)` NPE behavior verified against JDK 25 `ImmutableCollections$MapN` bytecode.
- Local link integrity verified across tracked Markdown files (`git status` clean prior to writing this snapshot).

**Not verified / remains unestablished**

- Live Ollama, OpenAI, Anthropic, and Jev endpoint behavior, schemas, or probability calibration.
- Docker-backed PGVector Testcontainers execution (`@Tag("docker")`) in this review pass.
- Runtime execution of tests in this review pass (findings are established from static inspection).

---

## Recommended execution tranches

1. **Tranche 1 — Critical security & crash fixes:** Restrict `IngestController` `source` (SSRF/LFI), harden `SecurityGuardrailsFilter` (`DELETE`/MCP/rate-limit bypass/filter order/path normalization), fix `ObservabilityController` `Map.of().containsKey(null)` NPE, isolate observability tests from `~/.spring-ai-apps/`, and add missing Boot 4 4xx handlers + 502/504 logging to `ApiExceptionHandler`.
2. **Tranche 2 — Core correctness & error sanitization:** Rework `TraceSpanSink` (bounded queue, writer-thread periodic pruning, per-write acks, shutdown guard, HikariCP sizing for `:memory:`), fix `EvalRunService` task cancellation/timeouts/ReDoS guard, fix `HybridDocumentRetriever` metadata + duplicate chunks + `RagQueryService` NPE, fix `AgentController` SSE `done`/406/error sanitization + `AgentService` multi-provider + `"kilometres"`, and harden `JevDecisionClient` (`NullNode` fallback + answer type/choice validation).
3. **Tranche 3 — Multimodal, structured & performance:** Profile-gate OpenAI media beans + pre-decode size/format/NaN checks in `ai-multimodal`, fix `ExtractedResult`/`CandidateProfile`/`JobHistory` + converter caching in `ai-structured`, add PGVector FTS GIN index + parallel retrieval + `LexicalReranker` O(N) pass in `ai-rag`, and migrate `ai-decision` to `RestClient` + Jackson 3.
4. **Tranche 4 — Hygiene, tests & docs:** Remove unused dependencies (`micrometer-tracing`, `spring-boot-starter-validation`, `jackson-datatype-jsr310`), fill the test gaps above, and reconcile `AGENTS.md` and module READMEs.
