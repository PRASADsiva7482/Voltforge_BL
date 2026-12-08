package in.voltforge.api.ai.conversation;

import in.voltforge.api.ai.dto.AiChatRequest;
import in.voltforge.api.ai.dto.AiResearchRequest;
import in.voltforge.api.ai.gateway.AiEntitlementPolicy;
import in.voltforge.api.ai.gateway.AiGatewayException;
import in.voltforge.api.ai.gateway.AiGatewayPolicy;
import in.voltforge.api.ai.gateway.AiResearchPolicy;
import in.voltforge.api.ai.gateway.AiUsageLedger;
import in.voltforge.api.ai.gateway.PermissiveAiEntitlementPolicy;
import in.voltforge.api.common.exception.*;
import in.voltforge.api.project.repository.ProjectRepository;
import in.voltforge.api.project.service.ProjectService;
import in.voltforge.api.user.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;

/** All mutations serialize on the conversation row; retrieval and provider calls never hold a DB lock. */
@Service
public class ConversationStore {
    private static final Set<String> VALID_MESSAGE_STATUSES = Set.of("pending", "completed", "failed", "interrupted");
    private static final String ERROR_STREAM_INTERRUPTED = "AI_STREAM_INTERRUPTED";
    private static final long STALE_PENDING_MINUTES = 5;

    private final ConversationRepository conversations;
    private final ConversationMessageRepository messages;
    private final UserRepository users;
    private final ProjectRepository projects;
    private final ProjectService projectService;
    private final AiGatewayPolicy policy;
    private final in.voltforge.api.ai.memory.UserMemoryService memory;
    private final in.voltforge.api.ai.document.DocumentService documents;
    private final in.voltforge.api.ai.observability.AiTelemetry telemetry;
    private final PlatformTransactionManager transactionManager;
    private final AiEntitlementPolicy entitlementPolicy;
    private final AiUsageLedger usageLedger;

    @Autowired
    public ConversationStore(
            ConversationRepository conversations,
            ConversationMessageRepository messages,
            UserRepository users,
            ProjectRepository projects,
            ProjectService projectService,
            AiGatewayPolicy policy,
            in.voltforge.api.ai.memory.UserMemoryService memory,
            in.voltforge.api.ai.document.DocumentService documents,
            in.voltforge.api.ai.observability.AiTelemetry telemetry,
            PlatformTransactionManager transactionManager,
            AiEntitlementPolicy entitlementPolicy,
            AiUsageLedger usageLedger) {
        this.conversations = conversations;
        this.messages = messages;
        this.users = users;
        this.projects = projects;
        this.projectService = projectService;
        this.policy = policy;
        this.memory = memory;
        this.documents = documents;
        this.telemetry = telemetry;
        this.transactionManager = transactionManager;
        this.entitlementPolicy = entitlementPolicy != null ? entitlementPolicy : new PermissiveAiEntitlementPolicy();
        this.usageLedger = usageLedger != null ? usageLedger : new AiUsageLedger(telemetry);
    }

    /** Compatibility constructor for tests without explicit entitlement/usage collaborators. */
    public ConversationStore(
            ConversationRepository conversations,
            ConversationMessageRepository messages,
            UserRepository users,
            ProjectRepository projects,
            ProjectService projectService,
            AiGatewayPolicy policy,
            in.voltforge.api.ai.memory.UserMemoryService memory,
            in.voltforge.api.ai.document.DocumentService documents,
            in.voltforge.api.ai.observability.AiTelemetry telemetry,
            PlatformTransactionManager transactionManager) {
        this(conversations, messages, users, projects, projectService, policy,
                memory, documents, telemetry, transactionManager,
                new PermissiveAiEntitlementPolicy(), new AiUsageLedger(telemetry));
    }

    public static String operationId(String conversationId, String clientRequestId) {
        return "conv:" + conversationId + ":req:" + clientRequestId;
    }

