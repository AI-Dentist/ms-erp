package com.dentalplatform.erp.financebilling.infrastructure.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRunWorker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "erp.supervisor.schedule.enabled", havingValue = "true")
public class SupervisorRunSchedule {
    private final SupervisorRunWorker worker;

    public SupervisorRunSchedule(SupervisorRunWorker worker) { this.worker = worker; }

    @Scheduled(fixedDelayString = "${erp.supervisor.schedule.poll-delay-ms:10000}")
    public void poll() { worker.tick(); }
}
