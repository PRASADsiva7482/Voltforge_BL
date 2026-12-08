package in.voltforge.api.ai.conversation;

import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.service.AiService;
import in.voltforge.api.ai.service.impl.AiServiceImpl;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.*;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;

@Service
public class ConversationStream {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ConversationStore store;
    private final AiService ai;
    private final JsonMapper mapper;
    private final in.voltforge.api.ai.observability.AiTelemetry telemetry;
    private final VoltforgeAiConfig aiConfig;
    private final AiUsageLedger usageLedger;

    @Autowired
    public ConversationStream(ConversationStore store,
                              AiService ai,
                              JsonMapper mapper,
                              in.voltforge.api.ai.observability.AiTelemetry telemetry,
                              VoltforgeAiConfig aiConfig,
                              AiUsageLedger usageLedger) {
        this.store = store;
        this.ai = ai;
        this.mapper = mapper;
        this.telemetry = telemetry;
        this.aiConfig = aiConfig != null ? aiConfig : new VoltforgeAiConfig();
        this.usageLedger = usageLedger != null ? usageLedger : store.getUsageLedger();
    }

    /** Compatibility constructor for tests without explicit usage ledger. */
    public ConversationStream(ConversationStore store,
                              AiService ai,
                              JsonMapper mapper,
                              in.voltforge.api.ai.observability.AiTelemetry telemetry,
                              VoltforgeAiConfig aiConfig) {
        this(store, ai, mapper, telemetry, aiConfig, store != null ? store.getUsageLedger() : new AiUsageLedger(telemetry));
    }

    /** Compatibility constructor for tests using default timeout configuration. */
    public ConversationStream(ConversationStore store,
                              AiService ai,
                              JsonMapper mapper,
                              in.voltforge.api.ai.observability.AiTelemetry telemetry) {
        this(store, ai, mapper, telemetry, new VoltforgeAiConfig(), store != null ? store.getUsageLedger() : new AiUsageLedger(telemetry));
    }

