package in.voltforge.api.ai.gateway;

import in.voltforge.api.ai.observability.AiTelemetry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Authoritative, bounded process-local usage reservation and settlement ledger.
 *
 * <p>Binds every AI execution attempt to a stable {@code operationId} and
 * {@code attemptId}, enforces {@code RESERVED -> FINALIZED | RELEASED} lifecycle
 * semantics, guarantees at most one final authoritative settlement per
 * {@code operationId}, and never retains prompts, code, queries, project names,
 * or raw AI responses.</p>
 *
 * <p>Durable SQL persistence of usage records is intentionally deferred to
 * PAY-002 / PAY-007 under DEC-07.</p>
 */
@Component
public class AiUsageLedger {

    public static final int DEFAULT_MAX_RETAINED_RECORDS = 1024;
    private static final Set<String> OPERATION_TYPES = Set.of("chat.stream", "chat.sync", "other");
    private static final Set<String> OUTCOMES = Set.of(
            "reserved", "completed", "partial", "failed", "interrupted",
            "cancelled", "rejected", "unavailable", "replay", "other");

    public enum UsageState {
        RESERVED,
        FINALIZED,
        RELEASED
    }

    public enum MeasurementStatus {
        MEASURED,
        PARTIAL,
        UNAVAILABLE
    }

    public record UsageMeasurement(
            MeasurementStatus measurementStatus,
            boolean tokensMeasured,
            int modelCalls,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            int documentRetrievals,
            int documentChunksUsed,
            int webSearchCalls,
            int webPagesFetched,
            long durationMs
    ) {
        public UsageMeasurement {
            measurementStatus = measurementStatus != null ? measurementStatus : MeasurementStatus.UNAVAILABLE;
            modelCalls = Math.max(0, modelCalls);
            documentRetrievals = Math.max(0, documentRetrievals);
            documentChunksUsed = Math.max(0, documentChunksUsed);
            webSearchCalls = Math.max(0, webSearchCalls);
            webPagesFetched = Math.max(0, webPagesFetched);
            durationMs = Math.max(0L, durationMs);
            if (!tokensMeasured
                    || measurementStatus == MeasurementStatus.UNAVAILABLE
                    || promptTokens == null
                    || completionTokens == null) {
                tokensMeasured = false;
                promptTokens = null;
                completionTokens = null;
                totalTokens = null;
                if (measurementStatus == MeasurementStatus.MEASURED) {
                    measurementStatus = MeasurementStatus.UNAVAILABLE;
                }
            } else {
                promptTokens = Math.max(0, promptTokens);
                completionTokens = Math.max(0, completionTokens);
                totalTokens = promptTokens + completionTokens;
            }
        }
    }

    public record UsageRecord(
            String operationId,
            String attemptId,
            String operationType,
            UsageState state,
            String outcome,
            MeasurementStatus measurementStatus,
            boolean tokensMeasured,
            int modelCalls,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            int documentRetrievals,
            int documentChunksUsed,
            int webSearchCalls,
            int webPagesFetched,
            long durationMs,
            Instant reservedAt,
            Instant settledAt
    ) {}

    public record ReservationResult(
            boolean reserved,
            boolean alreadySettled,
            boolean conflict,
            UsageRecord record
    ) {}

    private final AiTelemetry telemetry;
    private final int maxRetainedRecords;
    private final Map<String, UsageRecord> activeByAttempt = new LinkedHashMap<>();
    private final Map<String, UsageRecord> finalizedByOperation;
    private final Map<String, UsageRecord> operationsById;
    private final Map<String, UsageRecord> attemptsById;

    public AiUsageLedger() {
        this(new AiTelemetry(), DEFAULT_MAX_RETAINED_RECORDS);
    }

    @Autowired
    public AiUsageLedger(AiTelemetry telemetry) {
        this(telemetry, DEFAULT_MAX_RETAINED_RECORDS);
    }

    public AiUsageLedger(AiTelemetry telemetry, int maxRetainedRecords) {
        this.telemetry = telemetry != null ? telemetry : new AiTelemetry();
        this.maxRetainedRecords = Math.max(16, maxRetainedRecords);
        this.finalizedByOperation = boundedMap(this.maxRetainedRecords);
        this.operationsById = boundedMap(this.maxRetainedRecords);
        this.attemptsById = boundedMap(this.maxRetainedRecords);
    }

