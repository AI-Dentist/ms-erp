package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.shared.domain.vo.Money;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;

import static com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status.*;
import static com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal.*;
import static org.assertj.core.api.Assertions.assertThat;

class BusinessSupervisorUseCaseTest {
    // November 7, 23:00 in Bolivia, but November 8 in UTC.
    private static final Instant RUN = Instant.parse("2026-11-08T03:00:00Z");
    private static final LocalDate CUTOFF = LocalDate.parse("2026-11-07");
    private static final IncomePeriods PERIODS = new IncomePeriods(CUTOFF.minusDays(14), CUTOFF.minusDays(7), CUTOFF);

    @Test
    void theAgreedObjectiveProducesThreeIndependentFactualFindings() {
        var debt = new DebtSnapshot(2, Money.of("150.25"));
        var income = new IncomeTotals(Money.of("999.99"), Money.of("1000.00"));
        var stock = new StockSnapshot(3);
        var useCase = new BusinessSupervisorUseCase(cutoff -> {
            assertThat(cutoff).isEqualTo(CUTOFF);
            return Optional.of(debt);
        }, periods -> {
            assertThat(periods).isEqualTo(PERIODS);
            return Optional.of(income);
        }, asOf -> {
            assertThat(asOf).isEqualTo(RUN);
            return Optional.of(stock);
        });

        var result = useCase.decide(SupervisorObjective.parse(SupervisorObjectiveTest.AGREED), RUN);

        assertThat(result.evaluatedAt()).isEqualTo(RUN);
        assertThat(result.shouldNotify()).isTrue();
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::signal)
                .containsExactly(OVERDUE_DEBT, FALLING_INCOME, STOCK_SHORTAGE);
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::status)
                .containsExactly(DETECTED, DETECTED, DETECTED);
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::evidence)
                .containsExactly(Optional.of(new DebtEvidence(CUTOFF, debt)),
                        Optional.of(new IncomeEvidence(PERIODS, income)), Optional.of(new StockEvidence(RUN, stock)));
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::message).containsExactly(
                "2 cuotas vencidas por Bs 150.25.",
                "Ingresos de 2026-10-31 a 2026-11-06: Bs 999.99; de 2026-10-24 a 2026-10-30: Bs 1000.00; disminución: Bs 0.01.",
                "3 tipos de insumo con existencias iguales o inferiores al mínimo.");
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::recommendation).containsExactly(
                Optional.of("Revisá la cartera vencida y priorizá su seguimiento según las políticas de cobranza."),
                Optional.of("Contrastá la facturación y los cobros de ambos períodos antes de atribuir causas."),
                Optional.of("Verificá los conteos y los mínimos en inventario antes de planificar la reposición."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.00", "0.01"})
    void confirmedZerosAndEqualOrRisingIncomeAreNotAlerts(String currentTotal) {
        var useCase = new BusinessSupervisorUseCase(cutoff -> Optional.of(new DebtSnapshot(0, Money.zero())),
                periods -> Optional.of(new IncomeTotals(Money.of(currentTotal), Money.zero())),
                asOf -> Optional.of(new StockSnapshot(0)));
        var result = useCase.decide(new SupervisorObjective(15, Set.of(OVERDUE_DEBT, FALLING_INCOME, STOCK_SHORTAGE)), RUN);

        assertThat(result.shouldNotify()).isFalse();
        assertThat(result.findings()).allSatisfy(finding -> {
            assertThat(finding.status()).isEqualTo(NOT_DETECTED);
            assertThat(finding.evidence()).isPresent();
            assertThat(finding.recommendation()).isEmpty();
        });
    }

    @Test
    void unavailableStockDoesNotHideAnIndependentDebtFindingOrReadUnrequestedIncome() {
        var useCase = new BusinessSupervisorUseCase(cutoff -> Optional.of(new DebtSnapshot(1, Money.of("5"))),
                periods -> { throw new AssertionError("Unrequested income read"); }, asOf -> Optional.empty());
        var result = useCase.decide(new SupervisorObjective(15, Set.of(STOCK_SHORTAGE, OVERDUE_DEBT)), RUN);

        assertThat(result.shouldNotify()).isTrue();
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::signal)
                .containsExactly(OVERDUE_DEBT, STOCK_SHORTAGE);
        assertThat(result.findings()).extracting(BusinessSupervisorUseCase.Finding::status)
                .containsExactly(DETECTED, UNAVAILABLE);
        assertThat(result.findings().getLast().message()).isEqualTo("No hay datos de inventario suficientes para evaluar faltantes.");
        assertThat(result.findings().getLast().evidence()).isEmpty();
    }

    @Test
    void missingIncomeCoverageDoesNotLookHealthyAndNoUnrequestedPortsAreCalled() {
        var useCase = new BusinessSupervisorUseCase(cutoff -> { throw new AssertionError("Unrequested debt read"); },
                periods -> Optional.empty(), asOf -> { throw new AssertionError("Unrequested stock read"); });
        var result = useCase.decide(new SupervisorObjective(15, Set.of(FALLING_INCOME)), RUN);

        assertThat(result.shouldNotify()).isFalse();
        assertThat(result.findings()).singleElement().satisfies(finding -> {
            assertThat(finding.signal()).isEqualTo(FALLING_INCOME);
            assertThat(finding.status()).isEqualTo(UNAVAILABLE);
            assertThat(finding.message()).isEqualTo("No hay datos de ingresos completos para ambos períodos.");
            assertThat(finding.evidence()).isEmpty();
        });
    }

    @Test
    void unavailableDebtIsNotAConfirmedZero() {
        var useCase = new BusinessSupervisorUseCase(cutoff -> Optional.empty(),
                periods -> { throw new AssertionError("Unrequested income read"); },
                asOf -> { throw new AssertionError("Unrequested stock read"); });
        var result = useCase.decide(new SupervisorObjective(15, Set.of(OVERDUE_DEBT)), RUN);

        assertThat(result.shouldNotify()).isFalse();
        assertThat(result.findings()).singleElement().satisfies(finding -> {
            assertThat(finding.status()).isEqualTo(UNAVAILABLE);
            assertThat(finding.message()).isEqualTo("No hay datos de cartera suficientes para evaluar la deuda vencida.");
            assertThat(finding.evidence()).isEmpty();
        });
    }
}