    private static final Set<String> PUBLIC_METADATA=Set.of("confidence","citations","grounding","uncertainty","mode","model","fallbackUsed","fallbackReasonCode","engineeringAuthority","internetRetrieval","localRetrieval");
    private ServerSentEvent<String> event(String type,Object value) { return ServerSentEvent.<String>builder(mapper.writeValueAsString(Map.of("type",type,"data",value))).event(type).build(); }
    private ServerSentEvent<String> accepted(ConversationStore.Turn turn) {
        var payload = new LinkedHashMap<String,Object>();
        payload.put("type", "accepted"); payload.put("data", turn.user());
        if (turn.attemptId() != null) payload.put("attemptId", turn.attemptId());
        return ServerSentEvent.<String>builder(mapper.writeValueAsString(payload)).event("accepted").build();
    }
    public Flux<ServerSentEvent<String>> stream(ConversationStore.Turn turn) {
        if(turn.replay()) return Flux.just(accepted(turn),event("saved",turn.assistant()));
        var state=new State();
        Duration idleTimeout = Duration.ofSeconds(aiConfig.getStreamIdleTimeoutSeconds());
        Duration totalTimeout = Duration.ofSeconds(aiConfig.effectiveStreamingTimeoutSeconds());
        return Flux.usingWhen(Mono.just(turn), ignored -> Flux.concat(
            Flux.just(accepted(turn)),
            ai.chatStream(turn.request())
                .timeout(idleTimeout)
                .takeUntilOther(Mono.delay(totalTimeout).then(Mono.error(
                        new TimeoutException("AI stream total deadline exceeded"))))
                .publishOn(Schedulers.boundedElastic())
                .concatMapIterable(e -> { synchronized(state) { return process(turn,state,e); } })
                .takeUntil(e -> "saved".equals(e.event()))
                .concatWith(Flux.defer(() -> { synchronized(state) { return state.finished ? Flux.empty() : Flux.just(finish(turn,state,"interrupted")); } }))
                .onErrorResume(error -> {
                    synchronized(state) {
                        if (state.persistenceFailed) return Flux.error(error);
                        if (state.finished) return Flux.empty();
                        if (AiServiceImpl.isTimeoutException(error)) {
                            state.metadata.put("errorCode", "AI_GENERATION_TIMEOUT");
                            telemetry.recordFaultCode("AI_GENERATION_TIMEOUT");
                        }
                        return Flux.just(finish(turn, state, "failed"));
                    }
                })),
            ignored -> cleanup(turn,state), (ignored,error)->cleanup(turn,state), ignored->cleanup(turn,state));
    }
    private Mono<Void> cleanup(ConversationStore.Turn turn,State state) {
        return Mono.fromRunnable(()->{ synchronized(state) { if(!state.finished) finish(turn,state,"interrupted"); } }).subscribeOn(Schedulers.boundedElastic()).then();
    }
    private List<ServerSentEvent<String>> process(ConversationStore.Turn turn,State state,ServerSentEvent<String> event) {
        if(state.finished) return List.of();
        if(event.data()==null||(event.data().isBlank()&&event.comment()!=null)||event.data().equals("[DONE]")) return List.of(event);
        var json=mapper.readTree(event.data());
        var payload=json.has("payload") && json.get("payload").isObject() ? json.get("payload") : json;
        String type=json.path("type").asString(event.event()==null?"":event.event());
        String eventAttemptId=payload.path("attemptId").asString("");
        if(eventAttemptId.isBlank()) eventAttemptId=json.path("attemptId").asString("");
        if(type.equals("sources")) {
            if(state.outputEnded) return List.of();
            if(!turn.attemptId().equals(eventAttemptId)) return List.of(event("status",Map.of("stage","ignored-stale-sources")));
            if(payload.path("citations").isArray() && payload.path("citations").size()<=5)
                state.metadata.put("citations",mapper.convertValue(payload.get("citations"),Object.class));
        }
        if(type.equals("token")||type.equals("delta")) {
            if(state.outputEnded) return List.of();
            if(!eventAttemptId.isBlank() && !turn.attemptId().equals(eventAttemptId)) return List.of();
            state.content.append(payload.path("delta").asString(payload.path("content").asString("")));
        }
        if(type.equals("complete")||type.equals("done")) {
            if(state.outputEnded) return List.of();
            if(!eventAttemptId.isBlank() && !turn.attemptId().equals(eventAttemptId)) return List.of();
            state.outputEnded=true;
            String reply=payload.path("reply").asString(payload.path("content").asString(""));
            if(!reply.isEmpty()) { state.content.setLength(0); state.content.append(reply); }
            if(state.content.length()>120000) return List.of(finish(turn,state,"failed"));
            for(String key:PUBLIC_METADATA) {
                if(!payload.has(key)) continue;
                if("citations".equals(key)) {
                    var citations=payload.get("citations");
                    if(citations.isArray() && citations.size()<=5) {
                        state.metadata.put("citations",mapper.convertValue(citations,Object.class));
                    }
                } else {
                    state.metadata.put(key,mapper.convertValue(payload.get(key),Object.class));
                }
            }
            if(payload.has("usage") && payload.get("usage").isObject()) {
                state.usage = mapper.convertValue(payload.get("usage"), MAP_TYPE);
            }
            var terminal=finish(turn,state,state.content.isEmpty()?"failed":"completed");
            return List.of(event,terminal);
        }
        if(type.equals("error")) {
            if(state.outputEnded) return List.of();
            if(!eventAttemptId.isBlank() && !turn.attemptId().equals(eventAttemptId)) return List.of();
            state.outputEnded=true;
            String code=payload.path("code").asString("AI_STREAM_FAILED");
            telemetry.recordFaultCode(code);
            if(code.matches("[A-Z0-9_]{1,80}")) state.metadata.put("errorCode",code);
            if(payload.has("usage") && payload.get("usage").isObject()) {
                state.usage = mapper.convertValue(payload.get("usage"), MAP_TYPE);
            }
            var terminal=finish(turn,state,"failed");
            return List.of(event,terminal);
        }
        if(state.content.length()>120000) {
            state.outputEnded=true;
            return List.of(finish(turn,state,"failed"));
        }
        if(System.nanoTime()-state.lastCheckpoint>1_000_000_000L) {
            var saved=checkpoint(turn,state,"pending");
            state.lastCheckpoint=System.nanoTime();
            if(!saved.status().equals("pending")) {
                state.finished=true;
                state.outputEnded=true;
                return List.of(event("saved",saved));
            }
        }
        return List.of(event);
    }
    private ServerSentEvent<String> finish(ConversationStore.Turn turn,State state,String status) {
        if("failed".equals(status)) state.metadata.putIfAbsent("errorCode","AI_STREAM_FAILED");
        if("interrupted".equals(status)) state.metadata.putIfAbsent("errorCode","AI_STREAM_INTERRUPTED");
        String operationId = ConversationStore.operationId(turn.conversation().id(), turn.user().clientRequestId());
        long elapsedMs = Math.max(0L, (System.nanoTime() - state.startedNanos) / 1_000_000L);
        int blDocumentRetrievals = turn.request() != null
                && turn.request().getResearch() != null
                && !turn.request().getResearch().documentIds().isEmpty() ? 1 : 0;
        AiUsageLedger.MeasurementStatus overrideStatus = "completed".equals(status)
                ? null : AiUsageLedger.MeasurementStatus.PARTIAL;
        AiUsageLedger.UsageMeasurement measurement = AiUsageLedger.fromAiUsageMap(
                state.usage, overrideStatus, elapsedMs, blDocumentRetrievals);
        try {
            var saved=checkpoint(turn,state,status);
            state.finished=true;
            state.outputEnded=true;
            if (usageLedger != null && turn.attemptId() != null) {
                if ("completed".equals(status)) {
                    usageLedger.finalizeAttempt(operationId, turn.attemptId(), "completed", measurement);
                } else {
                    usageLedger.releaseAttempt(operationId, turn.attemptId(), status, measurement);
                }
            }
            return event("saved",saved);
        } catch (RuntimeException ex) {
            state.finished=true;
            state.outputEnded=true;
            state.persistenceFailed=true;
            if (usageLedger != null && turn.attemptId() != null) {
                usageLedger.releaseAttempt(operationId, turn.attemptId(), "failed", measurement);
            }
            throw ex;
        }
    }
    private ConversationStore.Message checkpoint(ConversationStore.Turn turn, State state, String status) {
        // The proxied store call includes transaction commit, unlike timing inside @Transactional.
        return telemetry.measure(in.voltforge.api.ai.observability.AiTelemetry.Stage.PERSISTENCE,
            () -> store.checkpoint(turn,state.content.toString(),status,state.metadata));
    }
    private static class State { final StringBuilder content=new StringBuilder(); final Map<String,Object> metadata=new HashMap<>(); final long startedNanos=System.nanoTime(); Map<String,Object> usage; long lastCheckpoint=System.nanoTime(); volatile boolean finished; volatile boolean outputEnded; volatile boolean persistenceFailed; }
}
