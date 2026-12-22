package com.dentalplatform.erp.financebilling.application.supervisor.lifecycle;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.Status;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;
import com.dentalplatform.erp.shared.domain.exception.ResourceNotFoundException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.Status.*;

@Service
@Transactional
@PreAuthorize("hasRole('ADMIN')")
public class SupervisorScheduleLifecycle {
    private final SupervisorScheduleStore store;
    private final SupervisorScheduleAuthorization authorization;
    private final Clock clock;

    public SupervisorScheduleLifecycle(SupervisorScheduleStore store, SupervisorScheduleAuthorization authorization,
                                       Clock clock) {
        this.store = store;
        this.authorization = authorization;
        this.clock = clock;
    }

    public record View(UUID id, SupervisorObjective objective, Status status, Instant nextRunAt) { }

    public View create(String instruction) {
        var owner = authorization.currentAdmin();
        var objective = SupervisorObjective.parse(instruction);
        return store.insert(owner, objective, nextRun(objective)).map(SupervisorScheduleLifecycle::view)
                .orElseThrow(() -> new BusinessRuleException("Ya existe un monitoreo activo o pausado para este objetivo"));
    }

    public List<View> list() {
        return store.listOwned(authorization.currentAdmin()).stream().map(SupervisorScheduleLifecycle::view).toList();
    }

    public View read(UUID id) { return view(owned(id, false)); }
    public View pause(UUID id) { return transition(id, PAUSED); }
    public View resume(UUID id) { return transition(id, ACTIVE); }
    public View cancel(UUID id) { return transition(id, CANCELLED); }

    private View transition(UUID id, Status target) {
        var schedule = owned(id, true);
        if (schedule.status() == target) return view(schedule);
        if (schedule.status() == CANCELLED) {
            throw new BusinessRuleException("El monitoreo cancelado no puede modificarse");
        }
        return view(store.changeStatus(schedule, target, target == ACTIVE ? nextRun(schedule.objective()) : null));
    }

    private SupervisorSchedule owned(UUID id, boolean lock) {
        return store.findOwned(id, authorization.currentAdmin(), lock)
                .orElseThrow(() -> new ResourceNotFoundException("El monitoreo no existe"));
    }

    private Instant nextRun(SupervisorObjective objective) {
        return clock.instant().plusSeconds(60L * objective.cadenceMinutes());
    }

    private static View view(SupervisorSchedule schedule) {
        return new View(schedule.id(), schedule.objective(), schedule.status(), schedule.nextRunAt());
    }
}
