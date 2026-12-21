package com.dentalplatform.erp.financebilling.application.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Evaluates one run. No client identity, scheduler, history, or delivery is owned here. */
public final class BusinessSupervisorUseCase {
    private static final ZoneId BOLIVIA = ZoneId.of("America/La_Paz");
    private static final int WINDOW_DAYS = 7;

    private final DebtReadPort debt;
    private final IncomeReadPort income;
    private final StockReadPort stock;

    public BusinessSupervisorUseCase(DebtReadPort debt, IncomeReadPort income, StockReadPort stock) {
        this.debt = Objects.requireNonNull(debt);
        this.income = Objects.requireNonNull(income);
        this.stock = Objects.requireNonNull(stock);
    }

    public Decision decide(SupervisorObjective objective, Instant evaluatedAt) {
        LocalDate cutoff = LocalDate.ofInstant(evaluatedAt, BOLIVIA);
        List<Finding> findings = Arrays.stream(Signal.values()).filter(objective.signals()::contains)
                .map(signal -> switch (signal) {
                    case OVERDUE_DEBT -> checkDebt(cutoff);
                    case FALLING_INCOME -> checkIncome(cutoff);
                    case STOCK_SHORTAGE -> checkStock(evaluatedAt);
                }).toList();
        return new Decision(evaluatedAt, findings);
    }

    private Finding checkDebt(LocalDate cutoff) {
        return debt.readOverdue(cutoff).map(snapshot -> observed(Signal.OVERDUE_DEBT,
                new DebtEvidence(cutoff, snapshot), snapshot.overdueInstallments() > 0,
                snapshot.overdueInstallments() + " cuotas vencidas por " + snapshot.overdueAmount() + ".",
                "Revisá la cartera vencida y priorizá su seguimiento según las políticas de cobranza."))
                .orElseGet(() -> unavailable(Signal.OVERDUE_DEBT,
                        "No hay datos de cartera suficientes para evaluar la deuda vencida."));
    }

    private Finding checkIncome(LocalDate cutoff) {
        var periods = new IncomePeriods(cutoff.minusDays(2L * WINDOW_DAYS), cutoff.minusDays(WINDOW_DAYS), cutoff);
        return income.readIncome(periods).map(totals -> compareIncome(periods, totals))
                .orElseGet(() -> unavailable(Signal.FALLING_INCOME,
                        "No hay datos de ingresos completos para ambos períodos."));
    }

    private Finding compareIncome(IncomePeriods periods, IncomeTotals totals) {
        boolean falling = totals.baseline().isGreaterThan(totals.current());
        String comparison = "Ingresos de " + periods.currentStart() + " a " + periods.endExclusive().minusDays(1)
                + ": " + totals.current() + "; de " + periods.baselineStart() + " a " + periods.currentStart().minusDays(1)
                + ": " + totals.baseline();
        String difference = falling ? "; disminución: " + totals.baseline().minus(totals.current()) : "";
        return observed(Signal.FALLING_INCOME, new IncomeEvidence(periods, totals), falling,
                comparison + difference + ".",
                "Contrastá la facturación y los cobros de ambos períodos antes de atribuir causas.");
    }

    private Finding checkStock(Instant evaluatedAt) {
        return stock.readShortages(evaluatedAt).map(snapshot -> observed(Signal.STOCK_SHORTAGE,
                new StockEvidence(evaluatedAt, snapshot), snapshot.shortageTypes() > 0,
                snapshot.shortageTypes() + " tipos de insumo con existencias iguales o inferiores al mínimo.",
                "Verificá los conteos y los mínimos en inventario antes de planificar la reposición."))
                .orElseGet(() -> unavailable(Signal.STOCK_SHORTAGE,
                        "No hay datos de inventario suficientes para evaluar faltantes."));
    }

    private static Finding observed(Signal signal, Evidence evidence, boolean detected, String message,
                                    String recommendation) {
        return new Finding(signal, detected ? Status.DETECTED : Status.NOT_DETECTED, Optional.of(evidence), message,
                detected ? Optional.of(recommendation) : Optional.empty());
    }

    private static Finding unavailable(Signal signal, String message) {
        return new Finding(signal, Status.UNAVAILABLE, Optional.empty(), message, Optional.empty());
    }

    public enum Status { DETECTED, NOT_DETECTED, UNAVAILABLE }

    public record Decision(Instant evaluatedAt, List<Finding> findings) {
        public Decision {
            findings = List.copyOf(findings);
        }

        /** An alert candidate, not a delivery event or authorization to send. */
        public boolean shouldNotify() {
            return findings.stream().anyMatch(finding -> finding.status() == Status.DETECTED);
        }
    }

    public record Finding(Signal signal, Status status, Optional<Evidence> evidence, String message,
                          Optional<String> recommendation) { }
}
