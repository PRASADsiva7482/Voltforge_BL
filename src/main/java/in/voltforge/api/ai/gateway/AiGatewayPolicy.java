package in.voltforge.api.ai.gateway;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import in.voltforge.api.ai.dto.AiChatRequest;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates the untrusted browser payload before it is sent to the local AI.
 * The project and revision supplied by the authenticated gateway are the
 * authoritative scope; nested copied context must agree with them.
 */
@Component
public class AiGatewayPolicy {

    private static final int MAX_COMPONENTS = 200;
    private static final int MAX_WIRES = 400;
    private static final int MAX_FILES = 20;
    private static final int MAX_DIAGNOSTICS = 100;
    private static final int MAX_BOARD_TYPE_CHARS = 80;
    private static final int MAX_COMPONENTS_BYTES = 300_000;
    private static final int MAX_WIRES_BYTES = 200_000;
    private static final int MAX_NETLIST_BYTES = 250_000;
    private static final int MAX_CANVAS_DATA_BYTES = 300_000;
    private static final int MAX_SIMULATION_STATE_BYTES = 150_000;
    private static final int MAX_FILES_BYTES = 260_000;
    private static final int MAX_DIAGNOSTICS_BYTES = 60_000;
    private static final Set<String> LIVE_EXECUTION_KEYS = Set.of(
            "execution", "isSimulating", "executionMode", "fidelityMode", "solverConverged",
            "pinStates", "debugSnapshot", "nodeVoltages", "branchCurrents", "componentPower",
            "oscilloscope", "serialBuffer", "diagnostics", "baudRate", "selectedOutput"
    );

    private final JsonMapper objectMapper;
    private final VoltforgeAiConfig config;

    public AiGatewayPolicy(JsonMapper objectMapper, VoltforgeAiConfig config) {
        this.objectMapper = objectMapper;
        this.config = config;
    }

