package com.dentalplatform.erp.financebilling.presentation.graphql;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule;
import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorScheduleLifecycle;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRun.Notification;
import com.dentalplatform.erp.financebilling.application.supervisor.run.SupervisorRunHistory;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Business Supervisor GraphQL surface, separate from {@code ejecutarAgenteErp}. The owner is always the authenticated
 * ADMIN resolved by the proxied use cases; no operation accepts an owner identity from the client.
 */
@Controller
public class SupervisorGraphQLController {
    private static final int MAX_RUNS = 100;
    private final SupervisorScheduleLifecycle lifecycle;
    private final SupervisorRunHistory history;

    public SupervisorGraphQLController(SupervisorScheduleLifecycle lifecycle, SupervisorRunHistory history) {
        this.lifecycle = lifecycle;
        this.history = history;
    }

    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public MonitoreoNegocio crearMonitoreoNegocio(@Argument String instruccion) {
        return view(lifecycle.create(instruccion));
    }

    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public MonitoreoNegocio pausarMonitoreoNegocio(@Argument UUID monitoreoId) {
        return view(lifecycle.pause(monitoreoId));
    }

    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public MonitoreoNegocio reanudarMonitoreoNegocio(@Argument UUID monitoreoId) {
        return view(lifecycle.resume(monitoreoId));
    }

    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public MonitoreoNegocio cancelarMonitoreoNegocio(@Argument UUID monitoreoId) {
        return view(lifecycle.cancel(monitoreoId));
    }

    @QueryMapping
    @PreAuthorize("hasRole('ADMIN')")
    public List<MonitoreoNegocio> listarMonitoreosNegocio() {
        return lifecycle.list().stream().map(SupervisorGraphQLController::view).toList();
    }

    @QueryMapping
    @PreAuthorize("hasRole('ADMIN')")
    public List<EjecucionMonitoreo> listarEjecucionesMonitoreo(@Argument UUID monitoreoId, @Argument Integer limite) {
        // The schema argument is nullable: an explicit null means the documented default, not a server error.
        if (limite == null) {
            limite = 20;
        }
        if (limite < 1 || limite > MAX_RUNS) {
            throw new BusinessRuleException("El límite debe estar entre 1 y " + MAX_RUNS);
        }
        return history.latest(monitoreoId).stream().limit(limite).map(SupervisorGraphQLController::view).toList();
    }

    private static MonitoreoNegocio view(SupervisorScheduleLifecycle.View schedule) {
        return new MonitoreoNegocio(schedule.id(), schedule.status(), schedule.objective().cadenceMinutes(),
                schedule.objective().signals().stream().sorted(Comparator.naturalOrder()).toList(), schedule.nextRunAt());
    }

    private static EjecucionMonitoreo view(SupervisorRun run) {
        return new EjecucionMonitoreo(run.eventId(), run.dueAt(), run.evaluatedAt(), run.state(),
                run.results().stream().map(r -> new HallazgoMonitoreo(r.signal(), r.status(), r.message(),
                        r.recommendation())).toList(),
                new NotificacionMonitoreo(run.notification(), run.notification() == Notification.WEBHOOK_ACCEPTED, false));
    }

    public record MonitoreoNegocio(UUID id, SupervisorSchedule.Status estado, int frecuenciaMinutos,
                                   List<Signal> senales, Instant proximaEjecucion) { }

    public record EjecucionMonitoreo(UUID eventoId, Instant vencimiento, Instant evaluadaEn, SupervisorRun.State estado,
                                     List<HallazgoMonitoreo> hallazgos, NotificacionMonitoreo notificacion) { }

    public record HallazgoMonitoreo(Signal senal, Status estado, String mensaje, String recomendacion) { }

    /** Acceptance by the n8n webhook is not delivery; delivery is never confirmed by this service. */
    public record NotificacionMonitoreo(Notification resultado, boolean aceptadaPorN8n, boolean entregaConfirmada) { }
}
