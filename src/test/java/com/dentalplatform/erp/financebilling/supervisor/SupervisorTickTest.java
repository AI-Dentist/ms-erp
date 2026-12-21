package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.*;
import com.dentalplatform.erp.financebilling.application.supervisor.notification.SupervisorNotificationPort;
import com.dentalplatform.erp.financebilling.application.supervisor.run.*;
import com.dentalplatform.erp.financebilling.infrastructure.persistence.SupervisorScheduleJdbcAdapter;
import com.dentalplatform.erp.financebilling.infrastructure.supervisor.*;
import com.dentalplatform.erp.shared.domain.exception.ResourceNotFoundException;
import com.dentalplatform.erp.shared.domain.vo.Money;
import com.dentalplatform.erp.support.EmbeddedPostgresSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun.Notification.*;
import static org.assertj.core.api.Assertions.*;

class SupervisorTickTest {
    private static final String ISSUER = "https://synthetic.example.invalid/realms/erp";
    private static final String REQUEST = "Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.";
    private static final Instant START = Instant.parse("2026-11-07T03:00:00Z");
    private JdbcTemplate jdbc;
    private final MutableClock clock = new MutableClock();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicLong debt = new AtomicLong(2);
    private final AtomicLong stock = new AtomicLong(0);
    private final List<UUID> sends = new CopyOnWriteArrayList<>();
    private final List<Signal> sentSignals = new CopyOnWriteArrayList<>();
    private Runnable duringStock = () -> {};
    private Runnable duringSend = () -> {};
    private boolean incomeAvailable = true;
    private SupervisorNotificationPort.Outcome outcome = SupervisorNotificationPort.Outcome.WEBHOOK_ACCEPTED;
    private AnnotationConfigApplicationContext app;
    private String owner;
    private UUID schedule;

