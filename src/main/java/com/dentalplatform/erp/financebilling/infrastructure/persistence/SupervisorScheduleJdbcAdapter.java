package com.dentalplatform.erp.financebilling.infrastructure.persistence;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.OwnerBinding;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.Status;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorScheduleStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class SupervisorScheduleJdbcAdapter implements SupervisorScheduleStore {
    private static final RowMapper<SupervisorSchedule> ROW = (rs, n) -> {
        var owner = new OwnerBinding(rs.getObject("owner_id", UUID.class), rs.getString("owner_issuer"),
                rs.getString("owner_subject"));
        var signals = EnumSet.noneOf(Signal.class);
        int mask = rs.getInt("signal_mask");
        for (Signal signal : Signal.values()) {
            if ((mask & bit(signal)) != 0) signals.add(signal);
        }
        var objective = new SupervisorObjective(rs.getInt("cadence_minutes"), signals);
        var next = rs.getObject("next_run_at", OffsetDateTime.class);
        return new SupervisorSchedule(rs.getObject("id", UUID.class), owner, objective,
                Status.valueOf(rs.getString("status")), next == null ? null : next.toInstant());
    };
    private final JdbcTemplate jdbc;

    public SupervisorScheduleJdbcAdapter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public Optional<UUID> lockActiveAdmin(String exactSubject) {
        // A single locked lookup prevents concurrent changes to the identity, active flag or role.
        return jdbc.query("""
                SELECT u.id FROM usuarios u JOIN roles r ON r.id = u.rol_id
                WHERE u.keycloak_id = ? AND u.activo AND r.codigo = 'ADMIN'
                FOR SHARE OF u, r
                """, (rs, n) -> rs.getObject("id", UUID.class), exactSubject).stream().findFirst();
    }

    @Override
    public Optional<SupervisorSchedule> insert(OwnerBinding owner, SupervisorObjective objective, Instant nextRunAt) {
        int mask = objective.signals().stream().mapToInt(SupervisorScheduleJdbcAdapter::bit).sum();
        return jdbc.query("""
                INSERT INTO supervisor_schedules (owner_id, owner_issuer, owner_subject, cadence_minutes,
                                                  signal_mask, status, next_run_at)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?)
                ON CONFLICT (owner_id, owner_issuer, owner_subject, cadence_minutes, signal_mask)
                    WHERE status <> 'CANCELLED' DO NOTHING
                RETURNING *
                """, ROW, owner.userId(), owner.issuer(), owner.subject(), objective.cadenceMinutes(), mask,
                nextRunAt.atOffset(ZoneOffset.UTC)).stream().findFirst();
    }

    @Override
    public Optional<SupervisorSchedule> findOwned(UUID id, OwnerBinding owner, boolean lock) {
        return jdbc.query("""
                SELECT * FROM supervisor_schedules
                WHERE id = ? AND owner_id = ? AND owner_issuer = ? AND owner_subject = ?
                """ + (lock ? "FOR UPDATE" : ""), ROW, id, owner.userId(), owner.issuer(), owner.subject())
                .stream().findFirst();
    }

    @Override
    public List<SupervisorSchedule> listOwned(OwnerBinding owner) {
        return jdbc.query("""
                SELECT * FROM supervisor_schedules
                WHERE owner_id = ? AND owner_issuer = ? AND owner_subject = ? ORDER BY id
                """, ROW, owner.userId(), owner.issuer(), owner.subject());
    }

    @Override
    public SupervisorSchedule changeStatus(SupervisorSchedule locked, Status status, Instant nextRunAt) {
        return jdbc.queryForObject("""
                UPDATE supervisor_schedules SET status = ?, next_run_at = ? WHERE id = ? RETURNING *
                """, ROW, status.name(), nextRunAt == null ? null : nextRunAt.atOffset(ZoneOffset.UTC), locked.id());
    }

    private static int bit(Signal signal) {
        return switch (signal) {
            case OVERDUE_DEBT -> 1;
            case FALLING_INCOME -> 2;
            case STOCK_SHORTAGE -> 4;
        };
    }
}
