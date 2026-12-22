package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase;
import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Finding;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.infrastructure.persistence.MonitoreoNegocioJdbcAdapter;
import com.dentalplatform.erp.shared.domain.vo.Money;
import com.dentalplatform.erp.support.EmbeddedPostgresSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status.*;
import static com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal.*;
import static org.assertj.core.api.Assertions.assertThat;

class SupervisorFinanceEvidenceTest {
    // Still November 7 in Bolivia. Both the database session and UTC are already on November 8.
    private static final Instant RUN = Instant.parse("2026-11-08T03:00:00Z");
    private static final LocalDate CUTOFF = LocalDate.parse("2026-11-07");
    private static final IncomePeriods PERIODS = new IncomePeriods(CUTOFF.minusDays(14), CUTOFF.minusDays(7), CUTOFF);
    private static final SupervisorObjective FINANCE = new SupervisorObjective(15, Set.of(OVERDUE_DEBT, FALLING_INCOME));

    private JdbcTemplate jdbc;

    @BeforeEach
    void createSyntheticSchema() {
        jdbc = isolatedSchema();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__init_erp_schema.sql"))
                .execute(jdbc.getDataSource());
        jdbc.update("INSERT INTO roles(codigo, nombre) VALUES ('TEST', 'Synthetic role')");
        jdbc.update("""
                INSERT INTO usuarios(rol_id, username, email, nombre_completo)
                SELECT id, 'fixture', 'fixture@example.invalid', 'Synthetic cashier' FROM roles WHERE codigo = 'TEST'
                """);
        jdbc.update("""
                INSERT INTO pacientes(ci_nit, nombres, apellidos, telefono_whatsapp, activo)
                VALUES ('synthetic', 'Synthetic', 'Patient', 'not-a-phone', false)
                """);
    }

    @Test
    void usesOverduePredicatesAndGrossIncomeAtBoliviaMidnights() {
        UUID pending = order("PENDIENTE");
        UUID partial = order("PARCIAL");
        installment(pending, 1, "PENDIENTE", "2026-11-06", "100.10");
        installment(partial, 1, "PENDIENTE", "2026-10-30", "50.15");
        installment(pending, 2, "PENDIENTE", "2026-11-07", "900.00");
        installment(pending, 3, "PENDIENTE", "2026-11-08", "900.00");
        installment(pending, 4, "PAGADA", "2026-11-06", "900.00");
        installment(pending, 5, "VENCIDA", "2026-11-06", "900.00");
        installment(order("PAGADO"), 1, "PENDIENTE", "2026-11-06", "900.00");
        installment(order("ANULADO"), 1, "PENDIENTE", "2026-11-06", "900.00");

        movement("INGRESO", "EFECTIVO", "2026-10-24T03:59:59.999999Z", "900.00");
        movement("INGRESO", "EFECTIVO", "2026-10-24T04:00:00Z", "120.25");
        movement("INGRESO", "QR_PAGOFACIL", "2026-10-31T03:59:59.999999Z", "80.00");
        movement("INGRESO", "TRANSFERENCIA", "2026-10-31T04:00:00Z", "60.24");
        movement("INGRESO", "EFECTIVO", "2026-11-07T03:59:59.999999Z", "40.00");
        movement("INGRESO", "EFECTIVO", "2026-11-07T04:00:00Z", "900.00");
        movement("EGRESO", "EFECTIVO", "2026-11-06T04:00:00Z", "900.00");
        movement("EGRESO", "EFECTIVO", null, "900.00");

        var decision = decide(jdbc);

        assertThat(decision.evaluatedAt()).isEqualTo(RUN);
        assertThat(decision.shouldNotify()).isTrue();
        assertThat(decision.findings()).containsExactly(
                new Finding(OVERDUE_DEBT, DETECTED,
                        Optional.of(new DebtEvidence(CUTOFF, new DebtSnapshot(2, Money.of("150.25")))),
                        "2 cuotas vencidas por Bs 150.25.", Optional.of(
                        "Revisá la cartera vencida y priorizá su seguimiento según las políticas de cobranza.")),
                new Finding(FALLING_INCOME, DETECTED,
                        Optional.of(new IncomeEvidence(PERIODS, new IncomeTotals(Money.of("100.24"), Money.of("200.25")))),
                        "Ingresos de 2026-10-31 a 2026-11-06: Bs 100.24; de 2026-10-24 a 2026-10-30: Bs 200.25; disminución: Bs 100.01.",
                        Optional.of("Contrastá la facturación y los cobros de ambos períodos antes de atribuir causas.")));
        assertThat(decide(jdbc)).isEqualTo(decision);
    }

