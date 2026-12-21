package com.dentalplatform.erp.financebilling.infrastructure.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.OwnerBinding;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun.*;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRunStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class SupervisorRunJdbcAdapter implements SupervisorRunStore {
    private static final TypeReference<List<Result>> RESULTS = new TypeReference<>() { };
    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public SupervisorRunJdbcAdapter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override public List<Candidate> due(Instant cutoff) {
        return jdbc.query("""
                SELECT id, owner_id, owner_issuer, owner_subject, next_run_at, lifecycle_revision
                FROM supervisor_schedules WHERE status = 'ACTIVE' AND next_run_at <= ?
                ORDER BY next_run_at, id
                """, (rs, n) -> new Candidate(rs.getObject("id", UUID.class),
                new OwnerBinding(rs.getObject("owner_id", UUID.class), rs.getString("owner_issuer"), rs.getString("owner_subject")),
                time(rs, "next_run_at"), rs.getLong("lifecycle_revision")), offset(cutoff));
    }

    @Override public long revision(UUID lockedScheduleId) {
        return jdbc.queryForObject("SELECT lifecycle_revision FROM supervisor_schedules WHERE id = ?",
                Long.class, lockedScheduleId);
    }

    @Override public Optional<UUID> claim(Candidate candidate, Instant expiresAt) {
        return jdbc.query("""
                INSERT INTO supervisor_runs (schedule_id, due_at, evaluation_expires_at, state)
                VALUES (?, ?, ?, 'EVALUATING') ON CONFLICT DO NOTHING RETURNING event_id
                """, (rs, n) -> rs.getObject(1, UUID.class), candidate.scheduleId(), offset(candidate.dueAt()),
                offset(expiresAt)).stream().findFirst();
    }

    @Override public void abandonExpired(Instant now) {
        jdbc.update("""
                UPDATE supervisor_runs SET state = 'ABANDONED'
                WHERE state = 'EVALUATING' AND evaluation_expires_at <= ?
                """, offset(now));
    }

    @Override public void endEvaluation(UUID eventId, State state) {
        jdbc.update("UPDATE supervisor_runs SET state = ? WHERE event_id = ? AND state = 'EVALUATING'",
                state.name(), eventId);
    }

    @Override public boolean saveDecision(UUID eventId, Instant now, Instant evaluatedAt, List<Result> results) {
        return jdbc.update("""
                UPDATE supervisor_runs SET state = 'COMPLETED', evaluated_at = ?, results = CAST(? AS jsonb)
                WHERE event_id = ? AND state = 'EVALUATING' AND evaluation_expires_at > ?
                """, offset(evaluatedAt), json.writeValueAsString(results), eventId, offset(now)) == 1;
    }

    @Override public void clearBaseline(UUID scheduleId, Signal signal) {
        jdbc.update("DELETE FROM supervisor_detection_baselines WHERE schedule_id = ? AND signal = ?",
                scheduleId, signal.name());
    }

    @Override public boolean changeBaseline(UUID scheduleId, Signal signal, List<String> values) {
        return jdbc.update("""
                INSERT INTO supervisor_detection_baselines (schedule_id, signal, detected_values)
                VALUES (?, ?, CAST(? AS jsonb)) ON CONFLICT (schedule_id, signal) DO UPDATE
                SET detected_values = EXCLUDED.detected_values
                WHERE supervisor_detection_baselines.detected_values IS DISTINCT FROM EXCLUDED.detected_values
                """, scheduleId, signal.name(), json.writeValueAsString(values)) == 1;
    }

    @Override public void setNotification(UUID eventId, Notification expected, Notification next) {
        jdbc.update("UPDATE supervisor_runs SET notification = ? WHERE event_id = ? AND notification = ?",
                next.name(), eventId, expected.name());
    }

    @Override public List<SupervisorRun> latest(UUID scheduleId) {
        return jdbc.query("""
                SELECT event_id, due_at, evaluated_at, state, results, notification FROM supervisor_runs
                WHERE schedule_id = ? ORDER BY due_at DESC LIMIT 100
                """, (rs, n) -> new SupervisorRun(rs.getObject("event_id", UUID.class), time(rs, "due_at"),
                time(rs, "evaluated_at"), State.valueOf(rs.getString("state")),
                json.readValue(rs.getString("results"), RESULTS), Notification.valueOf(rs.getString("notification"))),
                scheduleId);
    }

    private static OffsetDateTime offset(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
