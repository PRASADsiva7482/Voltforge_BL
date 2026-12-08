package in.voltforge.api.ai.controller;

import tools.jackson.databind.json.JsonMapper;
import in.voltforge.api.ai.dto.AiChatRequest;
import in.voltforge.api.ai.dto.AiChatResponse;
import in.voltforge.api.ai.gateway.AiEntitlementPolicy;
import in.voltforge.api.ai.gateway.AiGatewayException;
import in.voltforge.api.ai.gateway.AiGatewayPolicy;
import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.service.AiService;
import in.voltforge.api.config.VoltforgeAiConfig;
import in.voltforge.api.project.service.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.Map;

class AiControllerTest {

    private AiService aiService;
    private ProjectService projectService;
    private AiGatewayPolicy gatewayPolicy;
    private AiController controller;

    @BeforeEach
    void setUp() {
        aiService = mock(AiService.class);
        projectService = mock(ProjectService.class);
        gatewayPolicy = new AiGatewayPolicy(new JsonMapper(), new VoltforgeAiConfig());
        controller = new AiController(aiService, projectService, gatewayPolicy);
    }

    @Test
    void bindsJwtIdentityAndAllowsTheCurrentProjectRevision() {
        when(projectService.canAccessProject("project-027", "user-027")).thenReturn(true);
        when(projectService.getProjectRevision("project-027", "user-027")).thenReturn("revision-027");
        when(aiService.chat(any())).thenReturn(AiChatResponse.builder().reply("safe").build());

        AiChatRequest request = AiChatRequest.builder()
                .message("Explain this circuit")
                .authenticatedUserId("forged-user")
                .projectId("project-027")
                .projectRevision("revision-027")
                .build();

        assertThat(controller.chat(request, jwt("user-027"))).isNotNull();
        assertThat(request.getAuthenticatedUserId()).isEqualTo("user-027");
        verify(aiService).chat(request);
    }

    @Test
    void rejectsCrossProjectAccessBeforeCallingTheAiService() {
        when(projectService.canAccessProject("project-other", "user-027")).thenReturn(false);
        AiChatRequest request = AiChatRequest.builder()
                .message("Use the other project")
                .projectId("project-other")
                .build();

        assertThatThrownBy(() -> controller.chat(request, jwt("user-027")))
                .isInstanceOf(AiGatewayException.class)
                .satisfies(error -> {
                    AiGatewayException gatewayError = (AiGatewayException) error;
                    assertThat(gatewayError.getErrorCode()).isEqualTo("AI_PROJECT_ACCESS_DENIED");
                });
        verifyNoInteractions(aiService);
    }

    @Test
    void exposesHardwareCoverageThroughTheAuthenticatedBackendBoundary() {
        when(aiService.getHardwareCoverage()).thenReturn(Map.of(
                "reportId", "vfai-fu-001-ui-hardware-coverage",
                "entryCount", 49));

        assertThat(controller.hardwareCoverage().getBody().getData())
                .containsEntry("reportId", "vfai-fu-001-ui-hardware-coverage")
                .containsEntry("entryCount", 49);
        verify(aiService).getHardwareCoverage();
    }

    @Test
    void exposesComponentCoverageThroughTheAuthenticatedBackendBoundary() {
        when(aiService.getComponentCoverage()).thenReturn(Map.of(
                "reportId", "vfai-fu-011-ui-component-coverage",
                "entryCount", 60));

        assertThat(controller.componentCoverage().getBody().getData())
                .containsEntry("reportId", "vfai-fu-011-ui-component-coverage")
                .containsEntry("entryCount", 60);
        verify(aiService).getComponentCoverage();
    }

    @Test
    void rejectsAStaleProjectRevisionBeforeForwardingContext() {
        when(projectService.canAccessProject("project-027", "user-027")).thenReturn(true);
        when(projectService.getProjectRevision("project-027", "user-027")).thenReturn("revision-current");
        AiChatRequest request = AiChatRequest.builder()
                .message("Suggest a safe resistor")
                .projectId("project-027")
                .projectRevision("revision-old")
                .build();

        assertThatThrownBy(() -> controller.chatStream(request, jwt("user-027")))
                .isInstanceOf(AiGatewayException.class)
                .satisfies(error -> assertThat(((AiGatewayException) error).getErrorCode())
                        .isEqualTo("AI_PROJECT_REVISION_STALE"));
        verifyNoInteractions(aiService);
    }

