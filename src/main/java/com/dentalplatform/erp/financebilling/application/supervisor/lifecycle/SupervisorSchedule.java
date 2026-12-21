package com.dentalplatform.erp.financebilling.application.supervisor.lifecycle;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;

import java.time.Instant;
import java.util.UUID;

/** Internal persisted schedule; never expose the owner binding in a client view. */
public record SupervisorSchedule(UUID id, OwnerBinding owner, SupervisorObjective objective, Status status,
                                 Instant nextRunAt) {
    public enum Status { ACTIVE, PAUSED, CANCELLED }

    public record OwnerBinding(UUID userId, String issuer, String subject) { }
}