    @Test
    void anAvailableEmptyLedgerProducesVerifiedZeros() {
        var decision = decide(jdbc);

        assertThat(decision.shouldNotify()).isFalse();
        assertThat(decision.findings()).containsExactly(
                new Finding(OVERDUE_DEBT, NOT_DETECTED,
                        Optional.of(new DebtEvidence(CUTOFF, new DebtSnapshot(0, Money.zero()))),
                        "0 cuotas vencidas por Bs 0.00.", Optional.empty()),
                new Finding(FALLING_INCOME, NOT_DETECTED,
                        Optional.of(new IncomeEvidence(PERIODS, new IncomeTotals(Money.zero(), Money.zero()))),
                        "Ingresos de 2026-10-31 a 2026-11-06: Bs 0.00; de 2026-10-24 a 2026-10-30: Bs 0.00.", Optional.empty()));
    }

    @Test
    void anUndatedIncomeRowPreventsVerificationOfBothPeriodsWithoutHidingDebt() {
        installment(order("PENDIENTE"), 1, "PENDIENTE", "2026-11-06", "5.00");
        movement("INGRESO", "EFECTIVO", "2026-10-24T04:00:00Z", "100.00");
        movement("INGRESO", "EFECTIVO", "2026-10-31T04:00:00Z", "50.00");
        movement("INGRESO", "EFECTIVO", null, "80.00");

        var decision = decide(jdbc);

        assertThat(decision.shouldNotify()).isTrue();
        assertThat(decision.findings()).containsExactly(
                new Finding(OVERDUE_DEBT, DETECTED,
                        Optional.of(new DebtEvidence(CUTOFF, new DebtSnapshot(1, Money.of("5.00")))),
                        "1 cuotas vencidas por Bs 5.00.", Optional.of(
                        "Revisá la cartera vencida y priorizá su seguimiento según las políticas de cobranza.")),
                unavailableIncome());
    }

    @Test
    void unavailableRelationsDoNotProduceHealthyFindingsOrLeakSourceErrors() {
        var decision = decide(isolatedSchema());

        assertThat(decision.shouldNotify()).isFalse();
        assertThat(decision.findings()).containsExactly(
                new Finding(OVERDUE_DEBT, UNAVAILABLE, Optional.empty(),
                        "No hay datos de cartera suficientes para evaluar la deuda vencida.", Optional.empty()),
                unavailableIncome());
    }

    private static Finding unavailableIncome() {
        return new Finding(FALLING_INCOME, UNAVAILABLE, Optional.empty(),
                "No hay datos de ingresos completos para ambos períodos.", Optional.empty());
    }

    private static BusinessSupervisorUseCase.Decision decide(JdbcTemplate jdbc) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(JdbcTemplate.class, () -> jdbc);
            // Keep component discovery, but do not start ERP infrastructure or any external services.
            var scanner = new ClassPathBeanDefinitionScanner(context);
            var debt = new AssignableTypeFilter(DebtReadPort.class);
            var income = new AssignableTypeFilter(IncomeReadPort.class);
            scanner.addExcludeFilter((metadata, factory) -> !debt.match(metadata, factory) && !income.match(metadata, factory));
            scanner.scan(MonitoreoNegocioJdbcAdapter.class.getPackageName());
            context.refresh();
            return new BusinessSupervisorUseCase(context.getBean(DebtReadPort.class), context.getBean(IncomeReadPort.class),
                    evaluatedAt -> { throw new AssertionError("Unrequested stock read"); }).decide(FINANCE, RUN);
        }
    }

    private static JdbcTemplate isolatedSchema() {
        String url = EmbeddedPostgresSupport.jdbcUrl("postgres");
        String schema = "supervisor_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url));
        // Install pgcrypto in public before V1 runs, so it never lands in (and vanishes with) this schema and
        // later test classes can still resolve gen_salt. Do not add public to the search path: the
        // "unavailable" test must not see tables another test class migrated into public.
        admin.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        return new JdbcTemplate(new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?")
                + "currentSchema=" + schema + "&options=-c%20timezone%3DPacific%2FAuckland"));
    }

    private UUID order(String state) {
        return jdbc.queryForObject("""
                INSERT INTO ordenes_cobro(paciente_id, monto_subtotal_bs, monto_total_bs, saldo_pendiente_bs, estado)
                SELECT id, 1500, 1500, 1000, ? FROM pacientes WHERE ci_nit = 'synthetic' RETURNING id
                """, UUID.class, state);
    }

    private void installment(UUID order, int number, String state, String due, String amount) {
        jdbc.update("""
                INSERT INTO cuotas_pago(orden_cobro_id, numero_cuota, estado, fecha_vencimiento, monto_cuota_bs)
                VALUES (?, ?, ?, ?::date, ?::numeric)
                """, order, number, state, due, amount);
    }

    private void movement(String type, String method, String instant, String amount) {
        jdbc.update("""
                INSERT INTO movimientos_caja(usuario_cajero_id, tipo_movimiento, categoria, metodo_pago,
                                              monto_bs, descripcion, fecha_movimiento)
                SELECT id, ?, 'synthetic', ?, ?::numeric, 'Not supervisor evidence', ?::timestamptz
                FROM usuarios WHERE username = 'fixture'
                """, type, method, amount, instant);
    }
}
