package com.dentalplatform.erp.financebilling.application.supervisor.lifecycle;

import com.dentalplatform.erp.financebilling.application.supervisor.lifecycle.SupervisorSchedule.OwnerBinding;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class SupervisorScheduleAuthorization {
    private final SupervisorScheduleStore store;
    private final Environment environment;

    public SupervisorScheduleAuthorization(SupervisorScheduleStore store, Environment environment) {
        this.store = store;
        this.environment = environment;
    }

    OwnerBinding currentAdmin() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()
                || jwt.getToken().getIssuer() == null || jwt.getToken().getSubject() == null
                || jwt.getToken().getSubject().isBlank()) {
            throw denied();
        }
        String issuer = jwt.getToken().getIssuer().toString();
        String subject = jwt.getToken().getSubject();
        if (!matchesIssuer(issuer)) throw denied();
        return store.lockActiveAdmin(subject).map(id -> new OwnerBinding(id, issuer, subject))
                .orElseThrow(SupervisorScheduleAuthorization::denied);
    }

    /** Internal worker API: revalidate the persisted binding inside the transaction that uses it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isStillAuthorized(OwnerBinding binding) {
        return matchesIssuer(binding.issuer())
                && store.lockActiveAdmin(binding.subject()).filter(binding.userId()::equals).isPresent();
    }

    private boolean matchesIssuer(String issuer) {
        boolean localHeaderChain = environment.matchesProfiles("local")
                && environment.getProperty("erp.security.local-dev-user.enabled", Boolean.class, false);
        String configured = environment.getProperty(localHeaderChain ? "erp.security.local-dev-user.jwt-issuer-uri"
                : "spring.security.oauth2.resourceserver.jwt.issuer-uri", "").trim();
        return !configured.isEmpty() && configured.equals(issuer);
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("El monitoreo requiere una identidad JWT vinculada a un administrador activo");
    }
}