    public void validateChatRequest(AiChatRequest request) {
        if (request == null) {
            throw invalid("AI_REQUEST_INVALID", "AI request is required");
        }
        if (request.getAuthenticatedUserId() == null || request.getAuthenticatedUserId().isBlank()) {
            throw new AiGatewayException(HttpStatus.UNAUTHORIZED,
                    "AI_AUTHENTICATION_REQUIRED", "Authenticated AI identity required", false);
        }
        if (request.getMessage() == null || request.getMessage().isBlank()) {
            throw invalid("AI_REQUEST_INVALID", "AI message is required");
        }
        if (Boolean.FALSE.equals(request.getIncludeProjectContext()) && hasProjectContextData(request)) {
            throw invalid("AI_CONTEXT_INVALID", "Project context cannot be supplied when project sharing is off");
        }
        if (Boolean.TRUE.equals(request.getIncludeProjectContext())
                && (request.getProjectId() == null || request.getProjectId().isBlank())) {
            throw invalid("AI_PROJECT_SCOPE_INVALID", "A project scope is required when project sharing is enabled");
        }
        if (request.getProjectId() != null && request.getProjectId().isBlank()) {
            throw invalid("AI_PROJECT_SCOPE_INVALID", "Project scope is invalid");
        }
        if (request.getProjectRevision() != null && !request.getProjectRevision().isBlank()
                && (request.getProjectId() == null || request.getProjectId().isBlank())) {
            throw invalid("AI_PROJECT_SCOPE_INVALID", "A project revision requires a project scope");
        }
        if (request.getHistory() != null && request.getHistory().size() > 20) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Conversation history is too large");
        }
        if (request.getBoardType() != null && request.getBoardType().length() > MAX_BOARD_TYPE_CHARS) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Board type exceeds the permitted length");
        }
        if (request.getComponents() != null && request.getComponents().size() > MAX_COMPONENTS) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Too many components in AI context (max " + MAX_COMPONENTS + ")");
        }
        if (request.getWires() != null && request.getWires().size() > MAX_WIRES) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Too many wires in AI context (max " + MAX_WIRES + ")");
        }
        if (request.getFiles() != null && request.getFiles().size() > MAX_FILES) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Too many firmware files in AI context (max " + MAX_FILES + ")");
        }
        if (request.getDiagnostics() != null && request.getDiagnostics().size() > MAX_DIAGNOSTICS) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "Too many diagnostics in AI context (max " + MAX_DIAGNOSTICS + ")");
        }
        if (request.getContext() != null && request.getContext().length() > 60_000
                || request.getCanvasContext() != null && request.getCanvasContext().length() > 60_000
                || request.getCode() != null && request.getCode().length() > 200_000) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "AI context is too large");
        }

        enforceSerializedSize(request.getComponents(), MAX_COMPONENTS_BYTES, "Components context exceeds the permitted size");
        enforceSerializedSize(request.getWires(), MAX_WIRES_BYTES, "Wires context exceeds the permitted size");
        enforceSerializedSize(request.getNetlist(), MAX_NETLIST_BYTES, "Netlist context exceeds the permitted size");
        enforceSerializedSize(request.getCanvasData(), MAX_CANVAS_DATA_BYTES, "Canvas data exceeds the permitted size");
        enforceSerializedSize(request.getSimulationState(), MAX_SIMULATION_STATE_BYTES, "Simulation state exceeds the permitted size");
        enforceSerializedSize(request.getFiles(), MAX_FILES_BYTES, "Firmware files exceed the permitted size");
        enforceSerializedSize(request.getDiagnostics(), MAX_DIAGNOSTICS_BYTES, "Diagnostics exceed the permitted size");

        final int requestBytes;
        try {
            requestBytes = objectMapper.writeValueAsString(request).getBytes(StandardCharsets.UTF_8).length;
        } catch (Exception ex) {
            throw invalid("AI_REQUEST_INVALID", "AI request could not be validated");
        }
        if (requestBytes > config.getMaxRequestBytes()) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", "AI request exceeds the permitted size");
        }

        String projectId = request.getProjectId();
        String projectRevision = request.getProjectRevision();
        inspectStructuredContext(request.getComponents(), "components", projectId, projectRevision);
        inspectStructuredContext(request.getWires(), "wires", projectId, projectRevision);
        inspectStructuredContext(request.getNetlist(), "netlist", projectId, projectRevision);
        inspectStructuredContext(request.getCanvasData(), "canvasData", projectId, projectRevision);
        inspectStructuredContext(request.getSimulationState(), "simulationState", projectId, projectRevision);
        inspectStructuredContext(request.getFiles(), "files", projectId, projectRevision);
        inspectStructuredContext(request.getDiagnostics(), "diagnostics", projectId, projectRevision);
        AiResearchPolicy.validate(request.getResearch());
        inspectJsonContext(request.getContext(), "context", projectId, projectRevision);
        inspectJsonContext(request.getCanvasContext(), "canvasContext", projectId, projectRevision);
    }

    public void clearUnconsentedProjectContext(AiChatRequest request) {
        if (request == null) {
            return;
        }
        request.setIncludeProjectContext(false);
        request.setProjectId(null);
        request.setProjectRevision(null);
        request.setBoardType(null);
        request.setComponents(null);
        request.setWires(null);
        request.setNetlist(null);
        request.setCode(null);
        request.setCanvasData(null);
        request.setSimulationState(null);
        request.setContext(null);
        request.setCanvasContext(null);
        request.setFiles(null);
        request.setDiagnostics(null);
        request.setMemory(null);
        request.setRetrievedEvidence(null);
        request.setAuthorizedDocumentEvidence(null);
        request.setContextProvenance(buildContextProvenance(request));
    }

    public Map<String, Object> buildContextProvenance(AiChatRequest request) {
        Map<String, Object> provenance = new LinkedHashMap<>();
        if (request == null
                || Boolean.FALSE.equals(request.getIncludeProjectContext())
                || request.getProjectId() == null
                || request.getProjectId().isBlank()) {
            provenance.put("source", "none");
            provenance.put("includeProjectContext", false);
            provenance.put("liveExecutionAttached", false);
            provenance.put("selectedOutputAttached", false);
            return Collections.unmodifiableMap(provenance);
        }

        Map<String, Object> sim = request.getSimulationState();
        boolean hasSelectedOutput = sim != null
                && sim.get("selectedOutput") instanceof Map<?, ?> selected
                && !selected.isEmpty();
        boolean hasLiveKeys = hasLiveExecutionFields(sim);
        boolean markedSavedOnly = sim != null
                && "saved-project".equals(sim.get("source"))
                && !hasSelectedOutput
                && !hasLiveKeys;
        boolean hasLiveSim = sim != null && !sim.isEmpty() && !markedSavedOnly;
        boolean hasDiagnostics = request.getDiagnostics() != null && !request.getDiagnostics().isEmpty();
        boolean liveExecutionAttached = hasLiveSim || hasSelectedOutput || hasDiagnostics;
        String source = liveExecutionAttached ? "live-editor" : "saved-project";

        provenance.put("source", source);
        provenance.put("includeProjectContext", true);
        provenance.put("projectId", request.getProjectId());
        if (request.getProjectRevision() != null && !request.getProjectRevision().isBlank()) {
            provenance.put("projectRevision", request.getProjectRevision());
        }
        provenance.put("liveExecutionAttached", liveExecutionAttached);
        provenance.put("selectedOutputAttached", hasSelectedOutput);
        provenance.put("componentCount", request.getComponents() != null ? request.getComponents().size() : 0);
        provenance.put("wireCount", request.getWires() != null ? request.getWires().size() : 0);
        provenance.put("fileCount", request.getFiles() != null ? request.getFiles().size() : 0);
        provenance.put("diagnosticCount", request.getDiagnostics() != null ? request.getDiagnostics().size() : 0);
        return Collections.unmodifiableMap(provenance);
    }

    public boolean hasProjectContextData(AiChatRequest request) {
        if (request == null) {
            return false;
        }
        boolean hasBoard = request.getBoardType() != null
                && !request.getBoardType().isBlank()
                && !"unspecified".equalsIgnoreCase(request.getBoardType().trim());
        return hasNonEmptyText(request.getProjectId())
                || hasNonEmptyText(request.getProjectRevision())
                || hasBoard
                || hasNonEmptyText(request.getCode())
                || hasNonEmptyText(request.getContext())
                || hasNonEmptyText(request.getCanvasContext())
                || hasNonEmptyCollection(request.getComponents())
                || hasNonEmptyCollection(request.getWires())
                || hasNonEmptyMap(request.getNetlist())
                || hasNonEmptyMap(request.getCanvasData())
                || hasNonEmptyMap(request.getSimulationState())
                || hasNonEmptyCollection(request.getFiles())
                || hasNonEmptyCollection(request.getDiagnostics());
    }

    private boolean hasLiveExecutionFields(Map<String, Object> sim) {
        if (sim == null || sim.isEmpty()) {
            return false;
        }
        if ("live-editor".equals(sim.get("source"))) {
            return true;
        }
        for (String key : LIVE_EXECUTION_KEYS) {
            Object val = sim.get(key);
            if (val != null) {
                if (val instanceof Map<?, ?> map && map.isEmpty()) {
                    continue;
                }
                if (val instanceof List<?> list && list.isEmpty()) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private boolean hasNonEmptyText(String value) {
        return value != null && !value.isBlank();
    }

    private boolean hasNonEmptyCollection(List<?> values) {
        return values != null && !values.isEmpty();
    }

    private boolean hasNonEmptyMap(Map<?, ?> values) {
        return values != null && !values.isEmpty();
    }

    private void enforceSerializedSize(Object value, int maxBytes, String message) {
        if (value == null) {
            return;
        }
        final int bytes;
        try {
            bytes = objectMapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8).length;
        } catch (Exception ex) {
            throw invalid("AI_REQUEST_INVALID", "AI context could not be serialized");
        }
        if (bytes > maxBytes) {
            throw invalid("AI_REQUEST_LIMIT_REACHED", message);
        }
    }

    private void inspectStructuredContext(Object value, String field, String projectId, String projectRevision) {
        if (value == null) {
            return;
        }
        inspectNode(objectMapper.valueToTree(value), field, projectId, projectRevision);
    }

    private void inspectJsonContext(String value, String field, String projectId, String projectRevision) {
        if (value == null || value.isBlank()) {
            return;
        }
        String trimmed = value.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return;
        }
        try {
            inspectNode(objectMapper.readTree(trimmed), field, projectId, projectRevision);
        } catch (JacksonException ignored) {
            // Free-form context is intentionally left to the AI context
            // compiler. Only an explicitly structured context is scope-checked.
        }
    }

    private void inspectNode(JsonNode node, String field, String projectId, String projectRevision) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            node.forEachEntry((key, value) -> {
                if ("projectId".equalsIgnoreCase(key) || "project_id".equalsIgnoreCase(key)) {
                    if (projectId == null || !value.isString() || !projectId.equals(value.asString())) {
                        throw invalid("AI_PROJECT_CONTEXT_MISMATCH", "AI context does not match the selected project");
                    }
                }
                if ("projectRevision".equalsIgnoreCase(key) || "project_revision".equalsIgnoreCase(key)) {
                    if (projectRevision == null || !value.isString() || !projectRevision.equals(value.asString())) {
                        throw invalid("AI_PROJECT_REVISION_MISMATCH", "AI context does not match the selected project revision");
                    }
                }
                inspectNode(value, field, projectId, projectRevision);
            });
        } else if (node.isArray()) {
            node.forEach(item -> inspectNode(item, field, projectId, projectRevision));
        }
    }

    private AiGatewayException invalid(String code, String message) {
        return new AiGatewayException(HttpStatus.BAD_REQUEST, code, message, false);
    }
}