    public static UsageMeasurement unavailable(long durationMs) {
        return unavailable(durationMs, 0, 0);
    }

    public static UsageMeasurement unavailable(long durationMs, int documentRetrievals, int documentChunksUsed) {
        return new UsageMeasurement(
                MeasurementStatus.UNAVAILABLE,
                false,
                0,
                null,
                null,
                null,
                documentRetrievals,
                documentChunksUsed,
                0,
                0,
                durationMs);
    }

    /**
     * Parses a content-free {@code usage} payload from Voltforge_AI without ever
     * fabricating missing token measurements.
     */
    public static UsageMeasurement fromAiUsageMap(
            Map<String, Object> raw,
            MeasurementStatus overrideStatus,
            long fallbackDurationMs,
            int blDocumentRetrievals) {
        long durationMs = Math.max(0L, fallbackDurationMs);
        int safeDocRetrievals = Math.max(0, blDocumentRetrievals);
        if (raw == null || raw.isEmpty()) {
            return unavailable(durationMs, safeDocRetrievals, 0);
        }

        long aiDuration = readNonNegativeLong(raw.get("durationMs"), 0L);
        durationMs = Math.max(durationMs, aiDuration);
        int modelCalls = readNonNegativeInt(raw.get("modelCalls"), 0);

        int webSearchCalls = 0;
        int webPagesFetched = 0;
        int docSourcesProvided = 0;
        int sourcesUsed = 0;
        if (raw.get("retrieval") instanceof Map<?, ?> retrieval) {
            webSearchCalls = readNonNegativeInt(retrieval.get("webSearchCalls"), 0);
            webPagesFetched = readNonNegativeInt(retrieval.get("webPagesFetched"), 0);
            docSourcesProvided = readNonNegativeInt(retrieval.get("documentSourcesProvided"), 0);
            sourcesUsed = readNonNegativeInt(retrieval.get("sourcesUsed"), 0);
        }

        int effectiveDocRetrievals = Math.max(safeDocRetrievals, docSourcesProvided > 0 ? 1 : 0);
        int documentChunksUsed = 0;
        if (docSourcesProvided > 0) {
            documentChunksUsed = webPagesFetched == 0 ? sourcesUsed : Math.min(docSourcesProvided, sourcesUsed);
        }

        String statusStr = raw.get("measurementStatus") instanceof String s ? s.trim().toLowerCase(Locale.ROOT) : "";
        MeasurementStatus status = switch (statusStr) {
            case "measured" -> MeasurementStatus.MEASURED;
            case "partial" -> MeasurementStatus.PARTIAL;
            default -> MeasurementStatus.UNAVAILABLE;
        };

        boolean tokensMeasured = Boolean.TRUE.equals(raw.get("tokensMeasured"))
                && status != MeasurementStatus.UNAVAILABLE;
        Integer promptTokens = tokensMeasured ? readNullableNonNegativeInt(raw.get("promptTokens")) : null;
        Integer completionTokens = tokensMeasured ? readNullableNonNegativeInt(raw.get("completionTokens")) : null;
        if (promptTokens == null || completionTokens == null) {
            tokensMeasured = false;
            promptTokens = null;
            completionTokens = null;
            status = MeasurementStatus.UNAVAILABLE;
        } else if (overrideStatus == MeasurementStatus.PARTIAL && status == MeasurementStatus.MEASURED) {
            status = MeasurementStatus.PARTIAL;
        } else if (overrideStatus == MeasurementStatus.UNAVAILABLE) {
            tokensMeasured = false;
            promptTokens = null;
            completionTokens = null;
            status = MeasurementStatus.UNAVAILABLE;
        }

        Integer totalTokens = tokensMeasured ? promptTokens + completionTokens : null;
        return new UsageMeasurement(
                status,
                tokensMeasured,
                modelCalls,
                promptTokens,
                completionTokens,
                totalTokens,
                effectiveDocRetrievals,
                documentChunksUsed,
                webSearchCalls,
                webPagesFetched,
                durationMs);
    }

