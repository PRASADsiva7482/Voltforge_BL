package in.voltforge.api.ai.gateway;

import in.voltforge.api.config.VoltforgeAiConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiRequestAdmissionTest {

    @Test
    void limitsAUserAndReleasesCapacityExactlyOnce() {
        VoltforgeAiConfig config = new VoltforgeAiConfig();
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerUser", 1);
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerProject", 1);
        AiRequestAdmission admission = new AiRequestAdmission(config);

        AiRequestAdmission.Lease lease = admission.acquireStreaming("user-027", "project-027");
        assertThat(admission.activeStreamsForUser("user-027")).isEqualTo(1);
        assertThat(admission.activeStreamsForProject("project-027")).isEqualTo(1);
        assertThat(admission.activeStreamsTotal()).isEqualTo(1);
        assertThatThrownBy(() -> admission.acquireStreaming("user-027", "project-028"))
                .isInstanceOfSatisfying(AiGatewayException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("AI_USER_STREAM_LIMIT");
                    assertThat(error.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(error.isRetryable()).isTrue();
                    assertThat(error.getRetryAfterSeconds()).isEqualTo(5);
                });

        lease.close();
        lease.close();
        assertThat(admission.activeStreamsForUser("user-027")).isZero();
        assertThat(admission.activeStreamsForProject("project-027")).isZero();
        assertThat(admission.activeStreamsTotal()).isZero();
    }

    @Test
    void limitsSharedProjectStreamsAcrossUsers() {
        VoltforgeAiConfig config = new VoltforgeAiConfig();
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerUser", 2);
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerProject", 1);
        AiRequestAdmission admission = new AiRequestAdmission(config);

        AiRequestAdmission.Lease lease = admission.acquireStreaming("user-a", "project-shared");
        assertThatThrownBy(() -> admission.acquireStreaming("user-b", "project-shared"))
                .isInstanceOfSatisfying(AiGatewayException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("AI_PROJECT_STREAM_LIMIT");
                    assertThat(error.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(error.isRetryable()).isTrue();
                    assertThat(error.getRetryAfterSeconds()).isEqualTo(5);
                });
        lease.close();
        assertThat(admission.activeStreamsForUser("user-b")).isZero();
        assertThat(admission.activeStreamsTotal()).isZero();
    }

    @Test
    void enforcesGlobalCapacityAcrossUsersAndReleasesIdempotently() {
        VoltforgeAiConfig config = new VoltforgeAiConfig();
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerUser", 1);
        ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerProject", 1);
        ReflectionTestUtils.setField(config, "maxConcurrentStreams", 2);
        AiRequestAdmission admission = new AiRequestAdmission(config);

        AiRequestAdmission.Lease lease1 = admission.acquireStreaming("user-1", "proj-1");
        AiRequestAdmission.Lease lease2 = admission.acquireStreaming("user-2", "proj-2");
        assertThat(admission.activeStreamsTotal()).isEqualTo(2);

        assertThatThrownBy(() -> admission.acquireStreaming("user-3", "proj-3"))
                .isInstanceOfSatisfying(AiGatewayException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("AI_GLOBAL_STREAM_LIMIT");
                    assertThat(error.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(error.isRetryable()).isTrue();
                    assertThat(error.getRetryAfterSeconds()).isEqualTo(5);
                });
        assertThat(admission.activeStreamsTotal()).isEqualTo(2);

        lease1.close();
        lease1.close();
        assertThat(admission.activeStreamsTotal()).isEqualTo(1);

        AiRequestAdmission.Lease lease3 = admission.acquireStreaming("user-3", "proj-3");
        assertThat(admission.activeStreamsTotal()).isEqualTo(2);
        lease2.close();
        lease3.close();
        assertThat(admission.activeStreamsTotal()).isZero();
    }

    @Test
    void defaultConfigMatchesAlignedTimeoutAndFairnessDefaults() {
        VoltforgeAiConfig config = new VoltforgeAiConfig();
        assertThat(config.getMaxConcurrentStreamsPerUser()).isEqualTo(1);
        assertThat(config.getMaxConcurrentStreamsPerProject()).isEqualTo(1);
        assertThat(config.getMaxConcurrentStreams()).isEqualTo(3);
        assertThat(config.effectiveStreamingTimeoutSeconds()).isEqualTo(180);
        assertThat(config.getStreamIdleTimeoutSeconds()).isEqualTo(45);

        ReflectionTestUtils.setField(config, "streamingTimeoutSeconds", 999);
        ReflectionTestUtils.setField(config, "streamIdleTimeoutSeconds", 999);
        assertThat(config.effectiveStreamingTimeoutSeconds()).isEqualTo(300);
        assertThat(config.getStreamIdleTimeoutSeconds()).isEqualTo(300);
    }
}
