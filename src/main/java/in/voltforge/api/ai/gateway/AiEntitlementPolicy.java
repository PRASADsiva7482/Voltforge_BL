package in.voltforge.api.ai.gateway;

/**
 * Neutral pre-execution entitlement and quota policy seam.
 *
 * <p>Implementations evaluate whether an already-authenticated, authorized,
 * and consent-validated AI operation may proceed before expensive retrieval or
 * model inference begins. Ownership, project revision, and consent checks
 * always run before this seam.</p>
 */
public interface AiEntitlementPolicy {

    enum OperationType {
        CHAT_STREAM,
        CHAT_SYNC
    }

    record EntitlementCheckRequest(
            String userId,
            String projectId,
            OperationType operationType,
            String operationId,
            String attemptId,
            int requestedDocumentCount,
            boolean webResearchRequested
    ) {}

    record EntitlementReservation(
            boolean allowed,
            String reservationId,
            String reasonCode,
            String message
    ) {
        public static EntitlementReservation allowed(String reservationId) {
            return new EntitlementReservation(true, reservationId, null, null);
        }

        public static EntitlementReservation denied(String reasonCode, String message) {
            return new EntitlementReservation(false, null, reasonCode, message);
        }
    }

    /**
     * Authorizes and provisionally reserves entitlement capacity for a single
     * operation attempt. Implementations may either throw {@link AiGatewayException}
     * or return {@link EntitlementReservation#denied(String, String)}.
     */
    EntitlementReservation authorizeAndReserve(EntitlementCheckRequest request);
}
