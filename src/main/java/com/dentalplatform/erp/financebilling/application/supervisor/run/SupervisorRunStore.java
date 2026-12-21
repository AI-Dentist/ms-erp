package com.dentalplatform.erp.financebilling.application.supervisor.run;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.OwnerBinding;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SupervisorRunStore {
    record Candidate(UUID scheduleId, OwnerBinding owner, Instant dueAt, long revision) { }

    List<Candidate> due(Instant cutoff);
    long revision(UUID lockedScheduleId);
    Optional<UUID> claim(Candidate candidate, Instant expiresAt);
    void abandonExpired(Instant now);
    void endEvaluation(UUID eventId, State state);
    boolean saveDecision(UUID eventId, Instant now, Instant evaluatedAt, List<Result> results);
    void clearBaseline(UUID scheduleId, Signal signal);
    boolean changeBaseline(UUID scheduleId, Signal signal, List<String> values);
    void setNotification(UUID eventId, Notification expected, Notification next);
    List<SupervisorRun> latest(UUID scheduleId);
}
