package com.dentalplatform.erp.financebilling.application.supervisor;

import com.dentalplatform.erp.shared.domain.vo.Money;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/** Aggregate read contracts; empty means evidence could not be verified, not a verified zero. */
public final class SupervisorEvidence {
    private SupervisorEvidence() { }

    @FunctionalInterface
    public interface DebtReadPort {
        /** Pending installments due strictly before cutoff, on pending or partial orders only. */
        Optional<DebtSnapshot> readOverdue(LocalDate cutoff);
    }

    @FunctionalInterface
    public interface IncomeReadPort {
        /** Gross posted cash income, only when both date ranges have complete coverage. */
        Optional<IncomeTotals> readIncome(IncomePeriods periods);
    }

    @FunctionalInterface
    public interface StockReadPort {
        /** Fresh MS3 aggregate: distinct monitored item types at or below their minimum. */
        Optional<StockSnapshot> readShortages(Instant evaluatedAt);
    }

    public record DebtSnapshot(long overdueInstallments, Money overdueAmount) {
        public DebtSnapshot {
            Objects.requireNonNull(overdueAmount);
            if (overdueInstallments < 0 || (overdueInstallments == 0 && !overdueAmount.isZero())) {
                throw new IllegalArgumentException("Inconsistent overdue debt aggregate");
            }
        }
    }

    /** Consecutive half-open local-date ranges in America/La_Paz, split at currentStart. */
    public record IncomePeriods(LocalDate baselineStart, LocalDate currentStart, LocalDate endExclusive) { }

    public record IncomeTotals(Money current, Money baseline) {
        public IncomeTotals {
            Objects.requireNonNull(current);
            Objects.requireNonNull(baseline);
        }
    }

    public record StockSnapshot(long shortageTypes) {
        public StockSnapshot {
            if (shortageTypes < 0) {
                throw new IllegalArgumentException("Negative stock shortage count");
            }
        }
    }

    public sealed interface Evidence permits DebtEvidence, IncomeEvidence, StockEvidence { }
    public record DebtEvidence(LocalDate cutoff, DebtSnapshot snapshot) implements Evidence { }
    public record IncomeEvidence(IncomePeriods periods, IncomeTotals totals) implements Evidence { }
    public record StockEvidence(Instant evaluatedAt, StockSnapshot snapshot) implements Evidence { }
}
