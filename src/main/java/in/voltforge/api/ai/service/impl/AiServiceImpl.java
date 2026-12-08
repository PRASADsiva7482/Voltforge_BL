package in.voltforge.api.ai.service.impl;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import in.voltforge.api.ai.dto.*;
import in.voltforge.api.ai.gateway.AiGatewayException;
import in.voltforge.api.ai.gateway.AiGatewayPolicy;
import in.voltforge.api.ai.gateway.AiRequestAdmission;
import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.observability.AiTelemetry;
import in.voltforge.api.ai.service.AiService;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * Delegates VoltForge AI requests to the standalone Python AI microservice.
 */
@Slf4j
@Service
public class AiServiceImpl implements AiService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> MAP_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, String>>> STRING_MAP_LIST_TYPE = new TypeReference<>() {};
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_STRING_TYPE = new ParameterizedTypeReference<>() {};
    private static final String FALLBACK_CODE = """
            // VoltForge AI fallback code
            #include <Arduino.h>

            void setup() {
              Serial.begin(9600);
            }

            void loop() {
              delay(1000);
            }
            """;

    private final WebClient voltforgeAiWebClient;
    private final WebClient voltforgeAiStreamingClient;
    private final VoltforgeAiConfig aiConfig;
    private final JsonMapper objectMapper;
    private final AiGatewayPolicy gatewayPolicy;
    private final AiRequestAdmission requestAdmission;
    private final AiTelemetry telemetry;
    private final AiUsageLedger usageLedger;

    @Autowired
    public AiServiceImpl(@Qualifier("voltforgeAiWebClient") WebClient voltforgeAiWebClient,
                         @Qualifier("voltforgeAiStreamingClient") WebClient voltforgeAiStreamingClient,
                         VoltforgeAiConfig aiConfig,
                         JsonMapper objectMapper,
                         AiGatewayPolicy gatewayPolicy,
                         AiRequestAdmission requestAdmission,
                         AiTelemetry telemetry,
                         AiUsageLedger usageLedger) {
        this.voltforgeAiWebClient = voltforgeAiWebClient;
        this.voltforgeAiStreamingClient = voltforgeAiStreamingClient;
        this.aiConfig = aiConfig;
        this.objectMapper = objectMapper;
        this.gatewayPolicy = gatewayPolicy;
        this.requestAdmission = requestAdmission;
        this.telemetry = telemetry;
        this.usageLedger = usageLedger;
    }

    /** Compatibility constructor for focused tests without explicit usage ledger. */
    public AiServiceImpl(WebClient voltforgeAiWebClient,
                         WebClient voltforgeAiStreamingClient,
                         VoltforgeAiConfig aiConfig,
                         JsonMapper objectMapper,
                         AiGatewayPolicy gatewayPolicy,
                         AiRequestAdmission requestAdmission,
                         AiTelemetry telemetry) {
        this(voltforgeAiWebClient, voltforgeAiStreamingClient, aiConfig, objectMapper,
                gatewayPolicy, requestAdmission, telemetry, null);
    }

    /** Compatibility constructor for focused tests with explicit gateway collaborators. */
    public AiServiceImpl(WebClient voltforgeAiWebClient,
                         WebClient voltforgeAiStreamingClient,
                         VoltforgeAiConfig aiConfig,
                         JsonMapper objectMapper,
                         AiGatewayPolicy gatewayPolicy,
                         AiRequestAdmission requestAdmission) {
        this(voltforgeAiWebClient, voltforgeAiStreamingClient, aiConfig, objectMapper,
                gatewayPolicy, requestAdmission, new AiTelemetry(), null);
    }

    /** Compatibility constructor for focused unit tests and lightweight embedders. */
    public AiServiceImpl(WebClient voltforgeAiWebClient,
                         WebClient voltforgeAiStreamingClient,
                         VoltforgeAiConfig aiConfig,
                         JsonMapper objectMapper) {
        this(voltforgeAiWebClient, voltforgeAiStreamingClient, aiConfig, objectMapper,
                new AiGatewayPolicy(objectMapper, aiConfig), new AiRequestAdmission(aiConfig),
                new AiTelemetry(), null);
    }

    @Override
    public AiGenerateResponse generateCircuit(AiGenerateRequest request) {
        log.info("Delegating generateCircuit to VoltForge AI microservice");
        return callGenerateEndpoint("/api/v1/model/generate-code", request, "Circuit model generated by VoltForge AI.");
    }

    @Override
    public AiGenerateResponse suggestWiring(AiGenerateRequest request) {
        log.info("Delegating suggestWiring to VoltForge AI microservice");
        try {
            JsonNode data = post("/api/v1/model/suggest-wiring", buildGenerateBody(request));
            return AiGenerateResponse.builder()
                    .status(data.path("status").asString("SUCCESS"))
                    .message(data.path("message").asString("Wiring suggestions generated successfully."))
                    .wireSuggestions(parseWireSuggestions(data))
                    .additions(readMapList(data, "additions"))
                    .removals(readMapList(data, "removals"))
                    .codeFixes(readMapList(data, "codeFixes"))
                    .confidence(readDouble(data, "confidence"))
                    .build();
        } catch (Exception e) {
            log.error("AI suggestWiring request failed (errorType={})", e.getClass().getSimpleName());
            return AiGenerateResponse.builder()
                    .status("ERROR")
                    .message("VoltForge AI is temporarily unavailable. Please try again.")
                    .wireSuggestions(Collections.emptyList())
                    .build();
        }
    }

    @Override
    public AiGenerateResponse generateCode(AiGenerateRequest request) {
        log.info("Delegating generateCode to VoltForge AI microservice");
        return callGenerateEndpoint("/api/v1/model/generate-code", request, "Code generated successfully.");
    }

    @Override
    public AiChatResponse chat(AiChatRequest request) {
        log.info("Delegating chat to VoltForge AI microservice");
        gatewayPolicy.validateChatRequest(request);
        ensureChatSession(request);
        boolean trackLedger = isDirectOperation(request) && usageLedger != null;
        String operationId = trackLedger ? resolveDirectOperationId(request, "sync-" + UUID.randomUUID()) : null;
        String attemptId = trackLedger ? resolveDirectAttemptId(request, UUID.randomUUID().toString()) : null;
        long startedNanos = System.nanoTime();
        boolean reserved = trackLedger && usageLedger.reserve(operationId, attemptId, "chat.sync").reserved();
        try (AiRequestAdmission.Lease ignored = telemetry.measure(AiTelemetry.Stage.ADMISSION,
                () -> requestAdmission.acquireStreaming(request.getAuthenticatedUserId(), request.getProjectId()))) {
            JsonNode data = postChat("/api/v1/model/chat", buildChatBody(request), request);
            Map<String, Object> usageMap = readMap(data, "usage");
            if (reserved) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.finalizeAttempt(operationId, attemptId, "completed",
                        AiUsageLedger.fromAiUsageMap(usageMap, null, elapsedMs, 0));
            }

            return AiChatResponse.builder()
                    .schemaVersion(data.path("schemaVersion").asInt(1))
                    .contractVersion(data.path("contractVersion").asString("1.0.0"))
                    .requestId(readNullableText(data, "requestId"))
                    .sessionId(readNullableText(data, "sessionId"))
                    .projectRevision(readNullableText(data, "projectRevision"))
                    .model(readNullableText(data, "model"))
                    .mode(readNullableText(data, "mode"))
                    .artifact(readMap(data, "artifact"))
                    .readiness(readMap(data, "readiness"))
                    .reply(data.path("reply").asString("Unable to process query."))
                    .generatedCode(readNullableText(data, "generatedCode"))
                    .hasCode(data.path("hasCode").asBoolean(false))
                    .confidence(readDouble(data, "confidence"))
                    .citations(readMapList(data, "citations"))
                    .wireSuggestions(parseWireSuggestions(data))
                    .additions(readMapList(data, "additions"))
                    .removals(readMapList(data, "removals"))
                    .valueChanges(readMapList(data, "valueChanges"))
                    .codeFixes(readMapList(data, "codeFixes"))
                    .engineeringAuthorityActive(data.path("engineeringAuthorityActive").isBoolean()
                            ? data.path("engineeringAuthorityActive").asBoolean() : null)
                    .engineeringAuthority(readMap(data, "engineeringAuthority"))
                    .engineeringFindings(readMapList(data, "engineeringFindings"))
                    .omittedEngineeringFindingCount(data.path("omittedEngineeringFindingCount").isInt()
                            ? data.path("omittedEngineeringFindingCount").asInt() : null)
                    .localRetrieval(readMap(data, "localRetrieval"))
                    .internetRetrieval(readMap(data, "internetRetrieval"))
                    .grounding(readMap(data, "grounding"))
                    .memory(readMap(data, "memory"))
                    .usage(usageMap)
                    .build();

        } catch (AiGatewayException ex) {
            if (reserved) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.releaseAttempt(operationId, attemptId, "failed", AiUsageLedger.unavailable(elapsedMs));
            }
            telemetry.recordFaultCode(ex.getErrorCode());
            throw ex;
        } catch (RuntimeException e) {
            if (reserved) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.releaseAttempt(operationId, attemptId, "failed", AiUsageLedger.unavailable(elapsedMs));
            }
            log.error("AI chat request failed (errorType={})", e.getClass().getSimpleName());
            AiGatewayException mapped = mapGatewayException(e, "VoltForge AI is temporarily unavailable. Your project was not changed.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    @Override
    public Flux<ServerSentEvent<String>> chatStream(AiChatRequest request) {
        log.info("Delegating streaming chat to VoltForge AI microservice");
        ensureChatSession(request);
        String requestId = "gateway-" + UUID.randomUUID();
        boolean trackLedger = isDirectOperation(request) && usageLedger != null;
        String operationId = trackLedger ? resolveDirectOperationId(request, requestId) : null;
        String attemptId = trackLedger ? resolveDirectAttemptId(request, requestId) : null;
        return Flux.defer(() -> {
            AiTelemetry.Observation observation = telemetry.start("chat.stream");
            AiRequestAdmission.Lease lease = null;
            long startedNanos = System.nanoTime();
            boolean reserved = false;
            AtomicReference<Map<String, Object>> observedUsage = new AtomicReference<>();
            AtomicBoolean settled = new AtomicBoolean(false);
            try {
                gatewayPolicy.validateChatRequest(request);
                reserved = trackLedger && usageLedger.reserve(operationId, attemptId, "chat.stream").reserved();
                final boolean activeReservation = reserved;
                AiRequestAdmission.Lease acquiredLease = telemetry.measure(AiTelemetry.Stage.ADMISSION,
                        () -> requestAdmission.acquireStreaming(request.getAuthenticatedUserId(), request.getProjectId()));
                lease = acquiredLease;
                Map<String, Object> requestBody = buildChatBody(request);
                WebClient.RequestBodySpec requestSpec = voltforgeAiStreamingClient.post()
                        .uri("/api/v1/model/chat/stream")
                        .header("X-Voltforge-Request-Id", requestId)
                        .contentType(MediaType.APPLICATION_JSON);
                boolean sharingDisabled = isSharingDisabled(request);
                addMemoryIdentityHeaders(requestSpec, request.getAuthenticatedUserId(),
                        sharingDisabled ? null : request.getProjectId(), request.getSessionId());
                return requestSpec
                        .bodyValue(requestBody)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .retrieve()
                        // bodyToFlux is deliberately returned directly. Reactor
                        // cancellation closes the upstream HTTP response.
                        .bodyToFlux(SSE_STRING_TYPE)
                        .timeout(Duration.ofSeconds(aiConfig.effectiveStreamIdleTimeoutSeconds()))
                        .takeUntilOther(Mono.delay(Duration.ofSeconds(aiConfig.effectiveStreamingTimeoutSeconds()))
                                .then(Mono.error(new java.util.concurrent.TimeoutException(
                                        "AI streaming gateway deadline exceeded"))))
                        .doOnNext(event -> {
                            observeGatewayEvent(observation, event);
                            if (activeReservation) {
                                settleDirectStreamEvent(event, operationId, attemptId, startedNanos, observedUsage, settled);
                            }
                        })
                        .doOnCancel(() -> {
                            telemetry.finish(observation, "cancelled");
                            if (activeReservation && settled.compareAndSet(false, true)) {
                                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                                usageLedger.releaseAttempt(operationId, attemptId, "cancelled",
                                        AiUsageLedger.fromAiUsageMap(observedUsage.get(), AiUsageLedger.MeasurementStatus.PARTIAL, elapsedMs, 0));
                            }
                            log.debug("AI stream cancelled by gateway client (requestId={})", requestId);
                        })
                        .doOnError(error -> {
                            telemetry.finish(observation, telemetryOutcome(error));
                            if (activeReservation && settled.compareAndSet(false, true)) {
                                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                                usageLedger.releaseAttempt(operationId, attemptId, "failed",
                                        AiUsageLedger.fromAiUsageMap(observedUsage.get(), AiUsageLedger.MeasurementStatus.PARTIAL, elapsedMs, 0));
                            }
                        })
                        .doFinally(signal -> {
                            telemetry.finish(observation, streamOutcome(signal));
                            if (activeReservation && settled.compareAndSet(false, true)) {
                                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                                String outcome = signal == SignalType.CANCEL ? "cancelled"
                                        : (signal == SignalType.ON_ERROR ? "failed" : "interrupted");
                                usageLedger.releaseAttempt(operationId, attemptId, outcome,
                                        AiUsageLedger.fromAiUsageMap(observedUsage.get(), AiUsageLedger.MeasurementStatus.PARTIAL, elapsedMs, 0));
                            }
                            acquiredLease.close();
                        })
                        .onErrorResume(error -> {
                            log.error("AI streaming request failed (requestId={}, errorType={})",
                                    requestId, error.getClass().getSimpleName());
                            return Flux.just(gatewayErrorEvent(request, requestId, error));
                        });
            } catch (RuntimeException error) {
                log.warn("AI streaming setup failed (requestId={}, errorType={})",
                        requestId, error.getClass().getSimpleName());
                if (lease != null) {
                    lease.close();
                }
                if (reserved && settled.compareAndSet(false, true)) {
                    long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                    String outcome = error instanceof AiGatewayException gatewayError
                            && gatewayError.getStatus() == HttpStatus.TOO_MANY_REQUESTS
                            ? "rejected" : "failed";
                    usageLedger.releaseAttempt(operationId, attemptId, outcome, AiUsageLedger.unavailable(elapsedMs));
                }
                telemetry.finish(observation,
                        error instanceof AiGatewayException gatewayError
                                && gatewayError.getStatus() == org.springframework.http.HttpStatus.TOO_MANY_REQUESTS
                                ? "rejected" : "failure");
                return Flux.just(gatewayErrorEvent(request, requestId, error));
            }
        }).onErrorResume(error -> Flux.just(gatewayErrorEvent(request, requestId, error)));
    }

    private static boolean isDirectOperation(AiChatRequest request) {
        String opId = request != null ? request.getOperationId() : null;
        return opId == null || !opId.startsWith("conv:");
    }

    private static String resolveDirectOperationId(AiChatRequest request, String fallbackSuffix) {
        if (request != null && request.getOperationId() != null && !request.getOperationId().isBlank()) {
            return request.getOperationId();
        }
        return "direct:" + fallbackSuffix;
    }

    private static String resolveDirectAttemptId(AiChatRequest request, String fallback) {
        if (request != null && request.getAttemptId() != null && !request.getAttemptId().isBlank()) {
            return request.getAttemptId();
        }
        return fallback;
    }

    private void settleDirectStreamEvent(
            ServerSentEvent<String> event,
            String operationId,
            String attemptId,
            long startedNanos,
            AtomicReference<Map<String, Object>> observedUsage,
            AtomicBoolean settled) {
        if (event.data() == null || event.data().isBlank() || "[DONE]".equals(event.data())) {
            return;
        }
        try {
            var root = objectMapper.readTree(event.data());
            var payload = root.has("payload") && root.get("payload").isObject() ? root.get("payload") : root;
            String type = event.event();
            if (type == null || type.isBlank()) {
                type = root.path("type").asString("");
            }
            if (payload.has("usage") && payload.get("usage").isObject()) {
                observedUsage.set(objectMapper.convertValue(payload.get("usage"), MAP_TYPE));
            }
            if (("complete".equals(type) || "done".equals(type)) && settled.compareAndSet(false, true)) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.finalizeAttempt(operationId, attemptId, "completed",
                        AiUsageLedger.fromAiUsageMap(observedUsage.get(), null, elapsedMs, 0));
            } else if ("error".equals(type) && settled.compareAndSet(false, true)) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.releaseAttempt(operationId, attemptId, "failed",
                        AiUsageLedger.fromAiUsageMap(observedUsage.get(), AiUsageLedger.MeasurementStatus.PARTIAL, elapsedMs, 0));
            }
        } catch (RuntimeException ignored) {
            // Malformed SSE frames must not disrupt streaming.
        }
    }

    private String streamOutcome(SignalType signal) {
        if (signal == SignalType.CANCEL) {
            return "cancelled";
        }
        if (signal == SignalType.ON_ERROR) {
            return "failure";
        }
        return "success";
    }

    private void observeGatewayEvent(AiTelemetry.Observation observation, ServerSentEvent<String> event) {
        String type = event.event();
        if (event.data() == null || (event.data().isBlank() && event.comment() != null)) {
            if ((type == null || type.isBlank()) && event.comment() != null) {
                type = "keepalive";
            }
            telemetry.observeStreamEvent(observation, type, 0);
            return;
        }
        int bytes = event.data().getBytes(StandardCharsets.UTF_8).length;
        try {
            var root = objectMapper.readTree(event.data());
            var payload = root.has("payload") ? root.get("payload") : root;
            if (type == null || type.isBlank()) type = root.path("type").asString("");
            if ("token".equals(type) || "delta".equals(type)) {
                String text = payload.path("delta").asString(payload.path("token").asString(payload.path("content").asString("")));
                bytes = text.getBytes(StandardCharsets.UTF_8).length;
            }
            if ("error".equals(type)) {
                String errorCode = payload.path("code").asString("");
                telemetry.recordFaultCode(errorCode);
                if ("AI_BUSY".equals(errorCode)) {
                    telemetry.recordAdmissionRejected("AI_BUSY");
                }
            }
        } catch (RuntimeException ignored) {
            // Diagnostics must not change transport behavior or count malformed data as a token.
            if ("token".equals(type) || "delta".equals(type)) bytes = 0;
        }
        telemetry.observeStreamEvent(observation, type, bytes);
    }

    private ServerSentEvent<String> gatewayErrorEvent(AiChatRequest request, String requestId, Throwable error) {
        String code = "AI_GATEWAY_STREAM_FAILED";
        String message = "The VoltForge AI response could not continue.";
        boolean retryable = true;
        Integer retryAfterSeconds = null;
        if (error instanceof AiGatewayException gatewayError) {
            code = gatewayError.getErrorCode();
            message = gatewayError.getMessage();
            retryable = gatewayError.isRetryable();
            retryAfterSeconds = gatewayError.getRetryAfterSeconds();
            if (retryAfterSeconds == null && gatewayError.getStatus() == HttpStatus.TOO_MANY_REQUESTS) {
                retryAfterSeconds = 5;
            }
        } else if (isTimeoutException(error)) {
            code = "AI_GENERATION_TIMEOUT";
            message = "The VoltForge AI response timed out. Retry with a shorter question or less project context.";
            retryable = true;
        } else if (error instanceof org.springframework.web.reactive.function.client.WebClientResponseException upstream) {
            int status = upstream.getStatusCode().value();
            if (status == 401 || status == 403) {
                code = "AI_SERVICE_AUTH_FAILED";
                message = "The backend could not authenticate with the AI service.";
                retryable = false;
            } else if (status == 429) {
                code = "AI_BUSY";
                message = "The AI service is busy. Retry shortly.";
                retryable = true;
                retryAfterSeconds = parseRetryAfterSeconds(upstream.getHeaders().getFirst("Retry-After"), 5);
                telemetry.recordAdmissionRejected("AI_BUSY");
            } else if (status == 413 || status == 422) {
                code = "AI_REQUEST_LIMIT_REACHED";
                message = "The AI request was rejected. Reduce the question or selected context.";
                retryable = false;
            } else if (status == 503) {
                code = "AI_SERVICE_UNAVAILABLE";
                message = "The AI service is not ready. Your conversation is preserved.";
                retryable = true;
                retryAfterSeconds = parseRetryAfterSeconds(upstream.getHeaders().getFirst("Retry-After"), 5);
            }
        } else if (error instanceof org.springframework.web.reactive.function.client.WebClientRequestException) {
            code = "AI_SERVICE_UNAVAILABLE";
            message = "The backend could not reach the AI service.";
            retryable = true;
            retryAfterSeconds = 5;
        }
        if (retryAfterSeconds == null && Set.of(
                "AI_BUSY", "AI_USER_STREAM_LIMIT", "AI_PROJECT_STREAM_LIMIT",
                "AI_GLOBAL_STREAM_LIMIT", "AI_SERVICE_UNAVAILABLE").contains(code)) {
            retryAfterSeconds = 5;
        }

        telemetry.recordFaultCode(code);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("schemaVersion", 1);
        payload.put("contractVersion", "1.0.0");
        payload.put("type", "error");
        payload.put("eventId", "event:v1:" + requestId + ":0");
        payload.put("sequence", 0);
        payload.put("requestId", requestId);
        payload.put("sessionId", contractToken(request != null ? request.getSessionId() : null, "session:unknown"));
        payload.put("projectRevision", contractToken(request != null ? request.getProjectRevision() : null, "client:unbound"));
        if (request != null && request.getAttemptId() != null && !request.getAttemptId().isBlank()) {
            payload.put("attemptId", request.getAttemptId());
        }
        payload.put("model", "voltforge-local-engine-v1");
        payload.put("mode", "unavailable");
        ObjectNode artifact = payload.putObject("artifact");
        artifact.put("artifactVersion", "gateway-unavailable-v1");
        artifact.put("runtimeState", "unavailable");
        artifact.put("ready", false);

        ObjectNode eventPayload = payload.putObject("payload");
        eventPayload.put("type", "error");
        eventPayload.put("code", code);
        eventPayload.put("message", message);
        eventPayload.put("retryable", retryable);
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            eventPayload.put("retryAfterSeconds", retryAfterSeconds);
        }
        if (request != null && request.getAttemptId() != null && !request.getAttemptId().isBlank()) {
            eventPayload.put("attemptId", request.getAttemptId());
        }
        // Keep the temporary flat shape consumed by older UI clients.
        payload.put("code", code);
        payload.put("message", message);
        payload.put("retryable", retryable);
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            payload.put("retryAfterSeconds", retryAfterSeconds);
        }
        return ServerSentEvent.<String>builder(payload.toString()).event("error").build();
    }

    private String contractToken(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String token = value.replaceAll("[^A-Za-z0-9._:@/+\\-]", "_");
        return token.length() >= 3 ? token.substring(0, Math.min(token.length(), 160)) : fallback;
    }

    private Map<String, Object> buildChatBody(AiChatRequest request) {
        List<Map<String, String>> history = new ArrayList<>();
        if (request.getHistory() != null) {
            for (var msg : request.getHistory()) {
                history.add(Map.of(
                        "role", nullToEmpty(msg.getRole()),
                        "content", nullToEmpty(msg.getContent())
                ));
            }
        }
        boolean sharingDisabled = isSharingDisabled(request);
        Map<String, Object> provenance = sharingDisabled
                ? Map.of(
                        "source", "none",
                        "includeProjectContext", false,
                        "liveExecutionAttached", false,
                        "selectedOutputAttached", false)
                : (request.getContextProvenance() != null
                        ? request.getContextProvenance()
                        : gatewayPolicy.buildContextProvenance(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 1);
        body.put("contractVersion", "1.0.0");
        body.put("message", request.getMessage());
        body.put("sessionId", request.getSessionId());
        body.put("includeProjectContext", sharingDisabled ? Boolean.FALSE : request.getIncludeProjectContext());
        body.put("contextProvenance", provenance);
        body.put("projectId", sharingDisabled ? null : request.getProjectId());
        body.put("projectRevision", sharingDisabled ? null : request.getProjectRevision());
        body.put("context", !sharingDisabled && request.getContext() != null ? request.getContext() : "");
        body.put("canvasContext", !sharingDisabled && request.getCanvasContext() != null ? request.getCanvasContext() : "");
        body.put("boardType", !sharingDisabled ? defaultString(request.getBoardType(), "unspecified") : "unspecified");
        body.put("components", !sharingDisabled && request.getComponents() != null ? request.getComponents() : Collections.emptyList());
        body.put("wires", !sharingDisabled && request.getWires() != null ? request.getWires() : Collections.emptyList());
        body.put("netlist", !sharingDisabled && request.getNetlist() != null ? request.getNetlist() : Collections.emptyMap());
        body.put("code", !sharingDisabled ? defaultString(request.getCode(), "") : "");
        body.put("canvasData", !sharingDisabled && request.getCanvasData() != null ? request.getCanvasData() : Collections.emptyMap());
        body.put("simulationState", !sharingDisabled && request.getSimulationState() != null ? request.getSimulationState() : Collections.emptyMap());
        body.put("history", history);
        body.put("files", !sharingDisabled && request.getFiles() != null ? request.getFiles() : Collections.emptyList());
        body.put("diagnostics", !sharingDisabled && request.getDiagnostics() != null ? request.getDiagnostics() : Collections.emptyList());
        // Browser/client memory is never trusted. The Python service loads only
        // entries bound to the authenticated identity headers below.
        body.put("memory", Collections.emptyList());
        body.put("approvedUserPreferences", request.getApprovedUserPreferences() != null ? request.getApprovedUserPreferences() : Collections.emptyMap());
        // Evidence is produced by retrieval, never forwarded from a browser payload.
        body.put("research", request.getResearch() != null ? request.getResearch() : AiResearchRequest.disabled());
        body.put("attemptId", request.getAttemptId());
        body.put("authorizedDocumentEvidence", request.getAuthorizedDocumentEvidence()!=null?request.getAuthorizedDocumentEvidence():Collections.emptyList());
        return body;
    }

    @Override
    public Map<String, Object> inspectMemory(String userId, String projectId, String sessionId, String projectRevision) {
        String uri = "/api/v1/model/memory";
        if (projectRevision != null && !projectRevision.isBlank()) {
            uri += "?projectRevision=" + encodeQuery(projectRevision);
        }
        return memoryRequest(HttpMethod.GET, uri, null, userId, projectId, sessionId);
    }

    @Override
    public Map<String, Object> setMemoryPreference(String userId, String projectId, String sessionId,
                                                    AiMemoryPreferenceRequest request) {
        return memoryRequest(HttpMethod.PUT, "/api/v1/model/memory/preferences",
                objectMapper.convertValue(request, MAP_TYPE),
                userId, projectId, sessionId);
    }

    @Override
    public Map<String, Object> createMemoryEntry(String userId, String projectId, String sessionId,
                                                 AiMemoryWriteRequest request) {
        return memoryRequest(HttpMethod.POST, "/api/v1/model/memory/entries",
                objectMapper.convertValue(request, MAP_TYPE),
                userId, projectId, sessionId);
    }

    @Override
    public Map<String, Object> correctMemoryEntry(String userId, String projectId, String sessionId,
                                                  String memoryId, AiMemoryCorrectionRequest request) {
        return memoryRequest(HttpMethod.PATCH, "/api/v1/model/memory/entries/" + encodePath(memoryId),
                objectMapper.convertValue(request, MAP_TYPE),
                userId, projectId, sessionId);
    }

    @Override
    public Map<String, Object> deleteMemoryEntry(String userId, String projectId, String sessionId,
                                                 String memoryId) {
        return memoryRequest(HttpMethod.DELETE, "/api/v1/model/memory/entries/" + encodePath(memoryId),
                null, userId, projectId, sessionId);
    }

    @Override
    public Map<String, Object> clearMemory(String userId, String projectId, String sessionId, String scope) {
        return memoryRequest(HttpMethod.DELETE, "/api/v1/model/memory?scope=" + encodeQuery(scope),
                null, userId, projectId, sessionId);
    }

    @Override
    public AiCodeReviewResponse reviewCode(AiCodeReviewRequest request) {
        log.info("Delegating reviewCode to VoltForge AI microservice");
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("boardType", defaultString(request.getBoardType(), "ARDUINO_UNO"));
            requestBody.put("code", defaultString(request.getCode(), ""));
            requestBody.put("componentTypes", request.getComponentTypes() != null ? request.getComponentTypes() : Collections.emptyList());
            requestBody.put("components", request.getComponents() != null ? request.getComponents() : Collections.emptyList());
            requestBody.put("wires", request.getWires() != null ? request.getWires() : Collections.emptyList());
            requestBody.put("circuitDescription", defaultString(request.getCircuitDescription(), ""));
            requestBody.put("compilerDiagnostics", request.getCompilerDiagnostics() != null ? request.getCompilerDiagnostics() : Collections.emptyList());

            JsonNode data = post("/api/v1/model/review-code", requestBody);
            return AiCodeReviewResponse.builder()
                    .summary(data.path("summary").asString("Code review completed."))
                    .issues(parseReviewIssues(data))
                    .suggestions(readStringList(data, "suggestions"))
                    .improvedCode(data.path("improvedCode").asString(defaultString(request.getCode(), "")))
                    .score(data.path("score").asInt(100))
                    .confidence(readDouble(data, "confidence"))
                    .build();
        } catch (Exception e) {
            log.error("AI code-review request failed (errorType={})", e.getClass().getSimpleName());
            return AiCodeReviewResponse.builder()
                    .summary("AI code review is currently unavailable.")
                    .issues(Collections.emptyList())
                    .suggestions(List.of("Verify board compilation locally using the compile service."))
                    .improvedCode(request.getCode())
                    .score(0)
                    .confidence(0.0)
                    .build();
        }
    }

    @Override
    public AiGenerateResponse schematicToCode(AiSchematicToCodeRequest request) {
        log.info("Delegating schematicToCode to VoltForge AI microservice");
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("components", toMaps(request.getComponents()));
            requestBody.put("wires", toMaps(request.getWires()));
            requestBody.put("boardType", defaultString(request.getBoardType(), "ARDUINO_UNO"));
            requestBody.put("code", defaultString(request.getCode(), ""));
            requestBody.put("additionalInstructions", defaultString(request.getAdditionalInstructions(), ""));

            JsonNode data = post("/api/v1/model/schematic-to-code", requestBody);
            return AiGenerateResponse.builder()
                    .status(data.path("status").asString("SUCCESS"))
                    .message(data.path("message").asString("Code generated successfully from schematic layout."))
                    .generatedCode(data.path("generatedCode").asString(""))
                    .confidence(readDouble(data, "confidence"))
                    .citations(readStringMapList(data, "citations"))
                    .build();

        } catch (Exception e) {
            log.error("AI schematic-to-code request failed (errorType={})", e.getClass().getSimpleName());
            return AiGenerateResponse.builder()
                    .status("ERROR")
                    .message("VoltForge AI is temporarily unavailable. Please try again.")
                    .generatedCode(generateFallbackCode("schematicToCode"))
                    .confidence(0.0)
                    .build();
        }
    }

    @Override
    public AiValidatorResponse validateCircuit(AiValidatorRequest request) {
        log.info("Delegating validateCircuit to VoltForge AI microservice");
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("components", toMaps(request.getComponents()));
            requestBody.put("wires", toMaps(request.getWires()));
            requestBody.put("boardType", defaultString(request.getBoardType(), "ARDUINO_UNO"));
            requestBody.put("code", defaultString(request.getCode(), ""));
            requestBody.put("context", defaultString(request.getContext(), ""));
            requestBody.put("compilerDiagnostics", request.getCompilerDiagnostics() != null ? request.getCompilerDiagnostics() : Collections.emptyList());

            JsonNode data = post("/api/v1/model/validate-circuit", requestBody);

            return AiValidatorResponse.builder()
                    .isValid(data.path("isValid").asBoolean(true))
                    .safetyScore(data.path("safetyScore").asInt(100))
                    .issues(parseValidationIssues(data))
                    .generalFeedback(data.path("generalFeedback").asString(""))
                    .additions(readMapList(data, "additions"))
                    .removals(readMapList(data, "removals"))
                    .valueChanges(readMapList(data, "valueChanges"))
                    .wireSuggestions(parseWireSuggestions(data))
                    .codeFixes(readMapList(data, "codeFixes"))
                    .confidence(readDouble(data, "confidence"))
                    .build();

        } catch (Exception e) {
            log.error("AI circuit-validation request failed (errorType={})", e.getClass().getSimpleName());
            return AiValidatorResponse.builder()
                    .isValid(false)
                    .safetyScore(0)
                    .issues(Collections.emptyList())
                    .generalFeedback("AI microservice is currently offline.")
                    .additions(Collections.emptyList())
                    .removals(Collections.emptyList())
                    .valueChanges(Collections.emptyList())
                    .wireSuggestions(Collections.emptyList())
                    .codeFixes(Collections.emptyList())
                    .confidence(0.0)
                    .build();
        }
    }

    @Override
    public Map<String, Object> getHardwareCoverage() {
        try {
            JsonNode data = get("/api/v1/model/hardware-coverage");
            return objectMapper.convertValue(data, MAP_TYPE);
        } catch (RuntimeException ex) {
            log.warn("AI hardware coverage unavailable (errorType={})", ex.getClass().getSimpleName());
            AiGatewayException mapped = mapGatewayException(ex, "Hardware coverage is temporarily unavailable.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    @Override
    public Map<String, Object> getResearchCapabilities() {
        try {
            return objectMapper.convertValue(get("/api/v1/model/research/capabilities"), MAP_TYPE);
        } catch (RuntimeException ex) {
            log.warn("AI research capabilities unavailable (errorType={})", ex.getClass().getSimpleName());
            AiGatewayException mapped = mapGatewayException(
                    ex, "Research capabilities are temporarily unavailable. Ordinary chat uses the local model.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    @Override
    public Map<String, Object> getComponentCoverage() {
        try {
            JsonNode data = get("/api/v1/model/component-coverage");
            return objectMapper.convertValue(data, MAP_TYPE);
        } catch (RuntimeException ex) {
            log.warn("AI component coverage unavailable (errorType={})", ex.getClass().getSimpleName());
            AiGatewayException mapped = mapGatewayException(ex, "Component coverage is temporarily unavailable.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    @Override
    public Map<String, Object> runPcbDrc(PcbManufacturingRequest request) {
        log.info("Delegating PCB DRC to VoltForge AI microservice");
        try {
            JsonNode data = post("/api/v1/model/circuit/drc-check", buildPcbManufacturingBody(request));
            return objectMapper.convertValue(data, MAP_TYPE);
        } catch (Exception e) {
            log.error("AI PCB DRC request failed (errorType={})", e.getClass().getSimpleName());
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("passed", false);
            fallback.put("totalViolations", 1);
            fallback.put("errors", 1);
            fallback.put("warnings", 0);
            fallback.put("violations", List.of(Map.of(
                    "id", "drc_service_unavailable",
                    "severity", "ERROR",
                    "rule", "DRC service availability",
                    "message", "PCB DRC service is unavailable. Please try again."
            )));
            fallback.put("rulesChecked", Collections.emptyList());
            return fallback;
        }
    }

    @Override
    public byte[] exportPcbGerber(PcbManufacturingRequest request) {
        log.info("Delegating PCB Gerber export to VoltForge AI microservice");
        AiTelemetry.Observation observation = telemetry.start("gerber");
        Duration timeout = Duration.ofSeconds(aiConfig.getTimeoutSeconds());
        try {
            byte[] response = voltforgeAiWebClient.post()
                    .uri("/api/v1/model/circuit/export-gerber")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(buildPcbManufacturingBody(request))
                    .retrieve()
                    .bodyToMono(byte[].class)
                    .timeout(timeout)
                    .block(timeout);
            telemetry.finish(observation, "success");
            return response != null ? response : new byte[0];
        } catch (RuntimeException error) {
            log.warn("AI PCB Gerber export failed (errorType={})", error.getClass().getSimpleName());
            telemetry.finish(observation, telemetryOutcome(error));
            AiGatewayException mapped = mapGatewayException(error, "PCB Gerber export is temporarily unavailable.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    private AiGenerateResponse callGenerateEndpoint(String uri, AiGenerateRequest request, String defaultMessage) {
        try {
            JsonNode data = post(uri, buildGenerateBody(request));
            return AiGenerateResponse.builder()
                    .status(data.path("status").asString("SUCCESS"))
                    .message(data.path("message").asString(defaultMessage))
                    .canvasLayout(readMap(data, "canvasLayout"))
                    .componentConfig(readMap(data, "componentConfig"))
                    .wireSuggestions(parseWireSuggestions(data))
                    .generatedCode(data.path("generatedCode").asString(""))
                    .additions(readMapList(data, "additions"))
                    .removals(readMapList(data, "removals"))
                    .codeFixes(readMapList(data, "codeFixes"))
                    .citations(readStringMapList(data, "citations"))
                    .confidence(readDouble(data, "confidence"))
                    .build();
        } catch (Exception e) {
            log.error("AI generation request failed (errorType={})", e.getClass().getSimpleName());
            return AiGenerateResponse.builder()
                    .status("ERROR")
                    .message("VoltForge AI is temporarily unavailable. Please try again.")
                    .generatedCode(generateFallbackCode(request != null ? request.getPrompt() : ""))
                    .confidence(0.0)
                    .build();
        }
    }

    private JsonNode post(String uri, Map<String, Object> requestBody) {
        AiTelemetry.Observation observation = telemetry.start(operationForUri(uri));
        Duration timeout = Duration.ofSeconds(aiConfig.getTimeoutSeconds());
        try {
            JsonNode response = voltforgeAiWebClient.post()
                    .uri(uri)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .timeout(timeout)
                    .block(timeout);
            telemetry.finish(observation, "success");
            return unwrapData(response);
        } catch (RuntimeException error) {
            telemetry.finish(observation, telemetryOutcome(error));
            throw error;
        }
    }

    private JsonNode get(String uri) {
        AiTelemetry.Observation observation = telemetry.start(operationForUri(uri));
        Duration timeout = Duration.ofSeconds(aiConfig.getTimeoutSeconds());
        try {
            JsonNode response = voltforgeAiWebClient.get()
                    .uri(uri)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .timeout(timeout)
                    .block(timeout);
            telemetry.finish(observation, "success");
            return unwrapData(response);
        } catch (RuntimeException error) {
            telemetry.finish(observation, telemetryOutcome(error));
            throw error;
        }
    }

    private JsonNode postChat(String uri, Map<String, Object> requestBody, AiChatRequest request) {
        AiTelemetry.Observation observation = telemetry.start("chat.sync");
        Duration timeout = Duration.ofSeconds(aiConfig.getTimeoutSeconds());
        try {
            WebClient.RequestBodySpec requestSpec = voltforgeAiWebClient.post().uri(uri);
            boolean sharingDisabled = isSharingDisabled(request);
            addMemoryIdentityHeaders(requestSpec, request.getAuthenticatedUserId(),
                    sharingDisabled ? null : request.getProjectId(), request.getSessionId());
            JsonNode response = requestSpec
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .timeout(timeout)
                    .block(timeout);
            telemetry.finish(observation, "success");
            return unwrapData(response);
        } catch (RuntimeException error) {
            telemetry.finish(observation, telemetryOutcome(error));
            throw error;
        }
    }

    private String operationForUri(String uri) {
        if (uri == null) {
            return "other";
        }
        if (uri.contains("review-code")) return "review";
        if (uri.contains("validate-circuit")) return "validation";
        if (uri.contains("schematic-to-code")) return "schematic";
        if (uri.contains("drc-check")) return "drc";
        if (uri.contains("hardware-coverage")) return "hardware-coverage";
        if (uri.contains("component-coverage")) return "component-coverage";
        if (uri.contains("generate-code") || uri.contains("suggest-wiring")) return "generation";
        return "other";
    }

    private String telemetryOutcome(Throwable error) {
        if (isTimeoutException(error)
                || error.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("timeout")) {
            return "timeout";
        }
        if (error instanceof AiGatewayException gatewayError
                && gatewayError.getStatus() == org.springframework.http.HttpStatus.TOO_MANY_REQUESTS) {
            return "rejected";
        }
        return "failure";
    }

    public static boolean isTimeoutException(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 16) {
            if (current instanceof java.util.concurrent.TimeoutException
                    || current instanceof io.netty.handler.timeout.TimeoutException) {
                return true;
            }
            if (current instanceof IllegalStateException
                    && current.getMessage() != null
                    && current.getMessage().contains("Timeout on blocking read")) {
                return true;
            }
            if (current instanceof org.springframework.web.reactive.function.client.WebClientResponseException responseEx
                    && responseEx.getStatusCode().value() == 504) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private AiGatewayException mapGatewayException(Throwable error, String unavailableMessage) {
        if (error instanceof AiGatewayException gatewayError) {
            return gatewayError;
        }
        if (isTimeoutException(error)) {
            return new AiGatewayException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "AI_GENERATION_TIMEOUT",
                    "The VoltForge AI request timed out. Retry shortly.",
                    true);
        }
        if (error instanceof org.springframework.web.reactive.function.client.WebClientResponseException upstream) {
            int status = upstream.getStatusCode().value();
            if (status == 401 || status == 403) {
                return new AiGatewayException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "AI_SERVICE_AUTH_FAILED",
                        "The backend could not authenticate with the AI service.",
                        false);
            }
            if (status == 429) {
                int retryAfter = parseRetryAfterSeconds(upstream.getHeaders().getFirst("Retry-After"), 5);
                telemetry.recordAdmissionRejected("AI_BUSY");
                return new AiGatewayException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "AI_BUSY",
                        "The AI service is busy. Retry shortly.",
                        true,
                        retryAfter);
            }
            if (status == 413 || status == 422) {
                return new AiGatewayException(
                        HttpStatus.valueOf(status),
                        "AI_REQUEST_LIMIT_REACHED",
                        "The AI request was rejected. Reduce the question or selected context.",
                        false);
            }
            if (status == 503) {
                int retryAfter = parseRetryAfterSeconds(upstream.getHeaders().getFirst("Retry-After"), 5);
                return new AiGatewayException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "AI_SERVICE_UNAVAILABLE",
                        unavailableMessage,
                        true,
                        retryAfter);
            }
            if (status >= 500) {
                return new AiGatewayException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "AI_SERVICE_UNAVAILABLE",
                        unavailableMessage,
                        true);
            }
            return new AiGatewayException(
                    HttpStatus.BAD_REQUEST,
                    "AI_REQUEST_INVALID",
                    "The AI request could not be processed.",
                    false);
        }
        if (error instanceof org.springframework.web.reactive.function.client.WebClientRequestException) {
            return new AiGatewayException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_SERVICE_UNAVAILABLE",
                    "The backend could not reach the AI service.",
                    true,
                    5);
        }
        return new AiGatewayException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "AI_SERVICE_UNAVAILABLE",
                unavailableMessage,
                true);
    }

    private int parseRetryAfterSeconds(String headerValue, int fallback) {
        if (headerValue != null) {
            String trimmed = headerValue.trim();
            if (!trimmed.isEmpty() && trimmed.chars().allMatch(Character::isDigit)) {
                try {
                    int parsed = Integer.parseInt(trimmed);
                    if (parsed > 0) {
                        return Math.min(parsed, 300);
                    }
                } catch (NumberFormatException ignored) {
                    // Use fallback when header overflows int range.
                }
            }
        }
        return fallback;
    }

    private Map<String, Object> memoryRequest(HttpMethod method, String uri,
                                               Map<String, Object> body,
                                               String userId, String projectId, String sessionId) {
        AiTelemetry.Observation observation = telemetry.start("memory");
        Duration timeout = Duration.ofSeconds(aiConfig.getTimeoutSeconds());
        try {
            WebClient.RequestBodySpec requestSpec = voltforgeAiWebClient.method(method).uri(uri);
            addMemoryIdentityHeaders(requestSpec, userId, projectId, sessionId);
            WebClient.RequestHeadersSpec<?> prepared = body == null
                    ? requestSpec
                    : requestSpec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            JsonNode response = prepared.retrieve()
                    .bodyToMono(JsonNode.class)
                    .timeout(timeout)
                    .block(timeout);
            telemetry.finish(observation, "success");
            JsonNode value = unwrapData(response);
            return objectMapper.convertValue(value, MAP_TYPE);
        } catch (RuntimeException error) {
            log.warn("AI memory request failed (errorType={})", error.getClass().getSimpleName());
            telemetry.finish(observation, telemetryOutcome(error));
            AiGatewayException mapped = mapGatewayException(error, "AI memory service is temporarily unavailable.");
            telemetry.recordFaultCode(mapped.getErrorCode());
            throw mapped;
        }
    }

    private boolean isSharingDisabled(AiChatRequest request) {
        return request == null
                || Boolean.FALSE.equals(request.getIncludeProjectContext())
                || (request.getIncludeProjectContext() == null
                    && (request.getProjectId() == null || request.getProjectId().isBlank()));
    }

    private void addMemoryIdentityHeaders(WebClient.RequestHeadersSpec<?> request,
                                          String userId, String projectId, String sessionId) {
        if (userId != null && !userId.isBlank()) request.header("X-Voltforge-User-Id", userId);
        if (projectId != null && !projectId.isBlank()) request.header("X-Voltforge-Project-Id", projectId);
        if (sessionId != null && !sessionId.isBlank()) request.header("X-Voltforge-Session-Id", sessionId);
    }

    private void ensureChatSession(AiChatRequest request) {
        if (request.getAttemptId() == null || request.getAttemptId().isBlank()) {
            request.setAttemptId(UUID.randomUUID().toString());
        }
        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            request.setSessionId(UUID.randomUUID().toString());
        }
    }

    private String encodeQuery(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private String encodePath(String value) {
        return value.replaceAll("[^A-Za-z0-9._:-]", "");
    }

    private JsonNode unwrapData(JsonNode response) {
        if (response == null) {
            return objectMapper.createObjectNode();
        }
        if (response.has("data") && response.get("data").isObject()) {
            return response.get("data");
        }
        return response;
    }

    private Map<String, Object> buildGenerateBody(AiGenerateRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        String boardType = request != null && request.getBoardType() != null ? request.getBoardType().name() : "ARDUINO_UNO";
        List<Map<String, Object>> components = request != null && request.getComponents() != null
                ? request.getComponents()
                : Collections.emptyList();

        body.put("boardType", boardType);
        body.put("prompt", request != null ? defaultString(request.getPrompt(), "") : "");
        body.put("components", components);
        body.put("wires", request != null && request.getWires() != null ? request.getWires() : Collections.emptyList());
        body.put("code", request != null ? defaultString(request.getCode(), "") : "");
        body.put("context", request != null ? defaultString(request.getContext(), "") : "");
        body.put("componentTypes", request != null && request.getComponentTypes() != null ? request.getComponentTypes() : Collections.emptyList());
        return body;
    }

    private Map<String, Object> buildPcbManufacturingBody(PcbManufacturingRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("boardWidth_mm", request != null && request.getBoardWidthMm() != null ? request.getBoardWidthMm() : 100.0);
        body.put("boardHeight_mm", request != null && request.getBoardHeightMm() != null ? request.getBoardHeightMm() : 80.0);
        body.put("footprints", request != null && request.getFootprints() != null ? request.getFootprints() : Collections.emptyList());
        body.put("traces", request != null && request.getTraces() != null ? request.getTraces() : Collections.emptyList());
        body.put("vias", request != null && request.getVias() != null ? request.getVias() : Collections.emptyList());
        body.put("wires", request != null && request.getWires() != null ? request.getWires() : Collections.emptyList());
        body.put("projectName", sanitizeProjectName(request != null ? request.getProjectName() : null));
        return body;
    }

    private String sanitizeProjectName(String value) {
        String name = value != null && !value.isBlank() ? value : "VoltForge_PCB";
        return name.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private List<AiWireSuggestion> parseWireSuggestions(JsonNode data) {
        JsonNode suggestionsNode = data.path("suggestions");
        if (!suggestionsNode.isArray()) {
            suggestionsNode = data.path("wireSuggestions");
        }
        if (!suggestionsNode.isArray()) {
            return Collections.emptyList();
        }
        List<AiWireSuggestion> suggestions = new ArrayList<>();
        for (JsonNode node : suggestionsNode) {
            suggestions.add(AiWireSuggestion.builder()
                    .fromComponentId(node.path("fromComponentId").asString())
                    .fromPin(node.path("fromPin").asString())
                    .toComponentId(node.path("toComponentId").asString())
                    .toPin(node.path("toPin").asString())
                    .color(node.path("color").asString("#3b82f6"))
                    .description(node.path("description").asString())
                    .build());
        }
        return suggestions;
    }

    private List<AiValidatorResponse.ValidationIssue> parseValidationIssues(JsonNode data) {
        JsonNode issuesNode = data.path("issues");
        if (!issuesNode.isArray()) {
            return Collections.emptyList();
        }
        List<AiValidatorResponse.ValidationIssue> issues = new ArrayList<>();
        for (JsonNode node : issuesNode) {
            issues.add(AiValidatorResponse.ValidationIssue.builder()
                    .severity(node.path("severity").asString("INFO"))
                    .componentId(node.path("componentId").asString(""))
                    .message(node.path("message").asString(""))
                    .suggestedFix(node.path("suggestedFix").asString(""))
                    .build());
        }
        return issues;
    }

    private List<AiCodeReviewResponse.ReviewIssue> parseReviewIssues(JsonNode data) {
        JsonNode issuesNode = data.path("issues");
        if (!issuesNode.isArray()) {
            return Collections.emptyList();
        }
        List<AiCodeReviewResponse.ReviewIssue> issues = new ArrayList<>();
        for (JsonNode node : issuesNode) {
            issues.add(AiCodeReviewResponse.ReviewIssue.builder()
                    .severity(node.path("severity").asString("INFO"))
                    .line(node.path("line").asInt(1))
                    .message(node.path("message").asString(""))
                    .fix(node.path("fix").asString(""))
                    .build());
        }
        return issues;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> toMaps(Object value) {
        if (value == null) {
            return Collections.emptyList();
        }
        return objectMapper.convertValue(value, MAP_LIST_TYPE);
    }

    private Map<String, Object> readMap(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (!node.isObject()) {
            return null;
        }
        return objectMapper.convertValue(node, MAP_TYPE);
    }

    private List<Map<String, Object>> readMapList(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (!node.isArray() || node.isEmpty()) {
            return Collections.emptyList();
        }
        return objectMapper.convertValue(node, MAP_LIST_TYPE);
    }

    private List<Map<String, String>> readStringMapList(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (!node.isArray() || node.isEmpty()) {
            return Collections.emptyList();
        }
        return objectMapper.convertValue(node, STRING_MAP_LIST_TYPE);
    }

    private List<String> readStringList(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (!node.isArray() || node.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> values = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            values.add(item.asString());
        }
        return values;
    }

    private Double readDouble(JsonNode data, String field) {
        JsonNode node = data.path(field);
        return node.isNumber() ? node.asDouble() : null;
    }

    private String readNullableText(JsonNode data, String field) {
        JsonNode node = data.get(field);
        return node == null || node.isNull() ? null : node.asString();
    }

    private String defaultString(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private String nullToEmpty(String value) {
        return value != null ? value : "";
    }

    private String generateFallbackCode(String prompt) {
        return FALLBACK_CODE;
    }
}
