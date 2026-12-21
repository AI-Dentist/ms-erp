package com.dentalplatform.erp.financebilling.application.supervisor.notification;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Decision;
import java.util.UUID;

/** Dedicated internal supervisor alert transport. */
@FunctionalInterface
public interface SupervisorNotificationPort {
    Outcome notify(UUID eventId, Decision decision);

    enum Outcome { DISABLED, NOT_CONFIGURED, NO_DETECTION, INVALID_DECISION, WEBHOOK_ACCEPTED, WEBHOOK_REJECTED, UNCONFIRMED }
}
