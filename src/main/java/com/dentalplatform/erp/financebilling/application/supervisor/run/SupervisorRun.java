package com.dentalplatform.erp.financebilling.application.supervisor.run;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Finding;
import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Owner-visible history: aggregate evidence only, without identity, credentials or destinations. */
public record SupervisorRun(UUID eventId, Instant dueAt, Instant evaluatedAt, State state,
                            List<Result> results, Notification notification) {
    public SupervisorRun { results = List.copyOf(results); }

    public enum State { EVALUATING, COMPLETED, SUPERSEDED, ABANDONED, FAILED }
    public enum Notification {
        NOT_ATTEMPTED, SUPPRESSED_UNCHANGED, NO_DETECTION,
        DISABLED, NOT_CONFIGURED, INVALID_DECISION, WEBHOOK_ACCEPTED, WEBHOOK_REJECTED, UNCONFIRMED
    }

    public record Result(Signal signal, Status status, String message, String recommendation,
                         Map<String, String> evidence) {
        public Result { evidence = Map.copyOf(evidence); }

        static Result from(Finding finding) {
            var facts = switch (finding.evidence().orElse(null)) {
                case DebtEvidence e -> Map.of("cutoff", e.cutoff().toString(),
                        "count", Long.toString(e.snapshot().overdueInstallments()),
                        "amountBs", e.snapshot().overdueAmount().amount().toPlainString());
                case IncomeEvidence e -> Map.of("baselineStart", e.periods().baselineStart().toString(),
                        "currentStart", e.periods().currentStart().toString(),
                        "endExclusive", e.periods().endExclusive().toString(),
                        "currentBs", e.totals().current().amount().toPlainString(),
                        "baselineBs", e.totals().baseline().amount().toPlainString());
                case StockEvidence e -> Map.of("count", Long.toString(e.snapshot().shortageTypes()));
                case null -> Map.<String, String>of();
            };
            return new Result(finding.signal(), finding.status(), finding.message(),
                    finding.recommendation().orElse(null), facts);
        }

        List<String> detectionValues() {
            return switch (signal) {
                case OVERDUE_DEBT -> List.of(evidence.get("count"), evidence.get("amountBs"));
                case FALLING_INCOME -> List.of(evidence.get("currentBs"), evidence.get("baselineBs"));
                case STOCK_SHORTAGE -> List.of(evidence.get("count"));
            };
        }
    }
}