    AiUsageLedger getUsageLedger() {
        return usageLedger;
    }

    public record Summary(String id, String projectId, String title, LocalDateTime createdAt, LocalDateTime updatedAt) {
        static Summary of(Conversation c) { return new Summary(c.getId(), c.getProjectId(), c.getTitle(), c.getCreatedAt(), c.getUpdatedAt()); }
    }
    public record Message(String id, String conversationId, String clientRequestId, long sequenceNumber,
                          String role, String content, String status, LocalDateTime createdAt, Map<String,Object> metadata) {
        static Message of(ConversationMessage m) { return new Message(m.getId(),m.getConversationId(),m.getClientRequestId(),m.getSequenceNumber(),m.getRole(),m.getContent(),m.getStatus(),m.getCreatedAt(),m.getMetadata()); }
    }
    public record Turn(Summary conversation, Message user, Message assistant, String attemptId, AiChatRequest request, boolean replay) {}

    private record Preflight(Turn replay, AiChatRequest request, String projectRevision, boolean needsRecovery) {
        static Preflight ofReplay(Turn replay) { return new Preflight(replay, null, null, false); }
        static Preflight recovery() { return new Preflight(null, null, null, true); }
        static Preflight ready(AiChatRequest request, String projectRevision) { return new Preflight(null, request, projectRevision, false); }
    }

    private <T> T inReadTx(Supplier<T> action) {
        var tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx.execute(ignored -> action.get());
    }

    private <T> T inWriteTx(Supplier<T> action) {
        var tx = new TransactionTemplate(transactionManager);
        return tx.execute(ignored -> action.get());
    }

    private String owner(String subject) {
        return users.findByKeycloakId(subject).orElseThrow(() -> new ForbiddenException("Sign in with a registered account to use saved chat")).getId();
    }
    private Conversation owned(String id, String subject) {
        return conversations.lockOwned(id, owner(subject)).orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", id));
    }
    private void projectOwned(String projectId, String ownerId) {
        if (projectId == null) return;
        var project = projects.findById(projectId).orElseThrow(() -> new ResourceNotFoundException("Project", "id", projectId));
        if (!project.getOwner().getId().equals(ownerId)) throw new ForbiddenException("Only your own projects can be attached to saved chat");
    }

    private boolean isStalePending(ConversationMessage message, LocalDateTime cutoff) {
        return message.getUpdatedAt() != null && message.getUpdatedAt().isBefore(cutoff);
    }

    private void markInterrupted(ConversationMessage message) {
        message.setStatus("interrupted");
        Map<String, Object> metadata = message.getMetadata() == null
            ? new LinkedHashMap<>()
            : new LinkedHashMap<>(message.getMetadata());
        metadata.putIfAbsent("errorCode", ERROR_STREAM_INTERRUPTED);
        message.setMetadata(metadata);
    }

    private void touchConversation(Conversation c) {
        LocalDateTime now = LocalDateTime.now();
        if (c.getUpdatedAt() != null && !now.isAfter(c.getUpdatedAt())) {
            now = c.getUpdatedAt().plusNanos(1_000_000L);
        }
        c.setUpdatedAt(now);
        conversations.saveAndFlush(c);
    }

    private void recover(Conversation c) {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(STALE_PENDING_MINUTES);
        List<ConversationMessage> recovered = new ArrayList<>();
        List<String[]> ledgerReleases = new ArrayList<>();
        for (var m : messages.findByConversationIdAndStatus(c.getId(), "pending")) {
            if (isStalePending(m, cutoff)) {
                markInterrupted(m);
                recovered.add(m);
                if (m.getAttemptId() != null && !m.getAttemptId().isBlank() && m.getClientRequestId() != null) {
                    ledgerReleases.add(new String[]{operationId(c.getId(), m.getClientRequestId()), m.getAttemptId()});
                }
            }
        }
        if (!recovered.isEmpty()) {
            messages.saveAllAndFlush(recovered);
            touchConversation(c);
            releaseAttemptsAfterCommit(ledgerReleases, "interrupted");
        }
    }