    public synchronized ReservationResult reserve(String operationId, String attemptId, String operationType) {
        if (operationId == null || operationId.isBlank()) {
            throw new IllegalArgumentException("operationId is required");
        }
        if (attemptId == null || attemptId.isBlank()) {
            throw new IllegalArgumentException("attemptId is required");
        }

        UsageRecord settled = finalizedByOperation.get(operationId);
        if (settled != null) {
            return new ReservationResult(false, true, false, settled);
        }

        UsageRecord existingAttempt = activeByAttempt.get(attemptId);
        if (existingAttempt != null) {
            return new ReservationResult(false, false, true, existingAttempt);
        }
        UsageRecord historicalAttempt = attemptsById.get(attemptId);
        if (historicalAttempt != null) {
            return new ReservationResult(false, historicalAttempt.state() == UsageState.FINALIZED, false, historicalAttempt);
        }

        UsageRecord reserved = new UsageRecord(
                operationId,
                attemptId,
                safeOperationType(operationType),
                UsageState.RESERVED,
                "reserved",
                MeasurementStatus.UNAVAILABLE,
                false,
                0,
                null,
                null,
                null,
                0,
                0,
                0,
                0,
                0L,
                Instant.now(),
                null);
        activeByAttempt.put(attemptId, reserved);
        attemptsById.put(attemptId, reserved);
        operationsById.put(operationId, reserved);
        telemetry.recordUsageLifecycle("reserved", null);
        return new ReservationResult(true, false, false, reserved);
    }

    public synchronized UsageRecord finalizeAttempt(
            String operationId,
            String attemptId,
            String outcome,
            UsageMeasurement measurement) {
        UsageRecord alreadySettled = finalizedByOperation.get(operationId);
        if (alreadySettled != null) {
            UsageRecord staleActive = attemptId != null ? activeByAttempt.get(attemptId) : null;
            if (staleActive != null && Objects.equals(staleActive.operationId(), operationId)) {
                activeByAttempt.remove(attemptId);
                attemptsById.put(attemptId, new UsageRecord(
                        staleActive.operationId(),
                        staleActive.attemptId(),
                        staleActive.operationType(),
                        UsageState.RELEASED,
                        "replay",
                        MeasurementStatus.UNAVAILABLE,
                        false,
                        0,
                        null,
                        null,
                        null,
                        0,
                        0,
                        0,
                        0,
                        0L,
                        staleActive.reservedAt(),
                        Instant.now()));
            }
            return alreadySettled;
        }

        UsageRecord active = attemptId != null ? activeByAttempt.get(attemptId) : null;
        if (active == null || !Objects.equals(active.operationId(), operationId)) {
            UsageRecord historical = attemptId != null ? attemptsById.get(attemptId) : null;
            if (historical != null) {
                return historical;
            }
            return operationsById.get(operationId);
        }

        activeByAttempt.remove(attemptId);
        UsageMeasurement safe = measurement != null ? measurement : unavailable(0L);
        UsageRecord finalized = new UsageRecord(
                active.operationId(),
                active.attemptId(),
                active.operationType(),
                UsageState.FINALIZED,
                safeOutcome(outcome, "completed"),
                safe.measurementStatus(),
                safe.tokensMeasured(),
                safe.modelCalls(),
                safe.promptTokens(),
                safe.completionTokens(),
                safe.totalTokens(),
                safe.documentRetrievals(),
                safe.documentChunksUsed(),
                safe.webSearchCalls(),
                safe.webPagesFetched(),
                safe.durationMs(),
                active.reservedAt(),
                Instant.now());

        finalizedByOperation.put(operationId, finalized);
        operationsById.put(operationId, finalized);
        attemptsById.put(attemptId, finalized);
        telemetry.recordUsageLifecycle(
                "finalized",
                safe.measurementStatus().name().toLowerCase(Locale.ROOT));
        return finalized;
    }

