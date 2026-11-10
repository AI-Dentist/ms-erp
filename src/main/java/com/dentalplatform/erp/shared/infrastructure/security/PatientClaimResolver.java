package com.dentalplatform.erp.shared.infrastructure.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Resolves patient scope only from the verified access token, never from local identities. */
@Component
public class PatientClaimResolver {
    public UUID patientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) {
            throw denied();
        }
        Object value = jwt.getToken().getClaims().get("paciente_id");
        if (!(value instanceof String text)) {
            throw denied();
        }
        try {
            UUID id = UUID.fromString(text);
            if (!id.toString().equalsIgnoreCase(text)) {
                throw denied();
            }
            return id;
        } catch (IllegalArgumentException exception) {
            throw denied();
        }
    }

    private AccessDeniedException denied() {
        return new AccessDeniedException("Se requiere un JWT con paciente_id válido");
    }
}
