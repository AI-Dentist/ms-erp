package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.*;
import com.dentalplatform.erp.financebilling.infrastructure.persistence.SupervisorScheduleJdbcAdapter;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;
import com.dentalplatform.erp.shared.domain.exception.ResourceNotFoundException;
import com.dentalplatform.erp.support.EmbeddedPostgresSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.Status.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SupervisorLifecycleTest {
    private static final String ISSUER = "https://synthetic.example.invalid/realms/erp";
    private static final String OWNER = "subject-owner";
    private static final String REQUEST = "Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.";
    private static final Instant START = Instant.parse("2026-11-07T03:00:00Z");
    private static JdbcTemplate jdbc;
    private static UUID ownerId;
    private AnnotationConfigApplicationContext context;
    private SupervisorScheduleLifecycle lifecycle;
    private Clock clock;

    @BeforeAll
    static void upgradeFromV17() {
        String url = EmbeddedPostgresSupport.jdbcUrl("postgres");
        String schema = "lifecycle_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url));
        // pgcrypto is database-wide; keep it in public so test-class order cannot hide gen_salt.
        admin.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + "&currentSchema=" + schema + ",public");
        Flyway.configure().dataSource(dataSource).schemas(schema).target("17").load().migrate();
        // Pin the V17 -> V17.1 step itself; later supervisor migrations (V17.2) are applied afterwards.
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).target("17.1").load();
        var applied = flyway.migrate();
        assertThat(applied.migrations).extracting(m -> m.version).containsExactly("17.1");
        flyway = Flyway.configure().dataSource(dataSource).schemas(schema).load();
        flyway.migrate();
        assertThat(flyway.info().current().getVersion()).isLessThan(MigrationVersion.fromVersion("18"));
        flyway.validate();
        jdbc = new JdbcTemplate(dataSource);
        ownerId = user("owner", OWNER, true, "ADMIN");
        user("other-admin", "subject-other", true, "ADMIN");
        user("unlinked", null, true, "ADMIN");
        user("inactive", "subject-inactive", false, "ADMIN");
        user("cashier", "subject-cashier", true, "CAJERO");
    }

    @BeforeEach
    void startProxiedUseCases() {
        jdbc.update("DELETE FROM supervisor_schedules");
        jdbc.update("UPDATE usuarios SET activo = true, keycloak_id = ? WHERE id = ?", OWNER, ownerId);
        clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        startContextWithoutReset();
        jwt(ISSUER, OWNER, "owner", "ROLE_ADMIN");
    }

    private void startContextWithoutReset() {
        context = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER);
        context.register(Security.class, SupervisorScheduleLifecycle.class, SupervisorScheduleAuthorization.class,
                SupervisorScheduleJdbcAdapter.class);
        context.registerBean(Clock.class, () -> clock);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(jdbc.getDataSource()));
        context.refresh();
        lifecycle = context.getBean(SupervisorScheduleLifecycle.class);
    }

    @AfterEach
    void closeContext() {
        SecurityContextHolder.clearContext();
        if (context != null) context.close();
    }

    @Test
    void storesTypedObjectiveAndTransitionsWithServerTimeAndTerminalCancellation() {
        assertThatThrownBy(() -> lifecycle.create("Monitorea mi negocio"))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessage("Indicá cada cuántos minutos monitorear y qué señales vigilar por Telegram");
        assertThat(count()).isZero();
        var created = lifecycle.create(REQUEST);
        assertThat(created.objective()).isEqualTo(SupervisorObjective.parse(REQUEST));
        assertThat(created.status()).isEqualTo(ACTIVE);
        assertThat(created.nextRunAt()).isEqualTo(START.plusSeconds(900));
        assertThat(lifecycle.read(created.id())).isEqualTo(created);

        var paused = lifecycle.pause(created.id());
        assertThat(paused.status()).isEqualTo(PAUSED);
        assertThat(paused.nextRunAt()).isNull();
        assertThat(lifecycle.pause(created.id())).isEqualTo(paused);
        when(clock.instant()).thenReturn(START.plusSeconds(3000));
        var resumed = lifecycle.resume(created.id());
        assertThat(resumed.status()).isEqualTo(ACTIVE);
        assertThat(resumed.nextRunAt()).isEqualTo(START.plusSeconds(3900));
        when(clock.instant()).thenReturn(START.plusSeconds(4000));
        assertThat(lifecycle.resume(created.id())).isEqualTo(resumed);
        lifecycle.pause(created.id());
        var cancelled = lifecycle.cancel(created.id());
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.nextRunAt()).isNull();
        assertThat(lifecycle.cancel(created.id())).isEqualTo(cancelled);
        assertThatThrownBy(() -> lifecycle.resume(created.id())).isInstanceOf(BusinessRuleException.class)
                .hasMessage("El monitoreo cancelado no puede modificarse");
        assertThatThrownBy(() -> lifecycle.pause(created.id())).isInstanceOf(BusinessRuleException.class)
                .hasMessage("El monitoreo cancelado no puede modificarse");
        assertThat(lifecycle.read(created.id())).isEqualTo(cancelled);
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void deduplicatesCanonicalObjectivesWhileActiveOrPausedButNotAfterCancellation() {
        var created = lifecycle.create(REQUEST);
        String reordered = "Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectas falta de insumos, deudas vencidas o disminucion de ingresos";
        assertDuplicate(reordered, created);
        assertDuplicate(reordered, lifecycle.pause(created.id()));
        lifecycle.cancel(created.id());
        assertThat(lifecycle.create(reordered).id()).isNotEqualTo(created.id());
        assertThat(lifecycle.read(created.id()).status()).isEqualTo(CANCELLED);
        assertThat(count()).isEqualTo(2);
    }

    @Test
    void deniesNonJwtWrongIssuerAndUnlinkedInactiveOrNonAdminActors() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "owner", null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
        denied();
        jwt(ISSUER, OWNER, "owner", "ROLE_CAJERO");
        denied();
        jwt(ISSUER + "-other", OWNER, "owner", "ROLE_ADMIN");
        denied();
        jwt(ISSUER, OWNER.toUpperCase(java.util.Locale.ROOT), "owner", "ROLE_ADMIN");
        denied();
        jwt(ISSUER, "subject-unlinked", "unlinked", "ROLE_ADMIN");
        denied();
        jwt(ISSUER, "subject-inactive", "inactive", "ROLE_ADMIN");
        denied();
        jwt(ISSUER, "subject-cashier", "cashier", "ROLE_ADMIN");
        denied();
    }

    @Test
    void bindsEveryOperationAndSchedulerRevalidationToTheOriginalOwner() {
        var original = lifecycle.create(REQUEST);
        var binding = new SupervisorSchedule.OwnerBinding(ownerId, ISSUER, OWNER);
        jwt(ISSUER, "subject-other", "owner", "ROLE_ADMIN");
        assertMissing(original.id());
        jwt(ISSUER, OWNER, "ignored-username", "ROLE_ADMIN");
        assertThat(lifecycle.read(original.id())).isEqualTo(original);
        SecurityContextHolder.clearContext();
        assertThat(revalidate(binding)).isTrue();
        jdbc.update("UPDATE usuarios SET activo = false WHERE id = ?", ownerId);
        assertThat(revalidate(binding)).isFalse();
        jwt(ISSUER, OWNER, "owner", "ROLE_ADMIN");
        assertThatThrownBy(() -> lifecycle.read(original.id())).isInstanceOf(AccessDeniedException.class);
        jdbc.update("UPDATE usuarios SET activo = true, keycloak_id = 'replacement-subject' WHERE id = ?", ownerId);
        assertThat(revalidate(binding)).isFalse();
        jwt(ISSUER, "replacement-subject", "owner", "ROLE_ADMIN");
        assertMissing(original.id());
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void persistedOwnerCannotResumeAfterLocalRoleRevocation() {
        var added = lifecycle.create(REQUEST);
        var paused = lifecycle.pause(added.id());
        closeContext();
        startContextWithoutReset();
        jwt(ISSUER, OWNER, "unrelated", "ROLE_ADMIN");
        assertThat(lifecycle.read(added.id())).isEqualTo(paused);
        var binding = new SupervisorSchedule.OwnerBinding(ownerId, ISSUER, OWNER);
        assertThat(revalidate(binding)).isTrue();
        try {
            jdbc.update("UPDATE usuarios SET rol_id = (SELECT id FROM roles WHERE codigo = 'CAJERO') WHERE id = ?", ownerId);
            var before = jdbc.queryForObject("SELECT md5(row_to_json(s)::text) FROM supervisor_schedules s WHERE id = ?", String.class, added.id());
            assertThat(revalidate(binding)).isFalse();
            assertThatThrownBy(() -> lifecycle.resume(added.id())).isInstanceOf(AccessDeniedException.class)
                    .hasMessage("El monitoreo requiere una identidad JWT vinculada a un administrador activo");
            assertThat(jdbc.queryForObject("SELECT md5(row_to_json(s)::text) FROM supervisor_schedules s WHERE id = ?", String.class, added.id()))
                    .isEqualTo(before);
        } finally {
            jdbc.update("UPDATE usuarios SET rol_id = (SELECT id FROM roles WHERE codigo = 'ADMIN') WHERE id = ?", ownerId);
        }
        assertThat(lifecycle.cancel(added.id()).nextRunAt()).isNull();
    }

    private void assertDuplicate(String instruction, SupervisorScheduleLifecycle.View existing) {
        assertThatThrownBy(() -> lifecycle.create(instruction)).isInstanceOf(BusinessRuleException.class)
                .hasMessage("Ya existe un monitoreo activo o pausado para este objetivo");
        assertThat(lifecycle.read(existing.id())).isEqualTo(existing);
        assertThat(count()).isEqualTo(1);
    }

    private void denied() {
        assertThatThrownBy(() -> lifecycle.create(REQUEST)).isInstanceOf(AccessDeniedException.class);
        assertThat(count()).isZero();
    }

    private void assertMissing(UUID id) {
        for (var operation : java.util.List.<java.util.function.Function<UUID, ?>>of(
                lifecycle::read, lifecycle::pause, lifecycle::resume, lifecycle::cancel)) {
            assertThatThrownBy(() -> operation.apply(id)).isInstanceOf(ResourceNotFoundException.class)
                    .hasMessage("El monitoreo no existe");
        }
    }

    private boolean revalidate(SupervisorSchedule.OwnerBinding binding) {
        return new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).execute(tx ->
                context.getBean(SupervisorScheduleAuthorization.class).isStillAuthorized(binding));
    }

    private static UUID user(String username, String subject, boolean active, String role) {
        return jdbc.queryForObject("""
                INSERT INTO usuarios (username, keycloak_id, email, nombre_completo, activo, rol_id)
                SELECT ?, ?, ?, 'Synthetic', ?, id FROM roles WHERE codigo = ? RETURNING id
                """, UUID.class, username, subject, username + "@example.invalid", active, role);
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_schedules", Integer.class);
    }

    private static void jwt(String issuer, String subject, String username, String authority) {
        // Inject the authenticated result of Spring's resource-server boundary; no token is passed to the API.
        var jwt = Jwt.withTokenValue("synthetic-token").header("alg", "RS256")
                .issuer(issuer).subject(subject).claim("preferred_username", username).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList(authority), username));
    }

    @EnableTransactionManagement
    @EnableMethodSecurity
    static class Security { }
}
