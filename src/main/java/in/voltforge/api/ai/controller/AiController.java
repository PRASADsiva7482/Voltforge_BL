package in.voltforge.api.ai.controller;

import in.voltforge.api.ai.dto.*;
import in.voltforge.api.ai.gateway.AiEntitlementPolicy;
import in.voltforge.api.ai.gateway.AiGatewayException;
import in.voltforge.api.ai.gateway.AiGatewayPolicy;
import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.gateway.PermissiveAiEntitlementPolicy;
import in.voltforge.api.ai.service.AiService;
import in.voltforge.api.common.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.Map;
import java.util.UUID;
import in.voltforge.api.project.service.ProjectService;

@RestController
@RequestMapping("/api/v1/ai")
@Tag(name = "AI", description = "AI-assisted circuit and code generation APIs (powered by VoltForge AI)")
public class AiController {

    private final AiService aiService;
    private final ProjectService projectService;
    private final AiGatewayPolicy gatewayPolicy;
    private final AiEntitlementPolicy entitlementPolicy;
    private final AiUsageLedger usageLedger;

    @Autowired
    public AiController(AiService aiService,
                        ProjectService projectService,
                        AiGatewayPolicy gatewayPolicy,
                        AiEntitlementPolicy entitlementPolicy,
                        AiUsageLedger usageLedger) {
        this.aiService = aiService;
        this.projectService = projectService;
        this.gatewayPolicy = gatewayPolicy;
        this.entitlementPolicy = entitlementPolicy != null ? entitlementPolicy : new PermissiveAiEntitlementPolicy();
        this.usageLedger = usageLedger;
    }

    /** Compatibility constructor for focused controller unit tests with custom entitlement policy. */
    public AiController(AiService aiService,
                        ProjectService projectService,
                        AiGatewayPolicy gatewayPolicy,
                        AiEntitlementPolicy entitlementPolicy) {
        this(aiService, projectService, gatewayPolicy, entitlementPolicy, null);
    }

    /** Compatibility constructor for focused controller unit tests. */
    public AiController(AiService aiService,
                        ProjectService projectService,
                        AiGatewayPolicy gatewayPolicy) {
        this(aiService, projectService, gatewayPolicy, new PermissiveAiEntitlementPolicy(), null);
    }

    @PostMapping("/generate-circuit")
    @Operation(summary = "Generate circuit using AI")
    public ResponseEntity<ApiResponse<AiGenerateResponse>> generateCircuit(
            @Valid @RequestBody AiGenerateRequest request) {
        AiGenerateResponse response = aiService.generateCircuit(request);
        return ResponseEntity.ok(ApiResponse.success("Circuit generated", response));
    }

    @PostMapping("/suggest-wiring")
    @Operation(summary = "Get AI wiring suggestions")
    public ResponseEntity<ApiResponse<AiGenerateResponse>> suggestWiring(
            @Valid @RequestBody AiGenerateRequest request) {
        AiGenerateResponse response = aiService.suggestWiring(request);
        return ResponseEntity.ok(ApiResponse.success("Wiring suggestions generated", response));
    }

    @PostMapping("/generate-code")
    @Operation(summary = "Generate code using AI")
    public ResponseEntity<ApiResponse<AiGenerateResponse>> generateCode(
            @Valid @RequestBody AiGenerateRequest request) {
        AiGenerateResponse response = aiService.generateCode(request);
        return ResponseEntity.ok(ApiResponse.success("Code generated", response));
    }