    private void database() {
        String url = EmbeddedPostgresSupport.jdbcUrl("postgres");
        String schema = "ticks_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url));
        // pgcrypto is database-wide; keep it in public so every per-test schema can resolve gen_salt.
        admin.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url + "&currentSchema=" + schema + ",public");
        Flyway.configure().dataSource(source).schemas(schema).target("17.1").load().migrate();
        Flyway.configure().dataSource(source).schemas(schema).load().migrate();
        jdbc = new JdbcTemplate(source);
    }

    @BeforeEach
    void createSchedule() {
        database();
        app = start(ISSUER, false);
        owner = user();
        authenticate(owner);
        schedule = lifecycle().create(REQUEST).id();
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (app != null) app.close();
    }

    @Test
    void optInAndTwoWorkersShareOneSlotAndPersistBeforeCallingTransport() throws Exception {
        assertThat(app.getBeansOfType(SupervisorRunSchedule.class)).isEmpty();
        tick();
        assertThat(reads.get()).isZero();
        slot();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        duringStock = () -> { entered.countDown(); await(release); };
        duringSend = () -> {
            try {
                var persisted = history().getFirst();
                assertThat(persisted.eventId()).isEqualTo(sends.getFirst());
                assertThat(persisted.state()).isEqualTo(SupervisorRun.State.COMPLETED);
                assertThat(persisted.results()).hasSize(3);
                assertThat(persisted.notification()).isEqualTo(UNCONFIRMED);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
        try (var other = start(ISSUER, true); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> other.getBean(SupervisorRunSchedule.class).poll());
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var second = threads.submit(this::tick);
                second.get(10, TimeUnit.SECONDS);
                assertThat(reads.get()).isEqualTo(3);
                assertThat(history()).singleElement().satisfies(run -> {
                    assertThat(run.state()).isEqualTo(SupervisorRun.State.EVALUATING);
                    assertThat(run.dueAt()).isEqualTo(START.plusSeconds(900));
                });
                assertThat(sends).isEmpty();
            } finally {
                release.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
        }
        assertThat(history()).singleElement().satisfies(run -> {
            assertThat(run.notification()).isEqualTo(WEBHOOK_ACCEPTED);
            assertThat(sends).containsExactly(run.eventId());
        });
        assertThat(sentSignals).containsExactly(Signal.OVERDUE_DEBT);
    }

    @Test
    void preservesHistoryAcrossRestartAndOnlySendsNewOrChangedDetections() {
        incomeAvailable = false;
        slot(); tick();
        var first = history().getFirst();
        assertThat(first.results()).anySatisfy(result -> {
            assertThat(result.signal()).isEqualTo(Signal.FALLING_INCOME);
            assertThat(result.status().name()).isEqualTo("UNAVAILABLE");
            assertThat(result.recommendation()).isNull();
            assertThat(result.evidence()).isEmpty();
        }).anySatisfy(result -> {
            assertThat(result.signal()).isEqualTo(Signal.OVERDUE_DEBT);
            assertThat(result.recommendation()).isNotBlank();
            assertThat(result.evidence()).containsEntry("amountBs", "42.00");
        });
        restart();
        assertThat(history()).containsExactly(first);
        slot(); tick();
        assertThat(history().getFirst().notification()).isEqualTo(SUPPRESSED_UNCHANGED);
        assertThat(sends).containsExactly(first.eventId());
        stock.set(1);
        slot(); tick();
        assertThat(sentSignals).containsExactly(Signal.OVERDUE_DEBT, Signal.STOCK_SHORTAGE);
        debt.set(-1); // unavailable does not reset the last known detection
        slot(); tick();
        debt.set(2);
        slot(); tick();
        assertThat(history().getFirst().notification()).isEqualTo(SUPPRESSED_UNCHANGED);
        stock.set(0);
        debt.set(0);
        slot(); tick();
        assertThat(history().getFirst().notification()).isEqualTo(NO_DETECTION);
        debt.set(2);
        slot(); tick();
        assertThat(sends).hasSize(3);
        assertThat(history()).hasSize(7);
    }

    @Test
    void neverAutomaticallyRetriesAmbiguousHandoffEvenAfterCrashAndRestart() {
        duringSend = () -> { throw new SimulatedCrash(); };
        slot();
        assertThatThrownBy(this::tick).isInstanceOf(SimulatedCrash.class);
        assertThat(history().getFirst().notification()).isEqualTo(UNCONFIRMED);
        restart();
        duringSend = () -> {};
        tick();
        slot(); tick();
        assertThat(sends).hasSize(1);
        assertThat(history()).extracting(SupervisorRun::notification)
                .containsExactly(SUPPRESSED_UNCHANGED, UNCONFIRMED);
        outcome = SupervisorNotificationPort.Outcome.WEBHOOK_REJECTED;
        debt.set(3);
        slot(); tick();
        assertThat(history().getFirst().notification()).isEqualTo(WEBHOOK_REJECTED);
        outcome = SupervisorNotificationPort.Outcome.DISABLED;
        debt.set(4);
        slot(); tick();
        assertThat(history().getFirst().notification()).isEqualTo(DISABLED);
    }

    @Test
    void abandonedEvidenceIsNotReplayedAndMissedSlotsDoNotTriggerACatchUpBurst() {
        duringStock = () -> { throw new SimulatedCrash(); };
        slot();
        assertThatThrownBy(this::tick).isInstanceOf(SimulatedCrash.class);
        var abandonedId = history().getFirst().eventId();
        restart();
        duringStock = () -> {};
        clock.now.set(START.plusSeconds(3601));
        tick(); tick();
        assertThat(history()).extracting(SupervisorRun::state)
                .containsExactly(SupervisorRun.State.COMPLETED, SupervisorRun.State.ABANDONED);
        assertThat(history().getLast().eventId()).isEqualTo(abandonedId);
        assertThat(sends).containsExactly(history().getFirst().eventId());
    }

    @Test
    void pauseResumeAndCancellationInvalidateInFlightEvaluationWithoutBlockingOnEvidence() throws Exception {
        authenticate(owner);
        assertThat(lifecycle().pause(schedule).status()).isEqualTo(SupervisorSchedule.Status.PAUSED);
        SecurityContextHolder.clearContext();
        slot(); tick();
        assertThat(reads.get()).isZero();
        assertThat(history()).isEmpty();
        authenticate(owner);
        lifecycle().resume(schedule);
        SecurityContextHolder.clearContext();
        for (boolean cancel : List.of(false, true)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            duringStock = () -> { entered.countDown(); await(release); };
            slot();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var running = threads.submit(this::tick);
                try {
                    assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                    threads.submit(() -> {
                        authenticate(owner);
                        if (cancel) lifecycle().cancel(schedule);
                        else {
                            lifecycle().pause(schedule);
                            lifecycle().resume(schedule); // same next_run_at as the worker advanced to
                        }
                    }).get(10, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
                running.get(10, TimeUnit.SECONDS);
            }
            assertThat(history().getFirst().state()).isEqualTo(SupervisorRun.State.SUPERSEDED);
        }
        slot(); tick();
        assertThat(sends).isEmpty();
        assertThat(history()).hasSize(2);
        authenticate(owner);
        assertThat(lifecycle().read(schedule).status()).isEqualTo(SupervisorSchedule.Status.CANCELLED);
    }

    @Test
    void revalidatesLocalRoleSubjectAndIssuerAndHistoryDoesNotLeakAcrossOwners() {
        authenticate(user());
        assertThatThrownBy(() -> historyService().latest(schedule)).isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("El monitoreo no existe");
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> historyService().latest(schedule))
                .isInstanceOf(org.springframework.security.authentication.AuthenticationCredentialsNotFoundException.class);
        try (var other = start(ISSUER + "-replacement", false)) {
            slot();
            other.getBean(SupervisorRunWorker.class).tick();
            assertThat(reads.get()).isZero();
            assertThat(history()).isEmpty();
        }
        SecurityContextHolder.clearContext();
        duringStock = () -> role("CAJERO");
        tick();
        assertThat(sends).isEmpty();
        authenticate(owner);
        assertThatThrownBy(() -> historyService().latest(schedule)).isInstanceOf(AccessDeniedException.class);
        role("ADMIN");
        assertThat(history()).singleElement().satisfies(run ->
                assertThat(run.state()).isEqualTo(SupervisorRun.State.SUPERSEDED));
        jdbc.update("UPDATE usuarios SET keycloak_id = ? WHERE keycloak_id = ?", owner + "-new", owner);
        SecurityContextHolder.clearContext();
        slot(); tick();
        assertThat(reads.get()).isEqualTo(3);
        authenticate(owner + "-new");
        assertThatThrownBy(() -> historyService().latest(schedule)).isInstanceOf(ResourceNotFoundException.class);
    }

    private AnnotationConfigApplicationContext start(String issuer, boolean enable) {
        var ctx = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(ctx,
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + issuer,
                "erp.supervisor.schedule.enabled=" + enable);
        ctx.register(Security.class, SupervisorScheduleLifecycle.class, SupervisorScheduleAuthorization.class,
                SupervisorScheduleJdbcAdapter.class, SupervisorRunJdbcAdapter.class, SupervisorRunWorker.class,
                SupervisorRunConfiguration.class, SupervisorRunHistory.class, SupervisorRunSchedule.class);
        ctx.registerBean(Clock.class, () -> clock);
        ctx.registerBean(JdbcTemplate.class, () -> jdbc);
        ctx.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(jdbc.getDataSource()));
        ctx.registerBean(DebtReadPort.class, () -> date -> {
            countRead();
            long count = debt.get();
            return count < 0 ? Optional.empty() : Optional.of(new DebtSnapshot(count, Money.of(count == 0 ? "0" : "42")));
        });
        ctx.registerBean(IncomeReadPort.class, () -> periods -> {
            countRead();
            return incomeAvailable ? Optional.of(new IncomeTotals(Money.of("100"), Money.of("80"))) : Optional.empty();
        });
        ctx.registerBean(StockReadPort.class, () -> instant -> {
            countRead();
            duringStock.run();
            return Optional.of(new StockSnapshot(stock.get()));
        });
        ctx.registerBean(SupervisorNotificationPort.class, () -> (event, decision) -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            sends.add(event);
            sentSignals.addAll(decision.findings().stream().map(f -> f.signal()).toList());
            duringSend.run();
            return outcome;
        });
        ctx.refresh();
        return ctx;
    }

    private void countRead() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        reads.incrementAndGet();
    }

    private void restart() { app.close(); app = start(ISSUER, false); }
    private void tick() { app.getBean(SupervisorRunWorker.class).tick(); }
    private void slot() { clock.now.updateAndGet(t -> t.plusSeconds(900)); }
    private SupervisorScheduleLifecycle lifecycle() { return app.getBean(SupervisorScheduleLifecycle.class); }
    private SupervisorRunHistory historyService() { return app.getBean(SupervisorRunHistory.class); }
    private List<SupervisorRun> history() {
        var previous = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
        try {
            authenticate(owner);
            return historyService().latest(schedule);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void role(String role) {
        jdbc.update("UPDATE usuarios SET rol_id = (SELECT id FROM roles WHERE codigo = ?) WHERE keycloak_id = ?", role, owner);
    }

    private String user() {
        String name = "tick-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO usuarios (username, keycloak_id, email, nombre_completo, activo, rol_id)
                SELECT ?, ?, ?, 'Synthetic', true, id FROM roles WHERE codigo = 'ADMIN'
                """, name, name, name + "@example.invalid");
        return name;
    }

    private static void authenticate(String subject) {
        var jwt = Jwt.withTokenValue("synthetic-tick").header("alg", "RS256").issuer(ISSUER).subject(subject).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static final class SimulatedCrash extends Error { }
    private static final class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(START);
        @Override public Instant instant() { return now.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    }

    @EnableTransactionManagement
    @EnableMethodSecurity
    static class Security { }
}