    private void releaseAttemptsAfterCommit(List<String[]> releases, String outcome) {
        if (releases.isEmpty()) {
            return;
        }
        Runnable task = () -> {
            for (String[] pair : releases) {
                usageLedger.releaseAttempt(pair[0], pair[1], outcome, AiUsageLedger.unavailable(0L));
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void idle(Conversation c) {
        recover(c);
        if (!messages.findByConversationIdAndStatus(c.getId(), "pending").isEmpty())
            throw new ConflictException("CHAT_GENERATING", "A response is still generating. Stop it or wait before continuing.");
    }

    @Transactional public Summary create(String subject, String projectId) {
        String owner = owner(subject);
        projectOwned(projectId, owner);
        var c = new Conversation(); c.setOwnerId(owner); c.setProjectId(projectId); c.setTitle("New conversation");
        return Summary.of(conversations.saveAndFlush(c));
    }
    @Transactional(readOnly=true) public Page<Summary> list(String subject, String project, String query, int page, int size) {
        String search = query == null ? "" : query.trim();
        if (search.length() > 120) throw new BadRequestException("Search must not exceed 120 characters");
        search = search.toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return conversations.search(owner(subject),project,"%"+search+"%",PageRequest.of(Math.max(0,page),Math.clamp(size,1,50),Sort.by(Sort.Order.desc("updatedAt"),Sort.Order.desc("id")))).map(Summary::of);
    }
    @Transactional public Summary get(String subject, String id) { var c=owned(id,subject); recover(c); return Summary.of(c); }
    @Transactional public Page<Message> history(String subject, String id, int page, int size) {
        var c=owned(id,subject); recover(c);
        return messages.findByConversationId(id,PageRequest.of(Math.max(0,page),Math.clamp(size,1,100),Sort.by(Sort.Direction.DESC,"sequenceNumber"))).map(Message::of);
    }
    @Transactional public Summary rename(String subject,String id,String title) {
        var c=owned(id,subject); title=title.strip();
        if(title.isEmpty()||title.length()>200) throw new BadRequestException("Title must contain 1 to 200 characters");
        c.setTitle(title); return Summary.of(conversations.saveAndFlush(c));
    }
    @Transactional public void delete(String subject,String id) {
        var c=owned(id,subject); idle(c); messages.deleteByConversationId(id); conversations.delete(c);
    }

    public Turn begin(String subject, String id, ConversationRequests.Send input) {
        if (input == null) throw new BadRequestException("A valid request is required");
        AiResearchPolicy.validate(input.getResearch());
        var research = input.getResearch();
        Map<String, Object> researchRecord = research == null || research.mode() == AiResearchRequest.Mode.off
            ? (research == null || research.documentIds().isEmpty()
                ? Map.of("mode", "off")
                : Map.of("mode", "off", "documentIds", List.copyOf(research.documentIds())))
            : Map.of("mode", "on", "publicQuery", research.publicQuery(), "consentToExternalQuery", true,
                "documentIds", List.copyOf(research.documentIds()));
        if (input.getMessage() == null || input.getMessage().isBlank() || input.getMessage().length() > 6000) {
            throw new BadRequestException("Message must contain 1 to 6000 characters");
        }
        String normalizedMessage = input.getMessage().strip();
        try {
            UUID.fromString(input.getClientRequestId());
        } catch (Exception e) {
            throw new BadRequestException("A valid request ID is required");
        }

        Preflight preflight = inReadTx(() -> runPreflight(subject, id, input, normalizedMessage, researchRecord));
        if (preflight.needsRecovery()) {
            inWriteTx(() -> {
                var c = owned(id, subject);
                recover(c);
                return null;
            });
            preflight = inReadTx(() -> runPreflight(subject, id, input, normalizedMessage, researchRecord));
        }
        if (preflight.replay() != null) {
            return preflight.replay();
        }

        final var retrievalRequest = preflight.request();
        String operationId = operationId(id, input.getClientRequestId());
        String attemptId = UUID.randomUUID().toString();
        List<String> selectedDocIds = research == null ? List.of() : research.documentIds();
        boolean webRequested = research != null && research.mode() != AiResearchRequest.Mode.off;
        AiEntitlementPolicy.EntitlementReservation reservation = entitlementPolicy.authorizeAndReserve(
                new AiEntitlementPolicy.EntitlementCheckRequest(
                        subject,
                        retrievalRequest.getProjectId(),
                        AiEntitlementPolicy.OperationType.CHAT_STREAM,
                        operationId,
                        attemptId,
                        selectedDocIds.size(),
                        webRequested));
        if (reservation == null || !reservation.allowed()) {
            String reasonCode = reservation != null && reservation.reasonCode() != null && !reservation.reasonCode().isBlank()
                    ? reservation.reasonCode() : "AI_ENTITLEMENT_DENIED";
            String reasonMessage = reservation != null && reservation.message() != null && !reservation.message().isBlank()
                    ? reservation.message() : "This AI operation is not permitted under your current entitlement.";
            throw new AiGatewayException(HttpStatus.FORBIDDEN, reasonCode, reasonMessage, false);
        }

        AiUsageLedger.ReservationResult ledgerReservation = usageLedger.reserve(operationId, attemptId, "chat.stream");
        final boolean reservedLocally = ledgerReservation.reserved();
        final long startedNanos = System.nanoTime();
        final int docRetrievals = selectedDocIds.isEmpty() ? 0 : 1;
        try {
            List<Map<String, Object>> evidence = telemetry.measure(
                in.voltforge.api.ai.observability.AiTelemetry.Stage.DOCUMENT_RETRIEVAL,
                () -> documents.retrieve(
                    subject,
                    retrievalRequest.getProjectId(),
                    selectedDocIds,
                    normalizedMessage));

            final String expectedRevision = preflight.projectRevision();
            Turn turn = inWriteTx(() -> reserveTurn(
                    subject, id, input, normalizedMessage, researchRecord,
                    retrievalRequest, evidence, expectedRevision, attemptId, operationId));
            long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            if (reservedLocally) {
                if (turn.replay() && Objects.equals(attemptId, turn.attemptId())) {
                    usageLedger.finalizeAttempt(
                            operationId,
                            attemptId,
                            "completed",
                            AiUsageLedger.unavailable(elapsedMs, docRetrievals, 0));
                } else if (turn.replay()) {
                    usageLedger.releaseAttempt(
                            operationId,
                            attemptId,
                            "replay",
                            AiUsageLedger.unavailable(elapsedMs, docRetrievals, 0));
                }
            }
            return turn;
        } catch (RuntimeException ex) {
            if (reservedLocally) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                usageLedger.releaseAttempt(
                        operationId,
                        attemptId,
                        ex instanceof ConflictException ? "rejected" : "failed",
                        AiUsageLedger.unavailable(elapsedMs, docRetrievals, 0));
            }
            throw ex;
        }
    }

    private Preflight runPreflight(String subject, String id, ConversationRequests.Send input,
                                   String normalizedMessage, Map<String, Object> researchRecord) {
        String ownerId = owner(subject);
        var c = conversations.findByIdAndOwnerId(id, ownerId)
            .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", id));
        var prior = messages.findByConversationIdAndClientRequestIdAndRole(id, input.getClientRequestId(), "user");
        ConversationMessage user = null;
        ConversationMessage assistant = null;
        if (prior.isPresent()) {
            user = prior.get();
            if (!user.getContent().equals(normalizedMessage)) {
                throw new ConflictException("CHAT_REQUEST_REUSED", "This request ID belongs to another message");
            }
            assistant = requireMatchingAssistant(id, input.getClientRequestId());
            if ("completed".equals(assistant.getStatus())) {
                return Preflight.ofReplay(new Turn(Summary.of(c), Message.of(user), Message.of(assistant), null, null, true));
            }
            if (input.isRetry() && !Objects.equals(storedResearch(user), researchRecord)) {
                throw new ConflictException("CHAT_RESEARCH_CHANGED",
                    "Review and approve the original public query to retry. Send a new message to change research settings.");
            }
        }

        var pending = messages.findByConversationIdAndStatus(id, "pending");
        if (!pending.isEmpty()) {
            LocalDateTime cutoff = LocalDateTime.now().minusMinutes(STALE_PENDING_MINUTES);
            for (var m : pending) {
                if (!isStalePending(m, cutoff)) {
                    throw new ConflictException("CHAT_GENERATING",
                        "A response is still generating. Stop it or wait before continuing.");
                }
            }
            return Preflight.recovery();
        }

        if (prior.isPresent()) {
            if (!input.isRetry()) {
                return Preflight.ofReplay(new Turn(Summary.of(c), Message.of(user), Message.of(assistant), null, null, true));
            }
            if (assistant.getSequenceNumber() != c.getNextSequence()) {
                throw new ConflictException("CHAT_RETRY_STALE",
                    "Only the latest response can be retried. Send a new message to continue.");
            }
        }

        String projectRevision = verifyProjectContext(subject, c, input);
        long targetUserSequence = user != null ? user.getSequenceNumber() : c.getNextSequence() + 1;
        AiChatRequest request = prepareChatRequest(subject, id, input, c, normalizedMessage, targetUserSequence, projectRevision);
        policy.validateChatRequest(request);
        return Preflight.ready(request, projectRevision);
    }

    private Turn reserveTurn(String subject, String id, ConversationRequests.Send input,
                             String normalizedMessage, Map<String, Object> researchRecord,
                             AiChatRequest request, List<Map<String, Object>> evidence, String expectedRevision,
                             String reservedAttemptId, String operationId) {
        var c = owned(id, subject);
        var prior = messages.findByConversationIdAndClientRequestIdAndRole(id, input.getClientRequestId(), "user");
        ConversationMessage user;
        ConversationMessage assistant;
        if (prior.isPresent()) {
            user = prior.get();
            if (!user.getContent().equals(normalizedMessage)) {
                throw new ConflictException("CHAT_REQUEST_REUSED", "This request ID belongs to another message");
            }
            assistant = requireMatchingAssistant(id, input.getClientRequestId());
            if ("completed".equals(assistant.getStatus())) {
                return new Turn(Summary.of(c), Message.of(user), Message.of(assistant), null, null, true);
            }
            if (input.isRetry() && !Objects.equals(storedResearch(user), researchRecord)) {
                throw new ConflictException("CHAT_RESEARCH_CHANGED",
                    "Review and approve the original public query to retry. Send a new message to change research settings.");
            }
            idle(c);
            if (!input.isRetry()) {
                return new Turn(Summary.of(c), Message.of(user), Message.of(assistant), null, null, true);
            }
            if (assistant.getSequenceNumber() != c.getNextSequence()) {
                throw new ConflictException("CHAT_RETRY_STALE",
                    "Only the latest response can be retried. Send a new message to continue.");
            }
        } else {
            idle(c);
            user = new ConversationMessage();
            user.setConversationId(id);
            user.setClientRequestId(input.getClientRequestId());
            user.setSequenceNumber(c.getNextSequence() + 1);
            user.setRole("user");
            user.setStatus("completed");
            user.setContent(normalizedMessage);
            user.setMetadata(new LinkedHashMap<>(Map.of("research", researchRecord)));

            assistant = new ConversationMessage();
            assistant.setConversationId(id);
            assistant.setClientRequestId(input.getClientRequestId());
            assistant.setSequenceNumber(c.getNextSequence() + 2);
            assistant.setRole("assistant");
            c.setNextSequence(assistant.getSequenceNumber());
            if ("New conversation".equals(c.getTitle())) {
                String title = user.getContent().replaceAll("\\s+", " ");
                c.setTitle(title.matches("(?i)(test|hi|hello|hey)[!.?]*")
                    ? "General engineering chat"
                    : title.substring(0, Math.min(80, title.length())));
            }
        }

        String currentRevision = verifyProjectContext(subject, c, input);
        if (expectedRevision != null && !expectedRevision.equals(currentRevision)) {
            throw new ConflictException("AI_PROJECT_REVISION_STALE",
                "The project changed. Reload it before sharing project context.");
        }
        if (Boolean.TRUE.equals(request.getIncludeProjectContext())) {
            request.setProjectRevision(currentRevision);
        }
        List<String> selectedDocuments = request.getResearch() == null ? List.of() : request.getResearch().documentIds();
        documents.revalidateEvidenceAccess(subject, request.getProjectId(), selectedDocuments, evidence);

        request.setHistory(buildContextHistory(id, user.getSequenceNumber()));
        request.setMemory(null);
        request.setRetrievedEvidence(null);
        request.setContextProvenance(policy.buildContextProvenance(request));
        policy.validateChatRequest(request);
        request.setAuthorizedDocumentEvidence(evidence);

        // Preference commands and their confirmation commit atomically with the transcript.
        var memoryReply = memory.command(subject, user.getContent());
        request.setApprovedUserPreferences(memory.list(subject));
        String attempt = reservedAttemptId;
        assistant.setAttemptId(attempt);
        assistant.setStatus("pending");
        assistant.setContent("");
        assistant.setMetadata(null);
        request.setAttemptId(attempt);
        request.setOperationId(operationId);
        memoryReply.ifPresent(reply -> {
            assistant.setContent(reply);
            assistant.setStatus("completed");
            assistant.setMetadata(new LinkedHashMap<>(Map.of("source", "memory-service")));
        });
        messages.saveAndFlush(user);
        messages.saveAndFlush(assistant);
        touchConversation(c);
        return new Turn(Summary.of(c), Message.of(user), Message.of(assistant), attempt, request, memoryReply.isPresent());
    }

    private ConversationMessage requireMatchingAssistant(String conversationId, String clientRequestId) {
        return messages.findByConversationIdAndClientRequestIdAndRole(conversationId, clientRequestId, "assistant")
            .orElseThrow(() -> new ConflictException("CHAT_TURN_INCOMPLETE",
                "This request is incomplete and cannot be replayed. Send a new message to continue."));
    }

    private Object storedResearch(ConversationMessage user) {
        return user.getMetadata() == null ? Map.of("mode", "off") : user.getMetadata().getOrDefault("research", Map.of("mode", "off"));
    }

    private String verifyProjectContext(String subject, Conversation c, ConversationRequests.Send input) {
        if (!Boolean.TRUE.equals(input.getIncludeProjectContext())) {
            return null;
        }
        if (c.getProjectId() == null) {
            throw new BadRequestException("Attach a project before sharing project context");
        }
        projectOwned(c.getProjectId(), c.getOwnerId());
        if (input.getProjectId() != null && !input.getProjectId().equals(c.getProjectId())) {
            throw new BadRequestException("Project context does not match this conversation");
        }
        String currentRevision = projectService.getProjectRevision(c.getProjectId(), subject);
        if (input.getProjectRevision() != null && !input.getProjectRevision().equals(currentRevision)) {
            throw new ConflictException("AI_PROJECT_REVISION_STALE",
                "The project changed. Reload it before sharing project context.");
        }
        return currentRevision;
    }

    private AiChatRequest prepareChatRequest(String subject, String id, ConversationRequests.Send input,
                                             Conversation c, String normalizedMessage, long userSequence,
                                             String currentRevision) {
        boolean shareProject = Boolean.TRUE.equals(input.getIncludeProjectContext());
        AiChatRequest request = shareProject ? input : new AiChatRequest();
        request.setIncludeProjectContext(shareProject);
        request.setResearch(input.getResearch());
        request.setMessage(normalizedMessage);
        request.setSessionId(id);
        request.setAuthenticatedUserId(subject);
        // A project is sent to the provider only after explicit consent, including its bounded memory scope.
        request.setProjectId(shareProject ? c.getProjectId() : null);
        request.setProjectRevision(shareProject ? currentRevision : null);
        request.setHistory(buildContextHistory(id, userSequence));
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
        if (!shareProject) {
            policy.clearUnconsentedProjectContext(request);
        } else {
            request.setContextProvenance(policy.buildContextProvenance(request));
        }
        return request;
    }

    private List<AiChatRequest.ChatMessage> buildContextHistory(String id, long beforeSequence) {
        var history = new ArrayList<>(
            messages.findByConversationId(id, PageRequest.of(0, 22, Sort.by(Sort.Direction.DESC, "sequenceNumber"))).getContent());
        Collections.reverse(history);
        var contextHistory = new ArrayDeque<AiChatRequest.ChatMessage>();
        int contextCharacters = 0;
        for (var m : history.reversed()) {
            if (m.getSequenceNumber() >= beforeSequence || !"completed".equals(m.getStatus())) continue;
            String excerpt = m.getContent().substring(0, Math.min(m.getContent().length(), 12000));
            if (contextHistory.size() == 20 || contextCharacters + excerpt.length() > 60000) break;
            contextHistory.addFirst(new AiChatRequest.ChatMessage(m.getRole(), excerpt));
            contextCharacters += excerpt.length();
        }
        return new ArrayList<>(contextHistory);
    }

    @Transactional public Message checkpoint(Turn turn, String content, String status, Map<String, Object> metadata) {
        if (status == null || !VALID_MESSAGE_STATUSES.contains(status)) {
            throw new BadRequestException("Unsupported message status");
        }
        if (turn == null || turn.attemptId() == null || turn.request() == null) {
            throw new BadRequestException("A valid turn attempt is required");
        }
        var c = conversations.lockOwned(turn.conversation().id(), owner(turn.request().getAuthenticatedUserId()))
            .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", turn.conversation().id()));
        var m = messages.findById(turn.assistant().id())
            .orElseThrow(() -> new ResourceNotFoundException("Message", "id", turn.assistant().id()));
        if (!Objects.equals(m.getAttemptId(), turn.attemptId()) || !"pending".equals(m.getStatus())) {
            return Message.of(m);
        }
        String safeContent = content == null ? "" : content;
        m.setContent(safeContent.substring(0, Math.min(safeContent.length(), 120000)));
        m.setStatus(status);
        m.setMetadata(metadata == null ? null : new LinkedHashMap<>(metadata));
        messages.saveAndFlush(m);
        touchConversation(c);
        return Message.of(m);
    }

    @Transactional public void stop(String subject, String id) {
        var c = owned(id, subject);
        var pending = messages.findByConversationIdAndStatus(c.getId(), "pending");
        if (pending.isEmpty()) return;
        List<String[]> ledgerReleases = new ArrayList<>();
        for (var m : pending) {
            markInterrupted(m);
            if (m.getAttemptId() != null && !m.getAttemptId().isBlank() && m.getClientRequestId() != null) {
                ledgerReleases.add(new String[]{operationId(c.getId(), m.getClientRequestId()), m.getAttemptId()});
            }
        }
        messages.saveAllAndFlush(pending);
        touchConversation(c);
        releaseAttemptsAfterCommit(ledgerReleases, "interrupted");
    }
}
