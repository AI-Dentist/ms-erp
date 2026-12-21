package com.dentalplatform.erp.financebilling.application.supervisor.run;

import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorScheduleLifecycle;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class SupervisorRunHistory {
    private final SupervisorScheduleLifecycle lifecycle;
    private final SupervisorRunStore runs;

    public SupervisorRunHistory(SupervisorScheduleLifecycle lifecycle, SupervisorRunStore runs) {
        this.lifecycle = lifecycle;
        this.runs = runs;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public List<SupervisorRun> latest(UUID scheduleId) {
        lifecycle.read(scheduleId);
        return runs.latest(scheduleId);
    }
}