    @PostMapping("/chat")
    @Operation(summary = "Chat with VoltForge AI Assistant")
    public ResponseEntity<ApiResponse<AiChatResponse>> chat(
            @Valid @RequestBody AiChatRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        bindAuthenticatedScope(request, jwt);
        if(request.getResearch()!=null&&!request.getResearch().documentIds().isEmpty()) throw new AiGatewayException(HttpStatus.BAD_REQUEST,"DOCUMENT_STREAM_REQUIRED","Use a saved conversation to retrieve selected documents",false);
        authorizeOperationEntitlement(request, jwt, AiEntitlementPolicy.OperationType.CHAT_SYNC);
        AiChatResponse response = aiService.chat(request);
        return ResponseEntity.ok(ApiResponse.success("AI response generated", response));
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Streaming chat with VoltForge AI — SSE token-by-token")
    public ResponseEntity<Flux<ServerSentEvent<String>>> chatStream(
            @Valid @RequestBody AiChatRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        bindAuthenticatedScope(request, jwt);
        if(request.getResearch()!=null&&!request.getResearch().documentIds().isEmpty()) throw new AiGatewayException(HttpStatus.BAD_REQUEST,"DOCUMENT_STREAM_REQUIRED","Use a saved conversation to retrieve selected documents",false);
        authorizeOperationEntitlement(request, jwt, AiEntitlementPolicy.OperationType.CHAT_STREAM);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(aiService.chatStream(request));
    }

    @GetMapping("/hardware-coverage")
    @Operation(summary = "Get exact-variant AI hardware coverage")
    public ResponseEntity<ApiResponse<Map<String, Object>>> hardwareCoverage() {
        return ResponseEntity.ok(ApiResponse.success("AI hardware coverage loaded",
                aiService.getHardwareCoverage()));
    }

    @GetMapping("/research/capabilities")
    public ResponseEntity<ApiResponse<Map<String, Object>>> researchCapabilities() {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(ApiResponse.success("Research capabilities loaded", aiService.getResearchCapabilities()));
    }

    @GetMapping("/component-coverage")
    @Operation(summary = "Get fail-closed AI component coverage")
    public ResponseEntity<ApiResponse<Map<String, Object>>> componentCoverage() {
        return ResponseEntity.ok(ApiResponse.success("AI component coverage loaded",
                aiService.getComponentCoverage()));
    }

    @GetMapping("/memory")
    @Operation(summary = "Inspect bounded AI memory for the authenticated project scope")
    public ResponseEntity<ApiResponse<Map<String, Object>>> inspectMemory(
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String projectRevision,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        return ResponseEntity.ok(ApiResponse.success("AI memory inspected",
                aiService.inspectMemory(jwt.getSubject(), projectId, sessionId, projectRevision)));
    }

    @PutMapping("/memory/preferences")
    @Operation(summary = "Enable or disable bounded AI memory")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setMemoryPreference(
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @Valid @RequestBody AiMemoryPreferenceRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        return ResponseEntity.ok(ApiResponse.success("AI memory preference updated",
                aiService.setMemoryPreference(jwt.getSubject(), projectId, sessionId, request)));
    }

    @PostMapping("/memory/entries")
    @Operation(summary = "Create an explicitly approved bounded memory entry")
    public ResponseEntity<ApiResponse<Map<String, Object>>> createMemoryEntry(
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @Valid @RequestBody AiMemoryWriteRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        return ResponseEntity.ok(ApiResponse.success("AI memory entry created",
                aiService.createMemoryEntry(jwt.getSubject(), projectId, sessionId, request)));
    }

    @PatchMapping("/memory/entries/{memoryId}")
    @Operation(summary = "Correct a versioned bounded memory entry")
    public ResponseEntity<ApiResponse<Map<String, Object>>> correctMemoryEntry(
            @PathVariable String memoryId,
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @Valid @RequestBody AiMemoryCorrectionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        return ResponseEntity.ok(ApiResponse.success("AI memory entry corrected",
                aiService.correctMemoryEntry(jwt.getSubject(), projectId, sessionId, memoryId, request)));
    }

    @DeleteMapping("/memory/entries/{memoryId}")
    @Operation(summary = "Delete one bounded memory entry")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteMemoryEntry(
            @PathVariable String memoryId,
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        return ResponseEntity.ok(ApiResponse.success("AI memory entry deleted",
                aiService.deleteMemoryEntry(jwt.getSubject(), projectId, sessionId, memoryId)));
    }

    @DeleteMapping("/memory")
    @Operation(summary = "Clear session or project bounded memory")
    public ResponseEntity<ApiResponse<Map<String, Object>>> clearMemory(
            @RequestParam String projectId,
            @RequestParam(required = false) String sessionId,
            @RequestParam(defaultValue = "session") String scope,
            @AuthenticationPrincipal Jwt jwt) {
        requireProjectAccess(projectId, jwt);
        if (!scope.equals("session") && !scope.equals("project")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Memory clear scope is invalid");
        }
        return ResponseEntity.ok(ApiResponse.success("AI memory cleared",
                aiService.clearMemory(jwt.getSubject(), projectId, sessionId, scope)));
    }

    private void bindAuthenticatedScope(AiChatRequest request, Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            throw new AiGatewayException(HttpStatus.UNAUTHORIZED,
                    "AI_AUTHENTICATION_REQUIRED", "Authenticated AI identity required", false);
        }
        request.setAuthenticatedUserId(jwt.getSubject());
        if (Boolean.FALSE.equals(request.getIncludeProjectContext())) {
            gatewayPolicy.clearUnconsentedProjectContext(request);
        } else if (request.getProjectId() != null && !request.getProjectId().isBlank()) {
            requireProjectAccess(request.getProjectId(), jwt);
            String currentRevision = validateCurrentRevision(request, jwt);
            if ((request.getProjectRevision() == null || request.getProjectRevision().isBlank())
                    && currentRevision != null && !currentRevision.isBlank()) {
                request.setProjectRevision(currentRevision);
            }
        } else if (request.getIncludeProjectContext() == null
                && request.getProjectId() == null
                && (request.getProjectRevision() == null || request.getProjectRevision().isBlank())) {
            gatewayPolicy.clearUnconsentedProjectContext(request);
        }
        request.setMemory(null);
        request.setRetrievedEvidence(null);
        request.setAuthorizedDocumentEvidence(null);
        request.setApprovedUserPreferences(null);
        request.setAttemptId(null);
        request.setOperationId(null);
        request.setUsage(null);
        request.setTokenCount(null);
        request.setPromptTokens(null);
        request.setCompletionTokens(null);
        request.setTotalTokens(null);
        request.setEntitlement(null);
        request.setEntitlementToken(null);
        gatewayPolicy.validateChatRequest(request);
        request.setContextProvenance(gatewayPolicy.buildContextProvenance(request));
    }