    public synchronized UsageRecord releaseAttempt(
            String operationId,
            String attemptId,
            String outcome,
            UsageMeasurement partialMeasurement) {
        UsageRecord active = attemptId != null ? activeByAttempt.get(attemptId) : null;
        if (active == null || !Objects.equals(active.operationId(), operationId)) {
            UsageRecord historical = attemptId != null ? attemptsById.get(attemptId) : null;
            if (historical != null) {
                return historical;
            }
            return findOperation(operationId).orElse(null);
        }

        activeByAttempt.remove(attemptId);
        UsageMeasurement safe = partialMeasurement != null ? partialMeasurement : unavailable(0L);
        MeasurementStatus releaseStatus = safe.tokensMeasured()
                ? (safe.measurementStatus() == MeasurementStatus.MEASURED
                        ? MeasurementStatus.PARTIAL
                        : safe.measurementStatus())
                : MeasurementStatus.UNAVAILABLE;
        UsageMeasurement normalized = new UsageMeasurement(
                releaseStatus,
                safe.tokensMeasured(),
                safe.modelCalls(),
                safe.promptTokens(),
                safe.completionTokens(),
                safe.totalTokens(),
                safe.documentRetrievals(),
                safe.documentChunksUsed(),
                safe.webSearchCalls(),
                safe.webPagesFetched(),
                safe.durationMs());

        UsageRecord released = new UsageRecord(
                active.operationId(),
                active.attemptId(),
                active.operationType(),
                UsageState.RELEASED,
                safeOutcome(outcome, "released"),
                normalized.measurementStatus(),
                normalized.tokensMeasured(),
                normalized.modelCalls(),
                normalized.promptTokens(),
                normalized.completionTokens(),
                normalized.totalTokens(),
                normalized.documentRetrievals(),
                normalized.documentChunksUsed(),
                normalized.webSearchCalls(),
                normalized.webPagesFetched(),
                normalized.durationMs(),
                active.reservedAt(),
                Instant.now());

        attemptsById.put(attemptId, released);
        boolean hasOtherActiveAttempt = activeByAttempt.values().stream()
                .anyMatch(r -> Objects.equals(r.operationId(), operationId));
        if (!finalizedByOperation.containsKey(operationId) && !hasOtherActiveAttempt) {
            operationsById.put(operationId, released);
        }
        telemetry.recordUsageLifecycle(
                "released",
                normalized.measurementStatus().name().toLowerCase(Locale.ROOT));
        return released;
    }

    public synchronized Optional<UsageRecord> findOperation(String operationId) {
        if (operationId == null || operationId.isBlank()) {
            return Optional.empty();
        }
        UsageRecord finalized = finalizedByOperation.get(operationId);
        if (finalized != null) {
            return Optional.of(finalized);
        }
        for (UsageRecord active : activeByAttempt.values()) {
            if (Objects.equals(active.operationId(), operationId)) {
                return Optional.of(active);
            }
        }
        return Optional.ofNullable(operationsById.get(operationId));
    }

    public synchronized Optional<UsageRecord> findAttempt(String attemptId) {
        if (attemptId == null || attemptId.isBlank()) {
            return Optional.empty();
        }
        UsageRecord active = activeByAttempt.get(attemptId);
        if (active != null) {
            return Optional.of(active);
        }
        return Optional.ofNullable(attemptsById.get(attemptId));
    }

    public synchronized boolean isFinalizedCompleted(String operationId) {
        UsageRecord finalized = operationId != null ? finalizedByOperation.get(operationId) : null;
        return finalized != null && finalized.state() == UsageState.FINALIZED
                && "completed".equals(finalized.outcome());
    }

    public synchronized int activeReservationCount() {
        return activeByAttempt.size();
    }

    public synchronized int retainedOperationCount() {
        return operationsById.size();
    }

    public synchronized int retainedAttemptCount() {
        return attemptsById.size();
    }

    private static Map<String, UsageRecord> boundedMap(int maxEntries) {
        return new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, UsageRecord> eldest) {
                return size() > maxEntries;
            }
        };
    }

    private static String safeOperationType(String value) {
        if (value == null) {
            return "other";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return OPERATION_TYPES.contains(normalized) ? normalized : "other";
    }

    private static String safeOutcome(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (OUTCOMES.contains(normalized)) {
            return normalized;
        }
        return "other";
    }

    private static int readNonNegativeInt(Object value, int fallback) {
        if (value instanceof Number num) {
            long v = num.longValue();
            if (v >= 0 && v <= Integer.MAX_VALUE) {
                return (int) v;
            }
        }
        return fallback;
    }

    private static Integer readNullableNonNegativeInt(Object value) {
        if (value instanceof Number num) {
            long v = num.longValue();
            if (v >= 0 && v <= Integer.MAX_VALUE) {
                return (int) v;
            }
        }
        return null;
    }

    private static long readNonNegativeLong(Object value, long fallback) {
        if (value instanceof Number num) {
            long v = num.longValue();
            if (v >= 0) {
                return v;
            }
        }
        return fallback;
    }
}
