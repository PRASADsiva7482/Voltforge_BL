package in.voltforge.api.ai.gateway;

import in.voltforge.api.ai.dto.AiChatRequest;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiGatewayPolicyTest {

    private AiGatewayPolicy policy;

    @BeforeEach
    void setUp() {
        policy = new AiGatewayPolicy(new JsonMapper(), new VoltforgeAiConfig());
    }

    @Test
    void rejectsMissingIdentityAndBlankMessage() {
        AiChatRequest missingUser = AiChatRequest.builder().message("Hello").build();
        assertThatThrownBy(() -> policy.validateChatRequest(missingUser))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_AUTHENTICATION_REQUIRED"));

        AiChatRequest blankMsg = AiChatRequest.builder().authenticatedUserId("u1").message("   ").build();
        assertThatThrownBy(() -> policy.validateChatRequest(blankMsg))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_INVALID"));
    }

    @Test
    void rejectsAnyProjectOrExecutionContextWhenSharingIsOff() {
        List<AiChatRequest> invalidRequests = List.of(
                baseOff().projectId("proj-1").build(),
                baseOff().projectRevision("7").build(),
                baseOff().boardType("ARDUINO_UNO").build(),
                baseOff().code("void setup(){}").build(),
                baseOff().context("private note").build(),
                baseOff().canvasContext("{\"nodes\":[]}").build(),
                baseOff().components(List.of(Map.of("id", "c1"))).build(),
                baseOff().wires(List.of(Map.of("id", "w1"))).build(),
                baseOff().netlist(Map.of("nets", List.of())).build(),
                baseOff().canvasData(Map.of("nodes", List.of())).build(),
                baseOff().simulationState(Map.of("isSimulating", true)).build(),
                baseOff().files(List.of(Map.of("filename", "main.ino", "content", "// hi"))).build(),
                baseOff().diagnostics(List.of(Map.of("message", "warning"))).build()
        );

        for (AiChatRequest invalid : invalidRequests) {
            assertThatThrownBy(() -> policy.validateChatRequest(invalid))
                    .isInstanceOfSatisfying(AiGatewayException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_CONTEXT_INVALID"));
        }

        AiChatRequest cleanOff = baseOff().boardType("unspecified").build();
        assertThatCode(() -> policy.validateChatRequest(cleanOff)).doesNotThrowAnyException();
    }

    @Test
    void requiresProjectScopeWhenSharingIsOnAndRejectsOversizeCollections() {
        AiChatRequest missingProject = AiChatRequest.builder()
                .authenticatedUserId("u1")
                .message("Review")
                .includeProjectContext(true)
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(missingProject))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_SCOPE_INVALID"));

        List<Map<String, Object>> tooManyComponents = IntStream.range(0, 201)
                .mapToObj(i -> Map.<String, Object>of("id", "c" + i))
                .toList();
        AiChatRequest oversizeComponents = baseOn().components(tooManyComponents).build();
        assertThatThrownBy(() -> policy.validateChatRequest(oversizeComponents))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));

        List<Map<String, Object>> tooManyWires = IntStream.range(0, 401)
                .mapToObj(i -> Map.<String, Object>of("id", "w" + i))
                .toList();
        AiChatRequest oversizeWires = baseOn().wires(tooManyWires).build();
        assertThatThrownBy(() -> policy.validateChatRequest(oversizeWires))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));

        AiChatRequest oversizeSim = baseOn()
                .simulationState(Map.of("blob", "x".repeat(160_000)))
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(oversizeSim))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));
    }

    @Test
    void rejectsNestedProjectOrRevisionMismatchesIncludingSelectedOutput() {
        AiChatRequest mismatchedSelectedOutput = baseOn()
                .simulationState(Map.of("selectedOutput", Map.of("projectId", "other-project", "output", List.of("hi"))))
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(mismatchedSelectedOutput))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_CONTEXT_MISMATCH"));

        AiChatRequest mismatchedRevision = baseOn()
                .context("{\"projectRevision\":\"stale-rev\"}")
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(mismatchedRevision))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_REVISION_MISMATCH"));

        AiChatRequest mismatchedNetlist = baseOn()
                .netlist(Map.of("projectId", "wrong-proj"))
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(mismatchedNetlist))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_CONTEXT_MISMATCH"));

        AiChatRequest revisionWithoutProject = AiChatRequest.builder()
                .authenticatedUserId("u1")
                .message("Question")
                .projectRevision("7")
                .build();
        assertThatThrownBy(() -> policy.validateChatRequest(revisionWithoutProject))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_SCOPE_INVALID"));

        List<Map<String, Object>> tooManyFiles = IntStream.range(0, 21)
                .mapToObj(i -> Map.<String, Object>of("filename", "f" + i + ".ino", "content", "// ok"))
                .toList();
        assertThatThrownBy(() -> policy.validateChatRequest(baseOn().files(tooManyFiles).build()))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));

        List<Map<String, Object>> tooManyDiags = IntStream.range(0, 101)
                .mapToObj(i -> Map.<String, Object>of("message", "w" + i))
                .toList();
        assertThatThrownBy(() -> policy.validateChatRequest(baseOn().diagnostics(tooManyDiags).build()))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));

        assertThatThrownBy(() -> policy.validateChatRequest(baseOn().code("x".repeat(200_001)).build()))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));

        assertThatThrownBy(() -> policy.validateChatRequest(baseOn().context("x".repeat(60_001)).build()))
                .isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_REQUEST_LIMIT_REACHED"));
    }

    @Test
    void distinguishesNoneSavedProjectAndLiveEditorProvenance() {
        AiChatRequest stripped = baseOn()
                .boardType("ARDUINO_UNO")
                .code("void setup(){}")
                .simulationState(Map.of("selectedOutput", Map.of("runId", "r1", "output", List.of("ok"))))
                .build();
        policy.clearUnconsentedProjectContext(stripped);
        assertThat(stripped.getIncludeProjectContext()).isFalse();
        assertThat(stripped.getProjectId()).isNull();
        assertThat(stripped.getCode()).isNull();
        assertThat(stripped.getSimulationState()).isNull();
        assertThat(stripped.getContextProvenance())
                .containsEntry("source", "none")
                .containsEntry("includeProjectContext", false)
                .containsEntry("liveExecutionAttached", false);

        AiChatRequest savedOnly = baseOn()
                .boardType("ARDUINO_NANO")
                .code("saved")
                .simulationState(Map.of("source", "saved-project", "status", "No live runtime in AI Workspace; saved project configuration only"))
                .build();
        assertThat(policy.buildContextProvenance(savedOnly))
                .containsEntry("source", "saved-project")
                .containsEntry("includeProjectContext", true)
                .containsEntry("projectId", "proj-1")
                .containsEntry("projectRevision", "rev-1")
                .containsEntry("liveExecutionAttached", false)
                .containsEntry("selectedOutputAttached", false);

        AiChatRequest liveEditor = baseOn()
                .boardType("ARDUINO_UNO")
                .simulationState(Map.of("source", "live-editor", "executionMode", "avr8js",
                        "selectedOutput", Map.of("runId", "run-1", "output", List.of("line"))))
                .diagnostics(List.of(Map.of("message", "error")))
                .build();
        assertThat(policy.buildContextProvenance(liveEditor))
                .containsEntry("source", "live-editor")
                .containsEntry("liveExecutionAttached", true)
                .containsEntry("selectedOutputAttached", true)
                .containsEntry("diagnosticCount", 1);
    }

    private AiChatRequest.AiChatRequestBuilder baseOff() {
        return AiChatRequest.builder()
                .authenticatedUserId("u1")
                .message("General question")
                .includeProjectContext(false);
    }

    private AiChatRequest.AiChatRequestBuilder baseOn() {
        return AiChatRequest.builder()
                .authenticatedUserId("u1")
                .message("Project question")
                .includeProjectContext(true)
                .projectId("proj-1")
                .projectRevision("rev-1");
    }
}
