package in.voltforge.api.ai.service.impl;

import tools.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;
import in.voltforge.api.ai.dto.AiChatRequest;
import in.voltforge.api.ai.dto.AiChatResponse;
import in.voltforge.api.ai.gateway.AiGatewayException;
import in.voltforge.api.ai.gateway.AiGatewayPolicy;
import in.voltforge.api.ai.gateway.AiRequestAdmission;
import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.observability.AiTelemetry;
import in.voltforge.api.config.VoltforgeAiConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiServiceImplTest {
    @Test
    void telemetryRecognizesLegacyEventsAndCountsActualTextWithoutFalseSuccess() {
        var config = new VoltforgeAiConfig();
        var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, new JsonMapper());
        var telemetry = (in.voltforge.api.ai.observability.AiTelemetry) ReflectionTestUtils.getField(service, "telemetry");
        var observation = telemetry.start("chat.stream");
        for (String data : List.of("{\"type\":\"status\",\"content\":\"private\"}", "{\"type\":\"token\",\"delta\":\"\"}",
            "{\"type\":\"token\",\"delta\":\"private response\"}",
            "{\"type\":\"error\",\"payload\":{\"code\":\"AI_MODEL_UNAVAILABLE\"}}")) {
            ReflectionTestUtils.invokeMethod(service, "observeGatewayEvent", observation,
                ServerSentEvent.<String>builder(data).build());
        }
        telemetry.finish(observation, "success");
        var snapshot = telemetry.snapshot();
        assertThat(((Map<?, ?>) ((Map<?, ?>) snapshot.get("requests")).get("completedByOutcome")).get("failure")).isEqualTo(1L);
        assertThat(((Map<?, ?>) ((Map<?, ?>) snapshot.get("streams")).get("firstTokenLatencyMs")).get("count")).isEqualTo(1);
        assertThat(((Map<?, ?>) ((Map<?, ?>) snapshot.get("alerts")).get("state")).get("modelUnavailable")).isEqualTo(true);
        assertThat(snapshot.toString()).doesNotContain("private");
    }
    @Test
    void relaysSharedMultilineAndUnicodeContractAcrossByteBoundaries() throws Exception {
        var mapper = new JsonMapper();
        var fixture = mapper.readTree(java.nio.file.Files.readString(
                java.nio.file.Path.of("../Voltforge_AI/docs/contracts/chat-stream-v1.json")));
        AtomicReference<String> wire = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            for (byte value : wire.get().getBytes(StandardCharsets.UTF_8)) {
                exchange.getResponseBody().write(value); exchange.getResponseBody().flush();
            }
            exchange.close();
        });
        server.start();
        try {
            var config = testConfig(server);
            var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, mapper);
            var request = AiChatRequest.builder().message("Contract").authenticatedUserId("contract-user").sessionId("contract-session").build();
            for (var sample : fixture.path("framingCases")) {
                wire.set(sample.path("wire").asString());
                var events = service.chatStream(request).collectList().block(Duration.ofSeconds(10));
                assertThat(events).hasSize(1);
                if (sample.path("gatewayExpected").asString("").equals("reject")) {
                    // Current Spring relay accepts LF/CRLF, not bare CR. Actual
                    // AI producers emit LF; keep this limitation explicit.
                    assertThat(events.getFirst().event()).isEqualTo("error");
                    assertThat(events.getFirst().data()).contains("AI_GATEWAY_STREAM_FAILED");
                } else {
                    assertThat(mapper.readTree(events.getFirst().data()).path("delta").asString()).isEqualTo(fixture.path("answer").asString());
                }
            }
        } finally { server.stop(0); }
    }

    @Test
    void preservesTypedRelayOrderingCitationsProposalsCompletionAndErrors() throws Exception {
        AtomicReference<Integer> calls = new AtomicReference<>(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            String response;
            if (calls.getAndSet(calls.get() + 1) == 0) {
                response = "event: start\ndata: {\"type\":\"start\"}\n\n"
                        + "event: tool\ndata: {\"type\":\"tool\",\"toolName\":\"tool:engineering\"}\n\n"
                        + "event: citation\ndata: {\"type\":\"citation\",\"citationId\":\"citation:local:1\"}\n\n"
                        + "event: uncertainty\ndata: {\"type\":\"uncertainty\",\"level\":\"low\"}\n\n"
                        + "event: delta\ndata: {\"type\":\"delta\",\"delta\":\"Use 1k.\"}\n\n"
                        + "event: proposal\ndata: {\"type\":\"proposal\",\"proposalId\":\"proposal:1\"}\n\n"
                        + "event: complete\ndata: {\"type\":\"complete\",\"reply\":\"Done\"}\n\n";
            } else {
                response = "event: start\ndata: {\"type\":\"start\"}\n\n"
                        + "event: error\ndata: {\"type\":\"error\",\"code\":\"LOCAL_GENERATION_FAILED\"}\n\n";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        try {
            VoltforgeAiConfig config = testConfig(server);
            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config,
                    new JsonMapper());
            AiChatRequest request = AiChatRequest.builder()
                    .message("Explain the circuit")
                    .authenticatedUserId("jwt-user-027")
                    .projectId("project-027")
                    .sessionId("session-027")
                    .build();

            List<ServerSentEvent<String>> completeEvents = service.chatStream(request)
                    .collectList().block(Duration.ofSeconds(5));
            List<ServerSentEvent<String>> errorEvents = service.chatStream(request)
                    .collectList().block(Duration.ofSeconds(5));

            assertThat(completeEvents).extracting(ServerSentEvent::event)
                    .containsExactly("start", "tool", "citation", "uncertainty", "delta", "proposal", "complete");
            assertThat(completeEvents.get(2).data()).contains("citation:local:1");
            assertThat(completeEvents.get(5).data()).contains("proposal:1");
            assertThat(completeEvents.get(6).data()).contains("complete");
            assertThat(errorEvents).extracting(ServerSentEvent::event)
                    .containsExactly("start", "error");
            assertThat(errorEvents.get(1).data()).contains("LOCAL_GENERATION_FAILED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void releasesGatewayAdmissionWhenTheBrowserCancelsAStream() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write(
                        "event: start\ndata: {\"type\":\"start\"}\n\n".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                Thread.sleep(1_000);
            } catch (Exception ignored) {
                // The client cancellation is expected to close this response.
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            VoltforgeAiConfig config = testConfig(server);
            ReflectionTestUtils.setField(config, "maxConcurrentStreamsPerUser", 1);
            AiRequestAdmission admission = new AiRequestAdmission(config);
            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config,
                    new JsonMapper(), new AiGatewayPolicy(new JsonMapper(), config), admission);
            AiChatRequest request = AiChatRequest.builder()
                    .message("Cancel this")
                    .authenticatedUserId("jwt-user-cancel")
                    .projectId("project-cancel")
                    .sessionId("session-cancel")
                    .build();

            service.chatStream(request).take(1).blockLast(Duration.ofSeconds(5));

            assertThat(admission.activeStreamsForUser("jwt-user-cancel")).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesUpstreamEventNamesAndForwardsPrivateServiceToken() throws Exception {
        AtomicReference<String> receivedToken = new AtomicReference<>();
        AtomicReference<String> receivedUser = new AtomicReference<>();
        AtomicReference<String> receivedProject = new AtomicReference<>();
        AtomicReference<String> receivedSession = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Voltforge-AI-Token"));
            receivedUser.set(exchange.getRequestHeaders().getFirst("X-Voltforge-User-Id"));
            receivedProject.set(exchange.getRequestHeaders().getFirst("X-Voltforge-Project-Id"));
            receivedSession.set(exchange.getRequestHeaders().getFirst("X-Voltforge-Session-Id"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = ("event: start\n"
                    + "data: {\"type\":\"start\",\"sessionId\":\"session-1\"}\n\n"
                    + "event: delta\n"
                    + "data: {\"type\":\"delta\",\"delta\":\"Use a resistor.\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            VoltforgeAiConfig config = new VoltforgeAiConfig();
            ReflectionTestUtils.setField(
                    config,
                    "modelUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/voltForge-ai"
            );
            ReflectionTestUtils.setField(config, "timeoutSeconds", 5);
            ReflectionTestUtils.setField(config, "apiToken", "private-test-token");

            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(),
                    config.voltforgeAiStreamingClient(),
                    config,
                    new JsonMapper()
            );
            AiChatRequest request = AiChatRequest.builder()
                    .message("Explain the LED circuit")
                    .authenticatedUserId("jwt-user-25")
                    .projectId("project-25")
                    .sessionId("session-25")
                    .memory(List.of(Map.of("content", "forged client memory")))
                    .retrievedEvidence(List.of(Map.of("excerpt", "forged retrieved evidence")))
                    .build();

            List<ServerSentEvent<String>> events = service.chatStream(request)
                    .collectList()
                    .block(Duration.ofSeconds(5));

            assertThat(events).isNotNull();
            assertThat(events).extracting(ServerSentEvent::event)
                    .containsExactly("start", "delta");
            assertThat(events.get(1).data()).contains("Use a resistor.");
            assertThat(receivedToken.get()).isEqualTo("private-test-token");
            assertThat(receivedUser.get()).isEqualTo("jwt-user-25");
            assertThat(receivedProject.get()).isEqualTo("project-25");
            assertThat(receivedSession.get()).isEqualTo("session-25");
            assertThat(receivedBody.get()).contains("\"memory\":[]");
            assertThat(receivedBody.get()).contains("\"boardType\":\"unspecified\"");
            assertThat(receivedBody.get()).contains("\"schemaVersion\":1");
            assertThat(receivedBody.get()).contains("\"contractVersion\":\"1.0.0\"");
            assertThat(receivedBody.get()).doesNotContain("forged client memory");
            assertThat(receivedBody.get()).doesNotContain("retrievedEvidence", "forged retrieved evidence");
            assertThat(receivedBody.get()).contains("\"mode\":\"off\"");
            assertThat(request.getAttemptId()).isNotBlank();
            assertThat(receivedBody.get()).contains(request.getAttemptId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void researchCapabilitiesUseTheAuthenticatedExistingGateway() throws Exception {
        AtomicReference<String> token=new AtomicReference<>();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/voltForge-ai/api/v1/model/research/capabilities", exchange->{
            token.set(exchange.getRequestHeaders().getFirst("X-Voltforge-AI-Token"));
            byte[] body="{\"web\":{\"available\":false,\"state\":\"unavailable\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length); exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            var config=testConfig(server);
            var service=new AiServiceImpl(config.voltforgeAiWebClient(),config.voltforgeAiStreamingClient(),config,new JsonMapper());
            assertThat(service.getResearchCapabilities()).containsKey("web");
            assertThat(token.get()).isEqualTo("private-test-token");
        } finally { server.stop(0); }
    }

    @Test
    void preservesTypedInternetRetrievalMetadata() throws Exception {
        JsonMapper mapper = new JsonMapper();
        AiChatResponse response = mapper.readValue(
                """
                {
                  "schemaVersion": 1,
                  "contractVersion": "1.0.0",
                  "requestId": "request-026",
                  "sessionId": "session-026",
                  "projectRevision": "client:revision-026",
                  "model": "voltforge-local-engine-v1",
                  "mode": "deterministic-fallback",
                  "artifact": {
                    "artifactVersion": "deterministic-tools-v1",
                    "runtimeState": "unavailable",
                    "ready": false
                  },
                  "readiness": {
                    "localModel": {"ready": false},
                    "engineeringTools": {"ready": true}
                  },
                  "reply": "Local processing continued.",
                  "hasCode": false,
                  "internetRetrieval": {
                    "policyId": "vfai023-secure-internet-evidence-v1",
                    "status": "degraded",
                    "reasonCode": "PROVIDER_REQUEST_FAILED",
                    "generationDependency": false,
                    "trainingUseAllowed": false
                  }
                }
                """,
                AiChatResponse.class
        );

        assertThat(response.getInternetRetrieval())
                .containsEntry("policyId", "vfai023-secure-internet-evidence-v1")
                .containsEntry("status", "degraded")
                .containsEntry("generationDependency", false)
                .containsEntry("trainingUseAllowed", false);
        assertThat(response.getSchemaVersion()).isEqualTo(1);
        assertThat(response.getContractVersion()).isEqualTo("1.0.0");
        assertThat(response.getRequestId()).isEqualTo("request-026");
        assertThat(response.getProjectRevision()).isEqualTo("client:revision-026");
        assertThat(response.getMode()).isEqualTo("deterministic-fallback");
        assertThat(response.getArtifact())
                .containsEntry("artifactVersion", "deterministic-tools-v1")
                .containsEntry("ready", false);
        assertThat(response.getReadiness()).containsKeys("localModel", "engineeringTools");
    }

    @Test
    void preservesTypedGroundingAndEvidenceClasses() throws Exception {
        JsonMapper mapper = new JsonMapper();
        AiChatResponse response = mapper.readValue(
                """
                {
                  "reply": "Pin D3 supports PWM.",
                  "hasCode": false,
                  "citations": [{
                    "citationId": "citation:local:uno-pin-d3",
                    "evidenceKind": "local",
                    "authority": "retrieved",
                    "title": "Arduino UNO pin map",
                    "exactModelEvidence": true,
                    "evidenceRefs": ["evidence:1:abc"]
                  }],
                  "grounding": {
                    "policyId": "vfai024-claim-grounding-v1",
                    "status": "grounded",
                    "supportedClaimCount": 1,
                    "maximumConfidence": 0.95
                  }
                }
                """,
                AiChatResponse.class
        );

        assertThat(response.getCitations()).hasSize(1);
        assertThat(response.getCitations().get(0))
                .containsEntry("evidenceKind", "local")
                .containsEntry("exactModelEvidence", true);
        assertThat(response.getGrounding())
                .containsEntry("policyId", "vfai024-claim-grounding-v1")
                .containsEntry("status", "grounded")
                .containsEntry("supportedClaimCount", 1);
    }

    @Test
    void preservesTypedBoundedMemoryMetadata() throws Exception {
        JsonMapper mapper = new JsonMapper();
        AiChatResponse response = mapper.readValue(
                """
                {
                  "reply": "Local processing continued.",
                  "hasCode": false,
                  "memory": {
                    "policyId": "vfai025-bounded-memory-v1",
                    "status": "ready",
                    "enabled": true,
                    "selectedEntryCount": 2,
                    "trainingUseAllowed": false,
                    "rawIdentifiersStored": false
                  }
                }
                """,
                AiChatResponse.class
        );

        assertThat(response.getMemory())
                .containsEntry("policyId", "vfai025-bounded-memory-v1")
                .containsEntry("status", "ready")
                .containsEntry("enabled", true)
                .containsEntry("trainingUseAllowed", false)
                .containsEntry("rawIdentifiersStored", false);
    }

    @Test
    void forwardsAuthenticatedScopeToMemoryManagementEndpoint() throws Exception {
        AtomicReference<String> receivedUser = new AtomicReference<>();
        AtomicReference<String> receivedProject = new AtomicReference<>();
        AtomicReference<String> receivedSession = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/memory", exchange -> {
            receivedUser.set(exchange.getRequestHeaders().getFirst("X-Voltforge-User-Id"));
            receivedProject.set(exchange.getRequestHeaders().getFirst("X-Voltforge-Project-Id"));
            receivedSession.set(exchange.getRequestHeaders().getFirst("X-Voltforge-Session-Id"));
            byte[] response = "{\"enabled\":true,\"entryCount\":0,\"trainingUseAllowed\":false}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            VoltforgeAiConfig config = new VoltforgeAiConfig();
            ReflectionTestUtils.setField(config, "modelUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/voltForge-ai");
            ReflectionTestUtils.setField(config, "timeoutSeconds", 5);
            ReflectionTestUtils.setField(config, "apiToken", "private-test-token");
            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, new JsonMapper());

            Map<String, Object> memory = service.inspectMemory(
                    "jwt-user-memory", "project-memory", "session-memory", "revision-1");

            assertThat(memory)
                    .containsEntry("enabled", true)
                    .containsEntry("trainingUseAllowed", false);
            assertThat(receivedUser.get()).isEqualTo("jwt-user-memory");
            assertThat(receivedProject.get()).isEqualTo("project-memory");
            assertThat(receivedSession.get()).isEqualTo("session-memory");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void forwardsHardwareCoverageAsAReadOnlyTypedMap() throws Exception {
        AtomicReference<String> receivedToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/hardware-coverage", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Voltforge-AI-Token"));
            byte[] response = "{\"reportId\":\"vfai-fu-001-ui-hardware-coverage\",\"entryCount\":49}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            VoltforgeAiConfig config = testConfig(server);
            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, new JsonMapper());

            Map<String, Object> coverage = service.getHardwareCoverage();

            assertThat(coverage)
                    .containsEntry("reportId", "vfai-fu-001-ui-hardware-coverage")
                    .containsEntry("entryCount", 49);
            assertThat(receivedToken.get()).isEqualTo("private-test-token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void forwardsComponentCoverageAsAReadOnlyTypedMap() throws Exception {
        AtomicReference<String> receivedToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/component-coverage", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Voltforge-AI-Token"));
            byte[] response = "{\"reportId\":\"vfai-fu-011-ui-component-coverage\",\"entryCount\":60}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            VoltforgeAiConfig config = testConfig(server);
            AiServiceImpl service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, new JsonMapper());

            Map<String, Object> coverage = service.getComponentCoverage();

            assertThat(coverage)
                    .containsEntry("reportId", "vfai-fu-011-ui-component-coverage")
                    .containsEntry("entryCount", 60);
            assertThat(receivedToken.get()).isEqualTo("private-test-token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mapsUpstreamFailuresToSafeActionableErrorCodes() throws Exception {
        for (var scenario : Map.of(401,"AI_SERVICE_AUTH_FAILED",503,"AI_SERVICE_UNAVAILABLE",429,"AI_BUSY",413,"AI_REQUEST_LIMIT_REACHED").entrySet()) {
            HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
                byte[] body="private upstream details".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(scenario.getKey(),body.length);
                exchange.getResponseBody().write(body); exchange.close();
            });
            server.start();
            try {
                var config=testConfig(server);
                var service=new AiServiceImpl(config.voltforgeAiWebClient(),config.voltforgeAiStreamingClient(),config,new JsonMapper());
                var result=service.chatStream(AiChatRequest.builder().message("Hello").authenticatedUserId("test-user").build()).collectList().block(Duration.ofSeconds(5));
                assertThat(result).hasSize(1);
                assertThat(result.getFirst().event()).isEqualTo("error");
                assertThat(result.getFirst().data()).contains(scenario.getValue()).doesNotContain("private upstream details");
            } finally { server.stop(0); }
        }
    }

    @Test
    void mapsResearchCapabilitiesUpstreamFailureToTypedServiceUnavailable() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/research/capabilities", exchange -> {
            byte[] body = "upstream secret trace".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var config = testConfig(server);
            var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, new JsonMapper());
            assertThatThrownBy(service::getResearchCapabilities)
                    .isInstanceOfSatisfying(AiGatewayException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE");
                        assertThat(ex.getMessage()).doesNotContain("upstream secret trace");
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void buildChatBodyExcludesPrivateFieldsWhenSharingOffAndForwardsProvenanceWhenSharingOn() {
        var config = new VoltforgeAiConfig();
        var mapper = new JsonMapper();
        var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, mapper);

        var off = AiChatRequest.builder()
                .message("General question")
                .authenticatedUserId("u-1")
                .sessionId("s-1")
                .includeProjectContext(false)
                .projectId("proj-secret")
                .projectRevision("99")
                .boardType("ESP32")
                .code("secret firmware")
                .context("secret context")
                .components(List.of(Map.of("id", "c1")))
                .wires(List.of(Map.of("id", "w1")))
                .netlist(Map.of("nets", List.of("n1")))
                .simulationState(Map.of("selectedOutput", Map.of("output", List.of("secret line"))))
                .files(List.of(Map.of("filename", "main.ino", "content", "secret")))
                .diagnostics(List.of(Map.of("message", "secret diag")))
                .approvedUserPreferences(Map.of("response_detail", "concise"))
                .build();

        Map<String, Object> offBody = ReflectionTestUtils.invokeMethod(service, "buildChatBody", off);
        assertThat(offBody)
                .containsEntry("includeProjectContext", false)
                .containsEntry("projectId", null)
                .containsEntry("projectRevision", null)
                .containsEntry("boardType", "unspecified")
                .containsEntry("code", "")
                .containsEntry("context", "")
                .containsEntry("components", List.of())
                .containsEntry("wires", List.of())
                .containsEntry("netlist", Map.of())
                .containsEntry("simulationState", Map.of())
                .containsEntry("files", List.of())
                .containsEntry("diagnostics", List.of());
        assertThat(offBody.get("approvedUserPreferences"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("response_detail", "concise");
        assertThat(offBody.get("contextProvenance"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("source", "none")
                .containsEntry("includeProjectContext", false);

        var on = AiChatRequest.builder()
                .message("Explain run")
                .authenticatedUserId("u-1")
                .sessionId("s-1")
                .includeProjectContext(true)
                .projectId("proj-1")
                .projectRevision("7")
                .boardType("ARDUINO_UNO")
                .code("void setup(){}")
                .netlist(Map.of("nets", List.of(Map.of("id", "N1"))))
                .files(List.of(Map.of("filename", "main.ino", "language", "cpp", "content", "void setup(){}")))
                .simulationState(Map.of("source", "live-editor", "selectedOutput", Map.of("runId", "run-1")))
                .diagnostics(List.of(Map.of("message", "compile warning")))
                .build();
        Map<String, Object> onBody = ReflectionTestUtils.invokeMethod(service, "buildChatBody", on);
        assertThat(onBody)
                .containsEntry("includeProjectContext", true)
                .containsEntry("projectId", "proj-1")
                .containsEntry("projectRevision", "7");
        assertThat((List<?>) onBody.get("files")).hasSize(1);
        assertThat((List<?>) onBody.get("diagnostics")).hasSize(1);
        assertThat(onBody.get("netlist"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsKey("nets");
        assertThat(onBody.get("contextProvenance"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("source", "live-editor")
                .containsEntry("projectId", "proj-1")
                .containsEntry("projectRevision", "7")
                .containsEntry("selectedOutputAttached", true);

        var savedWorkspace = AiChatRequest.builder()
                .message("Review saved project")
                .authenticatedUserId("u-1")
                .sessionId("s-1")
                .includeProjectContext(true)
                .projectId("proj-1")
                .projectRevision("7")
                .boardType("ARDUINO_NANO")
                .simulationState(Map.of("source", "saved-project", "status", "No live runtime in AI Workspace; saved project configuration only"))
                .build();
        Map<String, Object> savedBody = ReflectionTestUtils.invokeMethod(service, "buildChatBody", savedWorkspace);
        assertThat(savedBody.get("contextProvenance"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("source", "saved-project")
                .containsEntry("liveExecutionAttached", false)
                .containsEntry("selectedOutputAttached", false);

        var omittedGeneral = AiChatRequest.builder()
                .message("General question")
                .authenticatedUserId("u-1")
                .sessionId("s-1")
                .code("stray code")
                .build();
        Map<String, Object> omittedBody = ReflectionTestUtils.invokeMethod(service, "buildChatBody", omittedGeneral);
        assertThat(omittedBody)
                .containsEntry("includeProjectContext", false)
                .containsEntry("projectId", null)
                .containsEntry("boardType", "unspecified")
                .containsEntry("code", "");
    }

    @Test
    void chatStreamOmitsProjectHeaderWhenSharingDisabled() throws Exception {
        AtomicReference<String> receivedProject = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            receivedProject.set(exchange.getRequestHeaders().getFirst("X-Voltforge-Project-Id"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "event: delta\ndata: {\"type\":\"delta\",\"delta\":\"OK\"}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var config = testConfig(server);
            var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, new JsonMapper());
            var request = AiChatRequest.builder()
                    .message("General chat")
                    .authenticatedUserId("user-1")
                    .sessionId("sess-1")
                    .includeProjectContext(false)
                    .approvedUserPreferences(Map.of("units", "metric"))
                    .build();
            service.chatStream(request).collectList().block(Duration.ofSeconds(5));
            assertThat(receivedProject.get()).isNull();
            assertThat(receivedBody.get()).contains("\"includeProjectContext\":false");
            assertThat(receivedBody.get()).contains("\"source\":\"none\"");
            assertThat(receivedBody.get()).contains("\"units\":\"metric\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void observesCommentOnlyKeepaliveEventsAsKeepaliveWithoutOtherFallback() {
        var config = new VoltforgeAiConfig();
        var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(), config, new JsonMapper());
        var telemetry = (in.voltforge.api.ai.observability.AiTelemetry) ReflectionTestUtils.getField(service, "telemetry");
        var observation = telemetry.start("chat.stream");
        ReflectionTestUtils.invokeMethod(service, "observeGatewayEvent", observation,
                ServerSentEvent.<String>builder().comment("keepalive").build());
        telemetry.finish(observation, "success");
        var events = (Map<?, ?>) ((Map<?, ?>) telemetry.snapshot().get("streams")).get("events");
        assertThat(events.get("keepalive")).isEqualTo(1L);
        assertThat(events.containsKey("other")).isFalse();
    }

    @Test
    void mapsStreamIdleTimeoutAnd429RetryAfterWithoutLeakingLeasesOrTraces() throws Exception {
        AtomicReference<Integer> mode = new AtomicReference<>(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (mode.get() == 0) {
                exchange.getResponseHeaders().set("Retry-After", "7");
                byte[] body = "secret busy stacktrace".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            if (mode.get() == 1) {
                byte[] body = "secret gateway timeout trace".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(504, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write("event: start\ndata: {\"type\":\"start\"}\n\n".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
            } catch (Exception ignored) {
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var config = testConfig(server);
            ReflectionTestUtils.setField(config, "streamIdleTimeoutSeconds", 1);
            ReflectionTestUtils.setField(config, "streamingTimeoutSeconds", 5);
            var admission = new AiRequestAdmission(config);
            var telemetry = new in.voltforge.api.ai.observability.AiTelemetry();
            var mapper = new JsonMapper();
            var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, mapper, new AiGatewayPolicy(mapper, config), admission, telemetry);
            var request = AiChatRequest.builder()
                    .message("Check timeout").authenticatedUserId("user-timeout").sessionId("sess-timeout").attemptId("att-timeout").build();

            mode.set(0);
            var busyEvents = service.chatStream(request).collectList().block(Duration.ofSeconds(5));
            assertThat(busyEvents).hasSize(1);
            var busyJson = mapper.readTree(busyEvents.getFirst().data());
            assertThat(busyJson.path("code").asString()).isEqualTo("AI_BUSY");
            assertThat(busyJson.path("retryable").asBoolean()).isTrue();
            assertThat(busyJson.path("retryAfterSeconds").asInt()).isEqualTo(7);
            assertThat(busyJson.path("payload").path("retryAfterSeconds").asInt()).isEqualTo(7);
            assertThat(busyJson.path("payload").path("attemptId").asString()).isEqualTo("att-timeout");
            assertThat(busyEvents.getFirst().data()).doesNotContain("secret busy stacktrace");
            assertThat(admission.activeStreamsTotal()).isZero();
            assertThat(((Map<?, ?>) ((Map<?, ?>) telemetry.snapshot().get("capacity")).get("admissionRejections")).get("AI_BUSY")).isEqualTo(1L);
            assertThat(((Map<?, ?>) ((Map<?, ?>) telemetry.snapshot().get("alerts")).get("state")).get("admissionSaturation")).isEqualTo(true);

            mode.set(1);
            var upstream504 = service.chatStream(request).collectList().block(Duration.ofSeconds(5));
            assertThat(upstream504).hasSize(1);
            assertThat(mapper.readTree(upstream504.getFirst().data()).path("code").asString()).isEqualTo("AI_GENERATION_TIMEOUT");
            assertThat(upstream504.getFirst().data()).doesNotContain("secret gateway timeout trace");
            assertThat(admission.activeStreamsTotal()).isZero();

            mode.set(2);
            var idleTimedOut = service.chatStream(request).collectList().block(Duration.ofSeconds(5));
            assertThat(idleTimedOut).extracting(ServerSentEvent::event).containsExactly("start", "error");
            assertThat(mapper.readTree(idleTimedOut.get(1).data()).path("code").asString()).isEqualTo("AI_GENERATION_TIMEOUT");
            assertThat(admission.activeStreamsTotal()).isZero();
            assertThat(((Map<?, ?>) telemetry.snapshot().get("faultCodes")).get("AI_GENERATION_TIMEOUT")).isEqualTo(2L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mapsSyncFailuresInChatCoverageMemoryAndGerberAndEnforcesChatAdmission() throws Exception {
        AtomicReference<Integer> statusMode = new AtomicReference<>(503);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (String path : List.of(
                "/voltForge-ai/api/v1/model/chat",
                "/voltForge-ai/api/v1/model/hardware-coverage",
                "/voltForge-ai/api/v1/model/component-coverage",
                "/voltForge-ai/api/v1/model/memory",
                "/voltForge-ai/api/v1/model/circuit/export-gerber")) {
            server.createContext(path, exchange -> {
                exchange.getRequestBody().readAllBytes();
                int code = statusMode.get();
                if (code == 429) {
                    exchange.getResponseHeaders().set("Retry-After", "6");
                }
                byte[] body = "private sync traceback".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        }
        server.start();
        try {
            var config = testConfig(server);
            var admission = new AiRequestAdmission(config);
            var mapper = new JsonMapper();
            var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, mapper, new AiGatewayPolicy(mapper, config), admission);

            var chatReq = AiChatRequest.builder().message("Sync hello").authenticatedUserId("sync-user").sessionId("sync-sess").build();
            var gerberReq = new in.voltforge.api.ai.dto.PcbManufacturingRequest();

            statusMode.set(429);
            assertThatThrownBy(() -> service.chat(chatReq)).isInstanceOfSatisfying(AiGatewayException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                assertThat(ex.getErrorCode()).isEqualTo("AI_BUSY");
                assertThat(ex.getRetryAfterSeconds()).isEqualTo(6);
                assertThat(ex.getMessage()).doesNotContain("private sync traceback");
            });
            assertThat(admission.activeStreamsTotal()).isZero();

            statusMode.set(503);
            assertThatThrownBy(service::getHardwareCoverage).isInstanceOfSatisfying(AiGatewayException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE");
            });
            assertThatThrownBy(service::getComponentCoverage).isInstanceOfSatisfying(AiGatewayException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE");
            });
            assertThatThrownBy(() -> service.inspectMemory("sync-user", "proj-1", "sync-sess", "1"))
                    .isInstanceOfSatisfying(AiGatewayException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE"));
            assertThatThrownBy(() -> service.exportPcbGerber(gerberReq))
                    .isInstanceOfSatisfying(AiGatewayException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE"));

            statusMode.set(504);
            assertThatThrownBy(() -> service.chat(chatReq)).isInstanceOfSatisfying(AiGatewayException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                assertThat(ex.getErrorCode()).isEqualTo("AI_GENERATION_TIMEOUT");
            });
            assertThat(admission.activeStreamsTotal()).isZero();

            // Verify sync chat respects active admission lease and rejects concurrent stream for same user.
            try (var activeLease = admission.acquireStreaming("sync-user", null)) {
                assertThatThrownBy(() -> service.chat(chatReq)).isInstanceOfSatisfying(AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_USER_STREAM_LIMIT"));
            }
            assertThat(admission.activeStreamsTotal()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void detectsWrappedReadTimeoutExceptionAndLeavesZeroLeakedLeasesAcrossRepeatedFailureCycles() throws Exception {
        var config = new VoltforgeAiConfig();
        var mapper = new JsonMapper();
        var admission = new AiRequestAdmission(config);
        var telemetry = new in.voltforge.api.ai.observability.AiTelemetry();
        var service = new AiServiceImpl(config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                config, mapper, new AiGatewayPolicy(mapper, config), admission, telemetry);

        var wrappedNettyTimeout = new org.springframework.web.reactive.function.client.WebClientRequestException(
                io.netty.handler.timeout.ReadTimeoutException.INSTANCE,
                org.springframework.http.HttpMethod.POST,
                java.net.URI.create("http://127.0.0.1:2002/voltForge-ai/api/v1/model/chat/stream"),
                new org.springframework.http.HttpHeaders());
        assertThat(AiServiceImpl.isTimeoutException(wrappedNettyTimeout)).isTrue();
        var timeoutEvent = ReflectionTestUtils.invokeMethod(service, "gatewayErrorEvent",
                AiChatRequest.builder().message("Timeout").authenticatedUserId("u").attemptId("att-read").build(),
                "req-read", wrappedNettyTimeout);
        assertThat(((ServerSentEvent<?>) timeoutEvent).data().toString()).contains("AI_GENERATION_TIMEOUT", "att-read");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<Integer> cycleStatus = new AtomicReference<>(429);
        server.createContext("/voltForge-ai/api/v1/model/chat/stream", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int code = cycleStatus.get();
            if (code == 200) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try {
                    exchange.getResponseBody().write("event: start\ndata: {\"type\":\"start\"}\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    Thread.sleep(600);
                } catch (Exception ignored) {
                } finally {
                    exchange.close();
                }
                return;
            }
            byte[] body = "upstream error".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var soakConfig = testConfig(server);
            ReflectionTestUtils.setField(soakConfig, "streamIdleTimeoutSeconds", 1);
            var soakAdmission = new AiRequestAdmission(soakConfig);
            var soakService = new AiServiceImpl(soakConfig.voltforgeAiWebClient(), soakConfig.voltforgeAiStreamingClient(),
                    soakConfig, mapper, new AiGatewayPolicy(mapper, soakConfig), soakAdmission);
            var req = AiChatRequest.builder()
                    .message("Soak").authenticatedUserId("soak-user").projectId("soak-proj").sessionId("soak-sess").build();

            for (int cycle = 0; cycle < 3; cycle++) {
                cycleStatus.set(429);
                soakService.chatStream(req).collectList().block(Duration.ofSeconds(5));
                cycleStatus.set(503);
                soakService.chatStream(req).collectList().block(Duration.ofSeconds(5));
                cycleStatus.set(200);
                soakService.chatStream(req).take(1).blockLast(Duration.ofSeconds(5));
                assertThat(soakAdmission.activeStreamsTotal()).isZero();
                assertThat(soakAdmission.activeStreamsForUser("soak-user")).isZero();
                assertThat(soakAdmission.activeStreamsForProject("soak-proj")).isZero();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void chatAndChatStreamRecordMeasuredUnavailableAndReleaseOnErrorWithoutDoubleTrackingConversation() throws Exception {
        AtomicReference<String> syncPayload = new AtomicReference<>("""
                {
                  "reply": "Measured sync reply",
                  "hasCode": false,
                  "usage": {
                    "schemaVersion": 1,
                    "operationType": "chat.sync",
                    "outcome": "completed",
                    "measurementStatus": "measured",
                    "tokensMeasured": true,
                    "modelCalls": 1,
                    "promptTokens": 25,
                    "completionTokens": 15,
                    "totalTokens": 40,
                    "durationMs": 12
                  }
                }
                """);
        AtomicInteger streamStatus = new AtomicInteger(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/voltForge-ai/api/v1/model/chat", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/stream")) {
                int code = streamStatus.get();
                if (code != 200) {
                    byte[] err = "{\"detail\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(code, err.length);
                    exchange.getResponseBody().write(err);
                    exchange.close();
                    return;
                }
                String sse = "event: start\ndata: {\"type\":\"start\"}\n\n"
                        + "event: complete\ndata: {\"type\":\"complete\",\"reply\":\"ok\",\"usage\":{\"measurementStatus\":\"measured\",\"tokensMeasured\":true,\"modelCalls\":1,\"promptTokens\":30,\"completionTokens\":10,\"totalTokens\":40,\"durationMs\":18}}\n\n";
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            byte[] body = syncPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var config = testConfig(server);
            var mapper = new JsonMapper();
            var telemetry = new AiTelemetry();
            var ledger = new AiUsageLedger(telemetry);
            var service = new AiServiceImpl(
                    config.voltforgeAiWebClient(), config.voltforgeAiStreamingClient(),
                    config, mapper, new AiGatewayPolicy(mapper, config),
                    new AiRequestAdmission(config), telemetry, ledger);

            // 1. Direct sync measured
            AiChatRequest syncReq = AiChatRequest.builder()
                    .message("Ohm law")
                    .authenticatedUserId("u-1")
                    .operationId("direct:sync-1")
                    .attemptId("att-sync-1")
                    .build();
            AiChatResponse syncResp = service.chat(syncReq);
            assertThat(syncResp.getUsage()).containsEntry("measurementStatus", "measured");
            assertThat(ledger.findOperation("direct:sync-1")).get().satisfies(r -> {
                assertThat(r.state()).isEqualTo(AiUsageLedger.UsageState.FINALIZED);
                assertThat(r.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.MEASURED);
                assertThat(r.totalTokens()).isEqualTo(40);
            });

            // 2. Direct sync unavailable (missing runtime usage)
            syncPayload.set("{\"reply\":\"Unmeasured\",\"hasCode\":false}");
            AiChatRequest unmeasuredReq = AiChatRequest.builder()
                    .message("Ohm law")
                    .authenticatedUserId("u-1")
                    .operationId("direct:sync-2")
                    .attemptId("att-sync-2")
                    .build();
            AiChatResponse unmeasuredResp = service.chat(unmeasuredReq);
            assertThat(unmeasuredResp.getUsage()).isNull();
            assertThat(ledger.findOperation("direct:sync-2")).get().satisfies(r -> {
                assertThat(r.state()).isEqualTo(AiUsageLedger.UsageState.FINALIZED);
                assertThat(r.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.UNAVAILABLE);
                assertThat(r.totalTokens()).isNull();
            });

            // 3. Direct stream measured
            AiChatRequest streamReq = AiChatRequest.builder()
                    .message("Stream")
                    .authenticatedUserId("u-1")
                    .operationId("direct:stream-1")
                    .attemptId("att-stream-1")
                    .build();
            service.chatStream(streamReq).collectList().block(Duration.ofSeconds(5));
            assertThat(ledger.findOperation("direct:stream-1")).get().satisfies(r -> {
                assertThat(r.state()).isEqualTo(AiUsageLedger.UsageState.FINALIZED);
                assertThat(r.totalTokens()).isEqualTo(40);
            });

            // 4. Direct stream upstream 503 releases reservation
            streamStatus.set(503);
            AiChatRequest failStreamReq = AiChatRequest.builder()
                    .message("Fail stream")
                    .authenticatedUserId("u-1")
                    .operationId("direct:stream-fail")
                    .attemptId("att-stream-fail")
                    .build();
            service.chatStream(failStreamReq).collectList().block(Duration.ofSeconds(5));
            assertThat(ledger.findOperation("direct:stream-fail")).get().satisfies(r ->
                    assertThat(r.state()).isEqualTo(AiUsageLedger.UsageState.RELEASED));

            // 5. Conversation-owned operationId is NOT double-reserved/settled by AiServiceImpl
            streamStatus.set(200);
            AiChatRequest convReq = AiChatRequest.builder()
                    .message("Conv owned")
                    .authenticatedUserId("u-1")
                    .operationId("conv:c1:req:r1")
                    .attemptId("att-conv-1")
                    .build();
            service.chatStream(convReq).collectList().block(Duration.ofSeconds(5));
            assertThat(ledger.findOperation("conv:c1:req:r1")).isEmpty();
            assertThat(ledger.activeReservationCount()).isZero();
        } finally {
            server.stop(0);
        }
    }

    private VoltforgeAiConfig testConfig(HttpServer server) {
        VoltforgeAiConfig config = new VoltforgeAiConfig();
        ReflectionTestUtils.setField(
                config,
                "modelUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/voltForge-ai"
        );
        ReflectionTestUtils.setField(config, "timeoutSeconds", 5);
        ReflectionTestUtils.setField(config, "streamingTimeoutSeconds", 5);
        ReflectionTestUtils.setField(config, "apiToken", "private-test-token");
        return config;
    }
}