    private void authorizeOperationEntitlement(
            AiChatRequest request,
            Jwt jwt,
            AiEntitlementPolicy.OperationType operationType) {
        String operationId = "direct:" + UUID.randomUUID();
        String attemptId = UUID.randomUUID().toString();
        if (usageLedger != null && usageLedger.isFinalizedCompleted(operationId)) {
            throw new AiGatewayException(HttpStatus.CONFLICT, "CHAT_REQUEST_REUSED",
                    "This AI operation has already completed.", false);
        }
        request.setOperationId(operationId);
        request.setAttemptId(attemptId);
        boolean webRequested = request.getResearch() != null
                && request.getResearch().mode() != AiResearchRequest.Mode.off;
        int requestedDocCount = request.getResearch() != null
                ? request.getResearch().documentIds().size() : 0;
        AiEntitlementPolicy.EntitlementReservation reservation = entitlementPolicy.authorizeAndReserve(
                new AiEntitlementPolicy.EntitlementCheckRequest(
                        jwt.getSubject(),
                        request.getProjectId(),
                        operationType,
                        operationId,
                        attemptId,
                        requestedDocCount,
                        webRequested));
        if (reservation == null || !reservation.allowed()) {
            String reasonCode = reservation != null && reservation.reasonCode() != null && !reservation.reasonCode().isBlank()
                    ? reservation.reasonCode() : "AI_ENTITLEMENT_DENIED";
            String message = reservation != null && reservation.message() != null && !reservation.message().isBlank()
                    ? reservation.message() : "This AI operation is not permitted under your current entitlement.";
            throw new AiGatewayException(HttpStatus.FORBIDDEN, reasonCode, message, false);
        }
    }

    private void requireProjectAccess(String projectId, Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null
                || !projectService.canAccessProject(projectId, jwt.getSubject())) {
            throw new AiGatewayException(HttpStatus.FORBIDDEN,
                    "AI_PROJECT_ACCESS_DENIED", "Project access denied", false);
        }
    }

    private String validateCurrentRevision(AiChatRequest request, Jwt jwt) {
        String currentRevision = projectService.getProjectRevision(
                request.getProjectId(), jwt.getSubject());
        if (request.getProjectRevision() != null && !request.getProjectRevision().isBlank()
                && currentRevision != null && !currentRevision.equals(request.getProjectRevision())) {
            throw new AiGatewayException(HttpStatus.CONFLICT,
                    "AI_PROJECT_REVISION_STALE",
                    "The project changed while this AI request was being prepared; regenerate from the current project",
                    false);
        }
        return currentRevision;
    }

    @PostMapping("/review-code")
    @Operation(summary = "AI-powered code review and analysis")
    public ResponseEntity<ApiResponse<AiCodeReviewResponse>> reviewCode(
            @Valid @RequestBody AiCodeReviewRequest request) {
        AiCodeReviewResponse response = aiService.reviewCode(request);
        return ResponseEntity.ok(ApiResponse.success("Code review completed", response));
    }

    @PostMapping("/schematic-to-code")
    @Operation(summary = "Generate code from circuit schematic layout")
    public ResponseEntity<ApiResponse<AiGenerateResponse>> schematicToCode(
            @Valid @RequestBody AiSchematicToCodeRequest request) {
        AiGenerateResponse response = aiService.schematicToCode(request);
        return ResponseEntity.ok(ApiResponse.success("Code generated from schematic", response));
    }

    @PostMapping("/validate-circuit")
    @Operation(summary = "Validate circuit safety and logic")
    public ResponseEntity<ApiResponse<AiValidatorResponse>> validateCircuit(
            @Valid @RequestBody AiValidatorRequest request) {
        AiValidatorResponse response = aiService.validateCircuit(request);
        return ResponseEntity.ok(ApiResponse.success("Circuit validation completed", response));
    }

    @PostMapping("/circuit/drc-check")
    @Operation(summary = "Run PCB design rule checks")
    public ResponseEntity<ApiResponse<Map<String, Object>>> runPcbDrc(
            @RequestBody PcbManufacturingRequest request) {
        Map<String, Object> response = aiService.runPcbDrc(request);
        return ResponseEntity.ok(ApiResponse.success("PCB DRC completed", response));
    }

    @PostMapping(value = "/circuit/export-gerber", produces = "application/zip")
    @Operation(summary = "Export PCB manufacturing Gerber ZIP")
    public ResponseEntity<byte[]> exportPcbGerber(
            @RequestBody PcbManufacturingRequest request) {
        byte[] zip = aiService.exportPcbGerber(request);
        String name = request != null && request.getProjectName() != null && !request.getProjectName().isBlank()
                ? request.getProjectName().replaceAll("[^A-Za-z0-9_.-]", "_")
                : "VoltForge_PCB";
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"" + name + "_gerber.zip\"")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(zip);
    }
}
