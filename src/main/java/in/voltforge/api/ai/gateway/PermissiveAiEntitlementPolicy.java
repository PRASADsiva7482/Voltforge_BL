package in.voltforge.api.ai.gateway;

import org.springframework.stereotype.Component;

/**
 * Default neutral entitlement policy preserving current free authorized behavior.
 *
 * <p>Introduces zero billing tables, pricing, credit wallets, or user restrictions.</p>
 */
@Component
public class PermissiveAiEntitlementPolicy implements AiEntitlementPolicy {

    @Override
    public EntitlementReservation authorizeAndReserve(EntitlementCheckRequest request) {
        String reservationId = request != null && request.attemptId() != null && !request.attemptId().isBlank()
                ? request.attemptId()
                : (request != null && request.operationId() != null && !request.operationId().isBlank()
                        ? request.operationId()
                        : "permissive");
        return EntitlementReservation.allowed(reservationId);
    }
}
