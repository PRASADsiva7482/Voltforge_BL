package in.voltforge.api;

import in.voltforge.api.ai.conversation.*;
import in.voltforge.api.ai.service.AiService;
import in.voltforge.api.auth.service.IdentityAvailabilityService;
import in.voltforge.api.common.exception.*;
import in.voltforge.api.user.entity.User;
import in.voltforge.api.user.repository.UserRepository;
import in.voltforge.api.project.entity.Project;
import in.voltforge.api.project.repository.ProjectRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.profiles.active=test","app.ai.documents.hybrid-enabled=false","spring.datasource.url=jdbc:h2:mem:chat;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=","spring.datasource.driver-class-name=org.h2.Driver",
    "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect","spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.flyway.enabled=false","server.address=127.0.0.1","logging.level.root=WARN","logging.level.in.voltforge.api=WARN","logging.level.org.springframework=WARN"
})
class ConversationIntegrationTest {
    @Autowired ConversationStore store;
    @Autowired ConversationStream stream;
    @Autowired ConversationMessageRepository messages;
    @Autowired ConversationRepository conversations;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired in.voltforge.api.ai.memory.UserMemoryService memory;
    @Autowired in.voltforge.api.ai.observability.AiTelemetry telemetry;
    @Autowired in.voltforge.api.ai.gateway.AiUsageLedger usageLedger;
    @Autowired in.voltforge.api.ai.gateway.AiGatewayPolicy gatewayPolicy;
    @Autowired in.voltforge.api.project.service.ProjectService projectService;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    in.voltforge.api.ai.memory.UserMemoryRepository memoryRows;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    in.voltforge.api.ai.document.DocumentService documents;
    @MockitoBean AiService ai;
    @MockitoBean JwtDecoder jwtDecoder;
    @MockitoBean IdentityAvailabilityService identityAvailability;
    @LocalServerPort int port;
    String alice,bob;
    @BeforeEach void setup() {
        alice="chat-a-"+UUID.randomUUID(); bob="chat-b-"+UUID.randomUUID();
        for(String subject:List.of(alice,bob)) users.saveAndFlush(User.builder().keycloakId(subject).username(subject).email(subject+"@example.invalid").build());
    }
    private ConversationRequests.Send input(String text) { var input=new ConversationRequests.Send(); input.setMessage(text); input.setClientRequestId(UUID.randomUUID().toString()); return input; }
    private ServerSentEvent<String> event(String data) { return ServerSentEvent.<String>builder(data).build(); }
    private void providerSuccess() { when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"token\",\"delta\":\"Hello \"}"),event("{\"type\":\"complete\",\"reply\":\"Hello world\",\"thought\":\"never persist this\",\"confidence\":null,\"mode\":\"neural\"}"))); }
    @Test void databaseConstraintFailureRollsBackAndAlertsWithoutSavedSuccess() {
        var c = store.create(alice, null);
        var turn = store.begin(alice, c.id(), input("Database fault probe"));
        providerSuccess();
        jdbc.execute("ALTER TABLE ai_messages ADD CONSTRAINT telemetry_fault CHECK (id <> '" + turn.assistant().id() + "' OR status = 'pending')");
        try {
            var delivered = new java.util.ArrayList<ServerSentEvent<String>>();
            assertThatThrownBy(() -> stream.stream(turn).doOnNext(delivered::add).blockLast(Duration.ofSeconds(10)))
                .isInstanceOf(RuntimeException.class);
            assertThat(delivered).noneMatch(e -> "saved".equals(e.event()));
            assertThat(messages.findById(turn.assistant().id()).orElseThrow().getStatus()).isEqualTo("pending");
            assertThat(messages.findById(turn.assistant().id()).orElseThrow().getContent()).isEmpty();
            assertThat(((Map<?, ?>) ((Map<?, ?>) telemetry.snapshot().get("alerts")).get("state")).get("persistenceFailure")).isEqualTo(true);
            assertThat(stageOutcome("persistence.failure")).isGreaterThan(0);
        } finally { jdbc.execute("ALTER TABLE ai_messages DROP CONSTRAINT telemetry_fault"); }
        stream.stream(turn).blockLast(Duration.ofSeconds(10));
        assertThat(messages.findById(turn.assistant().id()).orElseThrow().getStatus()).isEqualTo("completed");
    }
    @Test void acceptedEventBindsCurrentAttemptAndReplayKeepsStoredAnswer() {
        providerSuccess();
        long retrievalBefore = stageOutcome("document_retrieval.success");
        long persistenceBefore = stageOutcome("persistence.success");
        var conversation = store.create(alice, null);
        var request = input("Attempt contract");
        var turn = store.begin(alice, conversation.id(), request);
        var events = stream.stream(turn).collectList().block();
        var mapper = new tools.jackson.databind.json.JsonMapper();
        assertThat(mapper.readTree(events.getFirst().data()).path("attemptId").asString()).isEqualTo(turn.attemptId());
        assertThat(events.getLast().event()).isEqualTo("saved");
        var replay = stream.stream(store.begin(alice, conversation.id(), request)).collectList().block();
        assertThat(replay).extracting(ServerSentEvent::event).containsExactly("accepted", "saved");
        assertThat(replay.getLast().data()).contains("Hello world");
        assertThat(stageOutcome("document_retrieval.success")).isEqualTo(retrievalBefore + 1);
        assertThat(stageOutcome("persistence.success")).isEqualTo(persistenceBefore + 1);
        assertThat(telemetry.snapshot().toString()).doesNotContain(alice, conversation.id(), turn.attemptId(), "Attempt contract", "Hello world");
    }
    private long stageOutcome(String label) {
        var stages = (Map<?, ?>) telemetry.snapshot().get("stages");
        var outcomes = (Map<?, ?>) stages.get("outcomes");
        return outcomes.containsKey(label) ? (Long) outcomes.get(label) : 0L;
    }
    @Test void operationalDiagnosticsAreRestrictedToAdministrators() throws Exception {
        when(jwtDecoder.decode("diagnostic-user")).thenReturn(Jwt.withTokenValue("diagnostic-user")
            .header("alg","RS256").subject(alice).build());
        when(jwtDecoder.decode("diagnostic-admin")).thenReturn(Jwt.withTokenValue("diagnostic-admin")
            .header("alg","RS256").subject(bob).claim("realm_access",Map.of("roles",List.of("admin"))).build());
        String base="http://127.0.0.1:"+port+"/voltForge-app/actuator";
        try(var client=HttpClient.newHttpClient()) {
            for(String token:List.of("", "diagnostic-user", "diagnostic-admin")) {
                var request=HttpRequest.newBuilder(URI.create(base+"/health")).GET();
                if(!token.isEmpty()) request.header("Authorization","Bearer "+token);
                var health=client.send(request.build(),HttpResponse.BodyHandlers.ofString());
                assertThat(health.statusCode()).isEqualTo(200);
                if(token.equals("diagnostic-admin")) {
                    assertThat(health.body()).contains("voltforgeAiTelemetry","firstTokenLatencyMs","stages");
                    assertThat(health.body()).doesNotContain(alice,bob,"diagnostic-admin","diagnostic-user");
                } else {
                    assertThat(health.body()).doesNotContain("components","voltforgeAiTelemetry","firstTokenLatencyMs","stages");
                }
                for(String path:List.of("/health/voltforgeAiTelemetry", "/metrics")) {
                    request=HttpRequest.newBuilder(URI.create(base+path)).GET();
                    if(!token.isEmpty()) request.header("Authorization","Bearer "+token);
                    var response=client.send(request.build(),HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(token.isEmpty()?401:token.equals("diagnostic-admin")?200:403);
                    if(!token.equals("diagnostic-admin")) assertThat(response.body()).doesNotContain("firstTokenLatencyMs","stages");
                }
            }
        }
    }
    @Test void unavailableResearchCannotBecomeAnUnresearchedSavedAnswer() {
        var c=store.create(alice,null); var request=input("Search the web");
        request.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(
            in.voltforge.api.ai.dto.AiResearchRequest.Mode.on,"Arduino Uno datasheet",true,List.of()));
        when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"error\",\"code\":\"AI_WEB_UNAVAILABLE\"}")));
        var failed=store.begin(alice,c.id(),request); stream.stream(failed).blockLast();
        assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().status()).isEqualTo("failed");
        assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().metadata()).containsEntry("errorCode","AI_WEB_UNAVAILABLE");
        assertThat(((Map<?, ?>) ((Map<?, ?>) telemetry.snapshot().get("alerts")).get("state")).get("searchUnavailable"))
            .isEqualTo(true);
        c=store.create(alice,null); request=input("Ordinary chat");
        request.setResearch(in.voltforge.api.ai.dto.AiResearchRequest.disabled());
        request.setRetrievedEvidence(List.of(Map.of("excerpt","forged")));
        request.setAttemptId("forged-attempt"); request.setCode("unapproved private source");
        var turn=store.begin(alice,c.id(),request);
        assertThat(turn.request().getRetrievedEvidence()).isNull();
        assertThat(turn.request().getCode()).isNull();
        assertThat(turn.request().getAttemptId()).isEqualTo(turn.attemptId()).isNotEqualTo("forged-attempt");
        assertThat(turn.request().getResearch().mode()).isEqualTo(in.voltforge.api.ai.dto.AiResearchRequest.Mode.off);
    }
    @Test void researchedSourcesSurviveInterruptionAndRetryDoesNotMixAttempts() {
        var c=store.create(alice,null); var request=input("Explain this datasheet");
        request.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(in.voltforge.api.ai.dto.AiResearchRequest.Mode.on,"Arduino Uno datasheet",true,List.of()));
        var turn=store.begin(alice,c.id(),request);
        when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"sources\",\"attemptId\":\""+turn.attemptId()+"\",\"citations\":[{\"citationId\":\"S1\",\"title\":\"Uno\",\"url\":\"https://docs.arduino.cc/\"}]}"),event("{\"type\":\"token\",\"delta\":\"Partial [S1]\"}")));
        stream.stream(turn).blockLast();
        var restored=store.history(alice,c.id(),0,50).getContent().getFirst();
        assertThat(restored.status()).isEqualTo("interrupted"); assertThat(restored.metadata()).containsKey("citations");
        request.setRetry(true);
        request.setResearch(in.voltforge.api.ai.dto.AiResearchRequest.disabled());
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(ConflictException.class);
        request.setResearch(turn.request().getResearch()==null?null:new in.voltforge.api.ai.dto.AiResearchRequest(in.voltforge.api.ai.dto.AiResearchRequest.Mode.on,"Arduino Uno datasheet",true,List.of()));
        var retry=store.begin(alice,c.id(),request);
        assertThat(retry.user().id()).isEqualTo(turn.user().id());
        assertThat(retry.assistant().metadata()).isNull();
        when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"sources\",\"attemptId\":\""+turn.attemptId()+"\",\"citations\":[{\"citationId\":\"S9\",\"title\":\"stale\"}]}"),event("{\"type\":\"complete\",\"reply\":\"New response\",\"citations\":[]}")));
        stream.stream(retry).blockLast();
        restored=store.history(alice,c.id(),0,50).getContent().getFirst();
        assertThat(restored.content()).isEqualTo("New response");
        assertThat(restored.metadata().get("citations")).isEqualTo(List.of());
        assertThat(store.history(alice,c.id(),0,50).getTotalElements()).isEqualTo(2);
    }
    @Test void researchHttpContractRequiresAuthenticationAndRejectsInvalidModes() throws Exception {
        when(jwtDecoder.decode("research-token")).thenReturn(Jwt.withTokenValue("research-token").header("alg","RS256").subject(alice).build());
        when(ai.getResearchCapabilities()).thenReturn(Map.of("web",Map.of("available",false,"state","unavailable")));
        String base="http://127.0.0.1:"+port+"/voltForge-app/api/v1/ai";
        var c=store.create(alice,null);
        try(var client=HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base+"/research/capabilities")).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            var capabilities=client.send(HttpRequest.newBuilder(URI.create(base+"/research/capabilities")).header("Authorization","Bearer research-token").GET().build(),HttpResponse.BodyHandlers.ofString());
            assertThat(capabilities.statusCode()).isEqualTo(200);
            assertThat(capabilities.body()).contains("\"available\":false");
            for(String endpoint:List.of("/chat","/chat/stream","/conversations/"+c.id()+"/messages/stream")) {
                var invalid=client.send(HttpRequest.newBuilder(URI.create(base+endpoint)).header("Authorization","Bearer research-token").header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"Hello\",\"clientRequestId\":\""+UUID.randomUUID()+"\",\"research\":{\"mode\":\"invalid\"}}")).build(),HttpResponse.BodyHandlers.ofString());
                assertThat(invalid.statusCode()).isEqualTo(400);
            }
            assertThat(store.history(alice,c.id(),0,50)).isEmpty();
            verify(ai,never()).chat(any()); verify(ai,never()).chatStream(any());
        }
    }
    @Test void explicitMemoryCommandCommitsOnceAndReachesIndependentGeneralChat() {
        var c=store.create(alice,null); var request=input("Remember I prefer concise answers");
        var turn=store.begin(alice,c.id(),request);
        assertThat(turn.replay()).isTrue();
        var events=stream.stream(turn).collectList().block();
        assertThat(events).hasSize(2);
        assertThat(turn.assistant().content()).startsWith("Saved your response detail");
        assertThat(turn.assistant().status()).isEqualTo("completed");
        assertThat(memory.list(alice)).containsEntry("response_detail","concise");
        assertThat(memory.list(bob)).isEmpty();
        assertThat(store.begin(alice,c.id(),request).assistant().id()).isEqualTo(turn.assistant().id());
        var other=store.create(alice,null);
        var next=store.begin(alice,other.id(),input("Explain a resistor"));
        assertThat(next.request().getApprovedUserPreferences()).containsEntry("response_detail","concise");
        assertThat(next.request().getProjectId()).isNull();
        assertThat(next.request().getCode()).isNull();
        memory.put(alice,"response_detail","detailed");
        assertThat(memory.list(alice)).containsEntry("response_detail","detailed");
        memory.delete(bob,"response_detail");
        assertThat(memory.list(alice)).hasSize(1);
        memory.delete(alice,"response_detail");
        assertThat(memory.list(alice)).isEmpty();
        verifyNoInteractions(ai);
    }
    @Test void ambiguousAndSensitiveMemoryRequestsClarifyWithoutStorageOrProviderRefusal() {
        var c=store.create(alice,null);
        for(String text:List.of("save it to memory", "remember my password is secret", "remember I prefer concise answers and my API key is secret", "Remember my name is Alice")) {
            var turn=store.begin(alice,c.id(),input(text));
            assertThat(turn.assistant().content()).contains("What preference", "Chat history is saved separately");
            assertThat(turn.assistant().content()).doesNotContain("can't assist", "Saved your");
        }
        assertThat(memory.list(alice)).isEmpty();
        assertThatThrownBy(()->memory.put(alice,"password","secret")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(()->memory.put(alice,"units","secret")).isInstanceOf(BadRequestException.class);
        verifyNoInteractions(ai);
    }
    @Test void failedMemoryWriteRollsBackConfirmationAndRetryCanSucceed() {
        var c=store.create(alice,null); var request=input("Remember I prefer metric units");
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("storage unavailable")).when(memoryRows).saveAndFlush(any());
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(store.history(alice,c.id(),0,50)).isEmpty();
        assertThat(memory.list(alice)).isEmpty();
        reset(memoryRows);
        var retry=store.begin(alice,c.id(),request);
        assertThat(retry.assistant().content()).startsWith("Saved your units");
        assertThat(store.history(alice,c.id(),0,50)).hasSize(2);
    }
    @Test void generalChatCannotShareProjectAndNeverInheritsAReference() {
        var c=store.create(alice,null); var request=input("Explain this circuit");
        request.setIncludeProjectContext(true); request.setProjectId("some-project");
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(BadRequestException.class);
        assertThat(store.history(alice,c.id(),0,50)).isEmpty();
        request.setIncludeProjectContext(false); request.setApprovedUserPreferences(Map.of("units","imperial"));
        var turn=store.begin(alice,c.id(),request);
        assertThat(turn.request().getProjectId()).isNull();
        assertThat(turn.request().getApprovedUserPreferences()).isEmpty();
    }
    @Test void genericFirstMessageHasUsefulNeutralTitleAndManualRenameSurvives() {
        var c=store.create(alice,null); var turn=store.begin(alice,c.id(),input("test"));
        store.checkpoint(turn,"Hello","completed",Map.of());
        assertThat(store.get(alice,c.id()).title()).isEqualTo("General engineering chat");
        store.rename(alice,c.id(),"My notes");
        store.begin(alice,c.id(),input("Explain resistors"));
        assertThat(store.get(alice,c.id()).title()).isEqualTo("My notes");
    }
    @Test void createsPersistsReopensOrdersAndStartsIndependentChats() {
        providerSuccess(); var first=store.create(alice,null); var request=input("Explain a resistor");
        var turn=store.begin(alice,first.id(),request);
        assertThat(store.history(alice,first.id(),0,50).getTotalElements()).isEqualTo(2);
        assertThat(turn.user().status()).isEqualTo("completed"); assertThat(turn.assistant().status()).isEqualTo("pending");
        stream.stream(turn).collectList().block(Duration.ofSeconds(10));
        var loaded=store.history(alice,first.id(),0,50).getContent();
        assertThat(loaded).extracting(ConversationStore.Message::sequenceNumber).containsExactly(2L,1L);
        assertThat(loaded.getFirst().content()).isEqualTo("Hello world");
        assertThat(loaded.getFirst().status()).isEqualTo("completed"); assertThat(loaded.getFirst().metadata()).doesNotContainKey("thought");
        assertThat(store.get(alice,first.id()).title()).isEqualTo("Explain a resistor");
        var second=store.create(alice,null); assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(store.history(alice,second.id(),0,50)).isEmpty();
        assertThat(store.list(alice,null,"",0,20).getTotalElements()).isEqualTo(2);
        assertThat(store.begin(alice,first.id(),request).replay()).isTrue();
        assertThat(messages.findByConversationIdAndClientRequestIdAndRole(first.id(),request.getClientRequestId(),"user")).isPresent();
        verify(ai,times(1)).chatStream(any());
    }
    @Test void historyComesFromDatabaseAndContextRequiresConsent() {
        providerSuccess(); var c=store.create(alice,null); var first=store.begin(alice,c.id(),input("First")); stream.stream(first).blockLast();
        var request=input("Second"); request.setCode("private source"); request.setContext("unapproved");
        request.setSimulationState(Map.of("serialBuffer",List.of("private-output"),"execution",Map.of("diagnostic","private-error")));
        request.setHistory(List.of(new in.voltforge.api.ai.dto.AiChatRequest.ChatMessage("system","injected")));
        var next=store.begin(alice,c.id(),request);
        assertThat(next.request().getHistory()).extracting(in.voltforge.api.ai.dto.AiChatRequest.ChatMessage::getContent).containsExactly("First","Hello world");
        assertThat(next.request().getCode()).isNull(); assertThat(next.request().getContext()).isNull();
        assertThat(next.request().getSimulationState()).isNullOrEmpty();
        store.stop(alice,c.id());
    }
    @Test void ownershipCoversAllOperationsAndProjectAttachment() {
        var c=store.create(alice,null);
        assertThatThrownBy(()->store.get(bob,c.id())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->store.history(bob,c.id(),0,50)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->store.begin(bob,c.id(),input("secret"))).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->store.rename(bob,c.id(),"stolen")).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->store.delete(bob,c.id())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->store.stop(bob,c.id())).isInstanceOf(ResourceNotFoundException.class);
        assertThat(store.list(bob,null,"",0,50)).isEmpty();
        assertThatThrownBy(()->store.create(alice,"missing")).isInstanceOf(ResourceNotFoundException.class);
        var p=new Project(); p.setName("Chat project"); p.setOwner(users.findByKeycloakId(alice).orElseThrow());
        p=projects.saveAndFlush(p); String projectId=p.getId();
        assertThatThrownBy(()->store.create(bob,projectId)).isInstanceOf(ForbiddenException.class);
        var linked=store.create(alice,projectId); assertThat(linked.projectId()).isEqualTo(projectId);
        var request=input("Analyze"); request.setIncludeProjectContext(true); request.setProjectId(projectId); request.setCode("void setup(){}");
        request.setSimulationState(Map.of("selectedOutput",Map.of("runId","synthetic-run","output",List.of("sensor=42"))));
        var turn=store.begin(alice,linked.id(),request); assertThat(turn.request().getCode()).isEqualTo("void setup(){}");
        assertThat(turn.request().getProjectId()).isEqualTo(projectId);
        assertThat(turn.request().getSimulationState()).containsKey("selectedOutput");
        store.stop(alice,linked.id());
    }
    @Test void renameSearchPaginationAndDeletion() {
        var c=store.create(alice,null); store.rename(alice,c.id(),"  100% resistor_test  "); store.create(alice,null);
        assertThat(store.list(alice,null,"%",0,1).getContent()).extracting(ConversationStore.Summary::id).containsExactly(c.id());
        assertThat(store.list(alice,null,"RESISTOR_",0,50).getTotalElements()).isEqualTo(1);
        assertThat(store.list(alice,null,"",1,1).getContent()).hasSize(1);
        var turn=store.begin(alice,c.id(),input("Test")); store.checkpoint(turn,"Done","completed",Map.of());
        assertThat(store.history(alice,c.id(),0,1).getContent()).hasSize(1);
        store.delete(alice,c.id()); assertThat(conversations.existsById(c.id())).isFalse();
        assertThat(messages.findById(turn.user().id())).isEmpty();
        assertThatThrownBy(()->store.rename(alice,"missing","x")).isInstanceOf(ResourceNotFoundException.class);
    }
    @Test void failedAndInterruptedResponsesRetryWithoutDuplicateUserMessages() {
        when(ai.chatStream(any())).thenReturn(Flux.concat(Flux.just(event("{\"type\":\"token\",\"delta\":\"partial\"}")),Flux.error(new RuntimeException("provider unavailable"))));
        var c=store.create(alice,null); var request=input("Retry me");
        var turn=store.begin(alice,c.id(),request); stream.stream(turn).blockLast();
        var saved=store.history(alice,c.id(),0,50).getContent().getFirst();
        assertThat(saved.status()).isEqualTo("failed"); assertThat(saved.content()).isEqualTo("partial");
        request.setRetry(true); providerSuccess(); var retry=store.begin(alice,c.id(),request); stream.stream(retry).blockLast();
        assertThat(retry.user().id()).isEqualTo(turn.user().id()); assertThat(retry.assistant().id()).isEqualTo(turn.assistant().id());
        assertThat(store.history(alice,c.id(),0,50).getTotalElements()).isEqualTo(2);
        var next=store.begin(alice,c.id(),input("Interrupted"));
        when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"token\",\"delta\":\"partial\"}")));
        stream.stream(next).blockLast(); assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().status()).isEqualTo("interrupted");
    }
    @Test void modelUnavailableReasonSurvivesSaveReopenAndSuccessfulRetry() {
        when(ai.chatStream(any())).thenReturn(Flux.just(event("{\"type\":\"error\",\"code\":\"AI_MODEL_UNAVAILABLE\",\"message\":\"model unavailable\"}")));
        var c=store.create(alice,null); var request=input("Explain a resistor");
        var turn=store.begin(alice,c.id(),request);
        var events=stream.stream(turn).collectList().block();
        assertThat(events.getLast().event()).isEqualTo("saved");
        assertThat(events.getLast().data()).contains("AI_MODEL_UNAVAILABLE");
        var failed=store.history(alice,c.id(),0,50).getContent().getFirst();
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.content()).isEmpty();
        assertThat(failed.metadata()).containsEntry("errorCode","AI_MODEL_UNAVAILABLE");
        request.setRetry(true); providerSuccess();
        var retry=store.begin(alice,c.id(),request); stream.stream(retry).blockLast();
        var restored=store.history(alice,c.id(),0,50).getContent();
        assertThat(restored).hasSize(2);
        assertThat(restored.getFirst().id()).isEqualTo(turn.assistant().id());
        assertThat(restored.getFirst().status()).isEqualTo("completed");
        assertThat(restored.getFirst().metadata()).doesNotContainKey("errorCode");
    }
    @Test void outputLimitPreservesPartialAnswerAndReasonAfterReopen() {
        when(ai.chatStream(any())).thenReturn(Flux.just(
            event("{\"type\":\"token\",\"delta\":\"Partial calculation\"}"),
            event("{\"type\":\"error\",\"code\":\"AI_RESPONSE_LIMIT\"}")));
        var conversation=store.create(alice,null);
        var request=input("Explain the calculation");
        var turn=store.begin(alice,conversation.id(),request);
        stream.stream(turn).blockLast();
        var saved=store.history(alice,conversation.id(),0,50).getContent().getFirst();
        assertThat(saved.status()).isEqualTo("failed");
        assertThat(saved.content()).isEqualTo("Partial calculation");
        assertThat(saved.metadata()).containsEntry("errorCode","AI_RESPONSE_LIMIT");
        request.setRetry(true); providerSuccess();
        stream.stream(store.begin(alice,conversation.id(),request)).blockLast();
        var reopened=store.history(alice,conversation.id(),0,50);
        assertThat(reopened.getTotalElements()).isEqualTo(2);
        assertThat(reopened.getContent().getFirst().status()).isEqualTo("completed");
        assertThat(reopened.getContent().getFirst().metadata()).doesNotContainKey("errorCode");
    }
    @Test void stopAndAttemptLeaseProtectAgainstLateWrites() {
        var c=store.create(alice,null); var request=input("Stop"); var turn=store.begin(alice,c.id(),request);
        store.checkpoint(turn,"partial","pending",Map.of()); store.stop(alice,c.id());
        request.setRetry(true); var retry=store.begin(alice,c.id(),request);
        store.checkpoint(turn,"late","completed",Map.of());
        assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().content()).isEmpty();
        store.checkpoint(retry,"new","completed",Map.of());
        assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().content()).isEqualTo("new");
    }
    @Test void duplicateConcurrentSendsAndInvalidContentAreRejected() {
        var c=store.create(alice,null);
        for(String text:List.of("", "   ","x".repeat(6001))) assertThatThrownBy(()->store.begin(alice,c.id(),input(text))).isInstanceOf(BadRequestException.class);
        var request=input("One"); store.begin(alice,c.id(),request);
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(()->store.begin(alice,c.id(),input("Two"))).isInstanceOf(ConflictException.class);
        request.setMessage("Different"); assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(ConflictException.class);
        store.stop(alice,c.id());
        assertThat(store.history(alice,c.id(),0,50).getTotalElements()).isEqualTo(2);
    }
    @Test void cancelledSubscriptionKeepsTheAcceptedUserMessage() throws Exception {
        when(ai.chatStream(any())).thenReturn(Flux.never());
        var c=store.create(alice,null); var turn=store.begin(alice,c.id(),input("Cancel this request"));
        stream.stream(turn).take(1).blockLast(Duration.ofSeconds(5));
        long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
        while(messages.findById(turn.assistant().id()).orElseThrow().getStatus().equals("pending") && System.nanoTime()<deadline) Thread.sleep(20);
        assertThat(store.history(alice,c.id(),0,50).getContent()).hasSize(2);
        assertThat(messages.findById(turn.assistant().id()).orElseThrow().getStatus()).isEqualTo("interrupted");
    }
    @Test void sharedContextUsesSavedDocumentRevisionAndRejectsOldRevisionWithoutWriting() {
        var project=new Project(); project.setName("Stable revision"); project.setOwner(users.findByKeycloakId(alice).orElseThrow());
        project=projects.saveAndFlush(project);
        var conversation=store.create(alice,project.getId());
        var request=input("Review saved firmware"); request.setIncludeProjectContext(true);
        request.setProjectRevision(Long.toString(project.getDocumentRevision()));
        var turn=store.begin(alice,conversation.id(),request);
        assertThat(turn.request().getProjectRevision()).isEqualTo(request.getProjectRevision());
        store.checkpoint(turn,"Reviewed","completed",Map.of());
        project.setDescription("A real edit advances the revision"); projects.saveAndFlush(project);
        var stale=input("Review again"); stale.setIncludeProjectContext(true); stale.setProjectRevision(request.getProjectRevision());
        assertThatThrownBy(()->store.begin(alice,conversation.id(),stale))
                .isInstanceOfSatisfying(ConflictException.class,error->assertThat(error.getErrorCode()).isEqualTo("AI_PROJECT_REVISION_STALE"));
        assertThat(store.history(alice,conversation.id(),0,50)).hasSize(2);
    }
    @Test void staleProjectContextAndMalformedRequestIdsDoNotPersistMessages() {
        var p=new Project(); p.setName("Revision test"); p.setOwner(users.findByKeycloakId(alice).orElseThrow()); p=projects.saveAndFlush(p);
        var c=store.create(alice,p.getId()); var request=input("Review"); request.setIncludeProjectContext(true); request.setProjectRevision("stale");
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(ConflictException.class);
        request.setIncludeProjectContext(false); request.setClientRequestId("invalid");
        assertThatThrownBy(()->store.begin(alice,c.id(),request)).isInstanceOf(BadRequestException.class);
        assertThat(store.history(alice,c.id(),0,50)).isEmpty();
    }
    @Test void longResponsesStayDurableWhileProviderHistoryRemainsBounded() {
        var c=store.create(alice,null);
        for(int i=0;i<6;i++) {
            var turn=store.begin(alice,c.id(),input("Explain "+i));
            store.checkpoint(turn,"x".repeat(80000),"completed",Map.of());
        }
        var next=store.begin(alice,c.id(),input("Continue"));
        assertThat(next.request().getHistory().stream().mapToInt(m->m.getContent().length()).sum()).isLessThanOrEqualTo(60000);
        assertThat(store.history(alice,c.id(),0,50).getContent().get(2).content()).hasSize(80000);
        store.stop(alice,c.id());
    }
    @Test void actualHttpApiRequiresAuthenticationAndPersistsStreamingResult() throws Exception {
        providerSuccess(); when(jwtDecoder.decode("chat-token")).thenReturn(Jwt.withTokenValue("chat-token").header("alg","RS256").subject(alice).build());
        var c=store.create(alice,null);
        String base="http://127.0.0.1:"+port+"/voltForge-app/api/v1/ai/conversations";
        try(var client=HttpClient.newHttpClient()) {
            var unauthorized=client.send(HttpRequest.newBuilder(URI.create(base)).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertThat(unauthorized.statusCode()).isEqualTo(401);
            var sent=client.send(HttpRequest.newBuilder(URI.create(base+"/"+c.id()+"/messages/stream"))
                .header("Authorization","Bearer chat-token").header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"HTTP test\",\"clientRequestId\":\""+UUID.randomUUID()+"\"}")).build(),HttpResponse.BodyHandlers.ofString());
            assertThat(sent.statusCode()).isEqualTo(200); assertThat(sent.body()).contains("event:accepted","event:saved","Hello world");
            assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().status()).isEqualTo("completed");
        }
    }

    @Test void httpDeliversEachTokenBeforeProviderIsAllowedToComplete() throws Exception {
        long preparationBefore = stageOutcome("turn_preparation.success");
        var next=reactor.core.publisher.Sinks.<ServerSentEvent<String>>one();
        var complete=reactor.core.publisher.Sinks.<ServerSentEvent<String>>one();
        when(ai.chatStream(any())).thenReturn(Flux.concat(
            Flux.just(ServerSentEvent.<String>builder("{\"type\":\"token\",\"delta\":\"First\"}").event("token").build()),
            next.asMono(),complete.asMono()));
        when(jwtDecoder.decode("stream-token")).thenReturn(Jwt.withTokenValue("stream-token").header("alg","RS256").subject(alice).build());
        var c=store.create(alice,null);
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/voltForge-app/api/v1/ai/conversations/"+c.id()+"/messages/stream"))
            .header("Authorization","Bearer stream-token").header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"Streaming probe\",\"clientRequestId\":\""+UUID.randomUUID()+"\"}")).build();
        try(var client=HttpClient.newHttpClient(); var readerPool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var response=client.sendAsync(request,HttpResponse.BodyHandlers.ofLines()).get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store, no-transform");
            assertThat(response.headers().firstValue("X-Accel-Buffering")).hasValue("no");
            try(var lines=response.body()) {
                var iterator=lines.iterator();
                java.util.concurrent.Callable<String> readData=()-> {
                    while(iterator.hasNext()) { var line=iterator.next(); if(line.startsWith("data:")) return line; }
                    throw new AssertionError("Stream ended before next event");
                };
                assertThat(readerPool.submit(readData).get(10,java.util.concurrent.TimeUnit.SECONDS)).contains("accepted");
                assertThat(stageOutcome("turn_preparation.success")).isEqualTo(preparationBefore + 1);
                assertThat(readerPool.submit(readData).get(10,java.util.concurrent.TimeUnit.SECONDS)).contains("First");
                assertThat(store.history(alice,c.id(),0,50).getContent().getFirst().status()).isEqualTo("pending");
                next.tryEmitValue(ServerSentEvent.<String>builder("{\"type\":\"token\",\"delta\":\" second\"}").event("token").build());
                assertThat(readerPool.submit(readData).get(10,java.util.concurrent.TimeUnit.SECONDS)).contains(" second");
                complete.tryEmitValue(ServerSentEvent.<String>builder("{\"type\":\"complete\",\"reply\":\"First second\"}").event("complete").build());
                assertThat(readerPool.submit(readData).get(10,java.util.concurrent.TimeUnit.SECONDS)).contains("complete");
                assertThat(readerPool.submit(readData).get(10,java.util.concurrent.TimeUnit.SECONDS)).contains("saved","completed","First second");
                assertThat(store.history(alice,c.id(),0,50).getTotalElements()).isEqualTo(2);
            }
        } finally { next.tryEmitEmpty(); complete.tryEmitEmpty(); store.stop(alice,c.id()); }
    }

    @Test void memoryHttpApiUsesJwtIdentityAndRejectsUnsupportedValues() throws Exception {
        when(jwtDecoder.decode("memory-alice")).thenReturn(Jwt.withTokenValue("memory-alice").header("alg","RS256").subject(alice).build());
        when(jwtDecoder.decode("memory-bob")).thenReturn(Jwt.withTokenValue("memory-bob").header("alg","RS256").subject(bob).build());
        String base="http://127.0.0.1:"+port+"/voltForge-app/api/v1/ai/user-memory";
        try(var client=HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base)).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            var put=client.send(HttpRequest.newBuilder(URI.create(base+"/units")).header("Authorization","Bearer memory-alice").header("Content-Type","application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"value\":\"metric\",\"user_id\":\""+bob+"\"}")).build(),HttpResponse.BodyHandlers.ofString());
            assertThat(put.statusCode()).isEqualTo(200);
            assertThat(memory.list(alice)).containsEntry("units","metric"); assertThat(memory.list(bob)).isEmpty();
            var bobRead=client.send(HttpRequest.newBuilder(URI.create(base)).header("Authorization","Bearer memory-bob").GET().build(),HttpResponse.BodyHandlers.ofString());
            assertThat(bobRead.statusCode()).isEqualTo(200); assertThat(bobRead.body()).doesNotContain("metric");
            var invalid=client.send(HttpRequest.newBuilder(URI.create(base+"/units")).header("Authorization","Bearer memory-alice").header("Content-Type","application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"value\":\"arbitrary-secret\"}")).build(),HttpResponse.BodyHandlers.ofString());
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(memory.list(alice)).containsEntry("units","metric");
            var deleted=client.send(HttpRequest.newBuilder(URI.create(base+"/units")).header("Authorization","Bearer memory-alice").DELETE().build(),HttpResponse.BodyHandlers.ofString());
            assertThat(deleted.statusCode()).isEqualTo(200); assertThat(memory.list(alice)).isEmpty();
        }
    }

    @Test void concurrentDuplicateSendsReserveOnceAndLostAckReplayDoesNotReinvokeModel() throws Exception {
        var c = store.create(alice, null);
        String clientRequestId = UUID.randomUUID().toString();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        doAnswer(inv -> {
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return List.of();
        }).when(documents).retrieve(eq(alice), isNull(), anyList(), eq("Concurrent idempotency probe"));

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Object> sendAttempt = () -> {
                var req = new ConversationRequests.Send();
                req.setMessage("Concurrent idempotency probe");
                req.setClientRequestId(clientRequestId);
                try {
                    return store.begin(alice, c.id(), req);
                } catch (ConflictException ex) {
                    return ex;
                }
            };
            var f1 = pool.submit(sendAttempt);
            var f2 = pool.submit(sendAttempt);
            var r1 = f1.get(10, java.util.concurrent.TimeUnit.SECONDS);
            var r2 = f2.get(10, java.util.concurrent.TimeUnit.SECONDS);
            var results = List.of(r1, r2);
            var winner = results.stream().filter(ConversationStore.Turn.class::isInstance)
                .map(ConversationStore.Turn.class::cast).findFirst().orElseThrow();
            var loser = results.stream().filter(ConflictException.class::isInstance)
                .map(ConflictException.class::cast).findFirst().orElseThrow();
            assertThat(loser.getErrorCode()).isEqualTo("CHAT_GENERATING");
            assertThat(store.history(alice, c.id(), 0, 50).getTotalElements()).isEqualTo(2);

            providerSuccess();
            stream.stream(winner).collectList().block(Duration.ofSeconds(10));

            var replayNoRetry = new ConversationRequests.Send();
            replayNoRetry.setMessage("Concurrent idempotency probe");
            replayNoRetry.setClientRequestId(clientRequestId);
            replayNoRetry.setRetry(false);
            var replay1 = store.begin(alice, c.id(), replayNoRetry);
            assertThat(replay1.replay()).isTrue();
            assertThat(replay1.user().id()).isEqualTo(winner.user().id());
            assertThat(replay1.assistant().id()).isEqualTo(winner.assistant().id());
            assertThat(replay1.assistant().content()).isEqualTo("Hello world");

            replayNoRetry.setRetry(true);
            var replay2 = store.begin(alice, c.id(), replayNoRetry);
            assertThat(replay2.replay()).isTrue();
            assertThat(replay2.assistant().id()).isEqualTo(winner.assistant().id());

            verify(ai, times(1)).chatStream(any());
            assertThat(store.history(alice, c.id(), 0, 50).getTotalElements()).isEqualTo(2);
        } finally {
            reset(documents);
        }

        // Defensive guard: orphaned user row without assistant must throw structured 409 ConflictException.
        var orphan = new ConversationMessage();
        String orphanRequestId = UUID.randomUUID().toString();
        orphan.setConversationId(c.id());
        orphan.setClientRequestId(orphanRequestId);
        orphan.setSequenceNumber(99);
        orphan.setRole("user");
        orphan.setStatus("completed");
        orphan.setContent("Orphan turn");
        messages.saveAndFlush(orphan);
        var orphanReq = new ConversationRequests.Send();
        orphanReq.setMessage("Orphan turn");
        orphanReq.setClientRequestId(orphanRequestId);
        assertThatThrownBy(() -> store.begin(alice, c.id(), orphanReq))
            .isInstanceOfSatisfying(ConflictException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("CHAT_TURN_INCOMPLETE"));
    }

    @Test void beginDoesNotHoldConversationLockDuringSlowRetrievalAndDetectsConcurrentRevisionEdit() throws Exception {
        var project = new Project();
        project.setName("Concurrent revision edit");
        project.setOwner(users.findByKeycloakId(alice).orElseThrow());
        project = projects.saveAndFlush(project);
        var c = store.create(alice, project.getId());

        var retrievalStarted = new java.util.concurrent.CountDownLatch(1);
        var allowRetrievalFinish = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            retrievalStarted.countDown();
            assertThat(allowRetrievalFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return List.of();
        }).when(documents).retrieve(eq(alice), eq(project.getId()), anyList(), eq("Slow retrieval probe"));

        var req = input("Slow retrieval probe");
        req.setIncludeProjectContext(true);
        req.setProjectId(project.getId());
        req.setProjectRevision(Long.toString(project.getDocumentRevision()));

        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var beginFuture = pool.submit(() -> store.begin(alice, c.id(), req));
            assertThat(retrievalStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            // While documents.retrieve is blocked, concurrent row-locking operations on the conversation do not block.
            assertThat(store.get(alice, c.id()).id()).isEqualTo(c.id());
            store.stop(alice, c.id());

            // Advance the project revision while retrieval is still running.
            project.setDescription("Edited mid-retrieval");
            projects.saveAndFlush(project);

            allowRetrievalFinish.countDown();
            assertThatThrownBy(() -> {
                try {
                    beginFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    throw ex.getCause();
                }
            }).isInstanceOfSatisfying(ConflictException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_PROJECT_REVISION_STALE"));
            assertThat(store.history(alice, c.id(), 0, 50)).isEmpty();
        } finally {
            allowRetrievalFinish.countDown();
            reset(documents);
        }
    }

    @Test void stalePendingRecoveryPreservesPartialContentAndCitationsAndSupportsRetry() {
        var c = store.create(alice, null);
        var req1 = input("Crash recovery turn 1");
        req1.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(
            in.voltforge.api.ai.dto.AiResearchRequest.Mode.on, "ATmega328P datasheet", true, List.of()));
        var turn1 = store.begin(alice, c.id(), req1);
        store.checkpoint(turn1, "Partial answer [S1]", "pending",
            Map.of("citations", List.of(Map.of("citationId", "S1", "title", "ATmega328P"))));

        var staleTime = java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(10));
        jdbc.update("UPDATE ai_messages SET updated_at = ? WHERE id = ?", staleTime, turn1.assistant().id());
        jdbc.update("UPDATE ai_conversations SET updated_at = ? WHERE id = ?", staleTime, c.id());
        var beforeRecover = conversations.findById(c.id()).orElseThrow().getUpdatedAt();

        var recoveredHistory = store.history(alice, c.id(), 0, 50).getContent();
        assertThat(recoveredHistory.getFirst().status()).isEqualTo("interrupted");
        assertThat(recoveredHistory.getFirst().content()).isEqualTo("Partial answer [S1]");
        assertThat(recoveredHistory.getFirst().metadata()).containsKey("citations");
        assertThat(recoveredHistory.getFirst().metadata()).containsEntry("errorCode", "AI_STREAM_INTERRUPTED");
        assertThat(store.get(alice, c.id()).updatedAt()).isAfter(beforeRecover);

        // Also verify begin(..., retry=true) recovers a stale pending turn directly without a prior history() call.
        var req2 = input("Crash recovery turn 2");
        var turn2 = store.begin(alice, c.id(), req2);
        store.checkpoint(turn2, "Second partial", "pending", Map.of());
        jdbc.update("UPDATE ai_messages SET updated_at = ? WHERE id = ?", staleTime, turn2.assistant().id());
        req2.setRetry(true);
        providerSuccess();
        var retried = store.begin(alice, c.id(), req2);
        assertThat(retried.replay()).isFalse();
        assertThat(retried.user().id()).isEqualTo(turn2.user().id());
        assertThat(retried.assistant().id()).isEqualTo(turn2.assistant().id());
        assertThat(retried.attemptId()).isNotEqualTo(turn2.attemptId());
        stream.stream(retried).collectList().block(Duration.ofSeconds(10));
        var messagesAfter = store.history(alice, c.id(), 0, 50);
        assertThat(messagesAfter.getTotalElements()).isEqualTo(4);
        assertThat(messagesAfter.getContent().getFirst().status()).isEqualTo("completed");
        assertThat(messagesAfter.getContent().getFirst().content()).isEqualTo("Hello world");
    }

    @Test void stopSetsInterruptedErrorCodePreservesCitationsBumpsActivityAndBlocksLateComplete() {
        var c = store.create(alice, null);
        var req = input("Stop metadata probe");
        var turn = store.begin(alice, c.id(), req);
        store.checkpoint(turn, "Partial stop output", "pending",
            Map.of("citations", List.of(Map.of("citationId", "S1", "title", "Uno")), "mode", "neural"));
        var olderTime = java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(2));
        jdbc.update("UPDATE ai_conversations SET updated_at = ? WHERE id = ?", olderTime, c.id());
        var beforeStop = conversations.findById(c.id()).orElseThrow().getUpdatedAt();

        store.stop(alice, c.id());

        var afterStopSummary = store.get(alice, c.id());
        assertThat(afterStopSummary.updatedAt()).isAfter(beforeStop);
        var stopped = store.history(alice, c.id(), 0, 50).getContent().getFirst();
        assertThat(stopped.status()).isEqualTo("interrupted");
        assertThat(stopped.content()).isEqualTo("Partial stop output");
        assertThat(stopped.metadata()).containsEntry("errorCode", "AI_STREAM_INTERRUPTED");
        assertThat(stopped.metadata()).containsEntry("mode", "neural");
        assertThat(stopped.metadata()).containsKey("citations");

        assertThatThrownBy(() -> store.checkpoint(turn, "Bad", "invalid_status", Map.of()))
            .isInstanceOf(BadRequestException.class);

        when(ai.chatStream(any())).thenReturn(Flux.just(
            event("{\"type\":\"complete\",\"reply\":\"Late completion\",\"attemptId\":\"" + turn.attemptId() + "\"}")));
        var lateEvents = stream.stream(turn).collectList().block(Duration.ofSeconds(10));
        assertThat(lateEvents).isNotNull();
        assertThat(lateEvents.getLast().event()).isEqualTo("saved");
        assertThat(lateEvents.getLast().data()).contains("\"status\":\"interrupted\"").contains("Partial stop output");
        assertThat(lateEvents.getLast().data()).doesNotContain("Late completion");

        var persisted = store.history(alice, c.id(), 0, 50).getContent().getFirst();
        assertThat(persisted.status()).isEqualTo("interrupted");
        assertThat(persisted.content()).isEqualTo("Partial stop output");
        assertThat(persisted.metadata()).containsEntry("errorCode", "AI_STREAM_INTERRUPTED");
    }

    @Test void staleAttemptIdsAndLateOrDuplicateEventsAreIgnoredInStream() {
        var c = store.create(alice, null);
        var turn = store.begin(alice, c.id(), input("Attempt fencing"));
        when(ai.chatStream(any())).thenReturn(Flux.just(
            event("{\"type\":\"sources\",\"attemptId\":\"old-attempt\",\"citations\":[{\"citationId\":\"S9\",\"title\":\"Stale\"}]}"),
            event("{\"type\":\"token\",\"attemptId\":\"old-attempt\",\"delta\":\"STALE \"}"),
            event("{\"type\":\"complete\",\"attemptId\":\"old-attempt\",\"reply\":\"Stale reply\"}"),
            event("{\"type\":\"done\",\"attemptId\":\"old-attempt\",\"reply\":\"Stale done\"}"),
            event("{\"type\":\"error\",\"attemptId\":\"old-attempt\",\"code\":\"AI_STREAM_FAILED\"}"),
            event("{\"type\":\"sources\",\"attemptId\":\"" + turn.attemptId() + "\",\"citations\":[{\"citationId\":\"S1\",\"title\":\"Fresh\"}]}"),
            event("{\"type\":\"token\",\"attemptId\":\"" + turn.attemptId() + "\",\"delta\":\"Fresh \"}"),
            event("{\"type\":\"complete\",\"attemptId\":\"" + turn.attemptId() + "\",\"reply\":\"Fresh reply\",\"citations\":[{\"citationId\":\"S1\",\"title\":\"Fresh\"}]}"),
            event("{\"type\":\"token\",\"delta\":\" LATE_TAIL\"}"),
            event("{\"type\":\"complete\",\"reply\":\"OVERWRITTEN\"}"),
            event("{\"type\":\"error\",\"code\":\"LATE_ERROR\"}")));

        var events = stream.stream(turn).collectList().block(Duration.ofSeconds(10));
        assertThat(events).isNotNull();
        assertThat(events.stream().filter(e -> "saved".equals(e.event())).count()).isEqualTo(1);
        assertThat(events.getLast().event()).isEqualTo("saved");
        var serialized = events.stream().map(ServerSentEvent::data).collect(java.util.stream.Collectors.joining("\n"));
        assertThat(serialized).doesNotContain("Stale reply", "Stale done", "LATE_TAIL", "OVERWRITTEN", "LATE_ERROR");

        var saved = store.history(alice, c.id(), 0, 50).getContent().getFirst();
        assertThat(saved.status()).isEqualTo("completed");
        assertThat(saved.content()).isEqualTo("Fresh reply");
        assertThat(saved.metadata()).doesNotContainKey("errorCode");
        assertThat((List<?>) saved.metadata().get("citations")).hasSize(1);

        // Enforce <= 5 citations bound even when citations are delivered inside complete/done.
        var c2 = store.create(alice, null);
        var turn2 = store.begin(alice, c2.id(), input("Citation bound"));
        var sixCitations = java.util.stream.IntStream.range(1, 7)
            .mapToObj(i -> Map.of("citationId", "S" + i, "title", "Doc " + i)).toList();
        var completeWithTooMany = new tools.jackson.databind.json.JsonMapper()
            .writeValueAsString(Map.of("type", "complete", "reply", "Bounded", "citations", sixCitations));
        when(ai.chatStream(any())).thenReturn(Flux.just(event(completeWithTooMany)));
        stream.stream(turn2).collectList().block(Duration.ofSeconds(10));
        var saved2 = store.history(alice, c2.id(), 0, 50).getContent().getFirst();
        assertThat(saved2.status()).isEqualTo("completed");
        assertThat(saved2.metadata()).doesNotContainKey("citations");
    }

    @Test void sharingOffVsSavedVsLiveProvenanceMissingForeignPublicProjectAndToctouDocRevocation() throws Exception {
        var bobProject = new Project();
        bobProject.setName("Bob public project");
        bobProject.setOwner(users.findByKeycloakId(bob).orElseThrow());
        bobProject.setIsPublic(true);
        bobProject = projects.saveAndFlush(bobProject);
        final String bobPublicProjectId = bobProject.getId();

        // Missing, foreign private, and foreign public projects cannot be attached to a saved conversation.
        assertThatThrownBy(() -> store.create(alice, "missing-project-id"))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> store.create(alice, bobPublicProjectId))
                .isInstanceOf(ForbiddenException.class);

        var aliceProject = new Project();
        aliceProject.setName("Alice workspace");
        aliceProject.setOwner(users.findByKeycloakId(alice).orElseThrow());
        aliceProject.setBoardType(in.voltforge.api.common.enums.BoardType.ARDUINO_UNO);
        aliceProject = projects.saveAndFlush(aliceProject);

        memory.put(alice, "units", "metric");
        memory.put(bob, "units", "imperial");

        var linked = store.create(alice, aliceProject.getId());

        // 1. Sharing off excludes all private project/code/circuit/simulation/diagnostics fields, keeps user preferences
        //    plus independent account-scoped documents and public-web consent intact.
        var generalDoc = documents.save(alice, null, null, "General datasheet",
                new in.voltforge.api.ai.document.DocumentExtractor().extract(
                        "ZX700 voltage 3.3 V".getBytes(java.nio.charset.StandardCharsets.UTF_8), "general.txt"));
        var off = input("What is ZX700 voltage?");
        off.setIncludeProjectContext(false);
        off.setProjectId(aliceProject.getId());
        off.setProjectRevision(Long.toString(aliceProject.getDocumentRevision()));
        off.setBoardType("ARDUINO_UNO");
        off.setCode("private firmware");
        off.setComponents(List.of(Map.of("id", "c1")));
        off.setWires(List.of(Map.of("id", "w1")));
        off.setNetlist(Map.of("nets", List.of()));
        off.setSimulationState(Map.of("selectedOutput", Map.of("output", List.of("secret"))));
        off.setFiles(List.of(Map.of("filename", "main.ino", "content", "secret")));
        off.setDiagnostics(List.of(Map.of("message", "secret")));
        off.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(
                in.voltforge.api.ai.dto.AiResearchRequest.Mode.on,
                "ZX700 datasheet",
                true,
                List.of(generalDoc.id())));
        var offTurn = store.begin(alice, linked.id(), off);
        assertThat(offTurn.request().getIncludeProjectContext()).isFalse();
        assertThat(offTurn.request().getProjectId()).isNull();
        assertThat(offTurn.request().getProjectRevision()).isNull();
        assertThat(offTurn.request().getBoardType()).isNull();
        assertThat(offTurn.request().getCode()).isNull();
        assertThat(offTurn.request().getComponents()).isNull();
        assertThat(offTurn.request().getWires()).isNull();
        assertThat(offTurn.request().getNetlist()).isNull();
        assertThat(offTurn.request().getSimulationState()).isNull();
        assertThat(offTurn.request().getFiles()).isNull();
        assertThat(offTurn.request().getDiagnostics()).isNull();
        assertThat(offTurn.request().getContextProvenance())
                .containsEntry("source", "none")
                .containsEntry("includeProjectContext", false);
        assertThat(offTurn.request().getApprovedUserPreferences()).containsEntry("units", "metric");
        assertThat(offTurn.request().getApprovedUserPreferences()).doesNotContainValue("imperial");
        assertThat(offTurn.request().getAuthorizedDocumentEvidence()).hasSize(1);
        assertThat(offTurn.request().getResearch().mode()).isEqualTo(in.voltforge.api.ai.dto.AiResearchRequest.Mode.on);
        assertThat(offTurn.request().getResearch().publicQuery()).isEqualTo("ZX700 datasheet");
        store.stop(alice, linked.id());

        // 2. Sharing on in saved-project workspace mode populates authoritative revision & saved-project provenance.
        var saved = input("Review saved workspace");
        saved.setIncludeProjectContext(true);
        saved.setBoardType("ARDUINO_UNO");
        saved.setCode("void setup(){}");
        saved.setSimulationState(Map.of("source", "saved-project", "status", "No live runtime in AI Workspace; saved project configuration only"));
        var savedTurn = store.begin(alice, linked.id(), saved);
        assertThat(savedTurn.request().getProjectId()).isEqualTo(aliceProject.getId());
        assertThat(savedTurn.request().getProjectRevision()).isEqualTo(Long.toString(aliceProject.getDocumentRevision()));
        assertThat(savedTurn.request().getContextProvenance())
                .containsEntry("source", "saved-project")
                .containsEntry("projectId", aliceProject.getId())
                .containsEntry("projectRevision", Long.toString(aliceProject.getDocumentRevision()))
                .containsEntry("liveExecutionAttached", false)
                .containsEntry("selectedOutputAttached", false);
        store.stop(alice, linked.id());

        // 3. Sharing on in live-editor mode sets live-editor provenance and selectedOutputAttached=true.
        var live = input("Inspect live output");
        live.setIncludeProjectContext(true);
        live.setProjectId(aliceProject.getId());
        live.setBoardType("ARDUINO_UNO");
        live.setSimulationState(Map.of("source", "live-editor", "executionMode", "avr8js",
                "selectedOutput", Map.of("runId", "run-9", "projectId", aliceProject.getId(), "output", List.of("OK"))));
        live.setDiagnostics(List.of(Map.of("message", "warning")));
        var liveTurn = store.begin(alice, linked.id(), live);
        assertThat(liveTurn.request().getContextProvenance())
                .containsEntry("source", "live-editor")
                .containsEntry("liveExecutionAttached", true)
                .containsEntry("selectedOutputAttached", true);
        store.stop(alice, linked.id());

        // 4. TOCTOU document deletion and version drift detected during reserveTurn without persisting messages.
        var doc = documents.save(alice, aliceProject.getId(), null, "Scoped spec",
                new in.voltforge.api.ai.document.DocumentExtractor().extract(
                        "ZX900 voltage 3.3 V".getBytes(java.nio.charset.StandardCharsets.UTF_8), "spec.txt"));
        int messagesBeforeToctou = store.history(alice, linked.id(), 0, 50).getContent().size();

        var docReq = input("What is ZX900 voltage?");
        docReq.setIncludeProjectContext(true);
        docReq.setProjectId(aliceProject.getId());
        docReq.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(null, null, false, List.of(doc.id())));

        var docDeleteStarted = new java.util.concurrent.CountDownLatch(1);
        var allowDeleteResume = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            var realEvidence = (List<Map<String, Object>>) inv.callRealMethod();
            docDeleteStarted.countDown();
            assertThat(allowDeleteResume.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return realEvidence;
        }).when(documents).retrieve(eq(alice), eq(aliceProject.getId()), eq(List.of(doc.id())), eq("What is ZX900 voltage?"));

        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var beginFuture = pool.submit(() -> store.begin(alice, linked.id(), docReq));
            assertThat(docDeleteStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            documents.delete(alice, doc.id());
            allowDeleteResume.countDown();
            assertThatThrownBy(() -> {
                try {
                    beginFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    throw ex.getCause();
                }
            }).isInstanceOf(ResourceNotFoundException.class);
            assertThat(store.history(alice, linked.id(), 0, 50).getContent()).hasSize(messagesBeforeToctou);
        } finally {
            allowDeleteResume.countDown();
            reset(documents);
        }

        // 5. TOCTOU document version drift detected during reserveTurn without persisting messages.
        var versionedDoc = documents.save(alice, aliceProject.getId(), null, "Versioned spec",
                new in.voltforge.api.ai.document.DocumentExtractor().extract(
                        "ZX910 voltage 3.3 V".getBytes(java.nio.charset.StandardCharsets.UTF_8), "vspec.txt"));
        var driftReq = input("What is ZX910 voltage?");
        driftReq.setIncludeProjectContext(true);
        driftReq.setProjectId(aliceProject.getId());
        driftReq.setResearch(new in.voltforge.api.ai.dto.AiResearchRequest(null, null, false, List.of(versionedDoc.id())));

        var versionRetrieveDone = new java.util.concurrent.CountDownLatch(1);
        var allowVersionResume = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            var realEvidence = (List<Map<String, Object>>) inv.callRealMethod();
            versionRetrieveDone.countDown();
            assertThat(allowVersionResume.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return realEvidence;
        }).when(documents).retrieve(eq(alice), eq(aliceProject.getId()), eq(List.of(versionedDoc.id())), eq("What is ZX910 voltage?"));

        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var beginFuture = pool.submit(() -> store.begin(alice, linked.id(), driftReq));
            assertThat(versionRetrieveDone.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            documents.save(alice, aliceProject.getId(), versionedDoc.id(), "Versioned spec",
                    new in.voltforge.api.ai.document.DocumentExtractor().extract(
                            "ZX910 voltage 5.0 V".getBytes(java.nio.charset.StandardCharsets.UTF_8), "vspec.txt"));
            allowVersionResume.countDown();
            assertThatThrownBy(() -> {
                try {
                    beginFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    throw ex.getCause();
                }
            }).isInstanceOfSatisfying(ConflictException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("DOCUMENT_VERSION_CHANGED"));
            assertThat(store.history(alice, linked.id(), 0, 50).getContent()).hasSize(messagesBeforeToctou);
        } finally {
            allowVersionResume.countDown();
            reset(documents);
        }

        // 6. Account isolation: Bob cannot begin turns on Alice's conversation or access Alice's project/docs.
        assertThatThrownBy(() -> store.begin(bob, linked.id(), input("Bob probe")))
                .isInstanceOf(ResourceNotFoundException.class);
        var bobConv = store.create(bob, null);
        var bobTurn = store.begin(bob, bobConv.id(), input("Bob general"));
        assertThat(bobTurn.request().getApprovedUserPreferences()).containsEntry("units", "imperial");
        assertThat(bobTurn.request().getProjectId()).isNull();
    }

    @Test void idleAndTotalStreamDeadlinesSaveFailedGenerationTimeoutInsteadOfInterruptedAndProtectRetry() {
        var mapper = new tools.jackson.databind.json.JsonMapper();

        // 1. Idle timeout: Flux.never() expires streamIdleTimeoutSeconds -> status='failed', errorCode='AI_GENERATION_TIMEOUT'
        var idleConfig = new in.voltforge.api.config.VoltforgeAiConfig();
        org.springframework.test.util.ReflectionTestUtils.setField(idleConfig, "streamIdleTimeoutSeconds", 1);
        org.springframework.test.util.ReflectionTestUtils.setField(idleConfig, "streamingTimeoutSeconds", 10);
        var idleStream = new ConversationStream(store, ai, mapper, telemetry, idleConfig);

        var c1 = store.create(alice, null);
        var req1 = input("Idle timeout probe");
        var turn1 = store.begin(alice, c1.id(), req1);
        when(ai.chatStream(any())).thenReturn(Flux.never());
        var idleEvents = idleStream.stream(turn1).collectList().block(Duration.ofSeconds(5));
        assertThat(idleEvents).isNotNull();
        assertThat(idleEvents.getLast().event()).isEqualTo("saved");
        var savedIdle = store.history(alice, c1.id(), 0, 50).getContent().getFirst();
        assertThat(savedIdle.status()).isEqualTo("failed");
        assertThat(savedIdle.metadata()).containsEntry("errorCode", "AI_GENERATION_TIMEOUT");

        // 2. Total deadline: periodic keepalives keep idle timer alive, total deadline fires at 1s -> failed + AI_GENERATION_TIMEOUT
        var totalConfig = new in.voltforge.api.config.VoltforgeAiConfig();
        org.springframework.test.util.ReflectionTestUtils.setField(totalConfig, "streamIdleTimeoutSeconds", 5);
        org.springframework.test.util.ReflectionTestUtils.setField(totalConfig, "streamingTimeoutSeconds", 1);
        var totalStream = new ConversationStream(store, ai, mapper, telemetry, totalConfig);

        var c2 = store.create(alice, null);
        var req2 = input("Total timeout probe");
        var turn2 = store.begin(alice, c2.id(), req2);
        when(ai.chatStream(any())).thenReturn(Flux.interval(Duration.ofMillis(150))
                .map(ignored -> ServerSentEvent.<String>builder().comment("keepalive").build()));
        var totalEvents = totalStream.stream(turn2).collectList().block(Duration.ofSeconds(5));
        assertThat(totalEvents).isNotNull();
        assertThat(totalEvents.getLast().event()).isEqualTo("saved");
        var savedTotal = store.history(alice, c2.id(), 0, 50).getContent().getFirst();
        assertThat(savedTotal.status()).isEqualTo("failed");
        assertThat(savedTotal.metadata()).containsEntry("errorCode", "AI_GENERATION_TIMEOUT");
        assertThat(((Map<?, ?>) telemetry.snapshot().get("faultCodes")).get("AI_GENERATION_TIMEOUT")).isNotNull();

        // 3. Retrying after timeout rejects stale late events from timed-out attemptId.
        req2.setRetry(true);
        var retryTurn = store.begin(alice, c2.id(), req2);
        when(ai.chatStream(any())).thenReturn(Flux.just(
                event("{\"type\":\"token\",\"attemptId\":\"" + turn2.attemptId() + "\",\"delta\":\"LATE_STALE \"}"),
                event("{\"type\":\"complete\",\"attemptId\":\"" + turn2.attemptId() + "\",\"reply\":\"STALE_OVERWRITE\"}"),
                event("{\"type\":\"token\",\"attemptId\":\"" + retryTurn.attemptId() + "\",\"delta\":\"Fresh \"}"),
                event("{\"type\":\"complete\",\"attemptId\":\"" + retryTurn.attemptId() + "\",\"reply\":\"Fresh answer\"}")));
        stream.stream(retryTurn).collectList().block(Duration.ofSeconds(5));
        var retriedSaved = store.history(alice, c2.id(), 0, 50).getContent().getFirst();
        assertThat(retriedSaved.status()).isEqualTo("completed");
        assertThat(retriedSaved.content()).isEqualTo("Fresh answer");
        assertThat(retriedSaved.metadata()).doesNotContainKey("errorCode");
    }

    @Test void usageLedgerFinalizesOnceOnCompletionAndReplayDoesNotDoubleSettle() {
        int activeBefore = usageLedger.activeReservationCount();
        var c = store.create(alice, null);
        var req = input("Usage measured stream");
        var turn = store.begin(alice, c.id(), req);
        String opId = ConversationStore.operationId(c.id(), req.getClientRequestId());

        assertThat(usageLedger.findOperation(opId)).get().satisfies(r ->
                assertThat(r.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.RESERVED));

        when(ai.chatStream(any())).thenReturn(Flux.just(
                event("{\"type\":\"token\",\"attemptId\":\"" + turn.attemptId() + "\",\"delta\":\"Measured \"}"),
                event("{\"type\":\"complete\",\"attemptId\":\"" + turn.attemptId() + "\",\"reply\":\"Measured reply\","
                        + "\"usage\":{\"measurementStatus\":\"measured\",\"tokensMeasured\":true,\"modelCalls\":1,"
                        + "\"promptTokens\":60,\"completionTokens\":20,\"totalTokens\":80,\"durationMs\":45}}")));

        var events = stream.stream(turn).collectList().block(Duration.ofSeconds(5));
        assertThat(events).isNotNull();
        assertThat(events.getLast().event()).isEqualTo("saved");

        var settled = usageLedger.findOperation(opId).orElseThrow();
        assertThat(settled.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.FINALIZED);
        assertThat(settled.outcome()).isEqualTo("completed");
        assertThat(settled.measurementStatus()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.MeasurementStatus.MEASURED);
        assertThat(settled.totalTokens()).isEqualTo(80);
        assertThat(usageLedger.activeReservationCount()).isEqualTo(activeBefore);

        // Browser message metadata must never leak internal usage/accounting objects
        var savedMsg = store.history(alice, c.id(), 0, 50).getContent().getFirst();
        assertThat(savedMsg.metadata()).doesNotContainKey("usage");

        // Replay must not re-reserve or double-settle
        var replayTurn = store.begin(alice, c.id(), req);
        assertThat(replayTurn.replay()).isTrue();
        stream.stream(replayTurn).collectList().block(Duration.ofSeconds(5));
        assertThat(usageLedger.findOperation(opId)).contains(settled);
        assertThat(usageLedger.activeReservationCount()).isEqualTo(activeBefore);
    }

    @Test void missingRuntimeMeasurementRecordsUnavailableWithoutFabricatedTokens() {
        var c = store.create(alice, null);
        var req = input("Uninstrumented runtime");
        var turn = store.begin(alice, c.id(), req);
        String opId = ConversationStore.operationId(c.id(), req.getClientRequestId());

        when(ai.chatStream(any())).thenReturn(Flux.just(
                event("{\"type\":\"token\",\"attemptId\":\"" + turn.attemptId() + "\",\"delta\":\"Plain \"}"),
                event("{\"type\":\"complete\",\"attemptId\":\"" + turn.attemptId() + "\",\"reply\":\"Plain reply\"}")));

        stream.stream(turn).collectList().block(Duration.ofSeconds(5));

        var settled = usageLedger.findOperation(opId).orElseThrow();
        assertThat(settled.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.FINALIZED);
        assertThat(settled.measurementStatus()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.MeasurementStatus.UNAVAILABLE);
        assertThat(settled.tokensMeasured()).isFalse();
        assertThat(settled.promptTokens()).isNull();
        assertThat(settled.completionTokens()).isNull();
        assertThat(settled.totalTokens()).isNull();
    }

    @Test void stopAndRetryReleasesFirstAttemptAndSettlesNewAttemptOnce() {
        var c = store.create(alice, null);
        var req = input("Stop then retry");
        var turn1 = store.begin(alice, c.id(), req);
        String opId = ConversationStore.operationId(c.id(), req.getClientRequestId());

        store.stop(alice, c.id());
        var released = usageLedger.findAttempt(turn1.attemptId()).orElseThrow();
        assertThat(released.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.RELEASED);
        assertThat(released.outcome()).isEqualTo("interrupted");
        assertThat(usageLedger.isFinalizedCompleted(opId)).isFalse();

        req.setRetry(true);
        var turn2 = store.begin(alice, c.id(), req);
        assertThat(turn2.attemptId()).isNotEqualTo(turn1.attemptId());
        when(ai.chatStream(any())).thenReturn(Flux.just(
                event("{\"type\":\"complete\",\"attemptId\":\"" + turn2.attemptId() + "\",\"reply\":\"Retried reply\","
                        + "\"usage\":{\"measurementStatus\":\"measured\",\"tokensMeasured\":true,\"modelCalls\":1,"
                        + "\"promptTokens\":20,\"completionTokens\":10,\"totalTokens\":30,\"durationMs\":15}}")));

        stream.stream(turn2).collectList().block(Duration.ofSeconds(5));
        var settled = usageLedger.findOperation(opId).orElseThrow();
        assertThat(settled.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.FINALIZED);
        assertThat(settled.attemptId()).isEqualTo(turn2.attemptId());
        assertThat(settled.totalTokens()).isEqualTo(30);
    }

    @Test void databaseRollbackReleasesActiveUsageReservationCleanly() {
        int activeBefore = usageLedger.activeReservationCount();
        var c = store.create(alice, null);
        var req = input("Rollback usage release");
        var turn = store.begin(alice, c.id(), req);
        String opId = ConversationStore.operationId(c.id(), req.getClientRequestId());

        when(ai.chatStream(any())).thenReturn(Flux.just(
                event("{\"type\":\"complete\",\"attemptId\":\"" + turn.attemptId() + "\",\"reply\":\"Will rollback\"}")));

        jdbc.execute("ALTER TABLE ai_messages ADD CONSTRAINT usage_rollback_fault CHECK (id <> '" + turn.assistant().id() + "' OR status = 'pending')");
        try {
            assertThatThrownBy(() -> stream.stream(turn).blockLast(Duration.ofSeconds(10)))
                    .isInstanceOf(RuntimeException.class);
            var released = usageLedger.findAttempt(turn.attemptId()).orElseThrow();
            assertThat(released.state()).isEqualTo(in.voltforge.api.ai.gateway.AiUsageLedger.UsageState.RELEASED);
            assertThat(usageLedger.activeReservationCount()).isEqualTo(activeBefore);
            assertThat(usageLedger.isFinalizedCompleted(opId)).isFalse();
        } finally {
            jdbc.execute("ALTER TABLE ai_messages DROP CONSTRAINT usage_rollback_fault");
        }
    }

    @Test void customEntitlementPolicyRunsAfterOwnershipAndBeforeDocumentRetrieval() {
        in.voltforge.api.ai.gateway.AiEntitlementPolicy customPolicy = mock(in.voltforge.api.ai.gateway.AiEntitlementPolicy.class);
        var localLedger = new in.voltforge.api.ai.gateway.AiUsageLedger(telemetry);
        var gatedStore = new ConversationStore(
                conversations, messages, users, projects, projectService, gatewayPolicy,
                memory, documents, telemetry, transactionManager, customPolicy, localLedger);

        var aliceConv = gatedStore.create(alice, null);
        var bobReq = input("Bob unauthorized probe");
        clearInvocations(documents, ai);

        // 1. Ownership denial precedes entitlement policy and document retrieval
        assertThatThrownBy(() -> gatedStore.begin(bob, aliceConv.id(), bobReq))
                .isInstanceOf(ResourceNotFoundException.class);
        verifyNoInteractions(customPolicy, documents, ai);

        // 2. Entitlement denial runs BEFORE documents.retrieve and ai.chatStream
        when(customPolicy.authorizeAndReserve(any()))
                .thenReturn(in.voltforge.api.ai.gateway.AiEntitlementPolicy.EntitlementReservation.denied(
                        "AI_QUOTA_EXCEEDED", "Quota reached"));
        var aliceReq = input("Alice quota denied");
        assertThatThrownBy(() -> gatedStore.begin(alice, aliceConv.id(), aliceReq))
                .isInstanceOfSatisfying(in.voltforge.api.ai.gateway.AiGatewayException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_QUOTA_EXCEEDED"));
        verify(customPolicy).authorizeAndReserve(any());
        verifyNoInteractions(documents, ai);
        assertThat(localLedger.activeReservationCount()).isZero();
    }
}
