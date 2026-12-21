package com.dentalplatform.erp.financebilling.application.supervisor.run;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase;
import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Decision;
import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Finding;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorScheduleAuthorization;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorScheduleStore;
import com.dentalplatform.erp.financebilling.application.supervisor.notification.SupervisorNotificationPort;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun.*;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRunStore.Candidate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class SupervisorRunWorker {
    private static final Duration EVALUATION_LEASE = Duration.ofMinutes(1);
    private final SupervisorScheduleAuthorization authorization;
    private final SupervisorScheduleStore schedules;
    private final SupervisorRunStore runs;
    private final BusinessSupervisorUseCase supervisor;
    private final SupervisorNotificationPort notifications;
    private final Clock clock;
    private final TransactionTemplate tx;

    public SupervisorRunWorker(SupervisorScheduleAuthorization authorization, SupervisorScheduleStore schedules,
                               SupervisorRunStore runs, BusinessSupervisorUseCase supervisor,
                               SupervisorNotificationPort notifications, Clock clock, PlatformTransactionManager transactions) {
        this.authorization = authorization;
        this.schedules = schedules;
        this.runs = runs;
        this.supervisor = supervisor;
        this.notifications = notifications;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    public void tick() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Supervisor tick must run outside a transaction");
        }
        var cutoff = clock.instant();
        tx.executeWithoutResult(status -> runs.abandonExpired(cutoff));
        for (var candidate : runs.due(cutoff)) {
            var claim = tx.execute(status -> claim(candidate));
            if (claim != null) evaluate(candidate, claim);
        }
    }

    private Claim claim(Candidate candidate) {
        var schedule = authorizedActiveSchedule(candidate);
        if (schedule == null || !candidate.dueAt().equals(schedule.nextRunAt())) return null;
        var now = clock.instant();
        if (candidate.dueAt().isAfter(now)) return null;
        var eventId = runs.claim(candidate, now.plus(EVALUATION_LEASE));
        if (eventId.isEmpty()) return null;
        var cadence = Duration.ofMinutes(schedule.objective().cadenceMinutes());
        var elapsed = Duration.between(candidate.dueAt(), now).dividedBy(cadence);
        schedules.changeStatus(schedule, schedule.status(), candidate.dueAt().plus(cadence.multipliedBy(elapsed + 1)));
        return new Claim(eventId.get(), schedule.objective());
    }

    private SupervisorSchedule authorizedActiveSchedule(Candidate candidate) {
        // The lifecycle also locks identity/role first, then the schedule. Never reverse that order.
        if (!authorization.isStillAuthorized(candidate.owner())) return null;
        return schedules.findOwned(candidate.scheduleId(), candidate.owner(), true)
                .filter(schedule -> schedule.status() == SupervisorSchedule.Status.ACTIVE)
                .filter(schedule -> runs.revision(schedule.id()) == candidate.revision()).orElse(null);
    }

    private void evaluate(Candidate candidate, Claim claim) {
        Decision decision;
        try {
            decision = supervisor.decide(claim.objective(), clock.instant());
        } catch (RuntimeException unavailable) {
            tx.executeWithoutResult(status -> runs.endEvaluation(claim.eventId(), State.FAILED));
            return;
        }
        List<Finding> changes = tx.execute(status -> reserveNotification(candidate, claim, decision));
        if (changes == null || changes.isEmpty()) return;

        // Reservation and results have committed. No DB locks span this call; an interrupted attempt is never replayed.
        Notification outcome;
        try {
            outcome = Notification.valueOf(notifications.notify(claim.eventId(),
                    new Decision(decision.evaluatedAt(), changes)).name());
        } catch (RuntimeException ambiguous) {
            outcome = Notification.UNCONFIRMED;
        }
        if (outcome != Notification.UNCONFIRMED) {
            var recorded = outcome;
            tx.executeWithoutResult(status -> runs.setNotification(claim.eventId(), Notification.UNCONFIRMED, recorded));
        }
    }

    private List<Finding> reserveNotification(Candidate candidate, Claim claim, Decision decision) {
        if (authorizedActiveSchedule(candidate) == null) {
            runs.endEvaluation(claim.eventId(), State.SUPERSEDED);
            return List.of();
        }
        var results = decision.findings().stream().map(Result::from).toList();
        if (!runs.saveDecision(claim.eventId(), clock.instant(), decision.evaluatedAt(), results)) return List.of();
        List<Finding> changes = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            var result = results.get(i);
            switch (result.status()) {
                case UNAVAILABLE -> { }
                case NOT_DETECTED -> runs.clearBaseline(candidate.scheduleId(), result.signal());
                case DETECTED -> {
                    if (runs.changeBaseline(candidate.scheduleId(), result.signal(), result.detectionValues())) {
                        changes.add(decision.findings().get(i));
                    }
                }
            }
        }
        var state = !changes.isEmpty() ? Notification.UNCONFIRMED
                : decision.shouldNotify() ? Notification.SUPPRESSED_UNCHANGED : Notification.NO_DETECTION;
        runs.setNotification(claim.eventId(), Notification.NOT_ATTEMPTED, state);
        return changes;
    }

    private record Claim(UUID eventId, SupervisorObjective objective) { }
}