    @Test
    void rejectsStructuredContextCopiedFromAnotherProject() {
        when(projectService.canAccessProject("project-027", "user-027")).thenReturn(true);
        AiChatRequest request = AiChatRequest.builder()
                .message("Review this")
                .projectId("project-027")
                .context("{\"projectId\":\"project-other\",\"code\":\"void setup(){}\"}")
                .build();

        assertThatThrownBy(() -> controller.chat(request, jwt("user-027")))
                .isInstanceOf(AiGatewayException.class)
                .satisfies(error -> assertThat(((AiGatewayException) error).getErrorCode())
                        .isEqualTo("AI_PROJECT_CONTEXT_MISMATCH"));
        verifyNoInteractions(aiService);
    }

    @Test
    void stripsProjectContextWhenIncludeProjectContextIsFalse() {
        when(aiService.chat(any())).thenReturn(AiChatResponse.builder().reply("general").build());
        AiChatRequest request = AiChatRequest.builder()
                .message("General question")
                .includeProjectContext(false)
                .projectId("project-other")
                .projectRevision("9")
                .boardType("ARDUINO_UNO")
                .code("private firmware")
                .context("{\"projectId\":\"project-other\"}")
                .simulationState(Map.of("selectedOutput", Map.of("output", java.util.List.of("secret"))))
                .files(java.util.List.of(Map.of("filename", "main.ino", "content", "secret")))
                .diagnostics(java.util.List.of(Map.of("message", "secret")))
                .build();

        assertThat(controller.chat(request, jwt("user-027"))).isNotNull();
        assertThat(request.getProjectId()).isNull();
        assertThat(request.getProjectRevision()).isNull();
        assertThat(request.getBoardType()).isNull();
        assertThat(request.getCode()).isNull();
        assertThat(request.getContext()).isNull();
        assertThat(request.getSimulationState()).isNull();
        assertThat(request.getFiles()).isNull();
        assertThat(request.getDiagnostics()).isNull();
        assertThat(request.getContextProvenance()).containsEntry("source", "none").containsEntry("includeProjectContext", false);
        verifyNoInteractions(projectService);
        verify(aiService).chat(request);
    }

    @Test
    void populatesAuthoritativeRevisionAndLiveProvenanceWhenSharingEnabled() {
        when(projectService.canAccessProject("project-027", "user-027")).thenReturn(true);
        when(projectService.getProjectRevision("project-027", "user-027")).thenReturn("rev-42");
        when(aiService.chat(any())).thenReturn(AiChatResponse.builder().reply("ok").build());

        AiChatRequest request = AiChatRequest.builder()
                .message("Analyze output")
                .includeProjectContext(true)
                .projectId("project-027")
                .simulationState(Map.of("source", "live-editor", "selectedOutput", Map.of("runId", "r1")))
                .build();

        controller.chat(request, jwt("user-027"));
        assertThat(request.getProjectRevision()).isEqualTo("rev-42");
        assertThat(request.getContextProvenance())
                .containsEntry("source", "live-editor")
                .containsEntry("projectId", "project-027")
                .containsEntry("projectRevision", "rev-42")
                .containsEntry("selectedOutputAttached", true);
    }

    @Test
    void rejectsSharingEnabledWithoutProjectAndClearsStrayContextWhenUnlinked() {
        AiChatRequest missingProject = AiChatRequest.builder()
                .message("Share project")
                .includeProjectContext(true)
                .build();
        assertThatThrownBy(() -> controller.chatStream(missingProject, jwt("user-027")))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_SCOPE_INVALID"));
        verifyNoInteractions(aiService);

        when(aiService.chat(any())).thenReturn(AiChatResponse.builder().reply("ok").build());
        AiChatRequest unlinkedWithStray = AiChatRequest.builder()
                .message("General question")
                .code("stray private firmware")
                .simulationState(Map.of("selectedOutput", Map.of("output", java.util.List.of("stray"))))
                .build();
        controller.chat(unlinkedWithStray, jwt("user-027"));
        assertThat(unlinkedWithStray.getIncludeProjectContext()).isFalse();
        assertThat(unlinkedWithStray.getCode()).isNull();
        assertThat(unlinkedWithStray.getSimulationState()).isNull();
        assertThat(unlinkedWithStray.getContextProvenance()).containsEntry("source", "none");
    }

