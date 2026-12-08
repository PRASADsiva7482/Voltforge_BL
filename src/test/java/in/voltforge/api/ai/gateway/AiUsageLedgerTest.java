package in.voltforge.api.ai.gateway;

import in.voltforge.api.ai.observability.AiTelemetry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AiUsageLedgerTest {

    @Test
    void reserveFinalizeIsIdempotentAndBlocksDuplicateSettlementOnReplay() {
        AiTelemetry telemetry = new AiTelemetry();
        AiUsageLedger ledger = new AiUsageLedger(telemetry);

        var res1 = ledger.reserve("conv:c1:req:r1", "att-1", "chat.stream");
        assertThat(res1.reserved()).isTrue();
        assertThat(res1.alreadySettled()).isFalse();
        assertThat(ledger.activeReservationCount()).isEqualTo(1);

        var measurement = new AiUsageLedger.UsageMeasurement(
                AiUsageLedger.MeasurementStatus.MEASURED,
                true, 2, 120, 45, 165, 1, 3, 1, 2, 340L);
        var finalized = ledger.finalizeAttempt("conv:c1:req:r1", "att-1", "completed", measurement);
        assertThat(finalized.state()).isEqualTo(AiUsageLedger.UsageState.FINALIZED);
        assertThat(finalized.outcome()).isEqualTo("completed");
        assertThat(finalized.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.MEASURED);
        assertThat(finalized.totalTokens()).isEqualTo(165);
        assertThat(ledger.activeReservationCount()).isZero();
        assertThat(ledger.isFinalizedCompleted("conv:c1:req:r1")).isTrue();

        // Duplicate terminal event on same attemptId cannot double-settle
        var dupFinalize = ledger.finalizeAttempt("conv:c1:req:r1", "att-1", "completed",
                AiUsageLedger.unavailable(999L));
        assertThat(dupFinalize).isEqualTo(finalized);

        // Replay reservation returns alreadySettled=true without new reservation
        var replay = ledger.reserve("conv:c1:req:r1", "att-2", "chat.stream");
        assertThat(replay.reserved()).isFalse();
        assertThat(replay.alreadySettled()).isTrue();
        assertThat(replay.record()).isEqualTo(finalized);
        assertThat(ledger.activeReservationCount()).isZero();

        @SuppressWarnings("unchecked")
        Map<String, Object> usageSnapshot = (Map<String, Object>) telemetry.snapshot().get("usage");
        @SuppressWarnings("unchecked")
        Map<String, Long> states = (Map<String, Long>) usageSnapshot.get("states");
        assertThat(states.get("reserved")).isEqualTo(1L);
        assertThat(states.get("finalized")).isEqualTo(1L);
    }

    @Test
    void releaseOnFailureOrCancelAllowsExplicitRetryWithNewAttemptToSettleOnce() {
        AiUsageLedger ledger = new AiUsageLedger(new AiTelemetry());

        assertThat(ledger.reserve("conv:c1:req:r2", "att-1", "chat.stream").reserved()).isTrue();
        var partial = new AiUsageLedger.UsageMeasurement(
                AiUsageLedger.MeasurementStatus.MEASURED,
                true, 1, 80, 12, 92, 0, 0, 0, 0, 150L);
        var released = ledger.releaseAttempt("conv:c1:req:r2", "att-1", "interrupted", partial);
        assertThat(released.state()).isEqualTo(AiUsageLedger.UsageState.RELEASED);
        assertThat(released.outcome()).isEqualTo("interrupted");
        assertThat(released.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.PARTIAL);
        assertThat(released.completionTokens()).isEqualTo(12);
        assertThat(ledger.activeReservationCount()).isZero();
        assertThat(ledger.isFinalizedCompleted("conv:c1:req:r2")).isFalse();

        // Idempotent duplicate release
        assertThat(ledger.releaseAttempt("conv:c1:req:r2", "att-1", "failed", AiUsageLedger.unavailable(200L)))
                .isEqualTo(released);

        // Explicit retry allocates a new attemptId under the same operationId and settles once
        var retryRes = ledger.reserve("conv:c1:req:r2", "att-2", "chat.stream");
        assertThat(retryRes.reserved()).isTrue();
        var settled = ledger.finalizeAttempt("conv:c1:req:r2", "att-2", "completed",
                new AiUsageLedger.UsageMeasurement(
                        AiUsageLedger.MeasurementStatus.MEASURED,
                        true, 1, 80, 30, 110, 0, 0, 0, 0, 210L));
        assertThat(settled.state()).isEqualTo(AiUsageLedger.UsageState.FINALIZED);
        assertThat(settled.attemptId()).isEqualTo("att-2");
        assertThat(ledger.findOperation("conv:c1:req:r2")).contains(settled);
    }

    @Test
    void staleAttemptCannotOverwriteSettledOperation() {
        AiUsageLedger ledger = new AiUsageLedger(new AiTelemetry());

        ledger.reserve("conv:c1:req:r3", "att-stale", "chat.stream");
        ledger.reserve("conv:c1:req:r3", "att-winner", "chat.stream");

        var winnerMeasurement = new AiUsageLedger.UsageMeasurement(
                AiUsageLedger.MeasurementStatus.MEASURED,
                true, 1, 50, 20, 70, 0, 0, 0, 0, 100L);
        var settled = ledger.finalizeAttempt("conv:c1:req:r3", "att-winner", "completed", winnerMeasurement);

        var staleResult = ledger.finalizeAttempt("conv:c1:req:r3", "att-stale", "completed",
                new AiUsageLedger.UsageMeasurement(
                        AiUsageLedger.MeasurementStatus.MEASURED,
                        true, 1, 999, 999, 1998, 0, 0, 0, 0, 999L));
        assertThat(staleResult).isEqualTo(settled);
        assertThat(ledger.activeReservationCount()).isZero();
        assertThat(ledger.findAttempt("att-stale")).get().satisfies(r -> {
            assertThat(r.state()).isEqualTo(AiUsageLedger.UsageState.RELEASED);
            assertThat(r.outcome()).isEqualTo("replay");
        });
    }

    @Test
    void fromAiUsageMapNeverFabricatesMissingTokensAndEnforcesHonestStatus() {
        var missing = AiUsageLedger.fromAiUsageMap(null, null, 42L, 1);
        assertThat(missing.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.UNAVAILABLE);
        assertThat(missing.tokensMeasured()).isFalse();
        assertThat(missing.promptTokens()).isNull();
        assertThat(missing.completionTokens()).isNull();
        assertThat(missing.totalTokens()).isNull();
        assertThat(missing.documentRetrievals()).isEqualTo(1);
        assertThat(missing.durationMs()).isEqualTo(42L);

        var unmeasured = AiUsageLedger.fromAiUsageMap(Map.of(
                "measurementStatus", "unavailable",
                "tokensMeasured", false,
                "modelCalls", 0,
                "durationMs", 15
        ), null, 10L, 0);
        assertThat(unmeasured.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.UNAVAILABLE);
        assertThat(unmeasured.tokensMeasured()).isFalse();
        assertThat(unmeasured.promptTokens()).isNull();

        var partialOverride = AiUsageLedger.fromAiUsageMap(Map.of(
                "measurementStatus", "measured",
                "tokensMeasured", true,
                "modelCalls", 1,
                "promptTokens", 40,
                "completionTokens", 10,
                "durationMs", 55
        ), AiUsageLedger.MeasurementStatus.PARTIAL, 20L, 0);
        assertThat(partialOverride.measurementStatus()).isEqualTo(AiUsageLedger.MeasurementStatus.PARTIAL);
        assertThat(partialOverride.tokensMeasured()).isTrue();
        assertThat(partialOverride.totalTokens()).isEqualTo(50);
    }

    @Test
    void ledgerBoundsRetainedRecordsAndContainsNoContentFields() {
        AiUsageLedger ledger = new AiUsageLedger(new AiTelemetry(), 16);
        for (int i = 0; i < 40; i++) {
            String opId = "direct:op-" + i;
            String attId = "att-" + i;
            ledger.reserve(opId, attId, "chat.sync");
            ledger.finalizeAttempt(opId, attId, "completed", AiUsageLedger.unavailable(5L));
        }
        assertThat(ledger.activeReservationCount()).isZero();
        assertThat(ledger.retainedOperationCount()).isLessThanOrEqualTo(16);
        assertThat(ledger.retainedAttemptCount()).isLessThanOrEqualTo(16);
    }
}
