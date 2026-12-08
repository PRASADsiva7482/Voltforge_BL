package in.voltforge.api.ai.gateway;

import in.voltforge.api.ai.observability.AiTelemetry;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small process-local admission controller for long-lived AI streams.
 * Admission is non-blocking: a busy user receives a typed retryable error and
 * normal project editing threads are never held waiting for AI capacity.
 */
@Component
public class AiRequestAdmission {

    private static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

    private final VoltforgeAiConfig config;
    private final AiTelemetry telemetry;
    private final Map<String, Integer> activeByUser = new HashMap<>();
    private final Map<String, Integer> activeByProject = new HashMap<>();
    private int activeTotal;

    public AiRequestAdmission(VoltforgeAiConfig config) {
        this(config, new AiTelemetry());
    }

    @Autowired
    public AiRequestAdmission(VoltforgeAiConfig config, AiTelemetry telemetry) {
        this.config = config;
        this.telemetry = telemetry;
    }

    public synchronized Lease acquireStreaming(String userId, String projectId) {
        if (userId == null || userId.isBlank()) {
            telemetry.recordAdmissionRejected("AI_AUTHENTICATION_REQUIRED");
            throw new AiGatewayException(HttpStatus.UNAUTHORIZED,
                    "AI_AUTHENTICATION_REQUIRED", "Authenticated AI identity required", false);
        }
        String projectKey = projectId == null || projectId.isBlank() ? null : projectId;
        int userActive = activeByUser.getOrDefault(userId, 0);
        if (userActive >= Math.max(1, config.getMaxConcurrentStreamsPerUser())) {
            telemetry.recordAdmissionRejected("AI_USER_STREAM_LIMIT");
            throw new AiGatewayException(HttpStatus.TOO_MANY_REQUESTS,
                    "AI_USER_STREAM_LIMIT", "Too many AI responses are already active for this user",
                    true, DEFAULT_RETRY_AFTER_SECONDS);
        }
        if (projectKey != null && activeByProject.getOrDefault(projectKey, 0)
                >= Math.max(1, config.getMaxConcurrentStreamsPerProject())) {
            telemetry.recordAdmissionRejected("AI_PROJECT_STREAM_LIMIT");
            throw new AiGatewayException(HttpStatus.TOO_MANY_REQUESTS,
                    "AI_PROJECT_STREAM_LIMIT", "Too many AI responses are already active for this project",
                    true, DEFAULT_RETRY_AFTER_SECONDS);
        }
        if (activeTotal >= Math.max(1, config.getMaxConcurrentStreams())) {
            telemetry.recordAdmissionRejected("AI_GLOBAL_STREAM_LIMIT");
            throw new AiGatewayException(HttpStatus.TOO_MANY_REQUESTS,
                    "AI_GLOBAL_STREAM_LIMIT", "VoltForge AI capacity is currently busy. Retry shortly.",
                    true, DEFAULT_RETRY_AFTER_SECONDS);
        }
        activeByUser.merge(userId, 1, Integer::sum);
        if (projectKey != null) {
            activeByProject.merge(projectKey, 1, Integer::sum);
        }
        activeTotal += 1;
        return new Lease(userId, projectKey);
    }

    public synchronized int activeStreamsTotal() {
        return activeTotal;
    }

    public synchronized int activeStreamsForUser(String userId) {
        return activeByUser.getOrDefault(userId, 0);
    }

    public synchronized int activeStreamsForProject(String projectId) {
        return projectId == null ? 0 : activeByProject.getOrDefault(projectId, 0);
    }

    public final class Lease implements AutoCloseable {
        private final String userId;
        private final String projectId;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Lease(String userId, String projectId) {
            this.userId = userId;
            this.projectId = projectId;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release(userId, projectId);
            }
        }
    }

    private synchronized void release(String userId, String projectId) {
        decrement(activeByUser, userId);
        if (projectId != null) {
            decrement(activeByProject, projectId);
        }
        activeTotal = Math.max(0, activeTotal - 1);
    }

    private void decrement(Map<String, Integer> counts, String key) {
        Integer count = counts.get(key);
        if (count == null || count <= 1) {
            counts.remove(key);
        } else {
            counts.put(key, count - 1);
        }
    }
}