    @Test
    void ownershipRevisionAndPolicyRunBeforeEntitlementAndDenialBlocksAiService() {
        AiEntitlementPolicy denyingPolicy = mock(AiEntitlementPolicy.class);
        AiController gatedController = new AiController(
                aiService, projectService, gatewayPolicy, denyingPolicy, new AiUsageLedger());

        // 1. Ownership denial precedes entitlement check
        when(projectService.canAccessProject("project-forbidden", "user-027")).thenReturn(false);
        AiChatRequest forbiddenReq = AiChatRequest.builder()
                .message("Hello")
                .projectId("project-forbidden")
                .includeProjectContext(true)
                .build();
        assertThatThrownBy(() -> gatedController.chat(forbiddenReq, jwt("user-027")))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_ACCESS_DENIED"));
        verifyNoInteractions(denyingPolicy, aiService);

        // 2. Stale revision precedes entitlement check
        when(projectService.canAccessProject("project-027", "user-027")).thenReturn(true);
        when(projectService.getProjectRevision("project-027", "user-027")).thenReturn("rev-new");
        AiChatRequest staleReq = AiChatRequest.builder()
                .message("Hello")
                .projectId("project-027")
                .projectRevision("rev-old")
                .includeProjectContext(true)
                .build();
        assertThatThrownBy(() -> gatedController.chatStream(staleReq, jwt("user-027")))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_REVISION_STALE"));
        verifyNoInteractions(denyingPolicy, aiService);

        // 3. Policy validation precedes entitlement check
        AiChatRequest invalidPolicyReq = AiChatRequest.builder()
                .message("Share project")
                .includeProjectContext(true)
                .build();
        assertThatThrownBy(() -> gatedController.chatStream(invalidPolicyReq, jwt("user-027")))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_SCOPE_INVALID"));
        verifyNoInteractions(denyingPolicy, aiService);

        // 4. Custom entitlement denial blocks AiService execution
        when(denyingPolicy.authorizeAndReserve(any()))
                .thenReturn(AiEntitlementPolicy.EntitlementReservation.denied("AI_QUOTA_EXCEEDED", "Quota exceeded"));
        AiChatRequest validReq = AiChatRequest.builder()
                .message("Explain pull-up resistor")
                .includeProjectContext(false)
                .build();
        assertThatThrownBy(() -> gatedController.chat(validReq, jwt("user-027")))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_QUOTA_EXCEEDED"));
        verifyNoInteractions(aiService);
    }

    @Test
    void clientSuppliedUsageTokensAndEntitlementFieldsAreIgnoredOnDeserializationAndCleared() throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        String forgedJson = """
                {
                  "message": "Explain Ohm law",
                  "usage": {"promptTokens": 1, "completionTokens": 1, "totalTokens": 2},
                  "tokenCount": 9999,
                  "promptTokens": 123,
                  "completionTokens": 456,
                  "totalTokens": 579,
                  "entitlement": {"plan": "unlimited"},
                  "entitlementToken": "forged-token",
                  "attemptId": "forged-attempt",
                  "operationId": "forged-op"
                }
                """;
        AiChatRequest parsed = mapper.readValue(forgedJson, AiChatRequest.class);
        assertThat(parsed.getUsage()).isNull();
        assertThat(parsed.getTokenCount()).isNull();
        assertThat(parsed.getPromptTokens()).isNull();
        assertThat(parsed.getCompletionTokens()).isNull();
        assertThat(parsed.getTotalTokens()).isNull();
        assertThat(parsed.getEntitlement()).isNull();
        assertThat(parsed.getEntitlementToken()).isNull();
        assertThat(parsed.getAttemptId()).isNull();
        assertThat(parsed.getOperationId()).isNull();

        when(aiService.chat(any())).thenReturn(AiChatResponse.builder().reply("ok").build());
        parsed.setUsage(Map.of("totalTokens", 1));
        parsed.setTokenCount(10);
        parsed.setEntitlementToken("forged");
        controller.chat(parsed, jwt("user-027"));
        assertThat(parsed.getUsage()).isNull();
        assertThat(parsed.getTokenCount()).isNull();
        assertThat(parsed.getEntitlementToken()).isNull();
        assertThat(parsed.getOperationId()).startsWith("direct:");
        assertThat(parsed.getAttemptId()).isNotBlank();
    }

    private Jwt jwt(String subject) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject(subject)
                .build();
    }
}
