package com.dentalplatform.erp.financebilling.application.supervisor.lifecycle;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.OwnerBinding;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.Status;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Server-side persistence port. Locks are held until the caller's transaction ends. */
public interface SupervisorScheduleStore {
    Optional<UUID> lockActiveAdmin(String exactSubject);

    Optional<SupervisorSchedule> insert(OwnerBinding owner, SupervisorObjective objective, Instant nextRunAt);

    Optional<SupervisorSchedule> findOwned(UUID id, OwnerBinding owner, boolean lock);

    /** Every schedule bound to exactly this owner (id, issuer and subject), ordered by id. */
    List<SupervisorSchedule> listOwned(OwnerBinding owner);

    SupervisorSchedule changeStatus(SupervisorSchedule locked, Status status, Instant nextRunAt);
}
